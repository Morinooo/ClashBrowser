package com.jomo.clashbrowser

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 内核生命周期事件日志（本地滚动文件，用于跨进程死亡追查）。
 *
 * 与内存里的"内核日志"互补：内存日志在应用进程被杀后全部丢失，而本文件保留
 * 服务被系统销毁、内核退出码、配置自愈、恢复尝试等关键事件，便于定位现场问题。
 * 全程离线，不上传任何数据；上限约 64 KB，超出后只保留最近若干行。
 */
object CoreEventLog {

    private const val FILE_NAME = "diag_core_events.log"
    private const val MAX_BYTES = 64 * 1024
    private const val KEEP_LINES = 400

    private val lock = Any()

    fun append(context: Context, event: String) {
        synchronized(lock) {
            runCatching {
                val file = File(context.applicationContext.filesDir, FILE_NAME)
                val stamp = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.getDefault()).format(Date())
                file.appendText("$stamp $event\n")
                if (file.length() > MAX_BYTES) {
                    val kept = file.readLines().takeLast(KEEP_LINES)
                    file.writeText(kept.joinToString("\n", postfix = "\n"))
                }
            }
        }
    }

    fun read(context: Context): String {
        synchronized(lock) {
            return runCatching {
                File(context.applicationContext.filesDir, FILE_NAME)
                    .takeIf { it.exists() }?.readText().orEmpty()
            }.getOrDefault("")
        }
    }
}
