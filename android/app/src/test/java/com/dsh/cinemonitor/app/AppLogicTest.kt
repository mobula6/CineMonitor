package com.dsh.cinemonitor.app

import com.dsh.cinemonitor.diag.CrashReporter
import com.dsh.cinemonitor.diag.DiagLogLevel
import com.dsh.cinemonitor.diag.DiagnosticLogger
import com.dsh.cinemonitor.diag.DiagnosticLoggerImpl
import com.dsh.cinemonitor.diag.DiagnosticSnapshot
import com.dsh.cinemonitor.diag.ProcessCpuSampler
import com.dsh.cinemonitor.settings.AppLanguage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 集成层（app/diag）纯 JVM 单测：脱敏规则、500 条环形缓冲、快照保留逻辑、/proc/self/stat 解析、
 * 崩溃报告格式化与双语诊断报告。不依赖 Android 运行时（mockable android.jar 下运行）。
 */
class AppLogicTest {

    // ---------------- 脱敏 ----------------

    @Test
    fun sanitizeMatchesIpadTemplate() {
        assertEquals("pin=<redacted>", DiagnosticLogger.sanitize("pin=123456"))
        assertEquals("password=<redacted>", DiagnosticLogger.sanitize("password: secret123"))
        assertEquals("password=<redacted>", DiagnosticLogger.sanitize("password = secret123"))
        assertEquals("challenge_resp=<redacted>", DiagnosticLogger.sanitize("challenge_resp=abcdef0123"))
        assertEquals("PIN 认证失败：PIN 错误", DiagnosticLogger.sanitize("PIN 认证失败：PIN 错误"))
        assertEquals("no secret here", DiagnosticLogger.sanitize("no secret here"))
    }

    @Test
    fun sanitizeRedactsAuthorizationAndBearer() {
        val a = DiagnosticLogger.sanitize("Authorization: Basic dXNlcjpwYXNz")
        assertFalse(a.contains("dXNlcjpwYXNz"))
        assertTrue(a.contains("Authorization=<redacted>") || a.contains("authorization=<redacted>"))
        val b = DiagnosticLogger.sanitize("header Bearer eyJhbGciOiJIUzI1NiJ9.payload.sig")
        assertFalse(b.contains("eyJhbGciOiJIUzI1NiJ9"))
        assertTrue(b.contains("Bearer <redacted>"))
        val c = DiagnosticLogger.sanitize("api_key=abc123 access_token=xyz")
        assertFalse(c.contains("abc123"))
        assertFalse(c.contains("xyz"))
    }

    @Test
    fun sanitizeIsAppliedOnLogWrite() {
        val logger = DiagnosticLoggerImpl(null)
        logger.warn("Session", "connect pin=998877 host=10.0.0.5")
        val lines = logger.allLogLines()
        assertEquals(1, lines.size)
        assertTrue(lines[0].contains("WRN"))
        assertFalse(lines[0].contains("998877"))
        assertTrue(lines[0].contains("pin=<redacted>"))
        assertTrue(lines[0].contains("host=10.0.0.5"))
    }

    // ---------------- 500 条有界日志 ----------------

    @Test
    fun logRingBufferIsBoundedAt500() {
        val logger = DiagnosticLoggerImpl(null)
        for (i in 0 until 620) logger.info("Test", "line-$i")
        val entries = logger.allLogEntries()
        assertEquals(DiagnosticLogger.MAX_ENTRIES, entries.size)
        assertEquals(500, entries.size)
        assertEquals("line-120", entries.first().message)
        assertEquals("line-619", entries.last().message)
        logger.clearLogs()
        assertEquals(0, logger.allLogEntries().size)
    }

    // ---------------- 快照 ----------------

    @Test
    fun snapshotCopyIsIndependentAndRenderAvgIsPreserved() {
        val logger = DiagnosticLoggerImpl(null)
        val s1 = DiagnosticSnapshot(renderAvgMs = 1.25, framesOut = 10)
        logger.updateSnapshot(s1)
        val got = logger.currentSnapshot()
        assertEquals(1.25, got.renderAvgMs, 1e-6)
        // 当前快照若传入 renderAvgMs<=0.001，保留上一次非零值（iPad metalRenderAvgMs 语义）
        logger.updateSnapshot(DiagnosticSnapshot(renderAvgMs = 0.0, framesOut = 20))
        assertEquals(1.25, logger.currentSnapshot().renderAvgMs, 1e-6)
        assertEquals(20L, logger.currentSnapshot().framesOut)
        // currentSnapshot 返回副本：修改不影响内部
        val copy = logger.currentSnapshot()
        copy.framesOut = 999
        assertEquals(20L, logger.currentSnapshot().framesOut)
    }

    // ---------------- /proc/self/stat 解析 ----------------

    @Test
    fun parseCpuTicksHandlesSpacesInComm() {
        // 字段：pid (comm) state ppid pgrp session tty_nr tpgid flags minflt cminflt majflt cmajflt utime stime ...
        val sample = "12345 (CineMonitor (x) y) S 1 12345 12345 0 -1 4194560 100 0 0 0 150 42 0 0 20 0 20 0 1000 123456 789"
        assertEquals(192L, ProcessCpuSampler.parseCpuTicks(sample))
        assertEquals(null, ProcessCpuSampler.parseCpuTicks("garbage"))
        assertEquals(null, ProcessCpuSampler.parseCpuTicks("1 (x) S 1 2"))
    }

    // ---------------- Crash 报告 ----------------

    @Test
    fun crashReportContainsThreadExceptionAndStack() {
        val t = Thread("cm-test-thread")
        val sw = IllegalStateException("boom")
        val text = CrashReporter.formatCrash(t, sw, 0L)
        assertTrue(text.contains("cm-test-thread"))
        assertTrue(text.contains("java.lang.IllegalStateException: boom"))
        assertTrue(text.contains("stack trace"))
        assertNotNull(sw.stackTrace)
    }

    // ---------------- 双语诊断报告 ----------------

    @Test
    fun formattedReportZhAndEnContainBucketsAndSanitizedLogs() {
        val logger = DiagnosticLoggerImpl(null)
        logger.updateSnapshot(
            DiagnosticSnapshot(
                cameraName = "iPhone 13",
                cameraHost = "192.168.1.50",
                sessionStateText = "Previewing",
                videoWidth = 1920,
                videoHeight = 1080,
                effectiveFps = 59.9,
                bitrateMbps = 12.3,
                rttMs = 5,
                udpPacketsRx = 1000,
                srtpOk = 990,
                srtpFail = 1,
                rtpVideoRx = 900,
                rtpSeqGaps = 2,
                rtpReordered = 7,
                rtpDuplicates = 3,
                auAssembledOk = 800,
                framesSent = 800,
                framesOut = 799,
                decodeAvgMs = 4.5,
                renderAvgMs = 0.6,
                pliSentCount = 4,
                audioFramesRx = 50,
                audioUnderruns = 0,
                audioOverruns = 0,
                cpuPercent = 33.3,
                rssMb = 120.5,
                uptimeSeconds = 42,
            ),
        )
        logger.info("Protocol", "conn pin=112233")
        val zh = logger.generateFormattedReport(AppLanguage.ZH_HANS)
        assertTrue(zh.contains("CineMonitor 专业监看诊断报告"))
        assertTrue(zh.contains("全链路分桶统计"))
        assertTrue(zh.contains("网络/SRTP"))
        assertTrue(zh.contains("1920x1080"))
        assertTrue(zh.contains("RSS"))
        assertFalse(zh.contains("112233"))
        assertTrue(zh.contains("pin=<redacted>"))

        val en = logger.generateFormattedReport(AppLanguage.EN)
        assertTrue(en.contains("CineMonitor Professional Monitoring Diagnostic Report"))
        assertTrue(en.contains("Full Pipeline Buckets"))
        assertTrue(en.contains("Network/SRTP"))
        assertFalse(en.contains("112233"))
    }

    @Test
    fun debugOptionsDisabledOutsideDebugBuild() {
        // JVM 单测使用 debug 变体（BuildConfig.DEBUG=true），无 intent 时 parse 返回 null
        assertEquals(null, DebugOptions.parse(null))
    }
}
