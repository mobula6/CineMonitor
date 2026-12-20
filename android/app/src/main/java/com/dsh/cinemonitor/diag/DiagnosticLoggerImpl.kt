package com.dsh.cinemonitor.diag

import android.content.Context
import android.os.SystemClock
import com.dsh.cinemonitor.media.DecodeBackend
import com.dsh.cinemonitor.media.MediaTelemetryMath
import com.dsh.cinemonitor.settings.AppLanguage
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * [DiagnosticLogger] 实现：500 条有界环形缓冲 + 写入前脱敏 + 实时摘要快照 + 双语格式化报告。
 *
 * 对齐 iPad `CMDiagnosticLogger.m`：
 * - 日志行格式 `[HH:mm:ss.SSS][INF|WRN|ERR][Category] message`（与 iPad 一致：级别缩写 + 时间 + 分类 + 已脱敏消息）；
 * - `updateSnapshot` 保留上一次非零的 renderAvgMs（iPad 的 metalRenderAvgMs 逻辑）；
 * - `generateFormattedReport` 输出应用版本/设备信息/系统资源/全链路分桶统计/日志，并附带最近一次崩溃记录（Android 新增）。
 *
 * 线程安全：环形缓冲与快照均加锁；任何方法不得因内部异常抛出。
 */
class DiagnosticLoggerImpl(context: Context?) : DiagnosticLogger {

    private val appContext: Context? = context?.applicationContext
    private val lock = Any()
    private val ring = ArrayDeque<DiagLogEntry>(DiagnosticLogger.MAX_ENTRIES)

    @Volatile
    private var snapshot: DiagnosticSnapshot = DiagnosticSnapshot()

    private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    override fun log(level: DiagLogLevel, category: String, message: String) {
        val safe = try {
            DiagnosticLogger.sanitize(message)
        } catch (_: Throwable) {
            message
        }
        val entry = DiagLogEntry(
            timestampMs = System.currentTimeMillis(),
            level = level,
            category = category.ifBlank { "APP" },
            message = safe,
        )
        synchronized(lock) {
            if (ring.size >= DiagnosticLogger.MAX_ENTRIES) ring.removeFirst()
            ring.addLast(entry)
        }
    }

    override fun updateSnapshot(snapshot: DiagnosticSnapshot) {
        synchronized(lock) {
            val prevRenderAvg = this.snapshot.renderAvgMs
            if (snapshot.renderAvgMs <= 0.001 && prevRenderAvg > 0.001) {
                snapshot.renderAvgMs = prevRenderAvg
            }
            this.snapshot = snapshot
        }
    }

    override fun currentSnapshot(): DiagnosticSnapshot = snapshot.copy()

    override fun recordRenderAvgMs(avgMs: Double) {
        synchronized(lock) {
            snapshot = snapshot.copy(renderAvgMs = avgMs)
        }
    }

    override fun allLogEntries(): List<DiagLogEntry> = synchronized(lock) { ring.toList() }

    override fun allLogLines(): List<String> = allLogEntries().map { formatEntry(it) }

    override fun clearLogs() {
        synchronized(lock) { ring.clear() }
    }

    override fun generateFormattedReport(language: AppLanguage): String {
        val s = snapshot
        val logs = allLogEntries()
        val zh = language == AppLanguage.ZH_HANS
        val version = appVersionName()
        val device = DeviceInfo.summary()
        val rss = if (s.rssMb > 0.001) s.rssMb else ProcessCpuSampler.readRssMb()
        val cpu = if (s.cpuPercent > 0.001) s.cpuPercent else synchronized(cpuLock) { cpuFallbackPercent() }
        val crash = appContext?.let { CrashReporter.readLastCrash(it, 4000) }
        val sb = StringBuilder(8192)
        val videoCodec = s.videoCodec.ifBlank { "--" }
        val backend = decodeBackendText(s.decodeBackend)
        val colorText = s.colorSpaceText.ifBlank { MediaTelemetryMath.colorSpaceDisplayText(s.colorSpace) }
        val supported = if (s.supportedVideoCodecs.isEmpty()) "--" else s.supportedVideoCodecs.joinToString(",")
        val appVer = s.appVersion.ifBlank { "v$version" }
        val pageText = if (s.pageSizeBytes > 0) "${s.pageSizeBytes}B${if (s.is16KbPageDevice) "(16K)" else "(4K)"}" else "--"
        val caps = s.capabilities.ifBlank { "--" }

        if (zh) {
            sb.appendLine("=== CineMonitor 专业监看诊断报告 ===")
            sb.appendLine("应用版本：v$version")
            sb.appendLine("设备信息：$device")
            sb.appendLine("系统资源：RSS 内存 ${fmt1(rss)} MB · 进程 CPU ${fmt1(cpu)}% · 运行时长 ${s.uptimeSeconds}s")
            sb.appendLine("连接状态：${s.sessionStateText} · 相机：${s.cameraName} (${s.cameraHost})")
            sb.appendLine("协议与编解码：${s.protocolPath} | ${s.codecPath}")
            sb.appendLine("视频流：${s.videoWidth}x${s.videoHeight} · 有效帧率 ${fmt1(s.effectiveFps)} fps · 码率 ${fmt2(s.bitrateMbps)} Mbps · RTT ${s.rttMs} ms")
            sb.appendLine("解码路径：videoCodec=$videoCodec · decodeBackend=$backend · decoder=${s.videoDecoderName.ifBlank { "--" }} · software=${s.videoDecoderSoftware} · hardwareAccelerated=${s.videoDecoderHardwareAccelerated} · profile=${s.videoProfile.ifBlank { "--" }} · colorSpace=${s.colorSpace}/${colorText} · openGate=${s.isOpenGate} · supported=$supported")
            sb.appendLine("音频与相机：cameraModel=${s.cameraModel.ifBlank { "--" }} · audioCodec=${s.audioCodecName.ifBlank { "--" }} · sampleRate=${s.audioSampleRate}Hz · channels=${s.audioChannels}")
            sb.appendLine("平台：osVersion=${s.osVersion.ifBlank { "--" }} · osBuild=${s.osBuild.ifBlank { "--" }} · deviceModel=${s.deviceModel.ifBlank { "--" }} · sdkInt=${s.sdkInt} · targetSdk=${s.targetSdk} · appVersion=$appVer · pageSize=$pageText")
            sb.appendLine("兼容路径：backNavigationPath=${s.backNavigationPath.ifBlank { "--" }} · foregroundServiceMode=${s.foregroundServiceMode.ifBlank { "--" }} · lifecyclePath=${s.lifecyclePath.ifBlank { "--" }} · safeAreaActive=${s.safeAreaActive} · capabilities=$caps")
            sb.appendLine("")
            sb.appendLine("--- 全链路分桶统计 ---")
            sb.appendLine("网络/SRTP：UDP收包=${s.udpPacketsRx} | SRTP成功=${s.srtpOk} 失败=${s.srtpFail} | 视频RTP=${s.rtpVideoRx}")
            sb.appendLine("RTP 质量：真丢包(SeqGap)=${s.rtpSeqGaps} | 乱序重排=${s.rtpReordered} | 重复包=${s.rtpDuplicates} | PLI请求=${s.pliSentCount}")
            sb.appendLine("解包组装：成功AU=${s.auAssembledOk} | 残帧丢弃=${s.auDroppedIncomplete} | 等关键帧丢弃=${s.auDroppedWaitingIrap} | 背压丢弃=${s.auDroppedBackpressure}")
            sb.appendLine("解码与渲染：送解=${s.framesSent} 出帧=${s.framesOut} 坏帧=${s.framesCorrupt} | 解码耗时 Avg ${fmt2(s.decodeAvgMs)} / P95 ${fmt2(s.decodeP95Ms)} / Max ${fmt2(s.decodeMaxMs)} ms | 渲染 ${fmt2(s.renderAvgMs)} ms")
            sb.appendLine("音频链路：Opus收帧=${s.audioFramesRx} | 欠载(Underrun)=${s.audioUnderruns} | 溢出(Overrun)=${s.audioOverruns}")
            sb.appendLine("")
            sb.appendLine("--- 最近运行日志（共 ${logs.size} 条，已自动脱敏）---")
        } else {
            sb.appendLine("=== CineMonitor Professional Monitoring Diagnostic Report ===")
            sb.appendLine("App: v$version")
            sb.appendLine("Device: $device")
            sb.appendLine("System: RSS ${fmt1(rss)} MB | CPU ${fmt1(cpu)}% | Uptime ${s.uptimeSeconds}s")
            sb.appendLine("Session: ${s.sessionStateText} | Camera: ${s.cameraName} (${s.cameraHost})")
            sb.appendLine("Pipeline: ${s.protocolPath} | ${s.codecPath}")
            sb.appendLine("Video: ${s.videoWidth}x${s.videoHeight} | ${fmt1(s.effectiveFps)} fps | ${fmt2(s.bitrateMbps)} Mbps | RTT ${s.rttMs} ms")
            sb.appendLine("Decode Path: videoCodec=$videoCodec | decodeBackend=$backend | decoder=${s.videoDecoderName.ifBlank { "--" }} | software=${s.videoDecoderSoftware} | hardwareAccelerated=${s.videoDecoderHardwareAccelerated} | profile=${s.videoProfile.ifBlank { "--" }} | colorSpace=${s.colorSpace}/${colorText} | openGate=${s.isOpenGate} | supported=$supported")
            sb.appendLine("Audio & Camera: cameraModel=${s.cameraModel.ifBlank { "--" }} | audioCodec=${s.audioCodecName.ifBlank { "--" }} | sampleRate=${s.audioSampleRate}Hz | channels=${s.audioChannels}")
            sb.appendLine("Platform: osVersion=${s.osVersion.ifBlank { "--" }} | osBuild=${s.osBuild.ifBlank { "--" }} | deviceModel=${s.deviceModel.ifBlank { "--" }} | sdkInt=${s.sdkInt} | targetSdk=${s.targetSdk} | appVersion=$appVer | pageSize=$pageText")
            sb.appendLine("Compatibility: backNavigationPath=${s.backNavigationPath.ifBlank { "--" }} | foregroundServiceMode=${s.foregroundServiceMode.ifBlank { "--" }} | lifecyclePath=${s.lifecyclePath.ifBlank { "--" }} | safeAreaActive=${s.safeAreaActive} | capabilities=$caps")
            sb.appendLine("")
            sb.appendLine("--- Full Pipeline Buckets ---")
            sb.appendLine("Network/SRTP: udp=${s.udpPacketsRx} | srtpOk=${s.srtpOk} fail=${s.srtpFail} | rtpVideo=${s.rtpVideoRx}")
            sb.appendLine("RTP Quality: seqGaps=${s.rtpSeqGaps} | reordered=${s.rtpReordered} | duplicates=${s.rtpDuplicates} | pli=${s.pliSentCount}")
            sb.appendLine("Depacketizer: auOk=${s.auAssembledOk} | incomplete=${s.auDroppedIncomplete} | waitIrap=${s.auDroppedWaitingIrap} | backpressure=${s.auDroppedBackpressure}")
            sb.appendLine("Decode/Render: sent=${s.framesSent} out=${s.framesOut} corrupt=${s.framesCorrupt} | decode Avg ${fmt2(s.decodeAvgMs)} / P95 ${fmt2(s.decodeP95Ms)} / Max ${fmt2(s.decodeMaxMs)} ms | render ${fmt2(s.renderAvgMs)} ms")
            sb.appendLine("Audio: opusRx=${s.audioFramesRx} | underrun=${s.audioUnderruns} | overrun=${s.audioOverruns}")
            sb.appendLine("")
            sb.appendLine("--- Recent Sanitized Logs (${logs.size}) ---")
        }
        logs.forEach { sb.appendLine(formatEntry(it)) }

        if (!crash.isNullOrBlank()) {
            sb.appendLine("")
            sb.appendLine(if (zh) "--- 最近一次崩溃记录 ---" else "--- Last Crash Report ---")
            sb.appendLine(crash)
        }
        return sb.toString()
    }

    private fun appVersionName(): String = try {
        val ctx = appContext ?: return "0.0.0"
        val pkg = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        pkg.versionName ?: "0.0.0"
    } catch (_: Throwable) {
        "0.0.0"
    }

    private fun formatEntry(e: DiagLogEntry): String {
        val ts = synchronized(timeFormat) { timeFormat.format(Date(e.timestampMs)) }
        val lvl = when (e.level) {
            DiagLogLevel.ERROR -> "ERR"
            DiagLogLevel.WARN -> "WRN"
            DiagLogLevel.INFO -> "INF"
        }
        return "[$ts][$lvl][${e.category}] ${e.message}"
    }

    private fun fmt1(v: Double): String = String.format(Locale.US, "%.1f", v)
    private fun fmt2(v: Double): String = String.format(Locale.US, "%.2f", v)

    /** 与 iPad `CMDecodeBackend` 统一文本：None / Hard / Soft。 */
    private fun decodeBackendText(b: DecodeBackend): String = when (b) {
        DecodeBackend.NONE -> "None"
        DecodeBackend.HARD -> "Hard"
        DecodeBackend.SOFT -> "Soft"
    }

    private val cpuLock = Any()
    private var cpuLastTicks = -1L
    private var cpuLastMs = 0L

    /** 报告生成时的轻量 CPU 采样（不影响 SessionController 的 1Hz 采样器）。 */
    private fun cpuFallbackPercent(): Double = try {
        val ticks = ProcessCpuSampler.readCpuTicks() ?: return 0.0
        val now = SystemClock.elapsedRealtime()
        var pct = 0.0
        if (cpuLastTicks >= 0 && now > cpuLastMs && ticks >= cpuLastTicks) {
            pct = ((ticks - cpuLastTicks) / ProcessCpuSampler.clkTck()) / ((now - cpuLastMs) / 1000.0) * 100.0
        }
        cpuLastTicks = ticks
        cpuLastMs = now
        if (pct.isFinite()) pct.coerceIn(0.0, 100.0 * Runtime.getRuntime().availableProcessors()) else 0.0
    } catch (_: Throwable) {
        0.0
    }

    companion object {
        /** 读取 /proc/self/statm 的 RSS（MB）；不可用时回退 /proc/self/status 的 VmRSS，仍失败返回 0。 */
        fun readRssMb(): Double = ProcessCpuSampler.readRssMb()

        fun uptimeSeconds(): Long = try {
            SystemClock.elapsedRealtime() / 1000L
        } catch (_: Throwable) {
            0L
        }
    }
}
