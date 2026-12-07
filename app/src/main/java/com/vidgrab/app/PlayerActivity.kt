package com.vidgrab.app

import android.app.PictureInPictureParams
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.net.Uri
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Rational
import android.view.GestureDetector
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.C
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.ScaleAndRotateTransformation
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.PlayerView
import com.vidgrab.app.core.CookieStore
import com.vidgrab.app.core.DiagLog
import com.vidgrab.app.core.PlaybackStore
import com.vidgrab.app.ui.syncStatusBarOnly
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 边缓冲边播放：直接把检测到的 m3u8 / mpd / mp4 交给 ExoPlayer，
 * 并带上浏览器里的 Cookie / Referer / User-Agent。
 * 支持倍速（右半屏长按 0.5x~4x 调节）、横竖屏切换、字幕轨、亮度手势、
 * 画中画与断点续播。1.5.0 起新增手动画面旋转、锁定防误触与剧集连播。
 */
@UnstableApi
class PlayerActivity : ComponentActivity() {

    /** 屏幕方向策略：自动按视频比例、强制横屏、强制竖屏 */
    private enum class OrientationMode(val label: String) {
        AUTO("⟳ 自动"),
        LANDSCAPE("⟳ 横屏"),
        PORTRAIT("⟳ 竖屏")
    }

    private var player: ExoPlayer? = null
    private var playerView: PlayerView? = null
    private var overlay: LinearLayout? = null
    private var subtitleLabel = "字幕"
    private var settingsPopup: PopupWindow? = null
    private var subtitleIndex = 0
    private var currentUrl: String = ""

    // 1.5.0：手动画面旋转（0/90/180/270），兜底旋转元数据错误的视频
    private var manualRotation = 0
    // 1.5.0：剧集连播列表与当前集
    private val playlistUrls = mutableListOf<String>()
    private val playlistTitles = mutableListOf<String>()
    private var playlistIndex = 0
    // 1.5.0：播放页锁定（防误触）
    private var locked = false

    // 倍速：长按画面上下滑临时调速、松手恢复基准；面板可选「自动」或手动档
    private val manualSpeeds =
        listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f, 3.0f, 4.0f)
    private var speed = 1.0f              // 当前生效倍速
    private var manualSpeed = 1.0f        // 手动档基准
    private var autoSpeedEnabled = false  // 是否使用「自动」档
    private val speedChips = LinkedHashMap<Float, TextView>()
    private var autoSpeedChip: TextView? = null
    private var speedPanel: LinearLayout? = null
    private var panelScrim: View? = null
    private var centerHint: TextView? = null

    // 长按临时调速状态
    private var tempSpeedActive = false
    private var tempSpeedBase = 1.0f
    private var tempDownY = 0f
    private var tempDownX = 0f
    private var tempDownTime = 0L
    private var tempIsRightHalf = false
    private var longPressTimeout = 500L
    private var touchSlop = 8f
    private val speedHintHandler = Handler(Looper.getMainLooper())
    private val hideSpeedHintRunnable = Runnable {
        centerHint?.animate()?.alpha(0f)?.setDuration(180)
            ?.withEndAction {
                centerHint?.visibility = View.GONE
                centerHint?.alpha = 1f
            }?.start()
    }

    // 横竖屏：视频原始比例决定「自动」模式下是否横放
    private var orientationMode = OrientationMode.AUTO
    private var videoSizeKnown = false
    private var videoIsLandscape = false
    private var videoWidth = 0
    private var videoHeight = 0
    private lateinit var gestureDetector: GestureDetector

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        longPressTimeout = ViewConfiguration.getLongPressTimeout().toLong()
        touchSlop = ViewConfiguration.get(this).scaledTouchSlop.toFloat()
        val url = intent.getStringExtra(EXTRA_URL)
        if (url.isNullOrBlank()) {
            finish()
            return
        }
        currentUrl = url
        val title = intent.getStringExtra(EXTRA_TITLE)
        // 剧集连播：读取可选的分集列表，当前 URL 必须落在这个列表里
        val listUrls = intent.getStringArrayExtra(EXTRA_PLAYLIST_URLS)
        val listTitles = intent.getStringArrayExtra(EXTRA_PLAYLIST_TITLES)
        if (listUrls != null && listUrls.isNotEmpty()) {
            playlistUrls.addAll(listUrls)
            playlistTitles.addAll(listTitles ?: listUrls)
            playlistIndex = intent.getIntExtra(EXTRA_PLAYLIST_INDEX, 0).coerceIn(0, listUrls.size - 1)
            val idx = listUrls.indexOf(url)
            if (idx >= 0) playlistIndex = idx
        } else {
            playlistUrls.add(url)
            playlistTitles.add(title ?: url)
            playlistIndex = 0
        }

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val dark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        syncStatusBarOnly(this, dark)

        val mediaSource = mediaSourceFor(url)

        // 硬解不兼容（部分 vivo 机型对 B 站 VFR/High profile 会有掉帧）时自动回退软解
        val renderersFactory = androidx.media3.exoplayer.DefaultRenderersFactory(this)
            .setEnableDecoderFallback(true)
        val loadControl = androidx.media3.exoplayer.DefaultLoadControl.Builder()
            .setBufferDurationsMs(30_000, 120_000, 2_000, 5_000)
            .build()
        val exoPlayer = ExoPlayer.Builder(this, renderersFactory)
            .setLoadControl(loadControl)
            .build()
        player = exoPlayer
        exoPlayer.setMediaSource(mediaSource)
        exoPlayer.playWhenReady = true
        // 丢帧统计写入诊断日志：判断卡顿来自解码还是播放器
        exoPlayer.addAnalyticsListener(object : androidx.media3.exoplayer.analytics.AnalyticsListener {
            override fun onRenderedFirstFrame(
                eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime,
                output: Any,
                renderTimeMs: Long
            ) {
                DiagLog.w("Player", "first frame cost=${renderTimeMs}ms")
            }

            override fun onDroppedVideoFrames(
                eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime,
                droppedFrames: Int,
                elapsedMs: Long
            ) {
                DiagLog.w("Player", "dropped=$droppedFrames in ${elapsedMs}ms")
            }

            override fun onVideoInputFormatChanged(
                eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime,
                format: androidx.media3.common.Format,
                decoderReuseEvaluation: androidx.media3.exoplayer.DecoderReuseEvaluation?
            ) {
                DiagLog.w("Player", "format=${format.sampleMimeType} ${format.width}x${format.height} fps=${format.frameRate}")
            }
        })
        exoPlayer.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                Toast.makeText(
                    this@PlayerActivity,
                    "播放失败：${error.errorCodeName}",
                    Toast.LENGTH_LONG
                ).show()
            }

            override fun onTracksChanged(tracks: androidx.media3.common.Tracks) {
                updateSubtitleLabel()
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                // Media3 1.6 起旋转由渲染器统一应用，这里拿到的宽高即可判断横竖
                val w = videoSize.width
                val h = videoSize.height
                if (w <= 0 || h <= 0) return
                videoWidth = w
                videoHeight = h
                videoIsLandscape = w > h
                videoSizeKnown = true
                applyOrientation()
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED) {
                    onPlaybackEnded()
                }
            }
        })
        exoPlayer.prepare()

        val resumeMs = PlaybackStore.position(this, url)
        if (resumeMs > 5_000) {
            exoPlayer.seekTo(resumeMs)
            Toast.makeText(this, "已从上次位置继续", Toast.LENGTH_SHORT).show()
        }

        val view = GesturePlayerView(this@PlayerActivity).apply {
            player = exoPlayer
            useController = true
            setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING)
            setKeepContentOnPlayerReset(true)
            keepScreenOn = true
        }
        playerView = view
        // 手势监听在视图上屏前装好，避免首帧触摸时 lateinit 未初始化
        installGestures(view)
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(
                view,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    Gravity.CENTER
                )
            )
        }
        val topBar = buildOverlay()
        overlay = topBar
        root.addView(
            topBar,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.END
            )
        )
        updateOverlayMargins()
        // 倍速面板：半透明遮罩 + 底部面板，点遮罩或按返回键关闭
        val scrim = View(this).apply {
            setBackgroundColor(0x66000000)
            isClickable = true
            setOnClickListener { hideSpeedPanel() }
            visibility = View.GONE
        }
        panelScrim = scrim
        root.addView(
            scrim,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        val panel = buildSpeedPanel()
        speedPanel = panel
        root.addView(
            panel,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            ).apply { setMargins(dp(16), 0, dp(16), dp(96)) }
        )
        // 长按临时调速时画面中央显示当前倍速
        val hint = TextView(this).apply {
            text = "1.0x"
            setTextColor(Color.WHITE)
            textSize = 20f
            setPadding(dp(18), dp(10), dp(18), dp(10))
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(0xCC000000.toInt())
            }
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        centerHint = hint
        root.addView(
            hint,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        )
        setContentView(root)

        registerBackHandling()

        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, root).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        title?.let { Toast.makeText(this, it, Toast.LENGTH_SHORT).show() }
    }

    private fun buildOverlay(): LinearLayout {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val settings = overlayButton("⚙ 设置").also { b ->
            b.setOnClickListener { showSettingsMenu(b) }
        }
        bar.addView(settings)
        return bar
    }

    /** 右下角设置菜单：屏幕方向 / 画面旋转 / 倍速 / 字幕 / 锁定 / 画中画 */
    private fun showSettingsMenu(anchor: View) {
        if (settingsPopup != null) {
            dismissSettingsMenu()
            return
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(6), dp(6), dp(6), dp(6))
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(0xF2171C22.toInt())
            }
        }
        content.addView(menuItem("屏幕方向：${orientationLabel()}") {
            cycleOrientation()
            dismissSettingsMenu()
        })
        content.addView(menuItem("画面旋转 ${manualRotation}°") {
            cycleRotation()
            dismissSettingsMenu()
        })
        content.addView(menuItem("倍速  ${speedButtonLabel()}") {
            dismissSettingsMenu()
            showSpeedPanel()
        })
        content.addView(menuItem(subtitleLabel) {
            cycleSubtitle()
            dismissSettingsMenu()
        })
        content.addView(menuItem(if (locked) "🔓 解锁" else "🔒 锁定") {
            toggleLock()
            dismissSettingsMenu()
        })
        content.addView(menuItem("画中画") {
            dismissSettingsMenu()
            enterPip()
        })
        val popup = PopupWindow(content, dp(200), ViewGroup.LayoutParams.WRAP_CONTENT, true)
        popup.isOutsideTouchable = true
        popup.isFocusable = true
        settingsPopup = popup
        // 右下角弹出：菜单向上，右缘对齐按钮右缘
        content.measure(
            View.MeasureSpec.makeMeasureSpec(dp(200), View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        val xOff = anchor.width - dp(200)
        val yOff = -anchor.height - content.measuredHeight - dp(4)
        popup.showAsDropDown(anchor, xOff, yOff)
    }

    private fun dismissSettingsMenu() {
        settingsPopup?.dismiss()
        settingsPopup = null
    }

    private fun menuItem(label: String, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        setTextColor(Color.WHITE)
        textSize = 13f
        setPadding(dp(14), dp(11), dp(14), dp(11))
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
    }

    private fun overlayButton(label: String): TextView = TextView(this).apply {
        text = label
        setTextColor(Color.WHITE)
        textSize = 13f
        setPadding(dp(10), dp(6), dp(10), dp(6))
        setBackgroundColor(0x66000000)
        isClickable = true
        isFocusable = true
    }

    /**
     * 视频区（非底部进度条）接管手势：
     * - 左半屏上下滑 → 亮度（交给 GestureDetector）
     * - 右半屏长按后上下滑 → 临时倍速，松手恢复基准倍速
     * - 双击 → 暂停 / 播放
     */
    private inner class GesturePlayerView(context: Context) : PlayerView(context) {
        override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
            // 锁定后屏蔽所有手势（设置按钮在 PlayerView 之外，仍可解锁）
            if (locked) return true
            val inVideoArea = ev.y < height * 0.78f
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (inVideoArea) {
                        tempDownY = ev.y
                        tempDownX = ev.x
                        tempDownTime = SystemClock.uptimeMillis()
                        tempSpeedActive = false
                        tempIsRightHalf = ev.x >= width / 2f
                    }
                }
                MotionEvent.ACTION_MOVE -> {
                    if (inVideoArea && tempDownTime > 0) {
                        val held = SystemClock.uptimeMillis() - tempDownTime
                        val moved = abs(ev.y - tempDownY) + abs(ev.x - tempDownX)
                        if (!tempSpeedActive && tempIsRightHalf && held >= longPressTimeout && moved <= touchSlop * 2f) {
                            tempSpeedActive = true
                            tempSpeedBase = speed
                            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                        }
                        if (tempSpeedActive) {
                            applyTempSpeedFromDrag(ev.y)
                            return true
                        }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (tempSpeedActive) {
                        restoreBaseSpeed()
                        tempSpeedActive = false
                        tempDownTime = 0
                        return true
                    }
                    tempDownTime = 0
                }
            }
            if (!tempSpeedActive && inVideoArea) {
                gestureDetector.onTouchEvent(ev)
            }
            return super.dispatchTouchEvent(ev)
        }

        override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
            super.onLayout(changed, left, top, right, bottom)
            // 隐藏 Media3 默认控制条自带的设置齿轮，只保留我们右下角的「设置」按钮
            findViewById<View>(androidx.media3.ui.R.id.exo_settings)?.visibility = View.GONE
        }
    }

    private fun installGestures(view: PlayerView) {
        gestureDetector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true

            override fun onScroll(
                e1: MotionEvent?,
                e2: MotionEvent,
                distanceX: Float,
                distanceY: Float
            ): Boolean {
                if (e1 == null || view.height <= 0) return false
                val delta = (e1.y - e2.y) / view.height
                if (abs(delta) < 0.01f) return false
                // 左半屏调亮度；右半屏普通滑动不动作，倍速只走长按
                if (e1.x < view.width / 2f) {
                    adjustBrightness(delta)
                }
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                togglePlayPause()
                return true
            }

            override fun onFling(
                e1: MotionEvent?,
                e2: MotionEvent,
                velocityX: Float,
                velocityY: Float
            ): Boolean {
                if (e1 == null || view.width <= 0) return false
                val dx = e2.x - e1.x
                val dy = e2.y - e1.y
                // 只认横向快滑，避免和亮度/倍速的纵向手势冲突
                if (abs(dx) < abs(dy) || abs(dx) < view.width * 0.15f) return false
                if (abs(velocityX) < 600f) return false
                playAdjacent(if (dx < 0) 1 else -1)
                return true
            }
        })
    }

    // ---------------- 长按临时调速 ----------------

    private fun applyTempSpeedFromDrag(currentY: Float) {
        val view = playerView ?: return
        if (view.height <= 0) return
        // 上滑为正：以当前基准倍速所在档位为起点，整屏高度扫完 0.5x~4.0x 全部档位
        val deltaY = tempDownY - currentY
        val step = view.height / (manualSpeeds.size - 1).toFloat()
        val baseIndex = nearestSpeedIndex(tempSpeedBase)
        val offset = (deltaY / step).roundToInt()
        val targetIndex = (baseIndex + offset).coerceIn(0, manualSpeeds.size - 1)
        val target = manualSpeeds[targetIndex]
        player?.playbackParameters = PlaybackParameters(target, 1f)
        centerHint?.text = formatSpeed(target)
        centerHint?.alpha = 1f
        centerHint?.visibility = View.VISIBLE
        // 显示一小会后自动淡出，不长时间遮挡画面
        speedHintHandler.removeCallbacks(hideSpeedHintRunnable)
        speedHintHandler.postDelayed(hideSpeedHintRunnable, 800)
    }

    private fun nearestSpeedIndex(value: Float): Int =
        manualSpeeds.indices.minByOrNull { abs(manualSpeeds[it] - value) } ?: 2

    private fun restoreBaseSpeed() {
        centerHint?.visibility = View.GONE
        speedHintHandler.removeCallbacks(hideSpeedHintRunnable)
        applySpeedToPlayerAndUI()
    }

    // ---------------- 倍速面板 ----------------

    private fun buildSpeedPanel(): LinearLayout {
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(14), dp(12), dp(14), dp(10))
            background = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(0xF2171C22.toInt())
            }
            visibility = View.GONE
        }
        panel.addView(TextView(this).apply {
            text = "播放倍速"
            setTextColor(0xFFAEBDC9.toInt())
            textSize = 12f
            setPadding(0, 0, 0, dp(8))
        })
        // 第一行：「自动」占一整行，按视频时长自动选倍速
        val autoChip = TextView(this).apply {
            text = "自动（1.0x）"
            textSize = 13f
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, dp(10))
            isClickable = true
            setOnClickListener {
                enableAutoSpeed()
                hideSpeedPanel()
                Toast.makeText(
                    this@PlayerActivity,
                    "已回到自动倍速 1.0x",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
        autoSpeedChip = autoChip
        panel.addView(
            autoChip,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
        // 手动档分两行：第一行 5 档、第二行 4 档
        manualSpeeds.chunked(5).forEachIndexed { rowIndex, rowSpeeds ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
            }
            rowSpeeds.forEach { value ->
                val chip = TextView(this).apply {
                    text = formatSpeed(value)
                    textSize = 13f
                    gravity = Gravity.CENTER
                    setPadding(0, dp(8), 0, dp(8))
                    isClickable = true
                    setOnClickListener {
                        applyManualSpeed(value)
                        hideSpeedPanel()
                        Toast.makeText(
                            this@PlayerActivity,
                            "播放倍速 ${formatSpeed(value)}",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
                speedChips[value] = chip
                val lp = LinearLayout.LayoutParams(
                    0,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    1f
                )
                lp.marginStart = dp(3)
                lp.marginEnd = dp(3)
                row.addView(chip, lp)
            }
            val rowParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            if (rowIndex > 0) rowParams.topMargin = dp(4)
            panel.addView(row, rowParams)
        }
        panel.addView(TextView(this).apply {
            text = "右侧长按上下滑调倍速，左侧上下滑调亮度"
            setTextColor(0xFF7C8A96.toInt())
            textSize = 10f
            setPadding(0, dp(8), 0, 0)
        })
        return panel
    }

    private fun showSpeedPanel() {
        val panel = speedPanel ?: return
        if (panel.visibility == View.VISIBLE) return
        updateSpeedChipHighlight()
        panelScrim?.visibility = View.VISIBLE
        panel.visibility = View.VISIBLE
        panel.alpha = 0f
        panel.translationY = dp(20).toFloat()
        panel.animate().alpha(1f).translationY(0f).setDuration(160).start()
    }

    private fun hideSpeedPanel() {
        val panel = speedPanel ?: return
        if (panel.visibility != View.VISIBLE) return
        panel.animate().alpha(0f).translationY(dp(16).toFloat()).setDuration(120)
            .withEndAction {
                panel.visibility = View.GONE
                panel.alpha = 1f
                panel.translationY = 0f
                panelScrim?.visibility = View.GONE
            }
            .start()
    }

    private fun enableAutoSpeed() {
        autoSpeedEnabled = true
        speed = 1.0f
        applySpeedToPlayerAndUI()
    }

    private fun applyManualSpeed(value: Float) {
        autoSpeedEnabled = false
        manualSpeed = value
        speed = value
        applySpeedToPlayerAndUI()
    }

    private fun applySpeedToPlayerAndUI() {
        // 第二参为音调：1f 表示变速不变调
        player?.playbackParameters = PlaybackParameters(speed, 1f)
        updateSpeedChipHighlight()
    }

    private fun speedButtonLabel(): String =
        if (autoSpeedEnabled) "自动" else formatSpeed(speed)

    private fun updateSpeedChipHighlight() {
        autoSpeedChip?.let { styleSpeedChip(it, autoSpeedEnabled) }
        speedChips.forEach { (value, chip) ->
            styleSpeedChip(chip, !autoSpeedEnabled && value == manualSpeed)
        }
    }

    private fun styleSpeedChip(chip: TextView, selected: Boolean) {
        chip.background = GradientDrawable().apply {
            cornerRadius = dp(10).toFloat()
            setColor(if (selected) 0xFF0B5FFF.toInt() else 0x2EFFFFFF)
        }
        chip.setTextColor(if (selected) Color.WHITE else 0xFFD5DEE7.toInt())
        chip.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
    }

    private fun registerBackHandling() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (speedPanel?.visibility == View.VISIBLE) {
                    hideSpeedPanel()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
    }

    // ---------------- 横竖屏 ----------------

    private fun cycleOrientation() {
        orientationMode = when (orientationMode) {
            OrientationMode.AUTO -> OrientationMode.LANDSCAPE
            OrientationMode.LANDSCAPE -> OrientationMode.PORTRAIT
            OrientationMode.PORTRAIT -> OrientationMode.AUTO
        }
        applyOrientation()
        val msg = when (orientationMode) {
            OrientationMode.AUTO ->
                if (!videoSizeKnown) "自动旋转：跟随系统"
                else if (videoIsLandscape) "自动旋转：横屏视频横放"
                else "自动旋转：竖屏视频竖放"
            OrientationMode.LANDSCAPE -> "已锁定横屏"
            OrientationMode.PORTRAIT -> "已锁定竖屏"
        }
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    private fun applyOrientation() {
        val target = when (orientationMode) {
            OrientationMode.AUTO -> when {
                !videoSizeKnown -> return
                videoIsLandscape -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                else -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            }
            OrientationMode.LANDSCAPE -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            OrientationMode.PORTRAIT -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
        }
        if (requestedOrientation != target) requestedOrientation = target
    }

    private fun orientationLabel(): String = orientationMode.label.removePrefix("⟳ ")

    // ---------------- 手动画面旋转 ----------------

    private fun cycleRotation() {
        manualRotation = (manualRotation + 90) % 360
        applyVideoRotation()
        Toast.makeText(this, "画面旋转 ${manualRotation}°", Toast.LENGTH_SHORT).show()
    }

    private fun applyVideoRotation() {
        val effects: List<Effect> = if (manualRotation == 0) {
            emptyList()
        } else {
            listOf(
                ScaleAndRotateTransformation.Builder()
                    .setRotationDegrees(manualRotation.toFloat())
                    .build()
            )
        }
        player?.setVideoEffects(effects)
    }

    // ---------------- 播放页锁定 ----------------

    private fun toggleLock() {
        locked = !locked
        Toast.makeText(this, if (locked) "已锁定，手势已禁用" else "已解锁", Toast.LENGTH_SHORT).show()
    }

    // ---------------- 剧集连播 ----------------

    private fun onPlaybackEnded() {
        if (playlistIndex < playlistUrls.size - 1) {
            playEpisode(playlistIndex + 1)
        } else if (playlistUrls.size > 1) {
            Toast.makeText(this, "已播完最后一集", Toast.LENGTH_SHORT).show()
        }
    }

    private fun playAdjacent(delta: Int) {
        if (playlistUrls.size <= 1) return
        playEpisode(playlistIndex + delta)
    }

    private fun playEpisode(index: Int) {
        if (index !in playlistUrls.indices) return
        savePosition()
        dismissSettingsMenu()
        hideSpeedPanel()
        playlistIndex = index
        currentUrl = playlistUrls[index]
        val p = player ?: return
        p.setMediaSource(mediaSourceFor(currentUrl))
        p.prepare()
        p.playWhenReady = true
        applyVideoRotation()
        val label = playlistTitles.getOrNull(index)
        if (!label.isNullOrBlank()) {
            Toast.makeText(this, "第${index + 1}集：$label", Toast.LENGTH_SHORT).show()
        }
    }

    /** 按 URL 构建媒体源，Cookie / Referer / UA 与首次播放一致。 */
    private fun mediaSourceFor(url: String): androidx.media3.exoplayer.source.MediaSource {
        val headers = CookieStore.headersFor(url)
        val httpFactory = DefaultHttpDataSource.Factory()
            .setUserAgent(headers["User-Agent"] ?: DEFAULT_UA)
            .setDefaultRequestProperties(headers)
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(15_000)
            .setReadTimeoutMs(30_000)
        val dataSourceFactory = DefaultDataSource.Factory(this, httpFactory)
        val mediaItem = MediaItem.fromUri(url)
        return when {
            url.substringBefore('?').lowercase().endsWith(".m3u8") ->
                HlsMediaSource.Factory(dataSourceFactory).createMediaSource(mediaItem)
            url.substringBefore('?').lowercase().endsWith(".mpd") ->
                DashMediaSource.Factory(dataSourceFactory).createMediaSource(mediaItem)
            else ->
                ProgressiveMediaSource.Factory(dataSourceFactory).createMediaSource(mediaItem)
        }
    }

    // ---------------- 右下角设置按钮边距（横竖屏） ----------------

    private fun updateOverlayMargins() {
        val bar = overlay ?: return
        val lp = bar.layoutParams as? FrameLayout.LayoutParams ?: return
        val isLandscape =
            resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val bottom = if (isLandscape) dp(16) else dp(72)
        lp.setMargins(dp(12), 0, dp(12), bottom)
        bar.layoutParams = lp
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        updateOverlayMargins()
    }

    private fun adjustBrightness(delta: Float) {
        val attrs = window.attributes
        val current = if (attrs.screenBrightness < 0f) 0.5f else attrs.screenBrightness
        attrs.screenBrightness = (current + delta).coerceIn(0.05f, 1f)
        window.attributes = attrs
    }

    private fun togglePlayPause() {
        val p = player ?: return
        if (p.isPlaying) p.pause() else p.play()
    }

    private fun cycleSubtitle() {
        val p = player ?: return
        val groups = p.currentTracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }
        if (groups.isEmpty()) {
            Toast.makeText(this, "当前视频没有字幕轨", Toast.LENGTH_SHORT).show()
            return
        }
        subtitleIndex = (subtitleIndex + 1) % (groups.size + 1)
        val params = p.trackSelectionParameters.buildUpon()
        if (subtitleIndex == 0) {
            params.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                .clearOverridesOfType(C.TRACK_TYPE_TEXT)
        } else {
            val group = groups[subtitleIndex - 1]
            params.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, 0))
        }
        p.trackSelectionParameters = params.build()
        updateSubtitleLabel()
    }

    private fun updateSubtitleLabel() {
        val p = player ?: return
        val count = p.currentTracks.groups.count { it.type == C.TRACK_TYPE_TEXT }
        subtitleLabel = when {
            count == 0 -> "字幕"
            subtitleIndex == 0 -> "字幕关"
            else -> "字幕${minOf(subtitleIndex, count)}"
        }
    }

    private fun enterPip() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            Toast.makeText(this, "系统版本不支持画中画", Toast.LENGTH_SHORT).show()
            return
        }
        hideSpeedPanel()
        dismissSettingsMenu()
        // 按视频真实比例给小窗，竖屏短剧不再被塞进 16:9 的横条
        val ratio = if (videoWidth > 0 && videoHeight > 0) {
            videoWidth.toFloat() / videoHeight.toFloat()
        } else {
            0f
        }
        val aspect = if (ratio in 0.42f..2.39f) {
            Rational(videoWidth.coerceAtLeast(1), videoHeight.coerceAtLeast(1))
        } else {
            Rational(16, 9)
        }
        val params = PictureInPictureParams.Builder()
            .setAspectRatio(aspect)
            .build()
        runCatching { enterPictureInPictureMode(params) }
            .onFailure { Toast.makeText(this, "无法进入画中画", Toast.LENGTH_SHORT).show() }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (player?.isPlaying == true) enterPip()
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        playerView?.useController = !isInPictureInPictureMode
        overlay?.visibility = if (isInPictureInPictureMode) View.GONE else View.VISIBLE
        if (isInPictureInPictureMode) hideSpeedPanel()
    }

    private fun savePosition() {
        val p = player ?: return
        val pos = p.currentPosition
        val dur = p.duration
        if (pos > 5_000 && dur > 0 && pos < dur - 3_000) {
            PlaybackStore.save(this, currentUrl, pos, dur)
        } else if (pos > 0) {
            PlaybackStore.save(this, currentUrl, 0L, 0L)
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    private fun formatSpeed(speed: Float): String =
        if (speed == speed.toInt().toFloat()) "${speed.toInt()}.0x" else "${speed}x"

    override fun onStart() {
        super.onStart()
        player?.play()
    }

    override fun onStop() {
        super.onStop()
        savePosition()
        player?.pause()
    }

    override fun onDestroy() {
        super.onDestroy()
        dismissSettingsMenu()
        speedHintHandler.removeCallbacks(hideSpeedHintRunnable)
        savePosition()
        player?.release()
        player = null
    }

    companion object {
        private const val EXTRA_URL = "url"
        private const val EXTRA_TITLE = "title"
        private const val EXTRA_PLAYLIST_URLS = "playlist_urls"
        private const val EXTRA_PLAYLIST_TITLES = "playlist_titles"
        private const val EXTRA_PLAYLIST_INDEX = "playlist_index"

        private const val DEFAULT_UA =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/120.0.0.0 Mobile Safari/537.36"

        fun start(context: Context, url: String, title: String? = null) {
            start(context, listOf(url), listOf(title ?: url), 0)
        }

        /** 带剧集列表启动：连播 / 左右滑切集都基于这个列表。 */
        fun start(
            context: Context,
            urls: List<String>,
            titles: List<String>,
            index: Int
        ) {
            if (urls.isEmpty()) return
            // 支持 content://、http(s) 与本地绝对路径
            val safeUrls = urls.map {
                if (it.startsWith("/")) Uri.fromFile(File(it)).toString() else it
            }
            val safeIndex = index.coerceIn(0, safeUrls.size - 1)
            val intent = Intent(context, PlayerActivity::class.java)
                .putExtra(EXTRA_URL, safeUrls[safeIndex])
                .putExtra(EXTRA_TITLE, titles.getOrNull(safeIndex))
                .putExtra(EXTRA_PLAYLIST_URLS, safeUrls.toTypedArray())
                .putExtra(EXTRA_PLAYLIST_TITLES, titles.toTypedArray())
                .putExtra(EXTRA_PLAYLIST_INDEX, safeIndex)
            context.startActivity(intent)
        }
    }
}
