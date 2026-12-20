package com.dsh.cinemonitor.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** P2-1 解码器选择/软硬解后端/SDP profile 与 MediaCodecVideoDecoder.Snapshot 字段单测。 */
class DecoderTelemetryTest {

    @Test
    fun candidateOrderPutsPreferredThenVendorThenSoftwareLast() {
        val mime = "video/hevc"
        val listings = listOf(
            DecoderPolicy.CodecListing("c2.android.hevc.decoder", false, listOf(mime)),
            DecoderPolicy.CodecListing("OMX.google.hevc.decoder", false, listOf(mime)),
            DecoderPolicy.CodecListing("OMX.qcom.video.decoder.hevc", false, listOf(mime)),
            DecoderPolicy.CodecListing("OMX.hisi.video.decoder.hevc", false, listOf(mime)),
            DecoderPolicy.CodecListing("OMX.hisi.video.encoder.hevc", true, listOf(mime)),
            DecoderPolicy.CodecListing("OMX.hisi.video.decoder.avc", false, listOf("video/avc")),
        )
        val ordered = DecoderPolicy.orderCandidates(
            listOf("OMX.hisi.video.decoder.hevc", "OMX.hisi.video.decoder.HEVC"),
            listings,
            mime,
        )
        assertEquals(
            listOf(
                "OMX.hisi.video.decoder.hevc",
                "OMX.hisi.video.decoder.HEVC",
                "OMX.qcom.video.decoder.hevc",
                "c2.android.hevc.decoder",
                "OMX.google.hevc.decoder",
            ),
            ordered,
        )
        // 无 preferred 时：hisi 仍优先，其次硬解/厂商，软解最后
        val noHisi = DecoderPolicy.orderCandidates(emptyList(), listings, mime)
        assertEquals(
            listOf(
                "OMX.hisi.video.decoder.hevc",
                "OMX.qcom.video.decoder.hevc",
                "c2.android.hevc.decoder",
                "OMX.google.hevc.decoder",
            ),
            noHisi,
        )
        // 空列表安全
        assertTrue(DecoderPolicy.orderCandidates(emptyList(), emptyList(), mime).isEmpty())
    }

    @Test
    fun backendFlagsPreferCodecInfoThenFallbackByName() {
        // API29+ isSoftwareOnly/isHardwareAccelerated 优先
        val soft = DecoderPolicy.backendFlagsFor("OMX.hisi.video.decoder.hevc", true, false)
        assertTrue(soft.isSoftwareOnly)
        assertFalse(soft.isHardwareAccelerated)
        assertEquals(DecodeBackend.SOFT, soft.backend)

        val hard = DecoderPolicy.backendFlagsFor("OMX.google.hevc.decoder", false, true)
        assertFalse(hard.isSoftwareOnly)
        assertTrue(hard.isHardwareAccelerated)
        assertEquals(DecodeBackend.HARD, hard.backend)

        // 查询失败/低版本（null）：按名称回退
        val softName = DecoderPolicy.backendFlagsFor("OMX.google.hevc.decoder", null, null)
        assertEquals(DecodeBackend.SOFT, softName.backend)
        assertTrue(softName.isSoftwareOnly)
        assertEquals(DecodeBackend.SOFT, DecoderPolicy.backendFlagsFor("c2.android.hevc.decoder", null, null).backend)
        assertEquals(DecodeBackend.SOFT, DecoderPolicy.backendFlagsFor("hevc.sw.decoder", null, null).backend)
        val hardName = DecoderPolicy.backendFlagsFor("OMX.hisi.video.decoder.hevc", null, null)
        assertEquals(DecodeBackend.HARD, hardName.backend)
        assertTrue(hardName.isHardwareAccelerated)

        // 未选定 codec → NONE
        val none = DecoderPolicy.backendFlagsFor(null, null, null)
        assertEquals(DecodeBackend.NONE, none.backend)
        assertFalse(none.isSoftwareOnly)
        assertFalse(none.isHardwareAccelerated)
        assertEquals(DecodeBackend.NONE, DecoderPolicy.backendFlagsFor("", null, null).backend)
    }

    @Test
    fun snapshotCarriesBackendFlags() {
        val s = MediaCodecVideoDecoder.Snapshot(
            framesSent = 1, framesOut = 1, framesCorrupt = 0, decoderResets = 0,
            avgMs = 1.0, p95Ms = 1.0, maxMs = 1.0, queueDepth = 0, width = 1920, height = 1080,
            codecName = "OMX.hisi.video.decoder.hevc", isSoftwareOnly = false, isHardwareAccelerated = true,
        )
        assertEquals("OMX.hisi.video.decoder.hevc", s.codecName)
        assertFalse(s.isSoftwareOnly)
        assertTrue(s.isHardwareAccelerated)
        // 默认值保持向后兼容
        val legacy = MediaCodecVideoDecoder.Snapshot(0, 0, 0, 0, 0.0, 0.0, 0.0, 0, 0, 0, null)
        assertFalse(legacy.isSoftwareOnly)
        assertFalse(legacy.isHardwareAccelerated)
    }

    @Test
    fun sdpCodecProfileParsing() {
        val hevcMain = "m=video 9 UDP/TLS/RTP/SAVPF 96\r\na=rtpmap:96 H265/90000\r\na=fmtp:96 profile-id=1\r\n"
        val hevcMain10 = "m=video 9 UDP/TLS/RTP/SAVPF 96\r\na=rtpmap:96 H265/90000\r\na=fmtp:96 profile-id=2\r\n"
        val hevc422 = "m=video 9 UDP/TLS/RTP/SAVPF 96\r\na=rtpmap:96 H265/90000\r\na=fmtp:96 profile-id=4\r\n"
        val h264High = "m=video 9 UDP/TLS/RTP/SAVPF 102\r\na=rtpmap:102 H264/90000\r\na=fmtp:102 level-asymmetry-allowed=1;profile-level-id=640c1f\r\n"
        val h264Main = "a=rtpmap:102 H264/90000\r\na=fmtp:102 profile-level-id=4d401f\r\n"
        val h264Baseline = "a=rtpmap:102 H264/90000\r\na=fmtp:102 profile-level-id=42e01f\r\n"
        assertEquals("Main", SdpCodecProfile.videoProfileFromSdp(hevcMain))
        assertEquals("Main10", SdpCodecProfile.videoProfileFromSdp(hevcMain10))
        assertEquals("Main422-10", SdpCodecProfile.videoProfileFromSdp(hevc422))
        assertEquals("High", SdpCodecProfile.videoProfileFromSdp(h264High))
        assertEquals("Main", SdpCodecProfile.videoProfileFromSdp(h264Main))
        assertEquals("", SdpCodecProfile.videoProfileFromSdp(h264Baseline))
        assertEquals("", SdpCodecProfile.videoProfileFromSdp("a=rtpmap:96 VP8/90000"))
        assertTrue(SdpCodecProfile.isHevcSdp(hevcMain))
        assertFalse(SdpCodecProfile.isH264Sdp(hevcMain))
        assertTrue(SdpCodecProfile.isH264Sdp(h264High))
    }
}
