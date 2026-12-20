package com.dsh.cinemonitor.media

import android.graphics.Rect
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import java.nio.ByteBuffer
import java.util.ArrayDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * MediaCodec 硬解（HEVC / H.264）：低延迟异步模式，ByteBuffer 输出 → [VideoFrame]。
 *
 * - 解码器选择：优先 `OMX.hisi.video.decoder.hevc` / `OMX.hisi.video.decoder.avc`，其次任意 hisi 解码器，
 *   再回退 `OMX.google.*` / 系统默认；配置失败时自动尝试下一个候选。
 * - 输入：HEVC Annex-B（`csd-0` = VPS+SPS+PPS 合并 Annex-B）；H.264 AVCC（`csd-0`=SPS、`csd-1`=PPS）。
 * - `KEY_OPERATING_RATE` = 60、`KEY_PRIORITY` = 0（实时）。API 29 无 `KEY_LOW_LATENCY`（API 30+）。
 * - 输出：`getOutputImage`（YUV_420_888，按 cropRect 归一化可见宽高，保留 rowStride/pixelStride），
 *   失败回退原始输出缓冲按 `stride`/`slice-height` 解释为 I420/NV12。
 * - 单解码线程 HandlerThread("cm-decode")；`submit()` 持有 [onAccessUnit] 传入的 native 直接缓冲，
 *   喂入解码器后立即调用 [NativeWebRtc.nativeReleaseAuBuffer] 归还，并回调 [onAuConsumed]。
 */
internal class MediaCodecVideoDecoder(
    private val onFrame: (VideoFrame) -> Unit,
    private val onDecoded: (width: Int, height: Int) -> Unit,
    private val onAuConsumed: () -> Unit,
    private val onError: () -> Unit,
) {
    data class Snapshot(
        val framesSent: Long,
        val framesOut: Long,
        val framesCorrupt: Long,
        val decoderResets: Long,
        val avgMs: Double,
        val p95Ms: Double,
        val maxMs: Double,
        val queueDepth: Int,
        val width: Int,
        val height: Int,
        val codecName: String?,
        // P2-1：API 29+ 由 MediaCodecInfo.isSoftwareOnly/isHardwareAccelerated 查询并缓存；失败/低版本按名称回退
        val isSoftwareOnly: Boolean = false,
        val isHardwareAccelerated: Boolean = false,
    )

    private class PendingAu(
        val data: ByteBuffer,
        val ptsUs: Long,
        val keyframe: Boolean,
        val submitNs: Long,
    )

    private class SubmitRecord(val ptsUs: Long, val submitNs: Long)

    private val thread = HandlerThread("cm-decode").apply { start() }
    private val handler = Handler(thread.looper)

    // ---- decode-thread-only state ----
    private var codec: MediaCodec? = null
    private var codecName: String? = null
    @Volatile
    private var codecSoftwareOnly: Boolean = false
    @Volatile
    private var codecHardwareAccelerated: Boolean = false
    private var configuredType: MediaVideoCodec = MediaVideoCodec.UNKNOWN
    private var configuredSps: ByteArray? = null
    private var configuredPps: ByteArray? = null
    private var configuredVps: ByteArray? = null
    private var outputFormat: MediaFormat? = null
    private val freeInputs = ArrayDeque<Int>()
    private val pending = ArrayDeque<PendingAu>()
    private val submitRecords = ArrayDeque<SubmitRecord>()

    @Volatile
    private var needsKeyframe = true

    // ---- stats (guarded by statsLock for snapshot) ----
    private val statsLock = Any()
    private val framesSent = AtomicLong(0)
    private val framesOut = AtomicLong(0)
    private val framesCorrupt = AtomicLong(0)
    private val decoderResets = AtomicLong(0)
    private val latSamples = DoubleArray(64)
    private var latHead = 0
    private var latCount = 0
    @Volatile
    private var outWidth = 0
    @Volatile
    private var outHeight = 0

    fun configure(codecType: MediaVideoCodec, vps: ByteArray?, sps: ByteArray, pps: ByteArray) {
        if (codecType == MediaVideoCodec.UNKNOWN || sps.isEmpty() || pps.isEmpty()) return
        val v = if (vps != null && vps.isNotEmpty()) vps.copyOf() else null
        val s = sps.copyOf()
        val p = pps.copyOf()
        handler.post { configureInternal(codecType, v, s, p) }
    }

    fun submit(data: ByteBuffer, ptsUs: Long, keyframe: Boolean, codecType: MediaVideoCodec) {
        handler.post { submitInternal(data, ptsUs, keyframe, codecType) }
    }

    fun markNeedsKeyframe() {
        needsKeyframe = true
    }

    fun reset() {
        handler.post { resetInternal(incrementDiag = true) }
    }

    fun release() {
        val latch = CountDownLatch(1)
        handler.post {
            try {
                resetInternal(incrementDiag = false)
                releaseCodec()
            } finally {
                latch.countDown()
                Looper.myLooper()?.quitSafely()
            }
        }
        latch.await(1500, TimeUnit.MILLISECONDS)
        try {
            thread.join(500)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    fun snapshot(): Snapshot {
        val n: Int
        val tmp = DoubleArray(64)
        val sum: Double
        synchronized(statsLock) {
            n = latCount
            var s = 0.0
            for (i in 0 until n) {
                tmp[i] = latSamples[i]
                s += tmp[i]
            }
            sum = s
        }
        var avg = 0.0
        var p95 = 0.0
        var max = 0.0
        if (n > 0) {
            tmp.sort(0, n)
            avg = sum / n
            p95 = tmp[((n - 1) * 0.95).toInt()]
            max = tmp[n - 1]
        }
        val depth = synchronized(pending) { pending.size }
        return Snapshot(
            framesSent = framesSent.get(),
            framesOut = framesOut.get(),
            framesCorrupt = framesCorrupt.get(),
            decoderResets = decoderResets.get(),
            avgMs = avg,
            p95Ms = p95,
            maxMs = max,
            queueDepth = depth,
            width = outWidth,
            height = outHeight,
            codecName = codecName,
            isSoftwareOnly = codecSoftwareOnly,
            isHardwareAccelerated = codecHardwareAccelerated,
        )
    }

    // ======================= decode thread internals =======================

    private fun configureInternal(type: MediaVideoCodec, vps: ByteArray?, sps: ByteArray, pps: ByteArray) {
        val sameConfig = codec != null && configuredType == type &&
            configuredSps.contentEquals(sps) && configuredPps.contentEquals(pps) &&
            ((configuredVps == null && vps == null) || (configuredVps != null && vps != null && configuredVps.contentEquals(vps)))
        if (sameConfig) return

        if (codec != null) decoderResets.incrementAndGet()
        releaseCodec()
        clearPending()
        configuredType = type
        configuredVps = vps
        configuredSps = sps
        configuredPps = pps
        needsKeyframe = true
        startCodecWithFallbacks(type, vps, sps, pps)
    }

    private fun startCodecWithFallbacks(type: MediaVideoCodec, vps: ByteArray?, sps: ByteArray, pps: ByteArray) {
        val mime = if (type == MediaVideoCodec.HEVC) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
        val candidates = candidateDecoders(mime)
        for (name in candidates) {
            for (useDims in listOf(false, true)) {
                val fmt = buildFormat(mime, type, vps, sps, pps, if (useDims) 1920 else 0, if (useDims) 1080 else 0) ?: continue
                if (tryStart(name, fmt)) return
            }
            // last resort: system default codec for mime
        }
        val fmt = buildFormat(mime, type, vps, sps, pps, 1920, 1080) ?: return
        if (tryStart(null, fmt)) return
        onError()
    }

    private fun candidateDecoders(mime: String): List<String> {
        val preferred = if (mime == MediaFormat.MIMETYPE_VIDEO_HEVC) {
            listOf("OMX.hisi.video.decoder.hevc", "OMX.hisi.video.decoder.HEVC")
        } else {
            listOf("OMX.hisi.video.decoder.avc", "OMX.hisi.video.decoder.AVC")
        }
        val listings = ArrayList<DecoderPolicy.CodecListing>()
        try {
            val infos = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            for (info in infos) {
                val n = info.name ?: continue
                val types = try {
                    info.supportedTypes.toList()
                } catch (_: Throwable) {
                    emptyList()
                }
                listings.add(DecoderPolicy.CodecListing(n, info.isEncoder, types))
            }
        } catch (_: Throwable) {
        }
        // 顺序：preferred(hisi) → others(厂商/硬解) → google/c2.android（软解最后）
        return DecoderPolicy.orderCandidates(preferred, listings, mime)
    }

    /**
     * P2-1：查询所选 codec 的软/硬解标志。
     * API 29+ 使用 `MediaCodecInfo.isSoftwareOnly / isHardwareAccelerated`（异常回退）；
     * 低于 API 29 或查询失败 → 按名称回退（DecoderPolicy.backendFlagsFor）。
     */
    private fun resolveBackendFlags(name: String): DecoderPolicy.BackendFlags {
        var sw: Boolean? = null
        var hw: Boolean? = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                val infos = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
                val info = infos.firstOrNull { it.name == name }
                if (info != null) {
                    sw = info.isSoftwareOnly
                    hw = info.isHardwareAccelerated
                }
            } catch (_: Throwable) {
                sw = null
                hw = null
            }
        }
        return DecoderPolicy.backendFlagsFor(name, sw, hw)
    }

    private fun buildFormat(
        mime: String, type: MediaVideoCodec, vps: ByteArray?, sps: ByteArray, pps: ByteArray,
        width: Int, height: Int,
    ): MediaFormat? {
        return try {
            val fmt = MediaFormat.createVideoFormat(mime, if (width > 0) width else 1920, if (height > 0) height else 1080)
            if (width > 0 && height > 0) {
                fmt.setInteger(MediaFormat.KEY_WIDTH, width)
                fmt.setInteger(MediaFormat.KEY_HEIGHT, height)
            } else {
                fmt.setInteger(MediaFormat.KEY_WIDTH, 1920)
                fmt.setInteger(MediaFormat.KEY_HEIGHT, 1080)
            }
            if (type == MediaVideoCodec.HEVC) {
                val csd0 = NalParsing.concatAnnexB(listOfNotNull(vps, sps, pps))
                fmt.setByteBuffer("csd-0", ByteBuffer.wrap(csd0))
            } else {
                fmt.setByteBuffer("csd-0", ByteBuffer.wrap(NalParsing.withStartCode(sps)))
                fmt.setByteBuffer("csd-1", ByteBuffer.wrap(NalParsing.withStartCode(pps)))
            }
            try {
                fmt.setInteger(MediaFormat.KEY_OPERATING_RATE, 60)
                fmt.setInteger(MediaFormat.KEY_PRIORITY, 0)
            } catch (_: Throwable) {
            }
            fmt
        } catch (_: Throwable) {
            null
        }
    }

    private fun tryStart(name: String?, fmt: MediaFormat): Boolean {
        var c: MediaCodec? = null
        return try {
            c = if (name != null) MediaCodec.createByCodecName(name) else MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME)!!)
            val cb = object : MediaCodec.Callback() {
                override fun onInputBufferAvailable(mc: MediaCodec, index: Int) {
                    if (mc !== codec) return
                    freeInputs.addLast(index)
                    drainInputs()
                }

                override fun onOutputBufferAvailable(mc: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
                    if (mc !== codec) return
                    handleOutput(mc, index, info)
                }

                override fun onError(mc: MediaCodec, e: MediaCodec.CodecException) {
                    if (mc !== codec) return
                    handleCodecError(e)
                }

                override fun onOutputFormatChanged(mc: MediaCodec, format: MediaFormat) {
                    if (mc !== codec) return
                    outputFormat = format
                }
            }
            c.setCallback(cb, handler)
            c.configure(fmt, null, null, 0)
            c.start()
            codec = c
            val selectedName = c.name
            codecName = selectedName
            val flags = if (!selectedName.isNullOrEmpty()) resolveBackendFlags(selectedName) else DecoderPolicy.backendFlagsFor(null, null, null)
            codecSoftwareOnly = flags.isSoftwareOnly
            codecHardwareAccelerated = flags.isHardwareAccelerated
            freeInputs.clear()
            submitRecords.clear()
            needsKeyframe = true
            true
        } catch (_: Throwable) {
            try {
                c?.release()
            } catch (_: Throwable) {
            }
            false
        }
    }

    private fun releaseCodec() {
        val c = codec
        codec = null
        codecName = null
        codecSoftwareOnly = false
        codecHardwareAccelerated = false
        outputFormat = null
        freeInputs.clear()
        submitRecords.clear()
        if (c != null) {
            try {
                c.stop()
            } catch (_: Throwable) {
            }
            try {
                c.release()
            } catch (_: Throwable) {
            }
        }
    }

    private fun resetInternal(incrementDiag: Boolean) {
        if (incrementDiag) decoderResets.incrementAndGet()
        clearPending()
        needsKeyframe = true
        freeInputs.clear()
        submitRecords.clear()
        val c = codec ?: return
        try {
            // needs-flush-on-all-ports (OMX): flush then start() again to resume callbacks.
            c.flush()
            c.start()
        } catch (_: Throwable) {
            // Some vendor codecs cannot resume after flush in async mode: recreate on next config/AU.
            releaseCodec()
        }
    }

    private fun clearPending() {
        while (true) {
            val au = synchronized(pending) { pending.pollFirst() } ?: break
            releaseAu(au)
        }
    }

    private fun releaseAu(au: PendingAu) {
        try {
            NativeWebRtc.nativeReleaseAuBuffer(au.data)
        } catch (_: Throwable) {
        }
        onAuConsumed()
    }

    private fun submitInternal(data: ByteBuffer, ptsUs: Long, keyframe: Boolean, codecType: MediaVideoCodec) {
        if (codec == null) {
            // Try to discover parameter sets in-band (HEVC Annex-B VPS/SPS/PPS or H.264 SPS/PPS).
            val ps = extractParamSets(data, codecType)
            if (ps != null) {
                configureInternal(codecType, ps.vps, ps.sps, ps.pps)
            }
        }
        if (codec == null) {
            try {
                NativeWebRtc.nativeReleaseAuBuffer(data)
            } catch (_: Throwable) {
            }
            onAuConsumed()
            return
        }
        if (needsKeyframe && !keyframe) {
            try {
                NativeWebRtc.nativeReleaseAuBuffer(data)
            } catch (_: Throwable) {
            }
            onAuConsumed()
            return
        }
        synchronized(pending) { pending.addLast(PendingAu(data, ptsUs, keyframe, SystemClock.elapsedRealtimeNanos())) }
        drainInputs()
    }

    private fun drainInputs() {
        val c = codec ?: return
        while (true) {
            if (freeInputs.isEmpty()) return
            val au = synchronized(pending) { pending.pollFirst() } ?: return
            val index = freeInputs.removeFirst()
            var queued = false
            try {
                val ib = c.getInputBuffer(index)
                if (ib != null) {
                    ib.clear()
                    au.data.position(0)
                    ib.put(au.data)
                    val size = ib.position()
                    ib.position(0)
                    c.queueInputBuffer(index, 0, size, au.ptsUs, 0)
                    framesSent.incrementAndGet()
                    recordSubmit(au.ptsUs, au.submitNs)
                    queued = true
                }
            } catch (_: Throwable) {
                needsKeyframe = true
                framesCorrupt.incrementAndGet()
                onError()
            }
            if (!queued) {
                // input buffer could not be used: drop AU, request keyframe
                needsKeyframe = true
            }
            try {
                NativeWebRtc.nativeReleaseAuBuffer(au.data)
            } catch (_: Throwable) {
            }
            onAuConsumed()
        }
    }

    private fun recordSubmit(ptsUs: Long, submitNs: Long) {
        submitRecords.addLast(SubmitRecord(ptsUs, submitNs))
        while (submitRecords.size > 48) submitRecords.removeFirst()
    }

    private fun popSubmit(ptsUs: Long): Long {
        val it = submitRecords.iterator()
        while (it.hasNext()) {
            val r = it.next()
            if (r.ptsUs == ptsUs) {
                it.remove()
                return r.submitNs
            }
        }
        return 0L
    }

    private fun handleOutput(mc: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
        if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0 || info.size <= 0) {
            try {
                mc.releaseOutputBuffer(index, false)
            } catch (_: Throwable) {
            }
            return
        }
        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
            try {
                mc.releaseOutputBuffer(index, false)
            } catch (_: Throwable) {
            }
            return
        }
        val frame: VideoFrame? = try {
            buildFrame(mc, index, info)
        } catch (_: Throwable) {
            null
        }
        if (frame == null) {
            try {
                mc.releaseOutputBuffer(index, false)
            } catch (_: Throwable) {
            }
            return
        }
        val nowNs = SystemClock.elapsedRealtimeNanos()
        val submitNs = popSubmit(info.presentationTimeUs)
        if (submitNs > 0 && nowNs >= submitNs) {
            val ms = (nowNs - submitNs) / 1_000_000.0
            synchronized(statsLock) {
                latSamples[latHead] = ms
                latHead = (latHead + 1) and 63
                if (latCount < 64) latCount++
            }
        }
        framesOut.incrementAndGet()
        needsKeyframe = false
        outWidth = frame.width
        outHeight = frame.height
        onDecoded(frame.width, frame.height)
        onFrame(frame)
    }

    private fun handleCodecError(e: MediaCodec.CodecException) {
        needsKeyframe = true
        framesCorrupt.incrementAndGet()
        onError()
        try {
            codec?.flush()
            codec?.start()
        } catch (_: Throwable) {
            releaseCodec()
            val sps = configuredSps
            val pps = configuredPps
            if (sps != null && pps != null && configuredType != MediaVideoCodec.UNKNOWN) {
                startCodecWithFallbacks(configuredType, configuredVps, sps, pps)
            }
        }
        clearPending()
        freeInputs.clear()
        submitRecords.clear()
    }

    private fun buildFrame(mc: MediaCodec, index: Int, info: MediaCodec.BufferInfo): VideoFrame? {
        val ptsUs = info.presentationTimeUs
        val isKey = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
        val image = try {
            mc.getOutputImage(index)
        } catch (_: Throwable) {
            null
        }
        if (image != null) {
            try {
                val planes = image.planes
                if (planes.size < 3) return null
                val crop: Rect = image.cropRect ?: Rect(0, 0, image.width, image.height)
                val w = if (crop.width() > 0) crop.width() else image.width
                val h = if (crop.height() > 0) crop.height() else image.height
                if (w <= 0 || h <= 0) return null
                val yPlane = planes[0]
                val uPlane = planes[1]
                val vPlane = planes[2]
                val yBuf = yPlane.buffer
                val uBuf = uPlane.buffer
                val vBuf = vPlane.buffer
                val yStride = yPlane.rowStride
                val uStride = uPlane.rowStride
                val vStride = vPlane.rowStride
                val uPix = uPlane.pixelStride
                val vPix = vPlane.pixelStride
                val format: FrameFormat
                val uOut: ByteBuffer
                val vOut: ByteBuffer?
                val uRow: Int
                val vRow: Int
                val uPixOut: Int
                val vPixOut: Int
                if (uPix == 1 && vPix == 1) {
                    format = FrameFormat.YUV420_PLANAR
                    uOut = uBuf
                    vOut = vBuf
                    uRow = uStride
                    vRow = vStride
                    uPixOut = 1
                    vPixOut = 1
                } else {
                    // YUV_420_888 semi-planar: pick the buffer whose start is the interleaved UV plane.
                    // Android exposes planes[1]=U, planes[2]=V regardless of NV12/NV21 memory order.
                    if (vBuf.position() > uBuf.position()) {
                        format = FrameFormat.NV12 // U,V,U,V...
                        uOut = uBuf
                        vOut = uBuf
                        uRow = uStride
                        vRow = uStride
                    } else {
                        format = FrameFormat.NV21 // V,U,V,U...
                        uOut = vBuf
                        vOut = vBuf
                        uRow = vStride
                        vRow = vStride
                    }
                    uPixOut = 2
                    vPixOut = 2
                }
                val released = AtomicBoolean(false)
                return DecodedVideoFrame(
                    width = w,
                    height = h,
                    ptsUs = ptsUs,
                    format = format,
                    y = yBuf,
                    yRowStride = yStride,
                    u = uOut,
                    uRowStride = uRow,
                    uPixelStride = uPixOut,
                    v = vOut,
                    vRowStride = vRow,
                    vPixelStride = vPixOut,
                    cropLeft = crop.left,
                    cropTop = crop.top,
                    isKeyframe = isKey,
                    onRelease = {
                        if (released.compareAndSet(false, true)) {
                            try {
                                mc.releaseOutputBuffer(index, false)
                            } catch (_: Throwable) {
                            }
                        }
                    },
                )
            } catch (_: Throwable) {
                try {
                    mc.releaseOutputBuffer(index, false)
                } catch (_: Throwable) {
                }
                return null
            }
        }

        // Fallback: raw output buffer (non-flexible layouts)
        val buf = mc.getOutputBuffer(index) ?: return null
        val fmt = outputFormat ?: mc.outputFormat
        val color = try {
            fmt.getInteger(MediaFormat.KEY_COLOR_FORMAT)
        } catch (_: Throwable) {
            0
        }
        val stride = try {
            fmt.getInteger(MediaFormat.KEY_STRIDE)
        } catch (_: Throwable) {
            0
        }.let { if (it > 0) it else if (outWidth > 0) outWidth else 1920 }
        val sliceHeight = try {
            fmt.getInteger(MediaFormat.KEY_SLICE_HEIGHT)
        } catch (_: Throwable) {
            0
        }.let { if (it > 0) it else if (outHeight > 0) outHeight else 1088 }
        val w = if (outWidth > 0) outWidth else stride
        val h = if (outHeight > 0) outHeight else sliceHeight
        val pos = buf.position()
        val lim = buf.limit()
        val ySize = stride * sliceHeight
        val released = AtomicBoolean(false)
        // check remaining data for I420 vs semi-planar
        val remaining = lim - pos
        val isPlanar = color == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar ||
            (remaining >= ySize + 2 * (stride / 2) * (sliceHeight / 2) && color != MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar)
        if (isPlanar) {
            val uvSize = (stride / 2) * (sliceHeight / 2)
            val y = buf.duplicate().apply { position(pos); limit(minOf(lim, pos + ySize)) }
            val u = buf.duplicate().apply { position(pos + ySize); limit(minOf(lim, pos + ySize + uvSize)) }
            val v = buf.duplicate().apply { position(pos + ySize + uvSize); limit(minOf(lim, pos + ySize + 2 * uvSize)) }
            return DecodedVideoFrame(
                width = w, height = h, ptsUs = ptsUs, format = FrameFormat.YUV420_PLANAR,
                y = y, yRowStride = stride,
                u = u, uRowStride = stride / 2, uPixelStride = 1,
                v = v, vRowStride = stride / 2, vPixelStride = 1,
                isKeyframe = isKey,
                onRelease = {
                    if (released.compareAndSet(false, true)) {
                        try {
                            mc.releaseOutputBuffer(index, false)
                        } catch (_: Throwable) {
                        }
                    }
                },
            )
        } else {
            val y = buf.duplicate().apply { position(pos); limit(minOf(lim, pos + ySize)) }
            val uv = buf.duplicate().apply { position(pos + ySize); limit(lim) }
            return DecodedVideoFrame(
                width = w, height = h, ptsUs = ptsUs, format = FrameFormat.NV12,
                y = y, yRowStride = stride,
                u = uv, uRowStride = stride, uPixelStride = 2,
                v = uv, vRowStride = stride, vPixelStride = 2,
                isKeyframe = isKey,
                onRelease = {
                    if (released.compareAndSet(false, true)) {
                        try {
                            mc.releaseOutputBuffer(index, false)
                        } catch (_: Throwable) {
                        }
                    }
                },
            )
        }
    }

    // ======================= parameter set helpers =======================

    private fun extractParamSets(data: ByteBuffer, type: MediaVideoCodec): NalParsing.ParamSets? {
        return try {
            val dup = data.duplicate()
            dup.position(0)
            val arr = ByteArray(dup.remaining())
            dup.get(arr)
            if (type == MediaVideoCodec.HEVC) NalParsing.extractHevcParamSets(arr) else NalParsing.extractAvcParamSets(arr)
        } catch (_: Throwable) {
            null
        }
    }
}
