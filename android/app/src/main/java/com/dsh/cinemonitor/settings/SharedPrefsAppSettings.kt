package com.dsh.cinemonitor.settings

import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import com.dsh.cinemonitor.protocol.PreviewProfile
import com.dsh.cinemonitor.render.FrameGuideAspect
import com.dsh.cinemonitor.render.PeakingColor
import com.dsh.cinemonitor.render.PeakingSensitivity
import com.dsh.cinemonitor.render.RenderConfig
import com.dsh.cinemonitor.render.ScopeMode
import com.dsh.cinemonitor.render.VideoRotation
import java.util.concurrent.CopyOnWriteArraySet

/**
 * 基于 SharedPreferences 的 [AppSettings] 基础实现（设置工程师可在本文件继续补全/优化）。
 * 不依赖 androidx.security / DataStore；所有键名与 iPad 版保持可对照关系。
 */
class SharedPrefsAppSettings(context: Context) : AppSettings {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArraySet<(UiSettingsSnapshot) -> Unit>()

    override fun snapshot(): UiSettingsSnapshot = UiSettingsSnapshot(
        language = language,
        autoConnect = autoConnect,
        autoReconnect = autoReconnect,
        recordSafetyLock = recordSafetyLock,
        monitorVolume = monitorVolume,
        audioMuted = audioMuted,
        rightRailExpanded = rightRailExpanded,
        previewProfile = previewProfile,
        lastCamera = lastCamera,
        screenBrightness = screenBrightness,
        renderConfig = renderConfig,
    )

    override var language: AppLanguage
        get() = if (prefs.getInt(KEY_APP_LANGUAGE, 0) == 1) AppLanguage.EN else AppLanguage.ZH_HANS
        set(value) = putAndNotify { prefs.edit().putInt(KEY_APP_LANGUAGE, if (value == AppLanguage.EN) 1 else 0) }

    override var autoConnect: Boolean
        get() = prefs.getBoolean(KEY_AUTO_CONNECT, false)
        set(value) = putAndNotify { prefs.edit().putBoolean(KEY_AUTO_CONNECT, value) }

    override var autoReconnect: Boolean
        get() = prefs.getBoolean(KEY_AUTO_RECONNECT, true)
        set(value) = putAndNotify { prefs.edit().putBoolean(KEY_AUTO_RECONNECT, value) }

    override var recordSafetyLock: Boolean
        get() = prefs.getBoolean(KEY_RECORD_SAFETY_LOCK, true)
        set(value) = putAndNotify { prefs.edit().putBoolean(KEY_RECORD_SAFETY_LOCK, value) }

    override var monitorVolume: Float
        get() = prefs.getFloat(KEY_MONITOR_VOLUME, 1.0f).coerceIn(0f, 1f)
        set(value) = putAndNotify { prefs.edit().putFloat(KEY_MONITOR_VOLUME, value.coerceIn(0f, 1f)) }

    override var audioMuted: Boolean
        get() = prefs.getBoolean(KEY_AUDIO_MUTED, false)
        set(value) = putAndNotify { prefs.edit().putBoolean(KEY_AUDIO_MUTED, value) }

    override var rightRailExpanded: Boolean
        get() = prefs.getBoolean(KEY_RIGHT_RAIL_EXPANDED, false)
        set(value) = putAndNotify { prefs.edit().putBoolean(KEY_RIGHT_RAIL_EXPANDED, value) }

    override var previewProfile: PreviewProfile
        get() = PreviewProfile.values().getOrElse(prefs.getInt(KEY_PREVIEW_PROFILE, 0)) { PreviewProfile.AUTO_CAP30 }
        set(value) = putAndNotify { prefs.edit().putInt(KEY_PREVIEW_PROFILE, value.ordinal) }

    override var lastCamera: LastCamera?
        get() {
            val host = prefs.getString(KEY_LAST_CAMERA_HOST, null) ?: return null
            if (host.isBlank()) return null
            return LastCamera(
                host = host,
                port = prefs.getInt(KEY_LAST_CAMERA_PORT, 2222),
                deviceName = prefs.getString(KEY_LAST_CAMERA_NAME, null),
                modelName = prefs.getString(KEY_LAST_CAMERA_MODEL, null),
            )
        }
        set(value) {
            putAndNotify {
                val e = prefs.edit()
                if (value == null) {
                    e.remove(KEY_LAST_CAMERA_HOST).remove(KEY_LAST_CAMERA_PORT)
                        .remove(KEY_LAST_CAMERA_NAME).remove(KEY_LAST_CAMERA_MODEL)
                } else {
                    e.putString(KEY_LAST_CAMERA_HOST, value.host)
                        .putInt(KEY_LAST_CAMERA_PORT, value.port)
                        .putString(KEY_LAST_CAMERA_NAME, value.deviceName)
                        .putString(KEY_LAST_CAMERA_MODEL, value.modelName)
                }
            }
        }

    override var screenBrightness: Float
        get() = prefs.getFloat(KEY_SCREEN_BRIGHTNESS, -1f).coerceIn(-1f, 1f)
        set(value) = putAndNotify { prefs.edit().putFloat(KEY_SCREEN_BRIGHTNESS, value.coerceIn(-1f, 1f)) }

    override var renderConfig: RenderConfig
        get() {
            val d = RenderConfig.DEFAULT
            return RenderConfig(
                peakingEnabled = prefs.getBoolean(K_PEAKING_ENABLED, d.peakingEnabled),
                peakingColor = enumOf(prefs.getInt(K_PEAKING_COLOR, d.peakingColor.ordinal), PeakingColor.values(), d.peakingColor),
                peakingSensitivity = enumOf(prefs.getInt(K_PEAKING_SENS, d.peakingSensitivity.ordinal), PeakingSensitivity.values(), d.peakingSensitivity),
                peakingMonoBackground = prefs.getBoolean(K_PEAKING_MONO, d.peakingMonoBackground),
                zebraEnabled = prefs.getBoolean(K_ZEBRA_ENABLED, d.zebraEnabled),
                zebraHighThreshold = prefs.getFloat(K_ZEBRA_HIGH, d.zebraHighThreshold),
                zebraMidEnabled = prefs.getBoolean(K_ZEBRA_MID_ENABLED, d.zebraMidEnabled),
                zebraMidThreshold = prefs.getFloat(K_ZEBRA_MID, d.zebraMidThreshold),
                falseColorEnabled = prefs.getBoolean(K_FALSE_COLOR, d.falseColorEnabled),
                lutEnabled = prefs.getBoolean(K_LUT_ENABLED, d.lutEnabled),
                frameGuideAspect = enumOf(prefs.getInt(K_FRAME_GUIDE, d.frameGuideAspect.ordinal), FrameGuideAspect.values(), d.frameGuideAspect),
                frameMatteOpacity = prefs.getFloat(K_MATTE_OPACITY, d.frameMatteOpacity),
                ruleOfThirdsEnabled = prefs.getBoolean(K_THIRDS, d.ruleOfThirdsEnabled),
                centerCrossEnabled = prefs.getBoolean(K_CENTER_CROSS, d.centerCrossEnabled),
                safeAreaEnabled = prefs.getBoolean(K_SAFE_AREA, d.safeAreaEnabled),
                rotation = enumOf(prefs.getInt(K_ROTATION, d.rotation.ordinal), VideoRotation.values(), d.rotation),
                mirrorHorizontal = prefs.getBoolean(K_MIRROR_H, d.mirrorHorizontal),
                flipVertical = prefs.getBoolean(K_FLIP_V, d.flipVertical),
                // zoomScale / panOffset / scopeMode / isRecording / isSignalLost / isFullRangeYuv 为瞬态，不持久化
                zoomScale = d.zoomScale,
                panOffsetX = d.panOffsetX,
                panOffsetY = d.panOffsetY,
                scopeMode = ScopeMode.OFF,
                isRecording = false,
                isSignalLost = false,
                isFullRangeYuv = false,
            )
        }
        set(value) = putAndNotify {
            prefs.edit()
                .putBoolean(K_PEAKING_ENABLED, value.peakingEnabled)
                .putInt(K_PEAKING_COLOR, value.peakingColor.ordinal)
                .putInt(K_PEAKING_SENS, value.peakingSensitivity.ordinal)
                .putBoolean(K_PEAKING_MONO, value.peakingMonoBackground)
                .putBoolean(K_ZEBRA_ENABLED, value.zebraEnabled)
                .putFloat(K_ZEBRA_HIGH, value.zebraHighThreshold)
                .putBoolean(K_ZEBRA_MID_ENABLED, value.zebraMidEnabled)
                .putFloat(K_ZEBRA_MID, value.zebraMidThreshold)
                .putBoolean(K_FALSE_COLOR, value.falseColorEnabled)
                .putBoolean(K_LUT_ENABLED, value.lutEnabled)
                .putInt(K_FRAME_GUIDE, value.frameGuideAspect.ordinal)
                .putFloat(K_MATTE_OPACITY, value.frameMatteOpacity)
                .putBoolean(K_THIRDS, value.ruleOfThirdsEnabled)
                .putBoolean(K_CENTER_CROSS, value.centerCrossEnabled)
                .putBoolean(K_SAFE_AREA, value.safeAreaEnabled)
                .putInt(K_ROTATION, value.rotation.ordinal)
                .putBoolean(K_MIRROR_H, value.mirrorHorizontal)
                .putBoolean(K_FLIP_V, value.flipVertical)
        }

    override fun addListener(listener: (UiSettingsSnapshot) -> Unit) {
        listeners.add(listener)
    }

    override fun removeListener(listener: (UiSettingsSnapshot) -> Unit) {
        listeners.remove(listener)
    }

    private fun putAndNotify(block: () -> SharedPreferences.Editor) {
        block().apply()
        if (listeners.isNotEmpty()) {
            val snap = snapshot()
            mainHandler.post { listeners.forEach { it(snap) } }
        }
    }

    private fun <T> enumOf(ordinal: Int, values: Array<T>, fallback: T): T =
        values.getOrElse(ordinal) { fallback }

    companion object {
        const val PREFS_NAME = "cinemonitor_prefs"

        const val KEY_APP_LANGUAGE = "CM_AppLanguage"
        const val KEY_AUTO_CONNECT = "CM_AutoConnect"
        const val KEY_AUTO_RECONNECT = "CM_AutoReconnect"
        const val KEY_RECORD_SAFETY_LOCK = "CM_RecordSafetyLock"
        const val KEY_MONITOR_VOLUME = "CM_MonitorVolume"
        const val KEY_AUDIO_MUTED = "CM_AudioMuted"
        const val KEY_RIGHT_RAIL_EXPANDED = "CM_RightRailExpanded"
        const val KEY_PREVIEW_PROFILE = "CM_PreviewProfile"
        const val KEY_LAST_CAMERA_HOST = "CM_LastCameraHost"
        const val KEY_LAST_CAMERA_PORT = "CM_LastCameraPort"
        const val KEY_LAST_CAMERA_NAME = "CM_LastCameraDeviceName"
        const val KEY_LAST_CAMERA_MODEL = "CM_LastCameraModelName"
        const val KEY_SCREEN_BRIGHTNESS = "CM_ScreenBrightness"

        // 渲染辅助（与 iPad CMMonitorViewController.m:210-217 键名对应）
        const val K_PEAKING_ENABLED = "CM_PeakingEnabled"
        const val K_PEAKING_COLOR = "CM_PeakingColor"
        const val K_PEAKING_SENS = "CM_PeakingSensitivity"
        const val K_PEAKING_MONO = "CM_PeakingMonoBackground"
        const val K_ZEBRA_ENABLED = "CM_ZebraEnabled"
        const val K_ZEBRA_HIGH = "CM_ZebraHigh"
        const val K_ZEBRA_MID_ENABLED = "CM_ZebraMidEnabled"
        const val K_ZEBRA_MID = "CM_ZebraMid"
        const val K_FALSE_COLOR = "CM_FalseColorEnabled"
        const val K_LUT_ENABLED = "CM_LutEnabled"
        const val K_FRAME_GUIDE = "CM_FrameGuideAspect"
        const val K_MATTE_OPACITY = "CM_FrameMatteOpacity"
        const val K_THIRDS = "CM_RuleOfThirds"
        const val K_CENTER_CROSS = "CM_CenterCross"
        const val K_SAFE_AREA = "CM_SafeArea"
        const val K_ROTATION = "CM_Rotation"
        const val K_MIRROR_H = "CM_MirrorH"
        const val K_FLIP_V = "CM_FlipV"
    }
}
