package com.dsh.cinemonitor.media

import com.dsh.cinemonitor.protocol.WebRtcTransport

/**
 * 媒体层总契约（实现方：媒体工程师；默认占位 [StubMediaEngine]）。
 *
 * 负责（对齐 iPad 版 `CMWebRTCEngine.m` + `CMVideoDecoder` + `CMAudioEngine`）：
 * - libcmcore.so（libjuice 1.5.2 + mbedtls 2.28.9 DTLS1.2 + libsrtp 2.6.0 + usrsctp 0.9.5.0 + CMRTPDepacketizer.c）
 *   完成 ICE/DTLS/SRTP/SCTP/DataChannel 与 RTP 收包、解包、抗抖动、PLI；
 * - MediaCodec 硬解（HEVC/AVC，`OMX.hisi.video.decoder.*`，失败回退 `OMX.google.*`）→ [VideoFrame] → [frameSink]；
 * - libopus 1.5.2 解码 + 无锁 SPSC 环形缓冲 + AAudio/AudioTrack 低延迟输出 + Peak/RMS dBFS；
 * - 1Hz [MediaStats] 与调试计数。
 *
 * 线程模型（冻结）：
 * - [WebRtcTransport.transportListener]：由协议层设置；其回调在媒体/传输线程触发。
 * - [Listener] 的 `onAudioLevels`（≤50Hz）、`onMediaStats`（1Hz）、`onPreviewStreamRecovered`、`onMediaStateChanged`、
 *   `onVideoConfig`、`onAccessUnit` 在媒体内部线程触发，App 层负责切主线程；实现应避免高频回调阻塞传输线程。
 * - [frameSink] 的 [VideoFrameSink.onVideoFrame] 在解码线程直接调用（60fps 热路径，零主线程中转）。
 */
interface MediaEngine : WebRtcTransport {

    interface Listener {
        /** 收到新的解码配置（SDP fmtp 的 VPS/SPS/PPS）。 */
        fun onVideoConfig(config: VideoConfig) {}

        /** 解包产出完整接入单元（诊断/回退软解用；热路径不强制每帧回调）。 */
        fun onAccessUnit(au: AccessUnit) {}

        /**
         * 预览重协商后解码出第一帧干净画面（分辨率变化或新流首帧）。
         * App 必须调用 `ProtocolEngine.notifyPreviewStreamRecovered()` 确认档位切换成功。
         */
        fun onPreviewStreamRecovered(width: Int, height: Int) {}

        fun onAudioLevels(levels: AudioLevels) {}

        fun onMediaStats(stats: MediaStats) {}

        fun onMediaStateChanged(state: WebRtcState, detail: String?) {}

        fun onMediaDiagEvent(message: String) {}
    }

    var listener: Listener?

    /** 解码帧消费者（渲染器）；App 在装配时注入。 */
    var frameSink: VideoFrameSink?

    /** debug 诊断开关（对应 iPad CM_REC_DIAG / CM_DEBUG_RECORD_DIAG；Android 由 debug Intent extra 打开）。 */
    var diagEnabled: Boolean

    /** 静音：输出增益为 0，但电平表继续更新、音频解码与缓冲继续运行。 */
    fun setAudioMuted(muted: Boolean)

    /** 独立监听音量 0.0..1.0（在音频输出回调内实时生效，不改变系统媒体音量）。 */
    fun setMonitorVolume(volume: Float)

    /** 请求立即关键帧（RTCP PLI）。 */
    fun requestKeyFrame()

    /** Number of decoded frames over the lifetime of this engine, or null for a stub. */
    val decodedFrameCount: Long? get() = null

    /** 当前 1Hz 遥测快照（线程安全）。 */
    fun currentStats(): MediaStats

    /**
     * P2-3：线程安全读取最新一组音频电平（含 [AudioLevels.timestampMs]）快照；
     * 由媒体线程在音频回调里直接写入，UI 以 15Hz 轮询拉取，不再每包切主线程。
     */
    fun latestAudioLevels(): AudioLevels = AudioLevels.SILENCE

    /** 读取并清零每秒媒体调试计数（线程安全）。 */
    fun consumeMediaDiagSnapshot(): MediaDiagSnapshot

    /** 释放解码器、音频输出、native 引擎与全部线程。 */
    fun release()
}
