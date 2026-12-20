package com.dsh.cinemonitor.protocol

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round

/**
 * 相机属性应用器：把解码后的 [PbProperty] 映射为新的不可变 [CameraState] 快照。
 *
 * 逐分支对齐 iPad 版 `CMCameraState.m` 的 `applyDecodedProperty:`（第 358-599 行）与 `init`
 * 的默认初值（第 141-171 行）。纯函数，无 Android 依赖，便于 JVM 单测。
 */
object CameraStateReducer {

    /** 与 `CMCameraState init` 相同的初始状态（P1-14：ISO/WB/Tint 范围在相机回报 27/25/26 前显式不可用）。 */
    fun initialState(): CameraState = CameraState(
        fpsNum = 30,
        fpsDen = 1,
        fpsMinNum = 24,
        fpsMaxNum = 60,
        shutterMinDen = 24,
        shutterMaxDen = 8000,
        // P1-14：未收到 CAM_SENSIBILITY_RANGE(27) / WB(25) / TINT(26) 前为 0 → isXxxRangeAvailable=false，
        // 禁止回退硬编码 50–3200 / 32–6400 / 2500–10000。
        isoMin = 0,
        isoMax = 0,
        wbMin = 0,
        wbMax = 0,
        tintMin = 0,
        tintMax = 0,
        evMin = -2.0f,
        evMax = 2.0f,
        focusMin = 0.0f,
        focusMax = 1.0f,
        zoomFactor = 1.0f,
        batteryPercentage = -1.0f,
    )

    /** 对应 `applyDecodedProperty:`；`prop.hasValue == false` 时原样返回。 */
    fun apply(state: CameraState, prop: PbProperty, nowMonotonicMs: Long): CameraState {
        if (!prop.hasValue) return state

        return when (prop.id) {
            PropId.BATTERY -> state.copy(batteryPercentage = prop.batteryPercentage)

            PropId.ACTIVE_STORAGE -> state.copy(
                storageName = if (prop.storageName.isNotEmpty()) prop.storageName else state.storageName,
                storageTotalBytes = prop.storageTotalBytes,
                storageFreeBytes = prop.storageFreeBytes,
                storageRuntimeSeconds = prop.storageRuntimeSecs,
            )

            PropId.ACTIVE_CAM -> {
                val next = state.copy(
                    activeCameraId = if (prop.activeCamId.isNotEmpty()) prop.activeCamId else state.activeCameraId,
                    activeCameraAuto = prop.activeCamIsAuto,
                )
                // 切镜后相机 CAM_ZOOM 回到新镜头光变基点；按新镜头换算系数重新换算已缓存的相机原生值。
                withZoomConversion(next)
            }

            PropId.CAM_FRAMERATE -> {
                if (prop.playbackFps.num > 0) {
                    state.copy(
                        fpsNum = prop.playbackFps.num,
                        fpsDen = if (prop.playbackFps.den != 0) prop.playbackFps.den else 1,
                    )
                } else state
            }

            PropId.CAM_SHUTTER -> {
                var s = state.copy(shutterAuto = prop.shutterMetering == PbMetering.AUTO)
                if (prop.hasShutterSpeed && prop.shutterSpeed.den > 0) {
                    s = s.copy(shutterSpeedDen = prop.shutterSpeed.den)
                }
                if (prop.hasShutterAngle && prop.shutterAngle > 0.0f) {
                    s = s.copy(shutterAngle = prop.shutterAngle)
                } else if (prop.hasShutterSpeed && prop.shutterSpeed.den > 0) {
                    s = s.copy(shutterAngle = s.shutterAngleForSpeedDenominator(prop.shutterSpeed.den))
                }
                if (!prop.hasShutterSpeed && prop.hasShutterAngle && prop.shutterAngle > 0.0f) {
                    s = s.copy(shutterSpeedDen = s.shutterSpeedDenominatorForAngle(prop.shutterAngle))
                }
                s
            }

            PropId.CAM_SENSIBILITY -> state.copy(
                isoAuto = prop.isoMetering == PbMetering.AUTO,
                iso = if (prop.iso > 0) prop.iso else state.iso,
            )

            PropId.CAM_EXPOSURE_COMP -> state.copy(
                exposureCompStops = prop.exposureCompStops,
                exposureBiasEnabled = prop.evBiasEnabled,
            )

            PropId.CAM_WHITE_BALANCE -> state.copy(
                whiteBalanceAuto = prop.wbMetering == PbMetering.AUTO,
                whiteBalanceKelvin = if (prop.whiteBalanceKelvin > 0) prop.whiteBalanceKelvin else state.whiteBalanceKelvin,
            )

            PropId.CAM_TINT -> state.copy(
                tintAuto = prop.tintMetering == PbMetering.AUTO,
                tint = prop.tint,
            )

            PropId.CAM_FOCUS -> {
                var s = state.copy(
                    focusAuto = prop.focusIsAuto,
                    focusLocked = prop.focusIsLocked,
                )
                if (!prop.focusIsLocked) s = s.copy(aeAfLocked = false)
                if (prop.hasFocusValue) s = s.copy(focusValue = prop.focusValue)
                s
            }

            PropId.CAM_ZOOM -> if (prop.zoomFactor > 0.0f) {
                // 相机原生 CAM_ZOOM → 全局倍率（Xiaomi 为镜头本地倍率 × optical；iPhone 已是全局）。
                val lens = state.activeLens
                val raw = prop.zoomFactor
                val global = if (lens != null) lens.cameraToGlobalZoom(raw) else raw
                state.copy(zoomFactor = global, zoomFactorRaw = raw)
            } else state

            PropId.CAM_ORIENTATION -> state.copy(
                orientation = prop.orientation,
                isVerticalVideo = prop.isVerticalVideo,
            )

            PropId.CAM_STABILIZATION -> state.copy(stabilizationLevel = prop.stabilizationLevel)

            PropId.RECORDING_STATE -> {
                val wasRecording = state.isRecording
                var s = state.copy(
                    isRecording = prop.isRecording,
                    isWritingToStorage = prop.isWritingToStorage,
                    isRecordingPaused = prop.isRecordingPaused,
                    // A new take may arrive without system timecode. Never reuse the last clip's origin.
                    recordingStartSystemSeconds = if (prop.isRecording && !wasRecording) 0L else state.recordingStartSystemSeconds,
                    recordingStartFrameCount = if (prop.isRecording && !wasRecording) 0L else state.recordingStartFrameCount,
                )
                if (prop.hasSystemTimecode) {
                    s = s.copy(
                        recordingStartSystemSeconds = prop.systemTimecode.seconds,
                        recordingStartFrameCount = prop.systemTimecode.frameCount,
                    )
                }
                if (prop.hasRecordedDuration) {
                    s = s.copy(
                        lastRecordedDurationSeconds = prop.recordedDuration.seconds,
                        lastRecordedDurationFrames = prop.recordedDuration.frameCount,
                    )
                }
                s = when {
                    prop.isRecording && !wasRecording -> s.copy(localRecordStartedMonotonicMs = nowMonotonicMs)
                    !prop.isRecording -> s.copy(localRecordStartedMonotonicMs = 0L)
                    else -> s
                }
                s
            }

            PropId.RECORDING_FORMAT -> state.copy(
                videoWidth = if (prop.width > 0) prop.width else state.videoWidth,
                videoHeight = if (prop.height > 0) prop.height else state.videoHeight,
                colorSpace = prop.colorSpace,
                isOpenGate = prop.isOpenGate,
            )

            PropId.AVAILABLE_CAMS -> {
                val lenses = ArrayList<CameraLens>(prop.cameras.size)
                for (c in prop.cameras) {
                    if (c.isDisabled || c.isUnavailable || c.id.isEmpty()) continue
                    lenses.add(
                        CameraLens(
                            cameraId = c.id,
                            lensType = c.lensType,
                            focalLengthMm = c.focalLengthMm,
                            opticalZoomFactor = c.opticalZoomFactor,
                            maxAperture = c.maxAperture,
                            zoomMin = c.zoomMin,
                            zoomMax = c.zoomMax,
                            isDisabled = c.isDisabled,
                            isUnavailable = c.isUnavailable,
                        )
                    )
                }
                // Stable order: Rear physical lenses (widest -> longest), then Front lenses, then Auto.
                lenses.sortWith { a, b ->
                    val rankA = if (a.isAutoLens) 2 else if (a.isFront) 1 else 0
                    val rankB = if (b.isAutoLens) 2 else if (b.isFront) 1 else 0
                    if (rankA != rankB) {
                        return@sortWith if (rankA < rankB) -1 else 1
                    }
                    val za = if (a.opticalZoomFactor > 0.0f) a.opticalZoomFactor else a.minZoomFactor
                    val zb = if (b.opticalZoomFactor > 0.0f) b.opticalZoomFactor else b.minZoomFactor
                    if (abs(za - zb) > 0.01f) {
                        return@sortWith if (za < zb) -1 else 1
                    }
                    a.cameraId.compareTo(b.cameraId)
                }
                val next = state.copy(
                    supportsAutoLensSwitching = prop.availableCamsAutoSupported,
                    availableLenses = lenses,
                )
                withZoomConversion(next)
            }

            PropId.AUDIO_SOURCE -> state.copy(
                audioSourceName = if (prop.audioSourceName.isNotEmpty()) prop.audioSourceName else state.audioSourceName,
                audioChannels = prop.audioNumChannels,
            )

            PropId.CAM_WHITE_BALANCE_RANGE -> {
                if (prop.wbMin > 0 && prop.wbMax >= prop.wbMin) {
                    state.copy(wbMin = prop.wbMin, wbMax = prop.wbMax)
                } else state
            }

            PropId.CAM_TINT_RANGE -> {
                if (prop.tintMax >= prop.tintMin && (prop.tintMin != 0 || prop.tintMax != 0)) {
                    state.copy(tintMin = prop.tintMin, tintMax = prop.tintMax)
                } else state
            }

            PropId.CAM_SENSIBILITY_RANGE -> {
                if (prop.isoMin > 0 && prop.isoMax >= prop.isoMin) {
                    state.copy(isoMin = prop.isoMin, isoMax = prop.isoMax)
                } else state
            }

            PropId.CAM_FRAME_RATE_RANGE -> {
                var s = state
                if (prop.fpsMin.num > 0) {
                    s = s.copy(fpsMinNum = prop.fpsMin.num / if (prop.fpsMin.den != 0) prop.fpsMin.den else 1)
                }
                if (prop.fpsMax.num > 0) {
                    s = s.copy(fpsMaxNum = prop.fpsMax.num / if (prop.fpsMax.den != 0) prop.fpsMax.den else 1)
                }
                if (prop.fpsValues.isNotEmpty()) {
                    val list = ArrayList<ShootingFrameRateOption>(prop.fpsValues.size)
                    for (r in prop.fpsValues) {
                        if (r.num > 0) {
                            list.add(ShootingFrameRateOption(r.num, if (r.den != 0) r.den else 1))
                        }
                    }
                    s = s.copy(protocolFrameRates = list)
                }
                s
            }

            PropId.CAM_SHUTTER_RANGE -> {
                var s = state
                if (prop.shutterMin.den > 0) s = s.copy(shutterMinDen = prop.shutterMin.den)
                if (prop.shutterMax.den > 0) s = s.copy(shutterMaxDen = prop.shutterMax.den)
                s
            }

            PropId.CAM_EXPOSURE_COMP_RANGE -> {
                if (prop.evMax >= prop.evMin) {
                    state.copy(evMin = prop.evMin, evMax = prop.evMax)
                } else state
            }

            PropId.CAM_APERTURE -> {
                if (prop.aperture > 0.0f) state.copy(aperture = prop.aperture) else state
            }

            PropId.CAM_FOCUS_RANGE -> {
                if (prop.focusMax >= prop.focusMin) {
                    state.copy(focusMin = prop.focusMin, focusMax = prop.focusMax, focusRangeFromCamera = true)
                } else state
            }

            PropId.CAM_LIGHT -> state.copy(
                lightEnabled = prop.lightEnabled,
                lightValue = prop.lightValue,
            )

            PropId.AVAILABLE_LUTS -> state.copy(
                availableLuts = prop.availableLuts.filter { it.isNotEmpty() },
            )

            PropId.LUT -> state.copy(
                selectedLut = if (prop.selectedLut.isNotEmpty()) prop.selectedLut else null,
                isDisplayLut = prop.isDisplayLut,
                isRecordLut = prop.isRecordLut,
            )

            // ---- P2-4 扩展相机属性 ----
            PropId.CAM_FOCUS_MARKERS -> state.copy(
                focusMarkerPos = prop.focusMarkerPos,
                focusMarkerState = prop.focusMarkerState,
            )

            PropId.STATE -> state.copy(cameraStateCode = prop.stateCode)

            PropId.CLOUD_STATE -> state.copy(cloudStateRawPresent = true)

            PropId.CAM_APERTURE_VALUES -> state.copy(
                availableApertures = prop.apertureValues.filter { it > 0.0f },
                apertureLensName = prop.apertureLensName,
            )

            PropId.CAM_STABILIZATION_VALUES -> state.copy(
                availableStabilizationLevels = prop.stabilizationValues,
                stabilizationLensName = prop.stabilizationLensName,
            )

            PropId.AVAILABLE_SETTINGS_PRESETS -> state.copy(
                availableSettingsPresets = prop.settingsPresets.filter { it.isNotEmpty() },
            )

            PropId.SETTINGS_PRESET -> state.copy(
                settingsPreset = prop.settingsPreset.takeIf { it.isNotEmpty() },
            )

            PropId.CAM_ZOOM_TRANSITION -> state.copy(zoomTransition = prop.zoomTransition)

            PropId.AVAILABLE_AUTO_EXPOSURE_PREFERENCES -> state.copy(
                availableAutoExposurePreferences = prop.autoExposurePreferences,
            )

            PropId.CAM_AUTO_EXPOSURE_PREFERENCE -> state.copy(
                autoExposurePreference = prop.autoExposurePreference,
            )

            // 43/44：相机有响应即视为支持（清除未支持标记）；具体负载字段语义未知，仅安全跳过。
            PropId.CONTINUOUS_RECORDING -> state.copy(continuousRecordingUnsupported = false)

            PropId.FLICKER_FREE_SHUTTER -> state.copy(flickerFreeShutterUnsupported = false)

            else -> state
        }
    }

    /** 按当前 activeLens 的换算系数，把缓存的相机原生 `CAM_ZOOM` 重新换算为全局倍率。 */
    private fun withZoomConversion(state: CameraState): CameraState {
        val lens = state.activeLens ?: return state
        val raw = state.zoomFactorRaw
        if (raw <= 0f) return state
        val global = lens.cameraToGlobalZoom(raw)
        return if (abs(global - state.zoomFactor) < 1e-4f) state else state.copy(zoomFactor = global)
    }

    /** 与 iPad `CMCameraLens` 的格式化辅助（供 UI/集成层按需复用）。 */
    fun formattedZoomBadge(lens: CameraLens): String {
        val z = if (lens.opticalZoomFactor > 0.0f) lens.opticalZoomFactor else lens.minZoomFactor
        return if (abs(z - round(z)) < 0.05f) {
            String.format(java.util.Locale.US, "%.0fx", z)
        } else {
            String.format(java.util.Locale.US, "%.1fx", z)
        }
    }

    fun lensDisplayName(lens: CameraLens): String {
        val badge = formattedZoomBadge(lens)
        return when (lens.lensKind) {
            CameraLensKind.ULTRA_WIDE -> if (lens.focalLengthMm > 0) "超广角 $badge (${lens.focalLengthMm}mm)" else "超广角 $badge"
            CameraLensKind.WIDE_MAIN -> if (lens.focalLengthMm > 0) "广角主摄 $badge (${lens.focalLengthMm}mm)" else "广角主摄 $badge"
            CameraLensKind.TELEPHOTO -> if (lens.focalLengthMm > 0) "长焦 $badge (${lens.focalLengthMm}mm)" else "长焦 $badge"
            CameraLensKind.FRONT -> if (lens.focalLengthMm > 0) "前置 (${lens.focalLengthMm}mm)" else "前置摄像头"
            CameraLensKind.AUTO -> "自动镜头"
            else -> lens.cameraId.ifEmpty { "镜头" }
        }
    }

    fun lensDisplayLabel(lens: CameraLens): String {
        if (lens.isFront) return "前置"
        if (lens.isAutoLens) return "AUTO"
        if (lens.focalLengthMm > 0) return "${lens.focalLengthMm}mm"
        if (lens.opticalZoomFactor > 0.0f) return formattedZoomBadge(lens)
        return lens.cameraId.ifEmpty { "--" }
    }
}
