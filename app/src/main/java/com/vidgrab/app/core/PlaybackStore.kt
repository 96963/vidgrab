package com.vidgrab.app.core

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File

/**
 * 播放位置（断点续播）统一存取：播放页写、任务页读。
 * key 与 PlayerActivity.start 的 URL 归一化保持一致——
 * 本地绝对路径统一转 file://，content:// / http(s) 保持原样，
 * 这样「任务卡继续看」和「播放页续播」落在同一个 key 上。
 */
object PlaybackStore {

    private const val PREFS = "player_positions"

    /** 位置/时长变化时 +1，任务页据此刷新「继续看」进度条。 */
    val revision = MutableStateFlow(0)

    fun keyFor(url: String): String {
        val safe = if (url.startsWith("/")) Uri.fromFile(File(url)).toString() else url
        return "pos_${safe.hashCode()}"
    }

    fun position(context: Context, url: String): Long =
        prefs(context).getLong(keyFor(url), 0L)

    fun duration(context: Context, url: String): Long =
        prefs(context).getLong(keyFor(url) + "_dur", 0L)

    fun save(context: Context, url: String, positionMs: Long, durationMs: Long) {
        val key = keyFor(url)
        val editor = prefs(context).edit()
        if (positionMs > 0) editor.putLong(key, positionMs) else editor.remove(key)
        if (durationMs > 0) editor.putLong(key + "_dur", durationMs) else editor.remove(key + "_dur")
        editor.apply()
        revision.value = revision.value + 1
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
