package com.dsh.cinemonitor.diag

import android.content.Context
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 未捕获异常捕获（Android 新增；iPad 版无本地崩溃落盘）。
 *
 * 安装后替换默认 `UncaughtExceptionHandler`：崩溃线程上同步写入
 * `filesDir/diagnostics/crash-<yyyyMMdd-HHmmss>.txt`（含时间/线程/设备/异常/完整堆栈，最多保留最近 [KEEP_FILES] 份），
 * 同时向 [DiagnosticLogger] 记一条已脱敏 ERROR 日志（诊断报告会附带最近一次崩溃记录），随后交还原处理器
 * （保持系统默认崩溃行为 / logcat FATAL EXCEPTION 输出，不吞异常）。
 *
 * 线程安全：写文件使用独立锁；任何失败都不得阻止原处理器执行。
 */
object CrashReporter {

    const val CRASH_DIR = "diagnostics"
    const val KEEP_FILES = 5
    private const val CRASH_PREFIX = "crash-"

    private val lock = Any()

    @Volatile
    private var installed = false

    @Volatile
    private var lastCrashFile: File? = null

    /** 安装全局未捕获异常处理器；重复调用幂等。 */
    fun install(context: Context, diagnostics: DiagnosticLogger) {
        if (installed) return
        synchronized(lock) {
            if (installed) return
            installed = true
        }
        val appContext = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val file = writeCrash(appContext, thread, throwable)
                lastCrashFile = file
                diagnostics.error(
                    "Crash",
                    "Uncaught exception in ${thread.name}: ${throwable.javaClass.name}: ${throwable.message ?: ""} (saved ${file.name})",
                )
            } catch (_: Throwable) {
                // 崩溃路径自身不得再抛异常
            }
            try {
                previous?.uncaughtException(thread, throwable)
            } catch (_: Throwable) {
                // 原处理器（通常为系统默认）异常也不阻断后续默认终止
            }
        }
    }

    /** 最近一次崩溃文件（本次进程内优先返回已记录文件；否则扫描目录取最新）。 */
    fun lastCrashFile(context: Context): File? {
        lastCrashFile?.let { if (it.isFile) return it }
        return try {
            crashDir(context).listFiles { f -> f.isFile && f.name.startsWith(CRASH_PREFIX) }
                ?.maxByOrNull { it.lastModified() }
        } catch (_: Throwable) {
            null
        }
    }

    /** 最近一次崩溃报告文本（截断到 [maxChars] 字符）；无崩溃记录返回 null。 */
    fun readLastCrash(context: Context, maxChars: Int = 6000): String? = try {
        lastCrashFile(context)?.takeIf { it.isFile }?.readText(Charsets.UTF_8)?.take(maxChars)
    } catch (_: Throwable) {
        null
    }

    /** 格式化崩溃报告（纯函数，便于单测）。 */
    fun formatCrash(thread: Thread, throwable: Throwable, timestampMs: Long = System.currentTimeMillis()): String {
        val sw = StringWriter()
        throwable.printStackTrace(PrintWriter(sw))
        val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date(timestampMs))
        return buildString {
            appendLine("=== CineMonitor Android Crash Report ===")
            appendLine("time: $ts")
            appendLine("thread: ${thread.name} (id=${thread.id})")
            appendLine("device: ${DeviceInfo.summary()}")
            appendLine("exception: ${throwable.javaClass.name}: ${throwable.message ?: ""}")
            appendLine("--- stack trace ---")
            append(sw.toString())
        }
    }

    private fun crashDir(context: Context): File =
        File(context.applicationContext.filesDir, CRASH_DIR)

    private fun writeCrash(context: Context, thread: Thread, throwable: Throwable): File {
        synchronized(lock) {
            val dir = crashDir(context).apply { mkdirs() }
            val stamp = SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US).format(Date())
            var file = File(dir, "$CRASH_PREFIX$stamp.txt")
            var n = 1
            while (file.exists()) {
                file = File(dir, "$CRASH_PREFIX$stamp-$n.txt")
                n++
            }
            file.writeText(formatCrash(thread, throwable), Charsets.UTF_8)
            try {
                dir.listFiles { f -> f.isFile && f.name.startsWith(CRASH_PREFIX) }
                    ?.sortedByDescending { it.lastModified() }
                    ?.drop(KEEP_FILES)
                    ?.forEach { it.delete() }
            } catch (_: Throwable) {
            }
            return file
        }
    }
}
