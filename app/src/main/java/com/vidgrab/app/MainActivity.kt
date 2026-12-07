package com.vidgrab.app

import android.Manifest
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Language
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.zIndex
import androidx.core.content.ContextCompat
import androidx.activity.viewModels
import com.vidgrab.app.core.BrowserViewModel
import com.vidgrab.app.core.DownloadManager
import com.vidgrab.app.ui.BrowserScreen
import com.vidgrab.app.ui.HOME_URL
import com.vidgrab.app.ui.HomeScreen
import com.vidgrab.app.ui.TasksScreen
import com.vidgrab.app.ui.VidGrabTheme
import com.vidgrab.app.ui.syncSystemBars

class MainActivity : ComponentActivity() {

    private val pendingUrl = mutableStateOf<String?>(null)
    private val pendingTitle = mutableStateOf<String?>(null)
    private val pendingDirect = mutableStateOf(false)
    private val selectedTab = mutableIntStateOf(0)
    private val browserViewModel: BrowserViewModel by viewModels()
    // 剪贴板识别：回到前台时发现新链接就弹窗确认
    private val clipboardOffer = mutableStateOf<String?>(null)
    private var lastOfferedClipboard: String? = null

    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private val storagePermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (!granted) {
                // 用户拒绝存储权限，公共目录写入将失败，后续会回退到私有目录
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val tCreate = android.os.SystemClock.uptimeMillis()
        handleIntent(intent)
        requestNotificationPermission()
        requestStoragePermission()

        setContent {
            VidGrabTheme {
                // 同步状态栏/导航栏颜色
                syncSystemBars(this@MainActivity, isSystemInDarkTheme())
                var tab by selectedTab
                val pending = pendingUrl.value
                // 首帧渲染完成后再恢复中断的下载，避免阻塞启动
                LaunchedEffect(Unit) { DownloadManager.resumePending() }

                // 浏览器页与任务页首次进入才组合：BrowserScreen 首帧会创建 WebView，
                // 冷启动时把它一起组合会让首屏多等 0.3~0.6 秒（表现为启动卡顿/空白）。
                var browserReady by remember { mutableStateOf(false) }
                var tasksReady by remember { mutableStateOf(false) }
                LaunchedEffect(tab) {
                    if (tab == 1) browserReady = true
                    if (tab == 2) tasksReady = true
                }

                Scaffold(
                    bottomBar = {
                        NavigationBar {
                            NavigationBarItem(
                                selected = tab == 0,
                                onClick = { tab = 0 },
                                icon = { Icon(Icons.Default.Download, contentDescription = null) },
                                label = { Text("下载") }
                            )
                            NavigationBarItem(
                                selected = tab == 1,
                                onClick = { tab = 1 },
                                icon = { Icon(Icons.Default.Language, contentDescription = null) },
                                label = { Text("浏览器") }
                            )
                            NavigationBarItem(
                                selected = tab == 2,
                                onClick = { tab = 2 },
                                icon = { Icon(Icons.AutoMirrored.Filled.List, contentDescription = null) },
                                label = { Text("任务") }
                            )
                        }
                    }
                ) { padding ->
                    Box(modifier = Modifier.padding(padding)) {
                        // 三个页面始终常驻组合，仅把非活动页面移出屏幕。
                        // 这样切页签时 WebView 不会被销毁，页面/滚动/视频播放进度得以保留。
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .zIndex(if (tab == 0) 1f else 0f)
                                .graphicsLayer {
                                    translationX = if (tab == 0) 0f else 100000f
                                }
                        ) {
                            HomeScreen(
                                initialUrl = pending,
                                initialTitle = pendingTitle.value,
                                initialDirect = pendingDirect.value,
                                onConsumed = {
                                    pendingUrl.value = null
                                    pendingTitle.value = null
                                    pendingDirect.value = false
                                },
                                onTaskStarted = { tab = 2 }
                            )
                        }
                        if (browserReady) {
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .zIndex(if (tab == 1) 1f else 0f)
                                    .graphicsLayer {
                                        translationX = if (tab == 1) 0f else 100000f
                                    }
                            ) {
                                BrowserScreen(
                                    viewModel = browserViewModel,
                                    isActive = tab == 1,
                                    onUrlChange = { browserViewModel.updateUrl(it) },
                                    onDownload = { url, title, direct ->
                                        pendingUrl.value = url
                                        pendingTitle.value = title
                                        pendingDirect.value = direct
                                        tab = 0
                                    }
                                )
                            }
                        }
                        if (tasksReady) {
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .zIndex(if (tab == 2) 1f else 0f)
                                    .graphicsLayer {
                                        translationX = if (tab == 2) 0f else 100000f
                                    }
                            ) {
                                TasksScreen()
                            }
                        }
                    }
                }

                clipboardOffer.value?.let { url ->
                    AlertDialog(
                        onDismissRequest = { clipboardOffer.value = null },
                        title = { Text("检测到剪贴板链接") },
                        text = {
                            Text(
                                url,
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis
                            )
                        },
                        confirmButton = {
                            TextButton(onClick = {
                                clipboardOffer.value = null
                                pendingUrl.value = url
                                pendingTitle.value = null
                                pendingDirect.value = false
                                selectedTab.intValue = 0
                            }) { Text("解析下载") }
                        },
                        dismissButton = {
                            TextButton(onClick = { clipboardOffer.value = null }) { Text("忽略") }
                        }
                    )
                }
            }
        }
        // 记录首帧绘制耗时（诊断启动空白用）
        android.view.Choreographer.getInstance().postFrameCallback {
            com.vidgrab.app.core.DiagLog.w(
                "Boot",
                "first frame ${android.os.SystemClock.uptimeMillis() - tCreate}ms"
            )
        }
    }

    override fun onResume() {
        super.onResume()
        checkClipboard()
    }

    private fun checkClipboard() {
        val manager = getSystemService(ClipboardManager::class.java) ?: return
        val text = runCatching {
            manager.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()
        }.getOrNull()?.trim()
        com.vidgrab.app.core.DiagLog.w(
            "Clipboard",
            "resume text=" + (text?.let { "${it.length}:${it.take(40)}" } ?: "null")
        )
        val url = text?.let { URL_REGEX.find(it)?.value } ?: return
        if (url == lastOfferedClipboard) {
            com.vidgrab.app.core.DiagLog.w("Clipboard", "skip same url")
            return
        }
        lastOfferedClipboard = url
        clipboardOffer.value = url
        com.vidgrab.app.core.DiagLog.w("Clipboard", "offer url=${url.take(80)}")
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        if (intent == null) return
        if (intent.getBooleanExtra(EXTRA_OPEN_TASKS, false)) {
            selectedTab.intValue = 2
            return
        }
        intent.getStringExtra(EXTRA_BROWSER_URL)?.let { url ->
            browserViewModel.loadUrl(url)
            selectedTab.intValue = 1
            return
        }
        val text = when (intent.action) {
            Intent.ACTION_VIEW -> intent.dataString
            Intent.ACTION_SEND -> intent.getStringExtra(Intent.EXTRA_TEXT)
            else -> null
        } ?: return
        val url = URL_REGEX.find(text)?.value ?: return
        pendingUrl.value = url
        selectedTab.intValue = 0
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun requestStoragePermission() {
        // Android 9 (API 28) 及以下需要运行时申请 WRITE_EXTERNAL_STORAGE
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                storagePermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            }
        }
    }

    companion object {
        const val EXTRA_BROWSER_URL = "browser_url"
        const val EXTRA_OPEN_TASKS = "open_tasks"
        private val URL_REGEX = Regex("""https?://[^\s]+""")
    }
}
