package com.dsh.cinemonitor.protocol

/**
 * 协议层 → 媒体层的传输契约（对齐 iPad 版 `CMProtocolBridge.h` 的 `CMWebRTCTransport`）。
 * 实现方：媒体层（[com.dsh.cinemonitor.media.MediaEngine] 继承本接口）；调用方：协议层。
 *
 * 线程模型：所有方法可在协议层的串行调度线程调用；[Listener] 回调在媒体/传输线程触发，
 * 协议层实现必须自行保证线程安全（单线程 Dispatcher 或串行队列）。
 *
 * 关键互通规则（v0.4.4 实测结论，实现方必须遵守）：
 * 1. SDP Answer 路由（由 [Listener.onSdpAnswer] 携带的 `subordinateMsgId` 决定）：
 *    - `subordinateMsgId == 0L`：初始 WS 信令 Offer（可能是空 Offer 或含 `m=` 的 Offer）→
 *      协议层经 **WebSocket** 回 `{"type":"sdp_answer","data":{"value":"<answer>"}}`；
 *    - `subordinateMsgId != 0L`：DataChannel 上的 `WebRtcSdpRequest` 二次重协商 Offer →
 *      协议层经 **DataChannel** 回 Protobuf `webrtc_sdp_response` 且 `controller_message_id = subordinateMsgId`。
 * 2. 本地 ICE 候选：[Listener.onLocalIceCandidate] 在 libjuice 生成 host/srflx 候选后触发；
 *    WS 仍打开时协议层立即发送 `{"type":"ice_candidate","data":{"value":"<candidate>"}}`。
 * 3. Offer 内联候选：[handleRemoteSdpOffer] 必须解析 Offer 中的 `a=candidate:` 行并加入 ICE
 *    （不依赖单独 WS `ice_candidate` 先到）。
 * 4. [prepareForPreviewRenegotiation] 仅重置解包/SRTP 入站/解码器，不断开 DataChannel、不清空最后一帧。
 */
interface WebRtcTransport {

    interface Listener {
        /** 已生成 SDP Answer；`subordinateMsgId` 语义见接口 KDoc 第 1 条。 */
        fun onSdpAnswer(sdpAnswer: String, subordinateMsgId: Long)

        /** 本地 ICE 候选已收集（trickle）；协议层在 WS 打开时发 `ice_candidate`。 */
        fun onLocalIceCandidate(candidateSdp: String, sdpMid: String?, sdpMLineIndex: Int)

        /** "signaling-channel" DataChannel 打开。 */
        fun onDataChannelOpen()

        /** 收到 DataChannel 二进制载荷（Protobuf SubordinateMessages）。 */
        fun onDataChannelData(data: ByteArray)

        /** DataChannel 关闭。 */
        fun onDataChannelClosed()

        /** 传输状态文本变化（如 "ICE_CONNECTED"/"DTLS_CONNECTED"/"FAILED"/"DISCONNECTED"）。 */
        fun onTransportStateChanged(state: String)
    }

    /** 由协议层在连接前设置；媒体层不得覆盖为其他实现。 */
    var transportListener: Listener?

    /** 准备一个全新的 PeerConnection（LAN 场景无需 STUN/TURN）。 */
    fun preparePeerConnection(): Boolean

    /**
     * 应用远端 SDP Offer 并异步通过 [Listener.onSdpAnswer] 返回 Answer。
     * 对空 Offer 返回最小空 Answer（`v=0\r\no=- 1 0 IN IP4 0.0.0.0\r\ns=-\r\nt=0 0\r\na=group:BUNDLE\r\n`）。
     */
    fun handleRemoteSdpOffer(sdpOffer: String, subordinateMsgId: Long)

    /** 添加远端 ICE 候选（来自 WS `ice_candidate`）。 */
    fun addRemoteIceCandidate(candidateSdp: String, sdpMid: String?, sdpMLineIndex: Int)

    /** 经已打开的 DataChannel 发送二进制 Protobuf；未打开/失败返回 false。 */
    fun sendDataChannelData(data: ByteArray): Boolean

    /** 先关 DataChannel（Blackmagic Camera 要求先于 PeerConnection 关闭）。 */
    fun closeDataChannel()

    /** 关闭并彻底销毁 PeerConnection。 */
    fun closePeerConnection()

    /** 预览档位重协商前准备：重置解包/入站 SRTP/解码器，保留 DC 与最后一帧。 */
    fun prepareForPreviewRenegotiation()
}
