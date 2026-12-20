package com.dsh.cinemonitor.media

import com.dsh.cinemonitor.diag.DiagnosticSnapshot
import com.dsh.cinemonitor.protocol.ConnectionPhase
import com.dsh.cinemonitor.protocol.ConnectionStep
import com.dsh.cinemonitor.protocol.WriteErrorCode
import com.dsh.cinemonitor.protocol.WriteFailureInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 遥测 DTO / 基础共享类型默认值与映射纯函数单测（契约 §3.1 / §3.2 / §4.3 A）。 */
class MediaTelemetryTest {

    @Test
    fun mediaStatsNewFieldsDefaults() {
        val s = MediaStats.EMPTY
        assertEquals(MediaVideoCodec.UNKNOWN, s.activeVideoCodec)
        assertEquals(DecodeBackend.NONE, s.decodeBackend)
        assertEquals("", s.decoderName)
        assertEquals("", s.videoProfile)
        assertEquals("", s.audioCodecName)
        assertEquals(0, s.audioSampleRate)
        assertEquals(0, s.audioChannels)
        assertTrue(s.supportedVideoCodecs.isEmpty())
        assertEquals(MediaPipelineStats(), s.pipeline)
        // 既有字段保持兼容
        assertEquals(0.0, s.videoFps, 0.0)
        assertEquals(0, s.videoWidth)
        assertEquals(0, s.audioBufferMs)
    }

    @Test
    fun videoCodecDisplayTextMatchesContract() {
        assertEquals("--", MediaTelemetryMath.videoCodecDisplayText(MediaVideoCodec.UNKNOWN))
        assertEquals("H.264", MediaTelemetryMath.videoCodecDisplayText(MediaVideoCodec.H264))
        assertEquals("HEVC", MediaTelemetryMath.videoCodecDisplayText(MediaVideoCodec.HEVC))
        assertEquals("HEVC 10bit", MediaTelemetryMath.videoCodecDisplayText(MediaVideoCodec.HEVC, "Main10"))
        assertEquals("HEVC 422 10bit", MediaTelemetryMath.videoCodecDisplayText(MediaVideoCodec.HEVC, "Main422-10"))
        assertEquals("HEVC", MediaTelemetryMath.videoCodecDisplayText(MediaVideoCodec.HEVC, "Main"))
    }

    @Test
    fun decodeBackendFallbackRules() {
        // CodecInfo 查询优先
        assertEquals(DecodeBackend.SOFT, MediaTelemetryMath.decodeBackendFor("OMX.hisi.video.decoder.hevc", isSoftwareOnly = true, isHardwareAccelerated = false))
        assertEquals(DecodeBackend.HARD, MediaTelemetryMath.decodeBackendFor("c2.android.hevc.decoder", isSoftwareOnly = false, isHardwareAccelerated = true))
        // 名称回退：含 google / c2.android / sw.decoder → SOFT
        assertEquals(DecodeBackend.SOFT, MediaTelemetryMath.decodeBackendFor("OMX.google.hevc.decoder"))
        assertEquals(DecodeBackend.SOFT, MediaTelemetryMath.decodeBackendFor("c2.android.hevc.decoder"))
        assertEquals(DecodeBackend.SOFT, MediaTelemetryMath.decodeBackendFor("hevc.sw.decoder"))
        assertEquals(DecodeBackend.HARD, MediaTelemetryMath.decodeBackendFor("OMX.hisi.video.decoder.hevc"))
        // 未就绪
        assertEquals(DecodeBackend.NONE, MediaTelemetryMath.decodeBackendFor(""))
    }

    @Test
    fun colorSpaceDisplayTextMatchesContract() {
        assertEquals("Rec.709", MediaTelemetryMath.colorSpaceDisplayText(0))
        assertEquals("Rec.709", MediaTelemetryMath.colorSpaceDisplayText(1))
        assertEquals("Rec.2020", MediaTelemetryMath.colorSpaceDisplayText(2))
        assertEquals("Rec.2020 HLG", MediaTelemetryMath.colorSpaceDisplayText(3))
        assertEquals("Rec.2020 PQ", MediaTelemetryMath.colorSpaceDisplayText(4))
        assertEquals("ColorSpace(7)", MediaTelemetryMath.colorSpaceDisplayText(7))
    }

    @Test
    fun diagnosticSnapshotNewFieldsDefaultsAndCopy() {
        val s = DiagnosticSnapshot()
        assertEquals("", s.cameraModel)
        assertEquals("", s.appVersion)
        assertEquals("", s.videoCodec)
        assertEquals(DecodeBackend.NONE, s.decodeBackend)
        assertEquals("", s.videoDecoderName)
        assertFalse(s.videoDecoderSoftware)
        assertFalse(s.videoDecoderHardwareAccelerated)
        assertEquals("", s.videoProfile)
        assertEquals("", s.audioCodecName)
        assertEquals(0, s.audioSampleRate)
        assertEquals(0, s.audioChannels)
        assertTrue(s.supportedVideoCodecs.isEmpty())
        assertEquals(0, s.colorSpace)
        assertEquals("", s.colorSpaceText)
        assertFalse(s.isOpenGate)
        // P1-15 平台自检字段
        assertEquals("", s.osVersion)
        assertEquals("", s.osBuild)
        assertEquals("", s.deviceModel)
        assertEquals(0, s.sdkInt)
        assertEquals(0, s.pageSizeBytes)
        assertFalse(s.is16KbPageDevice)
        assertEquals(0, s.targetSdk)
        assertEquals("", s.backNavigationPath)
        assertEquals("", s.foregroundServiceMode)
        assertEquals("", s.lifecyclePath)
        assertFalse(s.safeAreaActive)
        assertEquals("", s.capabilities)

        val copied = s.copy(
            cameraModel = "M2101K9G",
            appVersion = "0.2.0 (2)",
            videoCodec = "HEVC",
            decodeBackend = DecodeBackend.SOFT,
            videoDecoderName = "OMX.google.hevc.decoder",
            videoDecoderSoftware = true,
            videoProfile = "Main10",
            audioCodecName = "Opus",
            audioSampleRate = 48000,
            audioChannels = 2,
            supportedVideoCodecs = listOf("H.264", "HEVC"),
            colorSpace = 1,
            colorSpaceText = "Rec.709",
            isOpenGate = false,
            osVersion = "10",
            sdkInt = 29,
            pageSizeBytes = 4096,
            is16KbPageDevice = false,
            targetSdk = 35,
            backNavigationPath = "onBackPressed(legacy)",
            foregroundServiceMode = "CONNECTED_DEVICE",
            lifecyclePath = "Legacy Activity + OnBackInvokedDispatcher(onBackPressed)",
            safeAreaActive = false,
            capabilities = "insets=API30+;back=API33+;page=4K;localNetwork=NSD",
        )
        assertEquals("M2101K9G", copied.cameraModel)
        assertEquals(DecodeBackend.SOFT, copied.decodeBackend)
        assertEquals("OMX.google.hevc.decoder", copied.videoDecoderName)
        assertEquals(48000, copied.audioSampleRate)
        assertEquals(2, copied.audioChannels)
        assertEquals(listOf("H.264", "HEVC"), copied.supportedVideoCodecs)
        assertEquals(29, copied.sdkInt)
        assertEquals(35, copied.targetSdk)
        assertEquals(4096, copied.pageSizeBytes)
    }

    @Test
    fun baseSharedTypesMatchContract() {
        assertEquals(
            listOf("IDLE", "SCANNING", "CONNECTING", "AUTHENTICATING", "NEGOTIATING", "ERROR"),
            ConnectionPhase.values().map { it.name },
        )
        assertEquals(
            listOf("NONE", "WS", "HELLO", "PIN", "SDP", "ICE", "DTLS", "DATA_CHANNEL", "PROTO_HELLO", "PREVIEW"),
            ConnectionStep.values().map { it.name },
        )
        assertEquals(
            listOf("UNKNOWN", "INVALID_VALUE", "OUT_OF_RANGE", "READ_ONLY", "TIMEOUT", "DISCONNECTED", "SEND_FAILED"),
            WriteErrorCode.values().map { it.name },
        )
        val info = WriteFailureInfo(
            propertyId = 8,
            paramKey = "iso",
            targetValue = 6400.0,
            rangeMin = 50.0,
            rangeMax = 3200.0,
            errorCode = WriteErrorCode.OUT_OF_RANGE,
        )
        assertEquals(8, info.propertyId)
        assertEquals("iso", info.paramKey)
        assertEquals(6400.0, info.targetValue!!, 0.0)
        assertEquals(50.0, info.rangeMin!!, 0.0)
        assertEquals(3200.0, info.rangeMax!!, 0.0)
        assertFalse(info.isAuto)
        assertEquals(WriteErrorCode.OUT_OF_RANGE, info.errorCode)
        assertEquals(-1, info.statusCode)
        assertEquals("", info.reason)
        val defaults = WriteFailureInfo(propertyId = 25, paramKey = "wb")
        assertEquals(null, defaults.targetValue)
        assertEquals(null, defaults.rangeMin)
        assertEquals(null, defaults.rangeMax)
        assertEquals(WriteErrorCode.UNKNOWN, defaults.errorCode)
    }
}
