package com.dsh.cinemonitor.render

import com.dsh.cinemonitor.media.DecodedVideoFrame
import com.dsh.cinemonitor.media.FrameFormat
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

class FrameReaderTest {

    private fun direct(size: Int, fill: (Int) -> Byte): ByteBuffer {
        val b = ByteBuffer.allocateDirect(size)
        for (i in 0 until size) b.put(i, fill(i))
        b.position(0)
        b.limit(size)
        return b
    }

    private fun heap(size: Int, fill: (Int) -> Byte): ByteBuffer {
        val b = ByteBuffer.allocate(size)
        for (i in 0 until size) b.put(i, fill(i))
        b.position(0)
        b.limit(size)
        return b
    }

    @Test
    fun planarDirectPaddedStrides() {
        val w = 8; val h = 4; val cw = 4; val ch = 2
        val yStride = 10; val uStride = 6; val vStride = 7
        val yBuf = direct(yStride * h) { i -> (i % 200 + 1).toByte() }
        val uBuf = direct(uStride * ch) { i -> (100 + i % 50).toByte() }
        val vBuf = direct(vStride * ch) { i -> (150 + i % 50).toByte() }
        val frame = DecodedVideoFrame(
            width = w, height = h, format = FrameFormat.YUV420_PLANAR,
            y = yBuf, yRowStride = yStride,
            u = uBuf, uRowStride = uStride, uPixelStride = 1,
            v = vBuf, vRowStride = vStride, vPixelStride = 1,
        )
        val r = FrameReader(frame)
        assertTrue(r.isValid)
        assertEquals(cw, r.cw); assertEquals(ch, r.ch)
        assertFalse(r.interleaved)
        assertEquals(FrameReader.PIXEL_FORMAT_PLANAR, r.pixelFormatForGl)
        assertTrue(r.canUploadYDirect)
        assertTrue(r.canUploadChromaDirect)
        // 采样与源缓冲一致
        for (y in 0 until h) for (x in 0 until w) {
            assertEquals(yBuf.get(y * yStride + x).toInt() and 0xFF, r.sampleY(x, y))
        }
        for (y in 0 until ch) for (x in 0 until cw) {
            assertEquals(uBuf.get(y * uStride + x).toInt() and 0xFF, r.sampleCb(x, y))
            assertEquals(vBuf.get(y * vStride + x).toInt() and 0xFF, r.sampleCr(x, y))
        }
        // packing 回退与采样一致
        val py = ByteBuffer.allocate(w * h)
        assertEquals(w * h, r.packY(py))
        for (y in 0 until h) for (x in 0 until w) assertEquals(r.sampleY(x, y), py.get(y * w + x).toInt() and 0xFF)
        val pu = ByteBuffer.allocate(cw * ch); val pv = ByteBuffer.allocate(cw * ch)
        assertEquals(cw * ch, r.packChromaPlanar(pu, pv))
        for (y in 0 until ch) for (x in 0 until cw) {
            assertEquals(r.sampleCb(x, y), pu.get(y * cw + x).toInt() and 0xFF)
            assertEquals(r.sampleCr(x, y), pv.get(y * cw + x).toInt() and 0xFF)
        }
    }

    @Test
    fun heapBuffersNotDirectButValid() {
        val w = 8; val h = 4
        val frame = DecodedVideoFrame(
            width = w, height = h, format = FrameFormat.YUV420_PLANAR,
            y = heap(w * h) { 20 }, yRowStride = w,
            u = heap((w / 2) * (h / 2)) { 128.toByte() }, uRowStride = w / 2, uPixelStride = 1,
            v = heap((w / 2) * (h / 2)) { 128.toByte() }, vRowStride = w / 2, vPixelStride = 1,
        )
        val r = FrameReader(frame)
        assertTrue(r.isValid)
        assertFalse(r.canUploadYDirect)
        assertFalse(r.canUploadChromaDirect)
        assertEquals(20, r.sampleY(3, 2))
        assertEquals(128, r.sampleCb(1, 1))
    }

    @Test
    fun nv12Interleaved() {
        val w = 8; val h = 4; val cw = 4; val ch = 2
        val uvStride = 10 // bytes per row (4 pairs = 8 bytes used, 2 padding)
        val yBuf = direct(w * h) { 50 }
        // UV 对：第 i 对 Cb = 10+i, Cr = 200+i
        val uvBuf = direct(uvStride * ch) { i -> 0 }
        for (y in 0 until ch) for (x in 0 until cw) {
            val off = y * uvStride + x * 2
            uvBuf.put(off, (10 + y * cw + x).toByte())
            uvBuf.put(off + 1, (200 + y * cw + x).toByte())
        }
        val frame = DecodedVideoFrame(
            width = w, height = h, format = FrameFormat.NV12,
            y = yBuf, yRowStride = w,
            u = uvBuf, uRowStride = uvStride, uPixelStride = 2,
            v = uvBuf, vRowStride = uvStride, vPixelStride = 2,
        )
        val r = FrameReader(frame)
        assertTrue(r.isValid)
        assertTrue(r.interleaved)
        assertFalse(r.nv21)
        assertEquals(FrameReader.PIXEL_FORMAT_NV12_RG, r.pixelFormatForGl)
        assertTrue(r.canUploadYDirect)
        assertTrue(r.canUploadChromaDirect)
        for (y in 0 until ch) for (x in 0 until cw) {
            assertEquals(10 + y * cw + x, r.sampleCb(x, y))
            assertEquals(200 + y * cw + x, r.sampleCr(x, y))
        }
        val packed = ByteBuffer.allocate(cw * ch * 2)
        assertEquals(cw * ch * 2, r.packChromaInterleaved(packed))
        for (y in 0 until ch) for (x in 0 until cw) {
            val idx = (y * cw + x) * 2
            assertEquals(10 + y * cw + x, packed.get(idx).toInt() and 0xFF)
            assertEquals(200 + y * cw + x, packed.get(idx + 1).toInt() and 0xFF)
        }
    }

    @Test
    fun nv21SwapsChromaAndPackNormalizes() {
        val w = 8; val h = 4
        val uvBuf = direct(w * (h / 2)) { 0 }
        // NV21: V(Cr) 在前，U(Cb) 在后
        for (y in 0 until h / 2) for (x in 0 until w / 2) {
            val off = y * w + x * 2
            uvBuf.put(off, (200 + x).toByte()) // Cr
            uvBuf.put(off + 1, (10 + x).toByte()) // Cb
        }
        val frame = DecodedVideoFrame(
            width = w, height = h, format = FrameFormat.NV21,
            y = direct(w * h) { 100 }, yRowStride = w,
            u = uvBuf, uRowStride = w, uPixelStride = 2,
            v = uvBuf, vRowStride = w, vPixelStride = 2,
        )
        val r = FrameReader(frame)
        assertTrue(r.interleaved)
        assertTrue(r.nv21)
        assertEquals(FrameReader.PIXEL_FORMAT_NV21, r.pixelFormatForGl)
        assertEquals(10, r.sampleCb(0, 0))
        assertEquals(200, r.sampleCr(0, 0))
        assertEquals(13, r.sampleCb(3, 1))
        assertEquals(203, r.sampleCr(3, 1))
        val packed = ByteBuffer.allocate((w / 2) * (h / 2) * 2)
        r.packChromaInterleaved(packed)
        // 回退打包统一为 (Cb, Cr) 顺序（着色器按 NV12 语义读取；直接路径才由 .gr 交换）
        assertEquals(10, packed.get(0).toInt() and 0xFF)
        assertEquals(200, packed.get(1).toInt() and 0xFF)
    }

    @Test
    fun invalidTruncatedBuffer() {
        val w = 8; val h = 4
        val frame = DecodedVideoFrame(
            width = w, height = h, format = FrameFormat.YUV420_PLANAR,
            y = direct(w * h - 4) { 10 }, yRowStride = w, // 少 4 字节
            u = direct((w / 2) * (h / 2)) { 128.toByte() }, uRowStride = w / 2, uPixelStride = 1,
            v = direct((w / 2) * (h / 2)) { 128.toByte() }, vRowStride = w / 2, vPixelStride = 1,
        )
        assertFalse(FrameReader(frame).isValid)
    }

    @Test
    fun cropAtBufferOriginVsFullFrameBuffer() {
        // 可见 4x2，缓冲为整幅 8x4，cropLeft=2, cropTop=1
        val yStride = 12
        val full = direct(yStride * 4) { i -> ((i / yStride) * 10 + (i % yStride)).toByte() }
        val frameFull = DecodedVideoFrame(
            width = 4, height = 2, format = FrameFormat.YUV420_PLANAR, cropLeft = 2, cropTop = 1,
            y = full, yRowStride = yStride,
            u = direct(8 * 2) { 128.toByte() }, uRowStride = 8, uPixelStride = 1,
            v = direct(8 * 2) { 128.toByte() }, vRowStride = 8, vPixelStride = 1,
        )
        val rf = FrameReader(frameFull)
        assertTrue(rf.isValid)
        assertEquals(1 * yStride + 2, rf.yBase)
        // (x=0,y=0) 对应源缓冲 row1,col2 → 10 + 2 = 12
        assertEquals(12, rf.sampleY(0, 0))
        assertEquals(10 + 3, rf.sampleY(1, 0))
        assertEquals(20 + 2, rf.sampleY(0, 1))

        // crop 起点缓冲：长度恰好为可见区域
        val yStrideC = 6
        val cropped = direct(yStrideC * 2) { i -> (30 + (i / yStrideC) * 10 + (i % yStrideC)).toByte() }
        val frameCrop = DecodedVideoFrame(
            width = 4, height = 2, format = FrameFormat.YUV420_PLANAR, cropLeft = 2, cropTop = 1,
            y = cropped, yRowStride = yStrideC,
            u = direct(4 * 1) { 128.toByte() }, uRowStride = 4, uPixelStride = 1,
            v = direct(4 * 1) { 128.toByte() }, vRowStride = 4, vPixelStride = 1,
        )
        val rc = FrameReader(frameCrop)
        assertTrue(rc.isValid)
        assertEquals(0, rc.yBase)
        assertEquals(30, rc.sampleY(0, 0))
        assertEquals(41, rc.sampleY(1, 1))
    }

    @Test
    fun oddDimensionsChromaDims() {
        val w = 5; val h = 3
        val frame = DecodedVideoFrame(
            width = w, height = h, format = FrameFormat.YUV420_PLANAR,
            y = direct(w * h) { 60 }, yRowStride = w,
            u = direct(maxOf(1, w / 2) * maxOf(1, h / 2)) { 128.toByte() }, uRowStride = maxOf(1, w / 2), uPixelStride = 1,
            v = direct(maxOf(1, w / 2) * maxOf(1, h / 2)) { 128.toByte() }, vRowStride = maxOf(1, w / 2), vPixelStride = 1,
        )
        val r = FrameReader(frame)
        assertEquals(2, r.cw); assertEquals(1, r.ch)
        assertTrue(r.isValid)
    }
}
