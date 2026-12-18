package com.dsh.cinemonitor.media

import java.nio.ByteBuffer

/**
 * JNI 桥接（`libcmcore.so`，源码 `app/src/main/cpp/media/`，构建脚本 `scripts/build_native.sh`）。
 *
 * 下行（Kotlin → native）方法均为 `@JvmStatic external fun`，C 侧符号
 * `Java_com_dsh_cinemonitor_media_NativeWebRtc_<name>`（见 `cm_jni.c`）。
 * 上行（native → Kotlin）为普通 `@JvmStatic fun`，由 C 侧 `JNI_OnLoad` 缓存 `GetStaticMethodID` 后
 * 在 native 事件线程（AttachCurrentThread）调用，转发给 [callback]（一般为 [WebRtcMediaEngine]）。
 *
 * 线程约定：
 * - 除 [nativeIsAudioOutputActive]/[nativeReadAudio]/[nativeSetAudioMuted]/[nativeSetMonitorVolume] 外，
 *   所有 native* 方法都会把命令投递到 native 事件线程并同步等待（若当前已在事件线程则内联执行，不会死锁）；
 *   不得在 [Callback] 回调中长时间阻塞。
 * - [nativeGetStats] 返回 27 个 double（索引见 `STAT_*` 常量）；[nativeConsumeDiagSnapshot] 返回 17 个 long
 *   （索引见 `DIAG_*` 常量），其中 Kotlin 侧负责的项由 native 留 0，由 [WebRtcMediaEngine] 合并。
 */
object NativeWebRtc {

    /** libcmcore.so 是否成功加载（ABI 不匹配时为 false）。 */
    val isLoaded: Boolean = try {
        System.loadLibrary("cmcore")
        true
    } catch (_: Throwable) {
        false
    }

    // ---- nativeGetStats() 数组索引（与 cm_webrtc_engine.h CM_STAT_* 一致） ----
    const val STAT_UDP_RX = 0
    const val STAT_SRTP_OK = 1
    const val STAT_SRTP_FAIL = 2
    const val STAT_RTP_VIDEO_RX = 3
    const val STAT_RTP_SEQ_GAPS = 4
    const val STAT_RTP_REORDERED = 5
    const val STAT_RTP_DUPLICATES = 6
    const val STAT_RTP_SEQ_WRAPS = 7
    const val STAT_AU_ASSEMBLED_OK = 8
    const val STAT_AU_DROPPED_INCOMPLETE = 9
    const val STAT_AU_DROPPED_WAITING_IRAP = 10
    const val STAT_PLI_SENT = 11
    const val STAT_KEYFRAME_RECOVERY_AVG_MS = 12
    const val STAT_KEYFRAME_RECOVERY_MAX_MS = 13
    const val STAT_AUDIO_FRAMES_RX = 14
    const val STAT_AUDIO_UNDERRUNS = 15
    const val STAT_AUDIO_OVERRUNS = 16
    const val STAT_VIDEO_FPS = 17
    const val STAT_VIDEO_BITRATE_KBPS = 18
    const val STAT_AUDIO_BITRATE_KBPS = 19
    const val STAT_RTT_MS = 20
    const val STAT_PACKET_LOSS_PERCENT = 21
    const val STAT_AUDIO_BUFFER_MS = 22
    const val STAT_ACTIVE_VIDEO_CODEC = 23
    const val STAT_AUDIO_OUTPUT_ACTIVE = 24
    const val STAT_VIDEO_WIDTH = 25
    const val STAT_VIDEO_HEIGHT = 26
    const val STAT_COUNT = 27

    // ---- nativeConsumeDiagSnapshot() 数组索引（与 cm_webrtc_engine.h CM_DIAG_* 一致） ----
    const val DIAG_SSRC_CHANGES = 0
    const val DIAG_PAYLOAD_TYPE_CHANGES = 1
    const val DIAG_SEQ_RESETS = 2
    const val DIAG_SRTP_FAIL_COUNT = 3
    const val DIAG_SRTP_REPLAY_OLD_COUNT = 4
    const val DIAG_SDP_RENEGOTIATIONS = 5
    const val DIAG_DECODER_RESETS = 6
    const val DIAG_BP_DROPS = 7
    const val DIAG_ENGINE_PLI_SENT = 8
    const val DIAG_RES_CHANGES = 9
    const val DIAG_LAST_SSRC = 10
    const val DIAG_LAST_SEQ = 11
    const val DIAG_LAST_VIDEO_PT = 12
    const val DIAG_MAX_PENDING = 13
    const val DIAG_MAX_AU_BYTES = 14
    const val DIAG_AU_BYTES_SUM = 15
    const val DIAG_AU_COUNT = 16
    const val DIAG_COUNT = 17

    /** native 上行回调接收者（由 [WebRtcMediaEngine] 安装；回调均在 native 事件线程触发）。 */
    interface Callback {
        fun onLocalIceCandidate(candidate: String, mid: String?, mline: Int)
        fun onDcOpen()
        fun onDcData(data: ByteArray)
        fun onDcClose()
        fun onState(state: Int)
        fun onVideoConfig(codec: Int, vps: ByteArray?, sps: ByteArray, pps: ByteArray)
        fun onStreamReset()
        fun onAccessUnit(data: ByteBuffer, ptsUs: Long, keyframe: Boolean, codec: Int)
        fun onAudioLevels(
            lPeak: Float, rPeak: Float, lRms: Float, rRms: Float,
            lClip: Boolean, rClip: Boolean, tsMs: Long,
        )
        fun onAudioOutputState(active: Boolean)
        fun onStatsTick(stats: DoubleArray)
        fun onDiagEvent(message: String)
    }

    @Volatile
    var callback: Callback? = null

    // ======================= 下行（Kotlin → native） =======================

    @JvmStatic
    external fun nativeVersion(): String

    @JvmStatic
    external fun nativeSelfTest(): Int

    @JvmStatic
    external fun nativePreparePeer(): Boolean

    /** 同步返回 Answer（空 Offer 返回最小空 Answer；无效 Offer 返回 null）。subId 由调用方回传协议层。 */
    @JvmStatic
    external fun nativeHandleOffer(sdpOffer: String, subordinateMsgId: Long): String?

    @JvmStatic
    external fun nativeAddIceCandidate(candidateSdp: String, sdpMid: String?, sdpMLineIndex: Int)

    @JvmStatic
    external fun nativeSendDc(data: ByteArray): Boolean

    @JvmStatic
    external fun nativeCloseDc()

    @JvmStatic
    external fun nativeClosePc()

    @JvmStatic
    external fun nativePrepareRenegotiation()

    @JvmStatic
    external fun nativeRequestKeyFrame()

    @JvmStatic
    external fun nativeForceWaitIrap()

    @JvmStatic
    external fun nativeSetDebugConfig(reorderSlots: Int, reorderMs: Int)

    @JvmStatic
    external fun nativeSetAudioMuted(muted: Boolean)

    @JvmStatic
    external fun nativeSetMonitorVolume(volume: Float)

    @JvmStatic
    external fun nativeIsAudioOutputActive(): Boolean

    /** AudioTrack 兜底拉流：`buffer` 为直接 ByteBuffer 视图（容量 ≥ frames*2 个 float），返回写入帧数。 */
    @JvmStatic
    external fun nativeReadAudio(buffer: ByteBuffer, frames: Int): Int

    @JvmStatic
    external fun nativeGetStats(): DoubleArray

    @JvmStatic
    external fun nativeConsumeDiagSnapshot(): LongArray

    /** 释放 [onAccessUnit] 传入的直接 ByteBuffer（由 native malloc，Kotlin 消费完毕后必须调用一次）。 */
    @JvmStatic
    external fun nativeReleaseAuBuffer(buffer: ByteBuffer)

    @JvmStatic
    external fun nativeRelease()

    // ======================= 上行（native → Kotlin；勿改名/改签名） =======================

    @JvmStatic
    fun onLocalIceCandidate(candidate: String, mid: String?, mline: Int) {
        callback?.onLocalIceCandidate(candidate, mid, mline)
    }

    @JvmStatic
    fun onDcOpen() {
        callback?.onDcOpen()
    }

    @JvmStatic
    fun onDcData(data: ByteArray) {
        callback?.onDcData(data)
    }

    @JvmStatic
    fun onDcClose() {
        callback?.onDcClose()
    }

    @JvmStatic
    fun onState(state: Int) {
        callback?.onState(state)
    }

    @JvmStatic
    fun onVideoConfig(codec: Int, vps: ByteArray?, sps: ByteArray, pps: ByteArray) {
        callback?.onVideoConfig(codec, vps, sps, pps)
    }

    @JvmStatic
    fun onStreamReset() {
        callback?.onStreamReset()
    }

    @JvmStatic
    fun onAccessUnit(data: ByteBuffer, ptsUs: Long, keyframe: Boolean, codec: Int) {
        callback?.onAccessUnit(data, ptsUs, keyframe, codec)
    }

    @JvmStatic
    fun onAudioLevels(
        lPeak: Float, rPeak: Float, lRms: Float, rRms: Float,
        lClip: Boolean, rClip: Boolean, tsMs: Long,
    ) {
        callback?.onAudioLevels(lPeak, rPeak, lRms, rRms, lClip, rClip, tsMs)
    }

    @JvmStatic
    fun onAudioOutputState(active: Boolean) {
        callback?.onAudioOutputState(active)
    }

    @JvmStatic
    fun onStatsTick(stats: DoubleArray) {
        callback?.onStatsTick(stats)
    }

    @JvmStatic
    fun onDiagEvent(message: String) {
        callback?.onDiagEvent(message)
    }

    // ======================= 兼容脚手架接口 =======================

    fun safeVersion(): String = if (isLoaded) try {
        nativeVersion()
    } catch (_: Throwable) {
        "unavailable"
    } else "unavailable"
}
