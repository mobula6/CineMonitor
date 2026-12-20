package com.dsh.cinemonitor.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraStateReducerTest {

    private val initial = CameraStateReducer.initialState()

    private fun apply(state: CameraState = initial, prop: PbProperty, now: Long = 0L): CameraState =
        CameraStateReducer.apply(state, prop, now)

    @Test
    fun initialStateMatchesIPadDefaults() {
        assertEquals(30, initial.fpsNum)
        assertEquals(1, initial.fpsDen)
        assertEquals(24, initial.fpsMinNum)
        assertEquals(60, initial.fpsMaxNum)
        assertEquals(24, initial.shutterMinDen)
        assertEquals(8000, initial.shutterMaxDen)
        // P1-14：未收到 27/25/26 前范围显式不可用（0/0，禁止 32–6400 / 2500–10000 / -50..50 回退）
        assertEquals(0, initial.isoMin)
        assertEquals(0, initial.isoMax)
        assertEquals(0, initial.wbMin)
        assertEquals(0, initial.wbMax)
        assertEquals(0, initial.tintMin)
        assertEquals(0, initial.tintMax)
        assertFalse(initial.isIsoRangeAvailable)
        assertFalse(initial.isWbRangeAvailable)
        assertFalse(initial.isTintRangeAvailable)
        assertEquals(-2.0f, initial.evMin)
        assertEquals(2.0f, initial.evMax)
        assertEquals(0.0f, initial.focusMin)
        assertEquals(1.0f, initial.focusMax)
        assertEquals(1.0f, initial.zoomFactor)
        assertEquals(-1.0f, initial.batteryPercentage)
        assertEquals(-1, initial.batteryPercentInt)
        assertEquals(30.0, initial.frameRate, 1e-9)
        assertEquals(8, initial.availableShootingFrameRates.size)
        assertEquals(30, initial.availableShutterSpeedDens.first())
        assertEquals(8000, initial.availableShutterSpeedDens.last())
        assertEquals(10, initial.availableShutterAngles.size)
        assertEquals("30", initial.formattedShootingFrameRate)
    }

    @Test
    fun batteryPercentageMapping() {
        val s1 = apply(prop = PbProperty(id = PropId.BATTERY, hasValue = true, batteryPercentage = 0.75f))
        assertEquals(0.75f, s1.batteryPercentage)
        assertEquals(75, s1.batteryPercentInt)
        val s2 = apply(s1, PbProperty(id = PropId.BATTERY, hasValue = true, batteryPercentage = 85f))
        assertEquals(85, s2.batteryPercentInt)
    }

    @Test
    fun storageAndActiveCamMappings() {
        var s = apply(
            prop = PbProperty(
                id = PropId.ACTIVE_STORAGE, hasValue = true,
                storageName = "SSD", storageTotalBytes = 1000, storageFreeBytes = 400, storageRuntimeSecs = 3600,
            )
        )
        assertEquals("SSD", s.storageName)
        assertEquals(1000L, s.storageTotalBytes)
        assertEquals(400L, s.storageFreeBytes)
        assertEquals(3600L, s.storageRuntimeSeconds)
        assertEquals("1h 00m", s.formattedRemainingStorage())
        // 空名称不覆盖旧值，其余字段仍更新
        s = apply(
            s,
            PbProperty(
                id = PropId.ACTIVE_STORAGE, hasValue = true,
                storageName = "", storageTotalBytes = 2000, storageFreeBytes = 800, storageRuntimeSecs = 1080,
            )
        )
        assertEquals("SSD", s.storageName)
        assertEquals(2000L, s.storageTotalBytes)
        assertEquals("18m", s.formattedRemainingStorage())

        var c = apply(
            s,
            PbProperty(id = PropId.ACTIVE_CAM, hasValue = true, activeCamId = "Lens24mm", activeCamIsAuto = true),
        )
        assertEquals("Lens24mm", c.activeCameraId)
        assertTrue(c.activeCameraAuto)
        c = apply(c, PbProperty(id = PropId.ACTIVE_CAM, hasValue = true, activeCamId = "", activeCamIsAuto = false))
        assertEquals("Lens24mm", c.activeCameraId)
        assertFalse(c.activeCameraAuto)
    }

    @Test
    fun frameRateMappingAndDiscreteRates() {
        var s = apply(prop = PbProperty(id = PropId.CAM_FRAMERATE, hasValue = true, playbackFps = PbRational(30000, 1001)))
        assertEquals(30000, s.fpsNum)
        assertEquals(1001, s.fpsDen)
        assertEquals(29.97002997, s.frameRate, 1e-6)
        assertEquals("29.97", s.formattedShootingFrameRate)
        // num == 0 被忽略
        s = apply(s, PbProperty(id = PropId.CAM_FRAMERATE, hasValue = true, playbackFps = PbRational(0, 1)))
        assertEquals(30000, s.fpsNum)
        // den == 0 回退 1
        s = apply(s, PbProperty(id = PropId.CAM_FRAMERATE, hasValue = true, playbackFps = PbRational(25, 0)))
        assertEquals(25, s.fpsNum)
        assertEquals(1, s.fpsDen)

        // 协议离散列表
        val rf = PbProperty(
            id = PropId.CAM_FRAME_RATE_RANGE, hasValue = true,
            fpsMin = PbRational(24000, 1001), fpsMax = PbRational(60000, 1001),
            fpsValues = listOf(
                PbRational(24000, 1001), PbRational(24, 1), PbRational(0, 1),
                PbRational(30000, 1001), PbRational(60, 0),
            ),
        )
        val r = apply(s, rf)
        assertEquals(23, r.fpsMinNum) // 24000/1001 整除
        assertEquals(59, r.fpsMaxNum) // 60000/1001 整除
        assertEquals(
            listOf("23.976", "24", "29.97", "60"),
            r.availableShootingFrameRates.map { it.displayLabel },
        )
        assertEquals(1, r.protocolFrameRates.last().den)
    }

    @Test
    fun shutterSpeedAngleConversionUsesActualShootingFps() {
        // 默认 30fps，仅快门速度 1/48：角度 = 360*30/48 = 225°，分母保持 48
        var s = apply(prop = PbProperty(id = PropId.CAM_SHUTTER, hasValue = true, shutterMetering = PbMetering.MANUAL, hasShutterSpeed = true, shutterSpeed = PbRational(1, 48)))
        assertFalse(s.shutterAuto)
        assertEquals(48, s.shutterSpeedDen)
        assertEquals(225.0f, s.shutterAngle, 1e-4f)
        assertEquals("1/48", s.formattedShutter())

        // 仅角度 180° @30fps：分母 = 360*30/180 = 60，自动模式
        val angleOnly = apply(
            prop = PbProperty(id = PropId.CAM_SHUTTER, hasValue = true, shutterMetering = PbMetering.AUTO, hasShutterAngle = true, shutterAngle = 180.0f)
        )
        assertTrue(angleOnly.shutterAuto)
        assertEquals(180.0f, angleOnly.shutterAngle)
        assertEquals(60, angleOnly.shutterSpeedDen)
        assertEquals("A 1/60", angleOnly.formattedShutter())
        assertEquals("A 180°", angleOnly.copy(shutterDisplayMode = ShutterDisplayMode.ANGLE).formattedShutter())

        // 同时给出速度与角度：速度分母保留，角度取相机回报值
        val both = apply(
            prop = PbProperty(
                id = PropId.CAM_SHUTTER, hasValue = true, shutterMetering = PbMetering.MANUAL,
                hasShutterSpeed = true, shutterSpeed = PbRational(1, 48), hasShutterAngle = true, shutterAngle = 90.0f,
            )
        )
        assertEquals(48, both.shutterSpeedDen)
        assertEquals(90.0f, both.shutterAngle)

        // 60fps 下角度换算必须使用实际拍摄帧率：360° @60fps → 60
        val fps60 = apply(initial, PbProperty(id = PropId.CAM_FRAMERATE, hasValue = true, playbackFps = PbRational(60, 1)))
        assertEquals(60, fps60.shutterSpeedDenominatorForAngle(360.0f))
        assertEquals(120, fps60.shutterSpeedDenominatorForAngle(180.0f))
        assertEquals(180.0f, fps60.shutterAngleForSpeedDenominator(120), 1e-4f)
        assertEquals(0.0f, fps60.shutterAngleForSpeedDenominator(0).let { 180.0f - it }, 1e-4f)
        // 钳制在快门范围
        assertEquals(8000, initial.shutterSpeedDenominatorForAngle(1.0f).coerceAtMost(8000))
        assertEquals(360.0f, initial.shutterAngleForSpeedDenominator(1).coerceAtMost(360.0f))
        // 快门范围更新
        val ranged = apply(
            initial,
            PbProperty(id = PropId.CAM_SHUTTER_RANGE, hasValue = true, shutterMin = PbRational(0, 30), shutterMax = PbRational(0, 1000)),
        )
        assertEquals(30, ranged.shutterMinDen)
        assertEquals(1000, ranged.shutterMaxDen)
        assertEquals(1000, ranged.shutterSpeedDenominatorForAngle(1.0f))
    }

    @Test
    fun exposureAndColorMappings() {
        var s = apply(prop = PbProperty(id = PropId.CAM_SENSIBILITY, hasValue = true, isoMetering = PbMetering.AUTO, iso = 800))
        assertTrue(s.isoAuto)
        assertEquals(800, s.iso)
        s = apply(s, PbProperty(id = PropId.CAM_SENSIBILITY, hasValue = true, isoMetering = PbMetering.MANUAL, iso = 0))
        assertFalse(s.isoAuto)
        assertEquals(800, s.iso)

        s = apply(s, PbProperty(id = PropId.CAM_EXPOSURE_COMP, hasValue = true, evMetering = PbMetering.AUTO, exposureCompStops = -0.7f, evBiasEnabled = true))
        assertEquals(-0.7f, s.exposureCompStops)
        assertTrue(s.exposureBiasEnabled)

        s = apply(s, PbProperty(id = PropId.CAM_WHITE_BALANCE, hasValue = true, wbMetering = PbMetering.MANUAL, whiteBalanceKelvin = 5600))
        assertFalse(s.whiteBalanceAuto)
        assertEquals(5600, s.whiteBalanceKelvin)
        s = apply(s, PbProperty(id = PropId.CAM_WHITE_BALANCE, hasValue = true, wbMetering = PbMetering.AUTO, whiteBalanceKelvin = 0))
        assertTrue(s.whiteBalanceAuto)
        assertEquals(5600, s.whiteBalanceKelvin)

        s = apply(s, PbProperty(id = PropId.CAM_TINT, hasValue = true, tintMetering = PbMetering.MANUAL, tint = -15))
        assertFalse(s.tintAuto)
        assertEquals(-15, s.tint)
        s = apply(s, PbProperty(id = PropId.CAM_TINT, hasValue = true, tintMetering = PbMetering.AUTO, tint = 0))
        assertTrue(s.tintAuto)
        assertEquals(0, s.tint)
    }

    @Test
    fun focusMappingClearsAeAfLockWhenUnlocked() {
        var s = initial.copy(aeAfLocked = true, focusValue = 0.1f)
        s = apply(s, PbProperty(id = PropId.CAM_FOCUS, hasValue = true, focusIsAuto = false, hasFocusValue = true, focusValue = 0.4f, focusIsLocked = false))
        assertFalse(s.focusAuto)
        assertFalse(s.focusLocked)
        assertFalse(s.aeAfLocked)
        assertEquals(0.4f, s.focusValue)
        // 无 hasFocusValue 不覆盖；locked=true 不清除 aeAfLocked
        val locked = s.copy(aeAfLocked = true)
        val s2 = apply(locked, PbProperty(id = PropId.CAM_FOCUS, hasValue = true, focusIsAuto = true, hasFocusValue = false, focusIsLocked = true))
        assertTrue(s2.focusAuto)
        assertTrue(s2.focusLocked)
        assertTrue(s2.aeAfLocked)
        assertEquals(0.4f, s2.focusValue)
    }

    @Test
    fun zoomOrientationStabilizationAndFormatMappings() {
        var s = apply(prop = PbProperty(id = PropId.CAM_ZOOM, hasValue = true, zoomFactor = 1.75f))
        assertEquals(1.75f, s.zoomFactor)
        s = apply(s, PbProperty(id = PropId.CAM_ZOOM, hasValue = true, zoomFactor = 0f))
        assertEquals(1.75f, s.zoomFactor)
        s = apply(s, PbProperty(id = PropId.CAM_ORIENTATION, hasValue = true, orientation = 90, isVerticalVideo = true))
        assertEquals(90, s.orientation)
        assertTrue(s.isVerticalVideo)
        s = apply(s, PbProperty(id = PropId.CAM_STABILIZATION, hasValue = true, stabilizationLevel = 2))
        assertEquals(2, s.stabilizationLevel)
        s = apply(s, PbProperty(id = PropId.RECORDING_FORMAT, hasValue = true, width = 3840, height = 2160, colorSpace = 3, isOpenGate = true))
        assertEquals(3840, s.videoWidth)
        assertEquals(2160, s.videoHeight)
        assertEquals(3, s.colorSpace)
        assertTrue(s.isOpenGate)
        // 0 宽高不覆盖
        s = apply(s, PbProperty(id = PropId.RECORDING_FORMAT, hasValue = true, width = 0, height = 0, colorSpace = 1, isOpenGate = false))
        assertEquals(3840, s.videoWidth)
        assertEquals(2160, s.videoHeight)
        assertEquals(1, s.colorSpace)
    }

    @Test
    fun recordingStateTracksMonotonicStartAndTimecode() {
        var s = apply(
            prop = PbProperty(
                id = PropId.RECORDING_STATE, hasValue = true,
                isRecording = true, isWritingToStorage = true,
                hasSystemTimecode = true, systemTimecode = PbTimecode(1700000000L, 7),
                hasRecordedDuration = true, recordedDuration = PbTimecode(3661L, 12),
            ),
            now = 5000L,
        )
        assertTrue(s.isRecording)
        assertTrue(s.isWritingToStorage)
        assertEquals(1700000000L, s.recordingStartSystemSeconds)
        assertEquals(7L, s.recordingStartFrameCount)
        assertEquals(3661L, s.lastRecordedDurationSeconds)
        assertEquals(12L, s.lastRecordedDurationFrames)
        assertEquals(5000L, s.localRecordStartedMonotonicMs)
        // 录制持续期间（false→true 才更新本地起点）
        s = apply(s, PbProperty(id = PropId.RECORDING_STATE, hasValue = true, isRecording = true), now = 9000L)
        assertEquals(5000L, s.localRecordStartedMonotonicMs)
        // 录制中按系统起始秒计时：1.5 秒 @30fps → 45 帧 → 00:00:01:15
        assertEquals("00:00:01:15", s.formattedTimecode(nowSystemMs = 1700000001500L, nowMonotonicMs = 9000L))
        // 停止录制后显示上次录制时长
        s = apply(s, PbProperty(id = PropId.RECORDING_STATE, hasValue = true, isRecording = false), now = 12000L)
        assertFalse(s.isRecording)
        assertEquals(0L, s.localRecordStartedMonotonicMs)
        assertEquals("01:01:01:12", s.formattedTimecode(nowSystemMs = 1700000012000L, nowMonotonicMs = 12000L))
    }

    @Test
    fun availableCamsFilterSortAndDerivedZoom() {
        val cams = listOf(
            ServerPb.CamSpec("LensAuto", 0, 0, 1.0f, 0.5f, 15f),
            ServerPb.CamSpec("LensFront", 4, 23, 1.0f, 1.0f, 1.0f),
            ServerPb.CamSpec("Lens24mm", 2, 26, 1.0f, 1.0f, 15.0f),
            ServerPb.CamSpec("Lens13mm", 1, 13, 0.5f, 0.5f, 1.0f),
            ServerPb.CamSpec("LensBad", 2, 26, 1.0f, 1f, 2f, disabled = true),
            ServerPb.CamSpec("LensGone", 2, 26, 1.0f, 1f, 2f, unavailable = true),
            ServerPb.CamSpec("", 2, 26, 1.0f, 1f, 2f),
        )
        val s = apply(
            prop = PbProperty(
                id = PropId.AVAILABLE_CAMS, hasValue = true,
                cameras = ServerPb.availableCams(cams, autoSupported = true).let { bytes ->
                    // 复用解码器解析出 PbProperty，确保与真实 wire 行为一致
                    val wrapper = ServerPb.readPropResp(1, PropId.AVAILABLE_CAMS, bytes)
                    ProtobufCodec.decodeSubordinateMessages(wrapper).single().property!!
                }.cameras,
                availableCamsAutoSupported = true,
            )
        )
        assertEquals(listOf("Lens13mm", "Lens24mm", "LensFront", "LensAuto"), s.availableLenses.map { it.cameraId })
        assertTrue(s.supportsAutoLensSwitching)
        assertEquals(CameraLensKind.ULTRA_WIDE, s.availableLenses[0].lensKind)
        assertEquals(CameraLensKind.WIDE_MAIN, s.availableLenses[1].lensKind)
        assertEquals(CameraLensKind.FRONT, s.availableLenses[2].lensKind)
        assertEquals(CameraLensKind.AUTO, s.availableLenses[3].lensKind)
        assertTrue(s.availableLenses[2].isFront)
        assertTrue(s.availableLenses[3].isAutoLens)

        assertTrue(s.hasFrontCamera)
        assertTrue(s.hasRearCamera)
        // 未同步 activeCameraId 时 activeLens 回退首镜头（超广角）
        assertEquals("Lens13mm", s.activeLens?.cameraId)
        assertEquals(0.5f, s.currentZoomMin)
        assertEquals(15.0f, s.currentZoomMax)
        assertEquals(listOf(0.5f, 1.0f), s.rearOpticalZoomStops)

        val wide = apply(s, PbProperty(id = PropId.ACTIVE_CAM, hasValue = true, activeCamId = "Lens24mm"))
        assertEquals("Lens24mm", wide.activeLens?.cameraId)
        assertFalse(wide.isFrontCameraActive)
        val front = apply(s, PbProperty(id = PropId.ACTIVE_CAM, hasValue = true, activeCamId = "LensFront"))
        assertTrue(front.isFrontCameraActive)
        assertEquals(1.0f, front.currentZoomMin)
        assertEquals(1.0f, front.currentZoomMax)
    }

    @Test
    fun audioRangesLightAndLutDoubleDetection() {
        var s = apply(prop = PbProperty(id = PropId.AUDIO_SOURCE, hasValue = true, audioSourceName = "Built-in Mic", audioNumChannels = 2))
        assertEquals("Built-in Mic", s.audioSourceName)
        assertEquals(2, s.audioChannels)
        s = apply(s, PbProperty(id = PropId.AUDIO_SOURCE, hasValue = true, audioSourceName = "", audioNumChannels = 4))
        assertEquals("Built-in Mic", s.audioSourceName)
        assertEquals(4, s.audioChannels)

        // 未收到范围前为不可用；收到 0/0 非法范围也应保持不可用
        s = apply(s, PbProperty(id = PropId.CAM_WHITE_BALANCE_RANGE, hasValue = true, wbMin = 0, wbMax = 0))
        assertEquals(0, s.wbMin)
        assertEquals(0, s.wbMax)
        assertFalse(s.isWbRangeAvailable)
        s = apply(s, PbProperty(id = PropId.CAM_WHITE_BALANCE_RANGE, hasValue = true, wbMin = 2500, wbMax = 10000))
        assertTrue(s.isWbRangeAvailable)
        assertEquals(2500, s.wbMin)
        assertEquals(10000, s.wbMax)
        // Tint 0/0 视为未收到 → 保持不可用
        s = apply(s, PbProperty(id = PropId.CAM_TINT_RANGE, hasValue = true, tintMin = 0, tintMax = 0))
        assertFalse(s.isTintRangeAvailable)
        s = apply(s, PbProperty(id = PropId.CAM_TINT_RANGE, hasValue = true, tintMin = -50, tintMax = 50))
        assertTrue(s.isTintRangeAvailable)
        assertEquals(-50, s.tintMin)
        assertEquals(50, s.tintMax)
        // ISO 范围非法（max<min）被忽略
        s = apply(s, PbProperty(id = PropId.CAM_SENSIBILITY_RANGE, hasValue = true, isoMin = 0, isoMax = 0))
        assertFalse(s.isIsoRangeAvailable)
        assertEquals(0, s.isoMin)
        s = apply(s, PbProperty(id = PropId.CAM_SENSIBILITY_RANGE, hasValue = true, isoMin = 100, isoMax = 12800))
        assertTrue(s.isIsoRangeAvailable)
        assertEquals(100, s.isoMin)
        assertEquals(12800, s.isoMax)
        s = apply(s, PbProperty(id = PropId.CAM_EXPOSURE_COMP_RANGE, hasValue = true, evMin = -3.0f, evMax = 3.0f))
        assertEquals(-3.0f, s.evMin)
        assertEquals(3.0f, s.evMax)
        s = apply(s, PbProperty(id = PropId.CAM_APERTURE, hasValue = true, aperture = 1.8f))
        assertEquals(1.8f, s.aperture)
        s = apply(s, PbProperty(id = PropId.CAM_FOCUS_RANGE, hasValue = true, focusMin = 0.1f, focusMax = 0.9f))
        assertEquals(0.1f, s.focusMin)
        assertEquals(0.9f, s.focusMax)
        s = apply(s, PbProperty(id = PropId.CAM_LIGHT, hasValue = true, lightEnabled = true, lightValue = 75))
        assertTrue(s.lightEnabled)
        assertEquals(75, s.lightValue)

        s = apply(s, PbProperty(id = PropId.AVAILABLE_LUTS, hasValue = true, availableLuts = listOf("Film.cube", "", "Rec709")))
        assertEquals(listOf("Film.cube", "Rec709"), s.availableLuts)

        // 双重 LUT：selectedLut 非空且 display 或 record 才判定为相机端 LUT 生效
        assertFalse(s.cameraLutEnabled)
        assertNull(s.cameraLutName)
        s = apply(s, PbProperty(id = PropId.LUT, hasValue = true, selectedLut = "Film.cube", isDisplayLut = true, isRecordLut = false))
        assertTrue(s.cameraLutEnabled)
        assertEquals("Film.cube", s.cameraLutName)
        s = apply(s, PbProperty(id = PropId.LUT, hasValue = true, selectedLut = "Film.cube", isDisplayLut = false, isRecordLut = true))
        assertTrue(s.cameraLutEnabled)
        s = apply(s, PbProperty(id = PropId.LUT, hasValue = true, selectedLut = "Film.cube", isDisplayLut = false, isRecordLut = false))
        assertFalse(s.cameraLutEnabled)
        s = apply(s, PbProperty(id = PropId.LUT, hasValue = true, selectedLut = "", isDisplayLut = true, isRecordLut = true))
        assertNull(s.selectedLut)
        assertFalse(s.cameraLutEnabled)
    }

    @Test
    fun unknownOrValuelessPropertyLeavesStateUnchanged() {
        val same = apply(initial, PbProperty(id = PropId.CAM_ZOOM, hasValue = true, zoomFactor = 2f))
        assertSame(initial, apply(initial, PbProperty(id = PropId.SLATE, hasValue = true)))
        assertSame(initial, apply(initial, PbProperty(id = PropId.CAM_ZOOM, hasValue = false, zoomFactor = 2f)))
        assertEquals(2f, same.zoomFactor)

        val s = apply(initial, PbProperty(id = PropId.AVAILABLE_LUTS, hasValue = true, availableLuts = listOf("Film.cube", "")))
        assertEquals(listOf("Film.cube"), s.availableLuts)
    }

    @Test
    fun extendedPropertiesParseApplyAndUnsupportedFlags() {
        // 31 CAM_APERTURE_VALUES
        var s = apply(
            initial,
            PbProperty(
                id = PropId.CAM_APERTURE_VALUES, hasValue = true,
                apertureLensName = "Lens25mm", apertureValues = listOf(1.79f, 2.8f),
            ),
        )
        assertEquals(listOf(1.79f, 2.8f), s.availableApertures)
        assertEquals("Lens25mm", s.apertureLensName)
        // 0 或负值过滤；空列表清空（换镜头无可用列表时不残留旧镜头）
        s = apply(s, PbProperty(id = PropId.CAM_APERTURE_VALUES, hasValue = true, apertureValues = listOf(0f, -1f)))
        assertEquals(emptyList<Float>(), s.availableApertures)

        // 32 CAM_STABILIZATION_VALUES
        s = apply(
            s,
            PbProperty(
                id = PropId.CAM_STABILIZATION_VALUES, hasValue = true,
                stabilizationLensName = "Lens25mm", stabilizationValues = listOf(1, 2),
            ),
        )
        assertEquals(listOf(1, 2), s.availableStabilizationLevels)
        assertEquals("Lens25mm", s.stabilizationLensName)

        // 35/36 场景预设
        s = apply(s, PbProperty(id = PropId.AVAILABLE_SETTINGS_PRESETS, hasValue = true, settingsPresets = listOf("A", "", "B")))
        assertEquals(listOf("A", "B"), s.availableSettingsPresets)
        s = apply(s, PbProperty(id = PropId.SETTINGS_PRESET, hasValue = true, settingsPreset = "A"))
        assertEquals("A", s.settingsPreset)
        s = apply(s, PbProperty(id = PropId.SETTINGS_PRESET, hasValue = true, settingsPreset = ""))
        assertNull(s.settingsPreset)

        // 37 CAM_ZOOM_TRANSITION
        s = apply(s, PbProperty(id = PropId.CAM_ZOOM_TRANSITION, hasValue = true, zoomTransition = 1.0f))
        assertEquals(1.0f, s.zoomTransition)

        // 38/39 AE 偏好
        s = apply(s, PbProperty(id = PropId.AVAILABLE_AUTO_EXPOSURE_PREFERENCES, hasValue = true, autoExposurePreferences = listOf(3)))
        assertEquals(listOf(3), s.availableAutoExposurePreferences)
        s = apply(s, PbProperty(id = PropId.CAM_AUTO_EXPOSURE_PREFERENCE, hasValue = true, autoExposurePreference = 3))
        assertEquals(3, s.autoExposurePreference)

        // 17 FOCUS_MARKERS
        s = apply(s, PbProperty(id = PropId.CAM_FOCUS_MARKERS, hasValue = true, focusMarkerPos = 0.5f, focusMarkerState = 2))
        assertEquals(0.5f, s.focusMarkerPos)
        assertEquals(2, s.focusMarkerState)

        // 20 STATE / 21 CLOUD_STATE
        s = apply(s, PbProperty(id = PropId.STATE, hasValue = true, stateCode = 2))
        assertEquals(2, s.cameraStateCode)
        assertFalse(s.cloudStateRawPresent)
        s = apply(s, PbProperty(id = PropId.CLOUD_STATE, hasValue = true))
        assertTrue(s.cloudStateRawPresent)

        // 43/44 收到响应 → 清除 unsupported；未支持标记由读取超时设置
        var unsupported = s.copy(continuousRecordingUnsupported = true, flickerFreeShutterUnsupported = true)
        unsupported = apply(unsupported, PbProperty(id = PropId.CONTINUOUS_RECORDING, hasValue = true))
        assertFalse(unsupported.continuousRecordingUnsupported)
        assertTrue(unsupported.flickerFreeShutterUnsupported)
        unsupported = apply(unsupported, PbProperty(id = PropId.FLICKER_FREE_SHUTTER, hasValue = true))
        assertFalse(unsupported.flickerFreeShutterUnsupported)

        // 34 FOCUS_RANGE 上报后标记 focusRangeFromCamera
        assertFalse(initial.focusRangeFromCamera)
        val focused = apply(initial, PbProperty(id = PropId.CAM_FOCUS_RANGE, hasValue = true, focusMin = 0f, focusMax = 10f))
        assertTrue(focused.focusRangeFromCamera)
        assertEquals(10f, focused.focusMax)
    }

    @Test
    fun xiaomiLocalCameraZoomConvertsToGlobalUsingActiveLens() {
        val l15 = CameraLens("Lens15mm", lensType = 1, focalLengthMm = 15, opticalZoomFactor = 0.6f, zoomMin = 1f, zoomMax = 10f)
        val l25 = CameraLens("Lens25mm", lensType = 5, focalLengthMm = 25, opticalZoomFactor = 1f, zoomMin = 1f, zoomMax = 10f)
        val l49 = CameraLens("Lens49mm", lensType = 3, focalLengthMm = 49, opticalZoomFactor = 2f, zoomMin = 1f, zoomMax = 10f)
        val auto = CameraLens("LensAuto", lensType = 2, focalLengthMm = 25, opticalZoomFactor = 1f, zoomMin = 0.6f, zoomMax = 10f)
        var s = CameraState(
            availableLenses = listOf(l15, l25, l49, auto),
            activeCameraId = "Lens25mm",
        )
        assertEquals(0.6f, s.currentZoomMin, 1e-4f)
        assertEquals(20.0f, s.currentZoomMax, 1e-4f)
        assertEquals(listOf(0.6f, 1.0f, 2.0f), s.rearOpticalZoomStops)

        // Lens25mm 本地 2.0 = 全局 2.0
        s = apply(s, PbProperty(id = PropId.CAM_ZOOM, hasValue = true, zoomFactor = 2f))
        assertEquals(2.0f, s.zoomFactor, 1e-4f)
        assertEquals(2.0f, s.zoomFactorRaw, 1e-4f)

        // 切到 Lens15mm（optical 0.6）：缓存 raw 重新换算为全局；相机推 1.0（本地）→ 全局 0.6
        s = apply(s, PbProperty(id = PropId.ACTIVE_CAM, hasValue = true, activeCamId = "Lens15mm"))
        assertEquals(1.2f, s.zoomFactor, 1e-4f)
        s = apply(s, PbProperty(id = PropId.CAM_ZOOM, hasValue = true, zoomFactor = 1f))
        assertEquals(0.6f, s.zoomFactor, 1e-4f)
        assertEquals(1.0f, s.zoomFactorRaw, 1e-4f)

        // 切到 Lens49mm（optical 2.0）：本地 1.0 → 全局 2.0；本地 2.5 → 全局 5.0
        s = apply(s, PbProperty(id = PropId.ACTIVE_CAM, hasValue = true, activeCamId = "Lens49mm"))
        assertEquals(2.0f, s.zoomFactor, 1e-4f)
        s = apply(s, PbProperty(id = PropId.CAM_ZOOM, hasValue = true, zoomFactor = 2.5f))
        assertEquals(5.0f, s.zoomFactor, 1e-4f)
        assertEquals(2.5f, s.zoomFactorRaw, 1e-4f)
    }

    @Test
    fun frameRateRangeDecodesAllOptionsBeyond16() {
        fun rat(n: Int, d: Int): ByteArray {
            val r = ServerPb.Writer(); r.u(1, n.toLong()); r.u(2, d.toLong()); return r.bytes()
        }
        val w = ServerPb.Writer()
        w.len(2, rat(12, 1))
        w.len(3, rat(60, 1))
        for (n in 12..60) w.len(4, rat(n, 1))
        val msg = ProtobufCodec.decodeSubordinateMessages(
            ServerPb.propChanged(1, PropId.CAM_FRAME_RATE_RANGE, w.bytes())
        ).single()
        val s = apply(prop = msg.property!!)
        // 实测 Xiaomi 3.3.2：f4 含 12..60 共 49 档；不能被 16 项上限截断导致选不到 30/50/60。
        assertEquals(49, s.protocolFrameRates.size)
        assertEquals(12, s.protocolFrameRates.first().num)
        assertEquals(60, s.protocolFrameRates.last().num)
        assertTrue(s.availableShootingFrameRates.any { it.num == 30 && it.den == 1 })
        assertEquals(60, s.availableShootingFrameRates.last().num)
    }

    @Test
    fun wireDecodeThenApplyEndToEnd() {
        // 用解码器 + 归约器走一遍真实 wire：Battery 0.75 / Shutter 1/48 / LUT Film.cube display
        val battery = ProtobufCodec.decodeSubordinateMessages(
            ServerPb.readPropResp(1, PropId.BATTERY, ServerPb.battery(0.75f))
        ).single().property!!
        val shutter = ProtobufCodec.decodeSubordinateMessages(
            ServerPb.readPropResp(2, PropId.CAM_SHUTTER, ServerPb.shutter(PbMetering.MANUAL, speedDen = 48))
        ).single().property!!
        val lut = ProtobufCodec.decodeSubordinateMessages(
            ServerPb.readPropResp(3, PropId.LUT, ServerPb.lut("Film.cube", display = true, record = false))
        ).single().property!!
        val s = CameraStateReducer.apply(
            CameraStateReducer.apply(CameraStateReducer.apply(initial, battery, 0L), shutter, 0L),
            lut, 0L,
        )
        assertEquals(75, s.batteryPercentInt)
        assertEquals("1/48", s.formattedShutter())
        assertEquals("Film.cube", s.cameraLutName)
    }
}
