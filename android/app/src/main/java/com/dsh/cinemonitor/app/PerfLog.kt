package com.dsh.cinemonitor.app

import android.content.Context
import com.dsh.cinemonitor.BuildConfig
import java.io.File
import java.io.PrintWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Debug 性能/诊断行落盘（对应 iPad `CMSessionCoordinator.m` 的 `Documents/cinemonitor_perf.log`）。
 *
 * iPad 始终写 perf 日志；Android 为避免 release 常驻写盘，仅在 debug 构建且通过
 * `--ez cm_rec_diag true` 开启时写 `filesDir/cinemonitor_perf.log`（每次开启覆盖旧文件，与 iPad `fopen("w")` 一致）。
 * 行格式：`[HH:mm:ss.SSS] [PERF] ...` / `[DIAG] ...` / `[LENS_TEST] ...`，供 `adb shell run-as com.dsh.cinemonitor cat files/cinemonitor_perf.log` 读取。
 */
class PerfLog(context: Context) {

    private val appContext = context.applicationContext
    private val lock = Any()
    private var writer: PrintWriter? = null
    private val tsFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    @Volatile
    var enabled: Boolean = false
        private set

    val file: File get() = File(appContext.filesDir, FILE_NAME)
    val path: String get() = file.absolutePath

    fun open(bootLine: String) {
        if (!BuildConfig.DEBUG) return
        synchronized(lock) {
            closeLocked()
            try {
                writer = PrintWriter(file.bufferedWriter(Charsets.UTF_8), true)
                enabled = true
                writeLocked("[BOOT] $bootLine")
            } catch (_: Throwable) {
                writer = null
                enabled = false
            }
        }
    }

    fun line(text: String) {
        if (!enabled) return
        synchronized(lock) { writeLocked(text) }
    }

    fun close() {
        synchronized(lock) { closeLocked() }
    }

    /** 读取当前 perf 日志文本（debug 自检/调试用）。 */
    fun readAll(): String = try {
        if (file.isFile) file.readText(Charsets.UTF_8) else ""
    } catch (_: Throwable) {
        ""
    }

    private fun writeLocked(text: String) {
        val w = writer ?: return
        try {
            val ts = synchronized(tsFormat) { tsFormat.format(Date()) }
            w.println("[$ts] $text")
        } catch (_: Throwable) {
        }
    }

    private fun closeLocked() {
        try {
            writer?.flush()
            writer?.close()
        } catch (_: Throwable) {
        }
        writer = null
        enabled = false
    }

    companion object {
        const val FILE_NAME = "cinemonitor_perf.log"
    }
}
