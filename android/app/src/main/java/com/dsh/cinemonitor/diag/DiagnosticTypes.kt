package com.dsh.cinemonitor.diag

import com.dsh.cinemonitor.media.DecodeBackend

/** 诊断日志级别（对齐 `CMDiagLogLevel`）。 */
enum class DiagLogLevel { INFO, WARN, ERROR }

/** 单条诊断日志（已脱敏）。 */
data class DiagLogEntry(
    val timestampMs: Long,
    val level: DiagLogLevel,
    val category: String,
    val message: String,
)

/**
 * 诊断摘要快照（字段对齐 iPad 版 `CMDiagnosticSnapshot`，`metalRenderAvgMs` 对应 Android 的
 * `renderAvgMs`；额外补充 Android 侧 CPU% 与 RSS 采集字段）。
 */
data class DiagnosticSnapshot(
    // 协议与编解码路径
    var protocolPath: String = "Blackmagic Remote WS + WebRTC",
    var codecPath: String = "",
    var cameraName: String = "",
    var cameraHost: String = "",
    var sessionStateText: String = "IDLE",

    // 相机与版本 / 协议与编解码路径（P2-1 / P1-15；字段名与 iPad 同名同序）
    var cameraModel: String = "",
    var appVersion: String = "",
    var videoCodec: String = "",
    var decodeBackend: DecodeBackend = DecodeBackend.NONE,
    var videoDecoderName: String = "",
    var videoDecoderSoftware: Boolean = false,
    var videoDecoderHardwareAccelerated: Boolean = false,
    var videoProfile: String = "",
    var audioCodecName: String = "",
    var audioSampleRate: Int = 0,
    var audioChannels: Int = 0,
    var supportedVideoCodecs: List<String> = emptyList(),
    var colorSpace: Int = 0,
    var colorSpaceText: String = "",
    var isOpenGate: Boolean = false,

    // 视频与音频流
    var videoWidth: Int = 0,
    var videoHeight: Int = 0,
    var effectiveFps: Double = 0.0,
    var bitrateMbps: Double = 0.0,
    var rttMs: Int = 0,

    // 全链路分桶计数
    var udpPacketsRx: Long = 0,
    var srtpOk: Long = 0,
    var srtpFail: Long = 0,
    var rtpVideoRx: Long = 0,
    var rtpSeqGaps: Long = 0,
    var rtpReordered: Long = 0,
    var rtpDuplicates: Long = 0,
    var auAssembledOk: Long = 0,
    var auDroppedIncomplete: Long = 0,
    var auDroppedWaitingIrap: Long = 0,
    var auDroppedBackpressure: Long = 0,
    var framesSent: Long = 0,
    var framesOut: Long = 0,
    var framesCorrupt: Long = 0,
    var decodeAvgMs: Double = 0.0,
    var decodeP95Ms: Double = 0.0,
    var decodeMaxMs: Double = 0.0,
    var renderAvgMs: Double = 0.0,
    var pliSentCount: Long = 0,
    var audioFramesRx: Long = 0,
    var audioUnderruns: Long = 0,
    var audioOverruns: Long = 0,

    // Android 系统资源
    var cpuPercent: Double = 0.0,
    var rssMb: Double = 0.0,
    var uptimeSeconds: Long = 0,

    // P1-15 平台自检（与 iPad 同名同序；见契约 §3.1 / §9.2）
    var osVersion: String = "",
    var osBuild: String = "",
    var deviceModel: String = "",
    var sdkInt: Int = 0,
    var pageSizeBytes: Int = 0,
    var is16KbPageDevice: Boolean = false,
    var targetSdk: Int = 0,
    var backNavigationPath: String = "",
    var foregroundServiceMode: String = "",
    var lifecyclePath: String = "",
    var safeAreaActive: Boolean = false,
    var capabilities: String = "",
)
