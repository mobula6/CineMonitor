package com.dsh.cinemonitor.diag

import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import java.io.File

/**
 * Android 进程资源采样（对齐 iPad `CMDiagnosticLogger` 的 `currentProcessCPUPercent` / `currentMemoryRSSMB`）。
 *
 * - CPU：读取 `/proc/self/stat` 的 utime+stime（jiffies），按两次采样间墙钟差换算为进程 CPU%（100 = 单核满载，
 *   多核合计可超过 100%，上限为 100 × 核数）。首次调用无基准返回 0；1Hz 调用即得到每秒平均 CPU%。
 * - RSS：优先 `/proc/self/statm`（resident pages × page size），失败回退 `/proc/self/status` 的 VmRSS。
 * - 运行时长：`SystemClock.elapsedRealtime()`（设备开机以来毫秒，含休眠）。
 *
 * 纯解析函数 [parseCpuTicks] 可在 JVM 单测中直接验证；读取失败一律返回 0/null，不抛异常、不伪造数据。
 */
class ProcessCpuSampler {

    private var lastTicks = -1L
    private var lastMonotonicMs = 0L

    /** 返回自上次调用以来的平均进程 CPU%；首次调用或读取失败返回 0.0。 */
    @Synchronized
    fun sample(): Double {
        val ticks = readCpuTicks() ?: return 0.0
        val now = SystemClock.elapsedRealtime()
        var result = 0.0
        if (lastTicks >= 0 && now > lastMonotonicMs && ticks >= lastTicks) {
            val deltaSec = (now - lastMonotonicMs) / 1000.0
            result = ((ticks - lastTicks) / clkTck()) / deltaSec * 100.0
        }
        lastTicks = ticks
        lastMonotonicMs = now
        val maxPct = 100.0 * Runtime.getRuntime().availableProcessors()
        return if (result.isFinite()) result.coerceIn(0.0, maxPct) else 0.0
    }

    companion object {
        @Volatile
        private var cachedClkTck = 0.0

        /** 系统时钟滴答频率（Linux 通常 100Hz）；通过 `sysconf(_SC_CLK_TCK)` 读取，失败回退 100。 */
        fun clkTck(): Double {
            var v = cachedClkTck
            if (v > 0.0) return v
            v = try {
                Os.sysconf(OsConstants._SC_CLK_TCK).toDouble()
            } catch (_: Throwable) {
                100.0
            }
            if (!v.isFinite() || v <= 0.0) v = 100.0
            cachedClkTck = v
            return v
        }

        fun readCpuTicks(): Long? = try {
            parseCpuTicks(File("/proc/self/stat").readText())
        } catch (_: Throwable) {
            null
        }

        /**
         * 解析 `/proc/self/stat`：先定位最后一个 `)`（comm 字段可能含空格/括号），其后字段 3 为 state；
         * utime = 字段 14（下标 11）、stime = 字段 15（下标 12）。返回 utime+stime，畸形返回 null。
         */
        fun parseCpuTicks(stat: String): Long? {
            val rparen = stat.lastIndexOf(')')
            if (rparen < 0 || rparen + 2 > stat.length) return null
            val fields = stat.substring(rparen + 2).trim().split(Regex("\\s+"))
            val utime = fields.getOrNull(11)?.toLongOrNull() ?: return null
            val stime = fields.getOrNull(12)?.toLongOrNull() ?: return null
            return utime + stime
        }

        /** 进程 RSS（MB）；读取失败返回 0.0。 */
        fun readRssMb(): Double = try {
            val parts = File("/proc/self/statm").readText().trim().split(Regex("\\s+"))
            val residentPages = parts.getOrNull(1)?.toLongOrNull() ?: 0L
            val pageSize = try {
                Os.sysconf(OsConstants._SC_PAGESIZE).toLong()
            } catch (_: Throwable) {
                4096L
            }
            residentPages * pageSize / (1024.0 * 1024.0)
        } catch (_: Throwable) {
            try {
                File("/proc/self/status").readLines()
                    .firstOrNull { it.startsWith("VmRSS:") }
                    ?.trim()?.split(Regex("\\s+"))?.getOrNull(1)?.toDoubleOrNull()?.let { it / 1024.0 } ?: 0.0
            } catch (_: Throwable) {
                0.0
            }
        }

        fun uptimeSeconds(): Long = try {
            SystemClock.elapsedRealtime() / 1000L
        } catch (_: Throwable) {
            0L
        }
    }
}

/** 设备/系统信息摘要（诊断报告用；不依赖 READ_PHONE_STATE 等敏感权限）。 */
object DeviceInfo {
    fun summary(): String = try {
        val rel = android.os.Build.VERSION.RELEASE ?: "?"
        val model = android.os.Build.MODEL ?: "unknown"
        val device = android.os.Build.DEVICE ?: "unknown"
        "Android $rel · $model ($device) · API ${android.os.Build.VERSION.SDK_INT}"
    } catch (_: Throwable) {
        "Android"
    }
}
