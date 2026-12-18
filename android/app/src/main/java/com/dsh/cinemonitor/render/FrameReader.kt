package com.dsh.cinemonitor.render

import com.dsh.cinemonitor.media.FrameFormat
import com.dsh.cinemonitor.media.VideoFrame
import java.nio.ByteBuffer

/**
 * `VideoFrame` 的平面寻址、格式判定、零拷贝上传条件与打包回退（纯 JVM 逻辑，可单测）。
 *
 * 约定（与媒体层 `VideoFrame` KDoc 一致）：
 * - 所有读取使用 `ByteBuffer` **绝对索引**（不改变原 buffer 的 position/limit）；
 * - 可见区域 = `width × height`，缓冲区可能带 `rowStride` 行填充与 `cropLeft/cropTop` 偏移；
 * - 支持 `YUV420_PLANAR`（Y/U/V 三个 R8 平面，pixelStride 通常为 1）、
 *   `NV12`（Y 平面 + UV 交错，Cb 在前 Cr 在后，pixelStride=2）、
 *   `NV21`（Y 平面 + VU 交错，Cr 在前 Cb 在后，pixelStride=2）；
 * - 缓冲区起始位置有两种常见约定：① 从可见区域左上角开始（MediaCodec crop 语义）；
 *   ② 从整幅缓冲左上角开始、需要再加 cropTop/rowStride + cropLeft。这里用可读长度
 *   `limit()` 做无歧义判定：仅当长度足够容纳「偏移 + 可见区域」时才加 crop 偏移。
 *
 * 上传策略（[GlScene.uploadFrame]）：
 * - 满足 `canUploadYDirect` / `canUploadChromaDirect` 时直接用 `glTexSubImage2D` 从原
 *   ByteBuffer（带 `GL_UNPACK_ROW_LENGTH`）上传到 GPU，零 CPU 拷贝、零色彩转换；
 * - 否则用 [packY] / [packChromaPlanar] / [packChromaInterleaved] 拷贝到复用直接缓冲区
 *   （仍不做 YUV→RGB 转换，转换全部在片元着色器完成）。
 */
class FrameReader(val frame: VideoFrame) {

    val width: Int = frame.width
    val height: Int = frame.height
    val format: FrameFormat = frame.format

    val cw: Int = maxOf(1, width / 2)
    val ch: Int = maxOf(1, height / 2)

    val yBuf: ByteBuffer = frame.y
    val yRowStride: Int = maxOf(frame.yRowStride, 1)
    val yBase: Int

    /** 色度是否以交错半平面（UV/VU）存放。 */
    val interleaved: Boolean
    /** 交错顺序为 VU（NV21）。 */
    val nv21: Boolean

    // 分离平面（YUV420_PLANAR）
    val uBuf: ByteBuffer
    val vBuf: ByteBuffer
    val uRowStride: Int
    val vRowStride: Int
    val uPixelStride: Int
    val vPixelStride: Int
    val uBase: Int
    val vBase: Int

    // 交错平面（NV12/NV21）
    val uvBase: Int

    val isValid: Boolean
    val canUploadYDirect: Boolean
    val canUploadChromaDirect: Boolean

    /** 传给着色器 `uPixelFormat`：0 = NV12（RG=Cb,Cr），1 = YUV420P（三平面），3 = NV21（RG=Cr,Cb）。 */
    val pixelFormatForGl: Int
        get() = when {
            !interleaved -> PIXEL_FORMAT_PLANAR
            nv21 -> PIXEL_FORMAT_NV21
            else -> PIXEL_FORMAT_NV12_RG
        }

    init {
        require(width > 0 && height > 0) { "VideoFrame size must be positive: ${width}x$height" }
        val cropL = frame.cropLeft.coerceAtLeast(0)
        val cropT = frame.cropTop.coerceAtLeast(0)

        yBase = resolveBase(yBuf, yRowStride, 1, width, height, cropL, cropT, 1)

        val uPix = maxOf(frame.uPixelStride, 1)
        val vPlane = frame.v
        uBuf = frame.u
        uRowStride = maxOf(frame.uRowStride, 1)

        // 与 media.VideoFrame KDoc 一致：交错半平面由 uPixelStride == 2 判定
        // （NV12/NV21 时 u/v 指向同一交错平面；pixelStride 1 则按独立平面读取）
        interleaved = uPix == 2
        nv21 = format == FrameFormat.NV21

        if (interleaved) {
            vBuf = uBuf
            vRowStride = uRowStride
            uPixelStride = 2
            vPixelStride = 2
            uvBase = resolveBase(uBuf, uRowStride, 2, cw, ch, cropL / 2, cropT / 2, 2)
            uBase = uvBase
            vBase = uvBase
        } else {
            vBuf = vPlane ?: frame.u
            vRowStride = if (vPlane != null) maxOf(frame.vRowStride, 1) else uRowStride
            vPixelStride = if (vPlane != null) maxOf(frame.vPixelStride, 1) else uPix
            uPixelStride = uPix
            uBase = resolveBase(uBuf, uRowStride, uPix, cw, ch, cropL / 2, cropT / 2, 1)
            vBase = if (vPlane != null) {
                resolveBase(vBuf, vRowStride, vPixelStride, cw, ch, cropL / 2, cropT / 2, 1)
            } else {
                uBase
            }
            uvBase = 0
        }

        val yOk = hasBytes(yBuf, yBase, yRowStride, 1, width, height, 1)
        val chromaOk = if (interleaved) {
            hasBytes(uBuf, uvBase, uRowStride, 2, cw, ch, 2)
        } else {
            hasBytes(uBuf, uBase, uRowStride, uPixelStride, cw, ch, 1) &&
                hasBytes(vBuf, vBase, vRowStride, vPixelStride, cw, ch, 1)
        }
        isValid = yOk && chromaOk

        canUploadYDirect = isValid && yBuf.isDirect && yRowStride >= width
        canUploadChromaDirect = isValid && if (interleaved) {
            uBuf.isDirect && uPixelStride == 2 && uRowStride >= cw * 2 && (uRowStride % 2 == 0)
        } else {
            uBuf.isDirect && vBuf.isDirect &&
                uPixelStride == 1 && vPixelStride == 1 &&
                uRowStride >= cw && vRowStride >= cw
        }
    }

    /** 读取可见区域 (x, y) 的原始 Y 采样（0..255）。 */
    fun sampleY(x: Int, y: Int): Int =
        yBuf.get(yBase + y * yRowStride + x).toInt() and 0xFF

    /** 读取色度 (x, y)（色度分辨率 cw×ch，对应亮度 2x,2y）的 Cb 采样（0..255）。 */
    fun sampleCb(x: Int, y: Int): Int {
        return if (interleaved) {
            val off = uvBase + y * uRowStride + x * 2
            uBuf.get(off + if (nv21) 1 else 0).toInt() and 0xFF
        } else {
            uBuf.get(uBase + y * uRowStride + x * uPixelStride).toInt() and 0xFF
        }
    }

    /** 读取色度 (x, y) 的 Cr 采样（0..255）。 */
    fun sampleCr(x: Int, y: Int): Int {
        return if (interleaved) {
            val off = uvBase + y * uRowStride + x * 2
            uBuf.get(off + if (nv21) 0 else 1).toInt() and 0xFF
        } else {
            vBuf.get(vBase + y * vRowStride + x * vPixelStride).toInt() and 0xFF
        }
    }

    /** 行主序打包 Y 平面到 dst（从索引 0 开始），返回写入字节数 width*height。 */
    fun packY(dst: ByteBuffer): Int {
        var idx = 0
        for (y in 0 until height) {
            val rowBase = yBase + y * yRowStride
            for (x in 0 until width) {
                dst.put(idx++, yBuf.get(rowBase + x))
            }
        }
        return idx
    }

    /** 分离平面：行主序打包 U(Cb) 与 V(Cr) 到 dstU/dstV，返回单平面字节数 cw*ch。 */
    fun packChromaPlanar(dstU: ByteBuffer, dstV: ByteBuffer): Int {
        var idx = 0
        for (y in 0 until ch) {
            for (x in 0 until cw) {
                dstU.put(idx, sampleCb(x, y).toByte())
                dstV.put(idx, sampleCr(x, y).toByte())
                idx++
            }
        }
        return idx
    }

    /** 交错平面：行主序打包 (Cb, Cr) 对（R=Cb, G=Cr，与 NV12 语义统一）到 dst，返回字节数 cw*ch*2。 */
    fun packChromaInterleaved(dst: ByteBuffer): Int {
        var idx = 0
        for (y in 0 until ch) {
            for (x in 0 until cw) {
                dst.put(idx++, sampleCb(x, y).toByte())
                dst.put(idx++, sampleCr(x, y).toByte())
            }
        }
        return idx
    }

    // ------------------------------------------------------------------
    // 批量拷贝（示波器 CPU 采样用：整行 bulk copy，避免逐点 ByteBuffer.get 的 JNI 开销）
    // ------------------------------------------------------------------

    /** 将可见 Y 平面行主序拷贝到 dst（长度 ≥ width*height），返回拷贝字节数。 */
    fun copyYTo(dst: ByteArray): Int {
        val need = width * height
        val dup = yBuf.duplicate()
        if (yRowStride == width) {
            dup.position(yBase)
            dup.get(dst, 0, need)
        } else {
            for (row in 0 until height) {
                dup.position(yBase + row * yRowStride)
                dup.get(dst, row * width, width)
            }
        }
        return need
    }

    /**
     * 将可见色度平面拆分拷贝为 Cb/Cr 行主序数组（长度 ≥ cw*ch）。
     * [rowScratch] 长度 ≥ cw*2（交错布局逐行解交织用）。
     */
    fun copyChromaTo(dstCb: ByteArray, dstCr: ByteArray, rowScratch: ByteArray): Int {
        val need = cw * ch
        if (interleaved) {
            val dup = uBuf.duplicate()
            val rowBytes = cw * 2
            for (row in 0 until ch) {
                val off = uvBase + row * uRowStride
                dup.position(off)
                dup.get(rowScratch, 0, rowBytes)
                val dstOff = row * cw
                if (nv21) {
                    for (x in 0 until cw) {
                        dstCr[dstOff + x] = rowScratch[x * 2]
                        dstCb[dstOff + x] = rowScratch[x * 2 + 1]
                    }
                } else {
                    for (x in 0 until cw) {
                        dstCb[dstOff + x] = rowScratch[x * 2]
                        dstCr[dstOff + x] = rowScratch[x * 2 + 1]
                    }
                }
            }
        } else if (uPixelStride == 1 && vPixelStride == 1) {
            val du = uBuf.duplicate()
            val dv = vBuf.duplicate()
            for (row in 0 until ch) {
                du.position(uBase + row * uRowStride)
                du.get(dstCb, row * cw, cw)
                dv.position(vBase + row * vRowStride)
                dv.get(dstCr, row * cw, cw)
            }
        } else {
            for (row in 0 until ch) {
                for (x in 0 until cw) {
                    dstCb[row * cw + x] = uBuf.get(uBase + row * uRowStride + x * uPixelStride)
                    dstCr[row * cw + x] = vBuf.get(vBase + row * vRowStride + x * vPixelStride)
                }
            }
        }
        return need
    }

    /**
     * 判定缓冲区起点偏移（0 = 缓冲区从可见区域左上角开始；否则为整幅缓冲中的 crop 偏移）。
     */
    private fun resolveBase(
        buf: ByteBuffer,
        rowStride: Int,
        pixelStride: Int,
        w: Int,
        h: Int,
        cropX: Int,
        cropY: Int,
        elemBytes: Int,
    ): Int {
        if (cropX == 0 && cropY == 0) return 0
        val needAtOrigin = (h - 1).toLong() * rowStride + (w - 1).toLong() * pixelStride + elemBytes
        val absStart = cropY.toLong() * rowStride + cropX.toLong() * pixelStride
        return if (buf.limit().toLong() >= needAtOrigin + absStart) absStart.toInt() else 0
    }

    private fun hasBytes(
        buf: ByteBuffer,
        base: Int,
        rowStride: Int,
        pixelStride: Int,
        w: Int,
        h: Int,
        elemBytes: Int,
    ): Boolean {
        if (base < 0 || w <= 0 || h <= 0) return false
        val need = base.toLong() + (h - 1).toLong() * rowStride + (w - 1).toLong() * pixelStride + elemBytes
        return need <= buf.limit().toLong()
    }

    companion object {
        const val PIXEL_FORMAT_NV12_RG = 0
        const val PIXEL_FORMAT_PLANAR = 1
        /** 2 保留给 OES 外部纹理（不着色器 uniform 的 pixelFormat 分支）。 */
        const val PIXEL_FORMAT_OES = 2
        const val PIXEL_FORMAT_NV21 = 3
    }
}
