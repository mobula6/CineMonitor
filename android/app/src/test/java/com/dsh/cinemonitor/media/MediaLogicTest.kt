package com.dsh.cinemonitor.media

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM 单元测试：覆盖无 Android 依赖的媒体纯逻辑（NAL 参数集提取/起始码、统计计算、模块降级）。
 * native 层（SDP 解析、RTP 解包向量、ICE/DTLS/SRTP/SCTP/Opus loopback）由
 * `scripts/build_media_tests.sh` 在 host 与真机上执行（见 文档/接口-媒体.md）。
 */
class MediaLogicTest {

    private fun annexB(vararg nals: ByteArray): ByteArray {
        var total = 0
        for (n in nals) total += 4 + n.size
        val out = ByteArray(total)
        var off = 0
        for (n in nals) {
            out[off + 3] = 1
            System.arraycopy(n, 0, out, off + 4, n.size)
            off += 4 + n.size
        }
        return out
    }

    private fun bytes(vararg v: Int): ByteArray = ByteArray(v.size) { v[it].toByte() }

    @Test
    fun withStartCode_normalizesRawAndPrefixedNals() {
        val raw = bytes(0x40, 0x01, 0x0C)
        assertArrayEquals(bytes(0, 0, 0, 1, 0x40, 0x01, 0x0C), NalParsing.withStartCode(raw))
        assertArrayEquals(bytes(0, 0, 0, 1, 0x42, 0x01), NalParsing.withStartCode(bytes(0, 0, 0, 1, 0x42, 0x01)))
        assertArrayEquals(bytes(0, 0, 0, 1, 0x44, 0x01), NalParsing.withStartCode(bytes(0, 0, 1, 0x44, 0x01)))
    }

    @Test
    fun concatAnnexB_joinsInOrder() {
        val out = NalParsing.concatAnnexB(listOf(bytes(0x40, 0x01), bytes(0x42, 0x01), bytes(0x44, 0x01)))
        assertArrayEquals(
            bytes(0, 0, 0, 1, 0x40, 0x01, 0, 0, 0, 1, 0x42, 0x01, 0, 0, 0, 1, 0x44, 0x01),
            out,
        )
    }

    @Test
    fun extractHevcParamSets_findsVpsSpsPpsAndSkipsIdr() {
        val vps = bytes(0x40, 0x01, 0x0C, 0x01)
        val sps = bytes(0x42, 0x01, 0x01, 0x60)
        val pps = bytes(0x44, 0x01, 0xC1, 0x72)
        val idr = bytes(0x26, 0x01, 0xAA, 0xBB)
        val au = annexB(vps, sps, pps, idr)
        val ps = NalParsing.extractHevcParamSets(au)
        assertNotNull(ps)
        assertArrayEquals(vps, ps!!.vps)
        assertArrayEquals(sps, ps.sps)
        assertArrayEquals(pps, ps.pps)
    }

    @Test
    fun extractHevcParamSets_handlesThreeByteStartCodesAndMissingPps() {
        // 00 00 01 prefix
        val au = bytes(0, 0, 1, 0x42, 0x01, 0x11, 0, 0, 1, 0x44, 0x01, 0x22)
        val ps = NalParsing.extractHevcParamSets(au)
        assertNotNull(ps)
        assertNull(ps!!.vps)
        assertArrayEquals(bytes(0x42, 0x01, 0x11), ps.sps)
        assertArrayEquals(bytes(0x44, 0x01, 0x22), ps.pps)
        assertNull(NalParsing.extractHevcParamSets(annexB(bytes(0x42, 0x01, 0x11))))
        // Not Annex-B (AVCC) -> null
        val avcc = bytes(0, 0, 0, 2, 0x42, 0x01, 0, 0, 0, 2, 0x44, 0x01)
        assertNull(NalParsing.extractHevcParamSets(avcc))
    }

    @Test
    fun extractAvcParamSets_handlesAvccAndAnnexB() {
        val sps = bytes(0x67, 0x42, 0x00, 0x1F)
        val pps = bytes(0x68, 0xCE, 0x3C, 0x80)
        val idr = bytes(0x65, 0x88, 0x84)
        // AVCC: 4-byte big-endian lengths
        val avcc = bytes(0, 0, 0, sps.size) + sps + bytes(0, 0, 0, pps.size) + pps + bytes(0, 0, 0, idr.size) + idr
        val ps = NalParsing.extractAvcParamSets(avcc)
        assertNotNull(ps)
        assertNull(ps!!.vps)
        assertArrayEquals(sps, ps.sps)
        assertArrayEquals(pps, ps.pps)
        // Annex-B variant
        val eb = annexB(sps, pps, idr)
        val ps2 = NalParsing.extractAvcParamSets(eb)
        assertNotNull(ps2)
        assertArrayEquals(sps, ps2!!.sps)
        assertArrayEquals(pps, ps2.pps)
        // Missing PPS -> null
        val onlySps = bytes(0, 0, 0, sps.size) + sps
        assertNull(NalParsing.extractAvcParamSets(onlySps))
    }

    @Test
    fun computeVideoFps_usesDeltaOverWindow() {
        assertEquals(60.0, MediaStatsMath.computeVideoFps(0, 60, 1000, 2000), 1e-9)
        assertEquals(59.0, MediaStatsMath.computeVideoFps(100, 159, 1000, 2000), 1e-9)
        // too-short window or first sample -> 0
        assertEquals(0.0, MediaStatsMath.computeVideoFps(0, 5, 0, 1000), 1e-9)
        assertEquals(0.0, MediaStatsMath.computeVideoFps(10, 12, 1000, 1050), 1e-9)
        // counter reset -> 0
        assertEquals(0.0, MediaStatsMath.computeVideoFps(100, 5, 1000, 2000), 1e-9)
    }

    @Test
    fun droppedFramesAndClampAndLoss() {
        assertEquals(7, MediaStatsMath.droppedFrames(2, 3, 2))
        assertEquals(0, MediaStatsMath.droppedFrames(0, 0, 0))
        assertEquals(Int.MAX_VALUE, MediaStatsMath.droppedFrames(Long.MAX_VALUE, 1, 0))
        assertEquals(0, MediaStatsMath.clampToInt(-5))
        assertEquals(Int.MAX_VALUE, MediaStatsMath.clampToInt(Long.MAX_VALUE))
        assertEquals(42, MediaStatsMath.clampToInt(42))
        assertEquals(0.0, MediaStatsMath.packetLossPercent(0, 0), 1e-9)
        assertEquals(10.0, MediaStatsMath.packetLossPercent(90, 10), 1e-9)
    }

    @Test
    fun mediaModule_fallsBackToStubWhenNativeUnavailableOnJvm() {
        // On the JVM there is no libcmcore.so -> NativeWebRtc.isLoaded == false
        assertFalse(NativeWebRtc.isLoaded)
        val engine = MediaModule.createEngine(null)
        assertTrue(engine is StubMediaEngine)
        assertFalse(engine.preparePeerConnection())
        assertFalse(engine.sendDataChannelData(byteArrayOf(1, 2, 3)))
        assertEquals(MediaStats.EMPTY, engine.currentStats())
        assertEquals(AudioLevels.SILENCE, engine.latestAudioLevels())
        engine.release()
    }

    @Test
    fun kotlinStatIndicesMatchHeaderLayout() {
        // Freeze check for NativeWebRtc constants (must match cm_webrtc_engine.h enums)
        assertEquals(27, NativeWebRtc.STAT_COUNT)
        assertEquals(17, NativeWebRtc.DIAG_COUNT)
        assertEquals(0, NativeWebRtc.STAT_UDP_RX)
        assertEquals(14, NativeWebRtc.STAT_AUDIO_FRAMES_RX)
        assertEquals(16, NativeWebRtc.STAT_AUDIO_OVERRUNS)
        assertEquals(23, NativeWebRtc.STAT_ACTIVE_VIDEO_CODEC)
        assertEquals(26, NativeWebRtc.STAT_VIDEO_HEIGHT)
        assertEquals(5, NativeWebRtc.DIAG_SDP_RENEGOTIATIONS)
        assertEquals(10, NativeWebRtc.DIAG_LAST_SSRC)
        assertEquals(16, NativeWebRtc.DIAG_AU_COUNT)
    }
}
