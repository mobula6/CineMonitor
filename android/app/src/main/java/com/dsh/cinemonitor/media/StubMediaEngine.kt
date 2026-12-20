package com.dsh.cinemonitor.media

import com.dsh.cinemonitor.protocol.WebRtcTransport

/**
 * 媒体层占位实现：不建立 PeerConnection、不解码、不出声。
 * `preparePeerConnection()` 返回 false，使协议层/App 明确感知媒体未接入。
 */
class StubMediaEngine(
    override var listener: MediaEngine.Listener? = null,
) : MediaEngine {

    override var transportListener: WebRtcTransport.Listener? = null
    override var frameSink: VideoFrameSink? = null
    override var diagEnabled: Boolean = false

    @Volatile
    private var muted = false

    @Volatile
    private var volume = 1f

    override fun preparePeerConnection(): Boolean = false

    override fun handleRemoteSdpOffer(sdpOffer: String, subordinateMsgId: Long) = Unit

    override fun addRemoteIceCandidate(candidateSdp: String, sdpMid: String?, sdpMLineIndex: Int) = Unit

    override fun sendDataChannelData(data: ByteArray): Boolean = false

    override fun closeDataChannel() = Unit

    override fun closePeerConnection() = Unit

    override fun prepareForPreviewRenegotiation() = Unit

    override fun setAudioMuted(muted: Boolean) {
        this.muted = muted
    }

    override fun setMonitorVolume(volume: Float) {
        this.volume = volume.coerceIn(0f, 1f)
    }

    override fun requestKeyFrame() = Unit

    override fun currentStats(): MediaStats = MediaStats.EMPTY

    override fun latestAudioLevels(): AudioLevels = AudioLevels.SILENCE

    override fun consumeMediaDiagSnapshot(): MediaDiagSnapshot = MediaDiagSnapshot()

    override fun release() = Unit
}
