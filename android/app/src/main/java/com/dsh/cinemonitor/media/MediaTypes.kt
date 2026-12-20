package com.dsh.cinemonitor.media

import java.nio.ByteBuffer

/**
 * 媒体层公共类型（对齐 iPad 版 `CMMediaTypes.h`）。
 */

enum class MediaVideoCodec { UNKNOWN, H264, HEVC }

/** 视频解码后端（契约 §3.1；对齐 iPad `CMDecodeBackend`）：NONE=未就绪，HARD=硬解，SOFT=软解。 */
enum class DecodeBackend { NONE, HARD, SOFT }

enum class WebRtcState { IDLE, CONNECTING, ICE_CONNECTED, DTLS_CONNECTED, READY, DISCONNECTED, FAILED }

enum class FrameFormat { YUV420_PLANAR, NV12, NV21 }

/** 双声道 Peak/RMS dBFS 电平（约 50Hz 更新；静音时电平仍更新，仅输出增益为 0）。 */
data class AudioLevels(
    val leftPeakDb: Float = -60f,
    val rightPeakDb: Float = -60f,
    val leftRmsDb: Float = -60f,
    val rightRmsDb: Float = -60f,
    val leftClipped: Boolean = false,
    val rightClipped: Boolean = false,
    val timestampMs: Long = 0L,
) {
    companion object {
        val SILENCE = AudioLevels()
    }
}

/** 全链路分桶累计计数（对齐 `CMMediaPipelineStats`）。 */
data class MediaPipelineStats(
    // 1. 网络/传输
    val udpPacketsRx: Long = 0,
    val srtpOk: Long = 0,
    val srtpFail: Long = 0,
    val rtpVideoRx: Long = 0,
    val rtpSeqGaps: Long = 0,
    val rtpReordered: Long = 0,
    val rtpDuplicates: Long = 0,
    val rtpSeqWraps: Long = 0,
    // 2. 解包/接入单元
    val auAssembledOk: Long = 0,
    val auDroppedIncomplete: Long = 0,
    val auDroppedWaitingIrap: Long = 0,
    // 3. 解码队列与解码器
    val auDroppedBackpressure: Long = 0,
    val framesSent: Long = 0,
    val framesOut: Long = 0,
    val framesCorrupt: Long = 0,
    val decodeAvgMs: Double = 0.0,
    val decodeP95Ms: Double = 0.0,
    val decodeMaxMs: Double = 0.0,
    val decodeQueueDepth: Int = 0,
    // 4. 恢复与音频
    val pliSentCount: Long = 0,
    val keyframeRecoveryAvgMs: Double = 0.0,
    val keyframeRecoveryMaxMs: Double = 0.0,
    val audioFramesRx: Long = 0,
    val audioUnderruns: Long = 0,
    val audioOverruns: Long = 0,
)

/** 1Hz 媒体遥测快照（顶栏 HUD 与诊断中心共用）。 */
data class MediaStats(
    val videoFps: Double = 0.0,
    val videoBitrateKbps: Double = 0.0,
    val audioBitrateKbps: Double = 0.0,
    val rttMs: Double = 0.0,
    val packetLossPercent: Double = 0.0,
    val videoWidth: Int = 0,
    val videoHeight: Int = 0,
    val droppedFrames: Int = 0,
    val pliCount: Int = 0,
    val audioBufferMs: Int = 0,
    val activeVideoCodec: MediaVideoCodec = MediaVideoCodec.UNKNOWN,
    /** 实际解码后端（P2-1；未就绪 NONE）。 */
    val decodeBackend: DecodeBackend = DecodeBackend.NONE,
    /** 实际解码器名（如 "OMX.hisi.video.decoder.hevc" / "OMX.google.hevc.decoder"）。 */
    val decoderName: String = "",
    /** 视频 profile 文本（"Main" / "Main10" / "Main422-10" / "High" / ""）。 */
    val videoProfile: String = "",
    /** 音频编码名（协议固定 "Opus"）。 */
    val audioCodecName: String = "",
    /** 音频采样率（Hz，协议固定 48000；0=未知）。 */
    val audioSampleRate: Int = 0,
    /** 音频声道数（实际渲染声道，默认 2）。 */
    val audioChannels: Int = 0,
    /** 协商/上报支持的视频 codec 列表。 */
    val supportedVideoCodecs: List<MediaVideoCodec> = emptyList(),
    val pipeline: MediaPipelineStats = MediaPipelineStats(),
) {
    companion object {
        val EMPTY = MediaStats()
    }
}

/** 遥测文本映射纯函数（契约 §3.2；A3/A4 与单测共用）。 */
object MediaTelemetryMath {
    /**
     * videoCodec 统一显示文本：H264→"H.264"；HEVC→"HEVC" / "HEVC 10bit" / "HEVC 422 10bit"；
     * 未知/未连接→"--"。禁用 "H264" 作为显示文本。
     */
    fun videoCodecDisplayText(codec: MediaVideoCodec, videoProfile: String = ""): String = when (codec) {
        MediaVideoCodec.H264 -> "H.264"
        MediaVideoCodec.HEVC -> {
            val p = videoProfile.lowercase()
            when {
                p.contains("422") && p.contains("10") -> "HEVC 422 10bit"
                p == "main10" || p.contains("main10") || p.contains("10bit") -> "HEVC 10bit"
                else -> "HEVC"
            }
        }
        MediaVideoCodec.UNKNOWN -> "--"
    }

    /**
     * decodeBackend 回退规则：优先用 `MediaCodecInfo.isSoftwareOnly / isHardwareAccelerated`
     *（API 29+，查询异常传 null）；未知时按解码器名回退：含 google / c2.android / sw.decoder → SOFT，
     * 其余 → HARD；解码器名也为空 → NONE。
     */
    fun decodeBackendFor(
        decoderName: String,
        isSoftwareOnly: Boolean? = null,
        isHardwareAccelerated: Boolean? = null,
    ): DecodeBackend {
        if (isSoftwareOnly == true) return DecodeBackend.SOFT
        if (isSoftwareOnly == false && isHardwareAccelerated == true) return DecodeBackend.HARD
        if (decoderName.isBlank()) return DecodeBackend.NONE
        val lower = decoderName.lowercase()
        return if (lower.contains("google") || lower.contains("c2.android") || lower.contains("sw.decoder")) {
            DecodeBackend.SOFT
        } else {
            DecodeBackend.HARD
        }
    }

    /** 协议 RECORDING_FORMAT.color_space 映射（契约 §3.2；1 按实测 SDR 输出暂定 Rec.709）。 */
    fun colorSpaceDisplayText(colorSpace: Int): String = when (colorSpace) {
        0, 1 -> "Rec.709"
        2 -> "Rec.2020"
        3 -> "Rec.2020 HLG"
        4 -> "Rec.2020 PQ"
        else -> "ColorSpace($colorSpace)"
    }
}

/** 每秒媒体层调试计数（对齐 `CMMediaDiagSnapshot`，仅 debug 诊断开关开启时累计）。 */
data class MediaDiagSnapshot(
    val ssrcChanges: Long = 0,
    val payloadTypeChanges: Long = 0,
    val seqResets: Long = 0,
    val srtpFailCount: Long = 0,
    val srtpReplayOldCount: Long = 0,
    val sdpRenegotiations: Long = 0,
    val decoderResets: Long = 0,
    val bpDrops: Long = 0,
    val enginePliSent: Long = 0,
    val resChanges: Long = 0,
    val lastSsrc: Long = 0,
    val lastSeq: Int = 0,
    val lastVideoPt: Int = 0,
    val maxPending: Int = 0,
    val maxAuBytes: Int = 0,
    val auBytesSum: Long = 0,
    val auCount: Long = 0,
)

/** 解码器初始化所需的参数集（SDP fmtp sprop-vps/sps/pps 或码流内提取）。 */
class VideoConfig(
    val codec: MediaVideoCodec,
    val sps: ByteArray,
    val pps: ByteArray,
    val vps: ByteArray? = null,
    val width: Int = 0,
    val height: Int = 0,
)

/** 解包后的单个接入单元（Annex-B for HEVC / AVCC for H.264）；也用于调试或软解回退路径。 */
class AccessUnit(
    val data: ByteArray,
    val ptsUs: Long,
    val isKeyframe: Boolean,
    val codec: MediaVideoCodec,
)

/**
 * 解码后的 YUV 帧视图（媒体层 → 渲染层零拷贝传递）。
 * 所有权：媒体层交给 [VideoFrameSink] 后，由渲染层在上传纹理完成后调用 [release]；
 * 实现可来自 ImageReader/MediaCodec 输出缓冲池（或带引用计数的拷贝缓冲）。
 */
interface VideoFrame {
    /** 可见宽度（已按 cropRect 裁剪语义，例如 1920）。 */
    val width: Int

    /** 可见高度（例如 1080；MediaCodec 的 1920×1088 对齐由实现方按 crop 处理）。 */
    val height: Int
    val cropLeft: Int
    val cropTop: Int
    val ptsUs: Long
    val format: FrameFormat

    /** Y 平面缓冲；位置/limit 语义由实现定义，读取时请使用 rowStride + 绝对索引。 */
    val y: ByteBuffer
    val yRowStride: Int

    /** U 平面（YUV420_PLANAR）或 NV12/NV21 的 UV 交错平面（UV 起始地址见 [u]）。 */
    val u: ByteBuffer
    val uRowStride: Int
    val uPixelStride: Int

    /** V 平面（YUV420_PLANAR）；NV12/NV21 交错格式下与 [u] 指向同一交错平面（按 [uPixelStride] 区分）。 */
    val v: ByteBuffer?
    val vRowStride: Int
    val vPixelStride: Int
    val isKeyframe: Boolean

    /** 释放帧所有权（幂等；渲染层必须调用一次）。 */
    fun release()
}

/** 脚手架/单测用默认实现：直接持有 Y/U/V 字节缓冲。 */
class DecodedVideoFrame(
    override val width: Int,
    override val height: Int,
    override val ptsUs: Long = 0L,
    override val format: FrameFormat = FrameFormat.YUV420_PLANAR,
    override val y: ByteBuffer,
    override val yRowStride: Int,
    override val u: ByteBuffer,
    override val uRowStride: Int,
    override val uPixelStride: Int = 1,
    override val v: ByteBuffer? = null,
    override val vRowStride: Int = uRowStride,
    override val vPixelStride: Int = 1,
    override val cropLeft: Int = 0,
    override val cropTop: Int = 0,
    override val isKeyframe: Boolean = false,
    private val onRelease: (() -> Unit)? = null,
) : VideoFrame {
    private val released = java.util.concurrent.atomic.AtomicBoolean(false)

    override fun release() {
        if (released.compareAndSet(false, true)) onRelease?.invoke()
    }
}

/** 帧消费者（渲染层 `MonitorRenderer` 实现）。在媒体/解码线程被调用，不得阻塞。 */
fun interface VideoFrameSink {
    fun onVideoFrame(frame: VideoFrame)
}
