package com.dsh.cinemonitor.media

import android.os.SystemClock
import com.dsh.cinemonitor.protocol.WebRtcTransport
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * 真实媒体引擎实现：libcmcore.so（ICE/DTLS/SRTP/SCTP/RTP/Opus）+ MediaCodec 硬解 + AAudio/AudioTrack 输出。
 *
 * 线程模型（与 iPad CMWebRTCEngine 对齐）：
 * - 传输/解包/状态/音频电平/统计回调均在 native 事件线程触发（JNI 已 AttachCurrentThread），
 *   本类直接转发给 [WebRtcTransport.Listener] / [MediaEngine.Listener]（App 层负责切主线程）。
 * - 解码在其内部 HandlerThread("cm-decode")；[VideoFrameSink.onVideoFrame] 在解码线程直通调用。
 * - 背压规则（对齐 CMWebRTCEngine.m onH265FrameAnnexB）：待解码帧数 pending >= 12 且连续 3 个非关键帧
 *   超阈值才丢帧，丢帧后 nativeForceWaitIrap + 解码器需关键帧 + RTCP PLI。
 */
class WebRtcMediaEngine(
    override var listener: MediaEngine.Listener? = null,
) : MediaEngine, NativeWebRtc.Callback {

    override var transportListener: WebRtcTransport.Listener? = null
    override var frameSink: VideoFrameSink? = null
    override var diagEnabled: Boolean = false

    @Volatile
    private var muted: Boolean = false
    @Volatile
    private var volume: Float = 1.0f
    @Volatile
    private var released: Boolean = false
    @Volatile
    private var currentState: WebRtcState = WebRtcState.IDLE
    @Volatile
    private var lastStats: MediaStats = MediaStats.EMPTY
    // P2-3：最新音频电平快照（媒体线程写入，UI 15Hz 拉取）
    @Volatile
    private var lastAudioLevels: AudioLevels = AudioLevels.SILENCE
    // P2-1：协商/观测到的 codec 与 profile
    @Volatile
    private var negotiatedCodec: MediaVideoCodec = MediaVideoCodec.UNKNOWN
    @Volatile
    private var negotiatedProfile: String = ""
    private val observedLock = Any()
    private val observedCodecs = LinkedHashSet<MediaVideoCodec>()

    private val fallbackAudio = AudioTrackFallback()
    private val decoder: MediaCodecVideoDecoder

    // ---- shared counters ----
    private val pendingDecodeFrames = AtomicInteger(0)
    private val awaitingPreviewRecovery = AtomicBoolean(false)

    // 背压配置（对齐默认值 pending>=12 且连续 3 个非关键帧）
    @Volatile
    private var bpDropThreshold: Int = 12
    @Volatile
    private var bpDropStreakNeeded: Int = 3
    private var bpOverStreak: Int = 0 // event thread only
    @Volatile
    private var auDroppedBackpressure: Long = 0
    @Volatile
    private var diagBpDrops: Long = 0
    @Volatile
    private var diagMaxPending: Int = 0

    // decoder diag deltas (consume)
    private var lastDecoderResetsSeen = 0L
    private var diagResChanges: Long = 0
    @Volatile
    private var lastWidth: Int = 0
    @Volatile
    private var lastHeight: Int = 0
    private var lastDiagResW: Int = 0
    private var lastDiagResH: Int = 0

    // 1Hz fps calculation (event thread)
    private var lastFpsFramesOut: Long = 0
    private var lastFpsTickMs: Long = 0
    @Volatile
    private var lastVideoFps: Double = 0.0

    // 1Hz tick 合并用（debug diag）
    private var diagAuCountCache: Long = 0

    init {
        decoder = MediaCodecVideoDecoder(
            onFrame = { frame ->
                val sink = frameSink
                if (sink == null) {
                    frame.release()
                } else {
                    try {
                        sink.onVideoFrame(frame)
                    } catch (_: Throwable) {
                        frame.release()
                    }
                }
            },
            onDecoded = { w, h -> handleDecoded(w, h) },
            onAuConsumed = { pendingDecodeFrames.decrementAndGet() },
            onError = { handleDecoderError() },
        )
        if (NativeWebRtc.isLoaded) {
            NativeWebRtc.callback = this
        }
    }

    // ======================= WebRtcTransport =======================

    override fun preparePeerConnection(): Boolean {
        if (!NativeWebRtc.isLoaded || released) return false
        resetSessionState()
        return try {
            NativeWebRtc.nativePreparePeer()
        } catch (_: Throwable) {
            false
        }
    }

    override fun handleRemoteSdpOffer(sdpOffer: String, subordinateMsgId: Long) {
        if (!NativeWebRtc.isLoaded || released) return
        // P2-1：从 Offer 记录协商 codec 与 profile（不猜测；与 StartPreview 偏好一致：H.264 优先，其次 HEVC）
        if (SdpCodecProfile.isH264Sdp(sdpOffer)) {
            negotiatedCodec = MediaVideoCodec.H264
            rememberObservedCodec(MediaVideoCodec.H264)
        } else if (SdpCodecProfile.isHevcSdp(sdpOffer)) {
            negotiatedCodec = MediaVideoCodec.HEVC
            rememberObservedCodec(MediaVideoCodec.HEVC)
        }
        val prof = SdpCodecProfile.videoProfileFromSdp(sdpOffer)
        if (prof.isNotEmpty()) negotiatedProfile = prof
        val answer = try {
            NativeWebRtc.nativeHandleOffer(sdpOffer, subordinateMsgId)
        } catch (_: Throwable) {
            null
        }
        if (!answer.isNullOrEmpty()) {
            transportListener?.onSdpAnswer(answer, subordinateMsgId)
        } else {
            listener?.onMediaStateChanged(WebRtcState.FAILED, "handleRemoteSdpOffer: invalid or empty offer")
        }
    }

    override fun addRemoteIceCandidate(candidateSdp: String, sdpMid: String?, sdpMLineIndex: Int) {
        if (!NativeWebRtc.isLoaded || released) return
        try {
            NativeWebRtc.nativeAddIceCandidate(candidateSdp, sdpMid, sdpMLineIndex)
        } catch (_: Throwable) {
        }
    }

    override fun sendDataChannelData(data: ByteArray): Boolean {
        if (!NativeWebRtc.isLoaded || released) return false
        return try {
            NativeWebRtc.nativeSendDc(data)
        } catch (_: Throwable) {
            false
        }
    }

    override fun closeDataChannel() {
        if (!NativeWebRtc.isLoaded || released) return
        try {
            NativeWebRtc.nativeCloseDc()
        } catch (_: Throwable) {
        }
    }

    override fun closePeerConnection() {
        if (released) return
        stopFallbackAudio()
        awaitingPreviewRecovery.set(false)
        if (NativeWebRtc.isLoaded) {
            try {
                NativeWebRtc.nativeClosePc()
            } catch (_: Throwable) {
            }
        }
        decoder.reset()
    }

    override fun prepareForPreviewRenegotiation() {
        if (!NativeWebRtc.isLoaded || released) return
        awaitingPreviewRecovery.set(true)
        try {
            NativeWebRtc.nativePrepareRenegotiation()
        } catch (_: Throwable) {
        }
        decoder.reset()
    }

    // ======================= MediaEngine =======================

    override fun setAudioMuted(muted: Boolean) {
        this.muted = muted
        if (NativeWebRtc.isLoaded && !released) {
            try {
                NativeWebRtc.nativeSetAudioMuted(muted)
            } catch (_: Throwable) {
            }
        }
    }

    override fun setMonitorVolume(volume: Float) {
        val v = volume.coerceIn(0f, 1f)
        this.volume = v
        if (NativeWebRtc.isLoaded && !released) {
            try {
                NativeWebRtc.nativeSetMonitorVolume(v)
            } catch (_: Throwable) {
            }
        }
    }

    override fun requestKeyFrame() {
        if (!NativeWebRtc.isLoaded || released) return
        try {
            NativeWebRtc.nativeRequestKeyFrame()
        } catch (_: Throwable) {
        }
    }

    override fun currentStats(): MediaStats {
        if (!NativeWebRtc.isLoaded || released) return lastStats
        return try {
            val nativeStats = NativeWebRtc.nativeGetStats()
            buildMediaStats(nativeStats, updateFps = false)
        } catch (_: Throwable) {
            lastStats
        }
    }

    override fun consumeMediaDiagSnapshot(): MediaDiagSnapshot {
        val arr = try {
            if (NativeWebRtc.isLoaded && !released) NativeWebRtc.nativeConsumeDiagSnapshot() else LongArray(NativeWebRtc.DIAG_COUNT)
        } catch (_: Throwable) {
            LongArray(NativeWebRtc.DIAG_COUNT)
        }
        val snapDec = decoder.snapshot()
        val decoderResetsDelta = (snapDec.decoderResets - lastDecoderResetsSeen).coerceAtLeast(0)
        lastDecoderResetsSeen = snapDec.decoderResets
        val bpDrops = diagBpDrops
        val resChanges = diagResChanges
        val maxPending = diagMaxPending
        diagBpDrops = 0
        diagResChanges = 0
        diagMaxPending = 0
        return MediaDiagSnapshot(
            ssrcChanges = arr[NativeWebRtc.DIAG_SSRC_CHANGES],
            payloadTypeChanges = arr[NativeWebRtc.DIAG_PAYLOAD_TYPE_CHANGES],
            seqResets = arr[NativeWebRtc.DIAG_SEQ_RESETS],
            srtpFailCount = arr[NativeWebRtc.DIAG_SRTP_FAIL_COUNT],
            srtpReplayOldCount = arr[NativeWebRtc.DIAG_SRTP_REPLAY_OLD_COUNT],
            sdpRenegotiations = arr[NativeWebRtc.DIAG_SDP_RENEGOTIATIONS],
            decoderResets = decoderResetsDelta,
            bpDrops = bpDrops,
            enginePliSent = arr[NativeWebRtc.DIAG_ENGINE_PLI_SENT],
            resChanges = resChanges,
            lastSsrc = arr[NativeWebRtc.DIAG_LAST_SSRC],
            lastSeq = arr[NativeWebRtc.DIAG_LAST_SEQ].toInt(),
            lastVideoPt = arr[NativeWebRtc.DIAG_LAST_VIDEO_PT].toInt(),
            maxPending = maxPending,
            maxAuBytes = arr[NativeWebRtc.DIAG_MAX_AU_BYTES].toInt(),
            auBytesSum = arr[NativeWebRtc.DIAG_AU_BYTES_SUM],
            auCount = arr[NativeWebRtc.DIAG_AU_COUNT],
        )
    }

    override fun release() {
        if (released) return
        released = true
        NativeWebRtc.callback = null
        stopFallbackAudio()
        try {
            decoder.release()
        } catch (_: Throwable) {
        }
        try {
            if (NativeWebRtc.isLoaded) NativeWebRtc.nativeRelease()
        } catch (_: Throwable) {
        }
        listener = null
        transportListener = null
        frameSink = null
    }

    // ======================= NativeWebRtc.Callback (native event thread) =======================

    override fun onLocalIceCandidate(candidate: String, mid: String?, mline: Int) {
        if (released) return
        transportListener?.onLocalIceCandidate(candidate, mid, mline)
    }

    override fun onDcOpen() {
        if (released) return
        transportListener?.onDataChannelOpen()
    }

    override fun onDcData(data: ByteArray) {
        if (released) return
        transportListener?.onDataChannelData(data)
    }

    override fun onDcClose() {
        if (released) return
        transportListener?.onDataChannelClosed()
    }

    override fun onState(state: Int) {
        if (released) return
        val st = WebRtcState.values().getOrElse(state) { WebRtcState.FAILED }
        currentState = st
        if (st == WebRtcState.DISCONNECTED || st == WebRtcState.FAILED) {
            stopFallbackAudio()
        }
        transportListener?.onTransportStateChanged(stateString(st))
        listener?.onMediaStateChanged(st, null)
    }

    override fun onVideoConfig(codec: Int, vps: ByteArray?, sps: ByteArray, pps: ByteArray) {
        if (released) return
        val type = when (codec) {
            CODEC_H264 -> MediaVideoCodec.H264
            CODEC_HEVC -> MediaVideoCodec.HEVC
            else -> MediaVideoCodec.UNKNOWN
        }
        if (type == MediaVideoCodec.UNKNOWN || sps.isEmpty() || pps.isEmpty()) return
        negotiatedCodec = type
        rememberObservedCodec(type)
        decoder.configure(type, vps, sps, pps)
        listener?.onVideoConfig(VideoConfig(codec = type, sps = sps, pps = pps, vps = vps))
    }

    override fun onStreamReset() {
        if (released) return
        awaitingPreviewRecovery.set(true)
        decoder.reset()
    }

    override fun onAccessUnit(data: ByteBuffer, ptsUs: Long, keyframe: Boolean, codec: Int) {
        if (released) {
            // Release buffer back to native allocator even if engine is being torn down
            try {
                NativeWebRtc.nativeReleaseAuBuffer(data)
            } catch (_: Throwable) {
            }
            return
        }
        val pending = pendingDecodeFrames.get()
        if (pending > diagMaxPending) diagMaxPending = pending
        val overThreshold = !keyframe && pending >= bpDropThreshold
        if (overThreshold) bpOverStreak++ else bpOverStreak = 0
        if (overThreshold && bpOverStreak >= bpDropStreakNeeded) {
            bpOverStreak = 0
            auDroppedBackpressure++
            diagBpDrops++
            try {
                NativeWebRtc.nativeForceWaitIrap()
            } catch (_: Throwable) {
            }
            decoder.markNeedsKeyframe()
            requestKeyFrame()
            try {
                NativeWebRtc.nativeReleaseAuBuffer(data)
            } catch (_: Throwable) {
            }
            return
        }
        val type = when (codec) {
            CODEC_H264 -> MediaVideoCodec.H264
            CODEC_HEVC -> MediaVideoCodec.HEVC
            else -> MediaVideoCodec.UNKNOWN
        }
        if (type != MediaVideoCodec.UNKNOWN) {
            if (negotiatedCodec == MediaVideoCodec.UNKNOWN) negotiatedCodec = type
            rememberObservedCodec(type)
        }
        pendingDecodeFrames.incrementAndGet()
        decoder.submit(data, ptsUs, keyframe, type)
    }

    override fun latestAudioLevels(): AudioLevels = lastAudioLevels

    override fun onAudioLevels(
        lPeak: Float, rPeak: Float, lRms: Float, rRms: Float,
        lClip: Boolean, rClip: Boolean, tsMs: Long,
    ) {
        if (released) return
        val levels = AudioLevels(
            leftPeakDb = lPeak,
            rightPeakDb = rPeak,
            leftRmsDb = lRms,
            rightRmsDb = rRms,
            leftClipped = lClip,
            rightClipped = rClip,
            timestampMs = if (tsMs > 0L) tsMs else SystemClock.elapsedRealtime(),
        )
        // P2-3：媒体线程直接写快照；UI 以 15Hz 拉取 latestAudioLevels()
        lastAudioLevels = levels
        listener?.onAudioLevels(levels)
    }

    override fun onAudioOutputState(active: Boolean) {
        if (released) return
        if (active) {
            stopFallbackAudio()
        } else {
            fallbackAudio.start()
        }
    }

    override fun onStatsTick(stats: DoubleArray) {
        if (released) return
        val s = buildMediaStats(stats, updateFps = true)
        lastStats = s
        listener?.onMediaStats(s)
    }

    override fun onDiagEvent(message: String) {
        if (released) return
        listener?.onMediaDiagEvent(message)
    }

    // ======================= internal =======================

    private val decodedFrames = java.util.concurrent.atomic.AtomicLong()
    override val decodedFrameCount: Long get() = decodedFrames.get()

    private fun handleDecoded(width: Int, height: Int) {
        if (width > 0 && height > 0) decodedFrames.incrementAndGet()
        lastWidth = width
        lastHeight = height
        if (width > 0 && height > 0) {
            if (lastDiagResW != 0 && (width != lastDiagResW || height != lastDiagResH)) {
                diagResChanges++
            }
            lastDiagResW = width
            lastDiagResH = height
        }
        if (awaitingPreviewRecovery.compareAndSet(true, false)) {
            listener?.onPreviewStreamRecovered(width, height)
        }
    }

    private fun handleDecoderError() {
        if (released) return
        // Same recovery as iOS corruptFrameHandler: force IRAP + request keyframe (PLI).
        try {
            NativeWebRtc.nativeForceWaitIrap()
        } catch (_: Throwable) {
        }
        requestKeyFrame()
    }

    private fun startFallbackAudio() {
        if (!released && !fallbackAudio.isRunning) {
            fallbackAudio.start()
        }
    }

    private fun rememberObservedCodec(codec: MediaVideoCodec) {
        if (codec == MediaVideoCodec.UNKNOWN) return
        synchronized(observedLock) { observedCodecs.add(codec) }
    }

    private fun snapshotObservedCodecs(): List<MediaVideoCodec> {
        synchronized(observedLock) { return observedCodecs.toList() }
    }

    private fun stopFallbackAudio() {
        if (fallbackAudio.isRunning) {
            try {
                fallbackAudio.stop()
            } catch (_: Throwable) {
            }
        }
    }

    private fun resetSessionState() {
        pendingDecodeFrames.set(0)
        awaitingPreviewRecovery.set(false)
        bpOverStreak = 0
        auDroppedBackpressure = 0
        diagBpDrops = 0
        diagMaxPending = 0
        lastWidth = 0
        lastHeight = 0
        lastDiagResW = 0
        lastDiagResH = 0
        lastFpsFramesOut = 0
        lastFpsTickMs = 0
        lastVideoFps = 0.0
        lastStats = MediaStats.EMPTY
        currentState = WebRtcState.IDLE
        lastAudioLevels = AudioLevels.SILENCE
        negotiatedCodec = MediaVideoCodec.UNKNOWN
        negotiatedProfile = ""
        synchronized(observedLock) { observedCodecs.clear() }
        stopFallbackAudio()
    }

    private fun buildMediaStats(native: DoubleArray, updateFps: Boolean): MediaStats {
        fun d(ix: Int): Double = if (ix in native.indices) native[ix] else 0.0
        val dec = decoder.snapshot()
        val nowMs = System.currentTimeMillis()
        if (updateFps) {
            if (lastFpsTickMs > 0) {
                lastVideoFps = MediaStatsMath.computeVideoFps(lastFpsFramesOut, dec.framesOut, lastFpsTickMs, nowMs)
            }
            lastFpsTickMs = nowMs
            lastFpsFramesOut = dec.framesOut
        }
        val pipeline = MediaPipelineStats(
            udpPacketsRx = d(NativeWebRtc.STAT_UDP_RX).toLong(),
            srtpOk = d(NativeWebRtc.STAT_SRTP_OK).toLong(),
            srtpFail = d(NativeWebRtc.STAT_SRTP_FAIL).toLong(),
            rtpVideoRx = d(NativeWebRtc.STAT_RTP_VIDEO_RX).toLong(),
            rtpSeqGaps = d(NativeWebRtc.STAT_RTP_SEQ_GAPS).toLong(),
            rtpReordered = d(NativeWebRtc.STAT_RTP_REORDERED).toLong(),
            rtpDuplicates = d(NativeWebRtc.STAT_RTP_DUPLICATES).toLong(),
            rtpSeqWraps = d(NativeWebRtc.STAT_RTP_SEQ_WRAPS).toLong(),
            auAssembledOk = d(NativeWebRtc.STAT_AU_ASSEMBLED_OK).toLong(),
            auDroppedIncomplete = d(NativeWebRtc.STAT_AU_DROPPED_INCOMPLETE).toLong(),
            auDroppedWaitingIrap = d(NativeWebRtc.STAT_AU_DROPPED_WAITING_IRAP).toLong(),
            auDroppedBackpressure = auDroppedBackpressure,
            framesSent = dec.framesSent,
            framesOut = dec.framesOut,
            framesCorrupt = dec.framesCorrupt,
            decodeAvgMs = dec.avgMs,
            decodeP95Ms = dec.p95Ms,
            decodeMaxMs = dec.maxMs,
            decodeQueueDepth = pendingDecodeFrames.get(),
            pliSentCount = d(NativeWebRtc.STAT_PLI_SENT).toLong(),
            keyframeRecoveryAvgMs = d(NativeWebRtc.STAT_KEYFRAME_RECOVERY_AVG_MS),
            keyframeRecoveryMaxMs = d(NativeWebRtc.STAT_KEYFRAME_RECOVERY_MAX_MS),
            audioFramesRx = d(NativeWebRtc.STAT_AUDIO_FRAMES_RX).toLong(),
            audioUnderruns = d(NativeWebRtc.STAT_AUDIO_UNDERRUNS).toLong(),
            audioOverruns = d(NativeWebRtc.STAT_AUDIO_OVERRUNS).toLong(),
        )
        // P2-1：真实解码器名 / 软硬解后端 / profile / 音频字段 / 协商 codec 列表
        val decName = dec.codecName ?: ""
        val decodeBackend = if (decName.isEmpty()) {
            DecodeBackend.NONE
        } else {
            MediaTelemetryMath.decodeBackendFor(decName, dec.isSoftwareOnly, dec.isHardwareAccelerated)
        }
        val activeFromNative = when (d(NativeWebRtc.STAT_ACTIVE_VIDEO_CODEC).toInt()) {
            CODEC_H264 -> MediaVideoCodec.H264
            CODEC_HEVC -> MediaVideoCodec.HEVC
            else -> MediaVideoCodec.UNKNOWN
        }
        val supported = snapshotObservedCodecs()
        val activeCodec = when {
            activeFromNative != MediaVideoCodec.UNKNOWN -> activeFromNative
            negotiatedCodec != MediaVideoCodec.UNKNOWN -> negotiatedCodec
            else -> supported.firstOrNull() ?: MediaVideoCodec.UNKNOWN
        }
        val dropped = MediaStatsMath.droppedFrames(
            pipeline.auDroppedIncomplete, pipeline.auDroppedWaitingIrap, pipeline.auDroppedBackpressure,
        )
        return MediaStats(
            videoFps = lastVideoFps,
            videoBitrateKbps = d(NativeWebRtc.STAT_VIDEO_BITRATE_KBPS),
            audioBitrateKbps = d(NativeWebRtc.STAT_AUDIO_BITRATE_KBPS),
            rttMs = d(NativeWebRtc.STAT_RTT_MS),
            packetLossPercent = MediaStatsMath.packetLossPercent(pipeline.rtpVideoRx, pipeline.rtpSeqGaps),
            videoWidth = if (dec.width > 0) dec.width else lastWidth,
            videoHeight = if (dec.height > 0) dec.height else lastHeight,
            droppedFrames = dropped,
            pliCount = MediaStatsMath.clampToInt(pipeline.pliSentCount),
            audioBufferMs = d(NativeWebRtc.STAT_AUDIO_BUFFER_MS).toInt(),
            activeVideoCodec = activeCodec,
            decodeBackend = decodeBackend,
            decoderName = decName,
            videoProfile = negotiatedProfile,
            audioCodecName = "Opus",
            audioSampleRate = 48000,
            audioChannels = 2,
            supportedVideoCodecs = supported,
            pipeline = pipeline,
        )
    }

    companion object {
        private const val CODEC_H264 = 1
        private const val CODEC_HEVC = 2

        private fun stateString(st: WebRtcState): String = when (st) {
            WebRtcState.IDLE -> "new"
            WebRtcState.CONNECTING -> "connecting"
            WebRtcState.ICE_CONNECTED -> "ICE_CONNECTED"
            WebRtcState.DTLS_CONNECTED -> "DTLS_CONNECTED"
            WebRtcState.READY -> "READY"
            WebRtcState.DISCONNECTED -> "DISCONNECTED"
            WebRtcState.FAILED -> "FAILED"
        }
    }
}
