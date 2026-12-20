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
 * 基于 SharedPreferences 的 [AppSettings] 基础实现（契约 §2.2 / §4.1）。
 *
 * 构造时通过 [SettingsPrefsCore] → [PrefsMigration.migrateIfNeeded] 执行一次性迁移（幂等、线程安全）：
 * 亮度覆盖重置为跟随系统 `-1f`、监听音量 `0.0f`、静音 `true`、`CM_ScreenBrightnessResetOnce=true`、
 * `CM_PrefsVersion=2`；语言 `CM_AppLanguage` 保留旧选择（默认 0=zh-Hans）。
 *
 * 不依赖 androidx.security / DataStore；所有键名与 iPad 版（`CMPreferences`）保持可对照关系。
 * 纯 JVM 偏好语义在 [SettingsPrefsCore] 中实现，可脱离 Android 运行时单测（见 `SettingsMigrationTest`）。
 */
class SharedPrefsAppSettings(context: Context) : AppSettings {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val core = SettingsPrefsCore(SharedPrefsStore(prefs))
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
        get() = core.language
        set(value) {
            core.language = value
            notifyChanged()
        }

    override var autoConnect: Boolean
        get() = core.autoConnect
        set(value) {
            core.autoConnect = value
            notifyChanged()
        }

    override var autoReconnect: Boolean
        get() = core.autoReconnect
        set(value) {
            core.autoReconnect = value
            notifyChanged()
        }

    override var recordSafetyLock: Boolean
        get() = core.recordSafetyLock
        set(value) {
            core.recordSafetyLock = value
            notifyChanged()
        }

    override var monitorVolume: Float
        get() = core.monitorVolume
        set(value) {
            core.monitorVolume = value
            notifyChanged()
        }

    override var audioMuted: Boolean
        get() = core.audioMuted
        set(value) {
            core.audioMuted = value
            notifyChanged()
        }

    override var rightRailExpanded: Boolean
        get() = core.rightRailExpanded
        set(value) {
            core.rightRailExpanded = value
            notifyChanged()
        }

    override var previewProfile: PreviewProfile
        get() = core.previewProfile
        set(value) {
            core.previewProfile = value
            notifyChanged()
        }

    override var lastCamera: LastCamera?
        get() = core.lastCamera
        set(value) {
            core.lastCamera = value
            notifyChanged()
        }

    override var screenBrightness: Float
        get() = core.screenBrightness
        set(value) {
            core.screenBrightness = value
            notifyChanged()
        }

    override var renderConfig: RenderConfig
        get() = core.renderConfig
        set(value) {
            core.renderConfig = value
            notifyChanged()
        }

    override val prefsVersion: Int get() = core.prefsVersion

    override val screenBrightnessResetOnce: Boolean get() = core.screenBrightnessResetOnce

    override fun addListener(listener: (UiSettingsSnapshot) -> Unit) {
        listeners.add(listener)
    }

    override fun removeListener(listener: (UiSettingsSnapshot) -> Unit) {
        listeners.remove(listener)
    }

    private fun notifyChanged() {
        if (listeners.isEmpty()) return
        val snap = snapshot()
        mainHandler.post { listeners.forEach { it(snap) } }
    }

    companion object {
        const val PREFS_NAME = "cinemonitor_prefs"

        const val KEY_PREFS_VERSION = PrefsMigration.KEY_PREFS_VERSION
        const val KEY_SCREEN_BRIGHTNESS_RESET_ONCE = PrefsMigration.KEY_SCREEN_BRIGHTNESS_RESET_ONCE

        const val KEY_APP_LANGUAGE = "CM_AppLanguage"
        const val KEY_AUTO_CONNECT = "CM_AutoConnect"
        const val KEY_AUTO_RECONNECT = "CM_AutoReconnect"
        const val KEY_RECORD_SAFETY_LOCK = "CM_RecordSafetyLock"
        const val KEY_MONITOR_VOLUME = PrefsMigration.KEY_MONITOR_VOLUME
        const val KEY_AUDIO_MUTED = PrefsMigration.KEY_AUDIO_MUTED
        const val KEY_RIGHT_RAIL_EXPANDED = "CM_RightRailExpanded"
        const val KEY_PREVIEW_PROFILE = "CM_PreviewProfile"
        const val KEY_LAST_CAMERA_HOST = "CM_LastCameraHost"
        const val KEY_LAST_CAMERA_PORT = "CM_LastCameraPort"
        const val KEY_LAST_CAMERA_NAME = "CM_LastCameraDeviceName"
        const val KEY_LAST_CAMERA_MODEL = "CM_LastCameraModelName"
        const val KEY_SCREEN_BRIGHTNESS = PrefsMigration.KEY_SCREEN_BRIGHTNESS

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

        // 契约 v2 新增渲染键
        const val K_PEAKING_MIX = "CM_PeakingMix"
        const val K_SAFE_AREA_NUM = "CM_SafeAreaAspectNum"
        const val K_SAFE_AREA_DEN = "CM_SafeAreaAspectDen"
        const val K_SAFE_AREA_WIDTH = "CM_SafeAreaWidthPercent"
    }
}

/**
 * 纯 JVM 偏好语义实现（无 Android 依赖）：构造时执行一次性迁移，getter 负责默认值/范围规整，
 * 写入 >0 的音量自动解除静音（契约 §1.2）。[SharedPrefsAppSettings] 与 `SettingsMigrationTest` 共用。
 */
internal class SettingsPrefsCore(private val store: PrefsStore) {

    init {
        PrefsMigration.migrateIfNeeded(store)
    }

    var language: AppLanguage
        get() = if (store.getInt(SharedPrefsAppSettings.KEY_APP_LANGUAGE, 0) == 1) AppLanguage.EN else AppLanguage.ZH_HANS
        set(value) = store.putInt(SharedPrefsAppSettings.KEY_APP_LANGUAGE, if (value == AppLanguage.EN) 1 else 0)

    var autoConnect: Boolean
        get() = store.getBoolean(SharedPrefsAppSettings.KEY_AUTO_CONNECT, false)
        set(value) = store.putBoolean(SharedPrefsAppSettings.KEY_AUTO_CONNECT, value)

    var autoReconnect: Boolean
        get() = store.getBoolean(SharedPrefsAppSettings.KEY_AUTO_RECONNECT, true)
        set(value) = store.putBoolean(SharedPrefsAppSettings.KEY_AUTO_RECONNECT, value)

    var recordSafetyLock: Boolean
        get() = store.getBoolean(SharedPrefsAppSettings.KEY_RECORD_SAFETY_LOCK, true)
        set(value) = store.putBoolean(SharedPrefsAppSettings.KEY_RECORD_SAFETY_LOCK, value)

    /** 0..1；默认 0.0f；写入 > 0 时若当前静音则自动解除静音（音量调 0 不自动静音）。 */
    var monitorVolume: Float
        get() {
            val raw = store.getFloat(SharedPrefsAppSettings.KEY_MONITOR_VOLUME, PrefsMigration.DEFAULT_MONITOR_VOLUME)
            return if (raw.isNaN()) 0f else raw.coerceIn(0f, 1f)
        }
        set(value) {
            val v = if (value.isNaN()) 0f else value.coerceIn(0f, 1f)
            store.putFloat(SharedPrefsAppSettings.KEY_MONITOR_VOLUME, v)
            if (v > 0f && store.getBoolean(SharedPrefsAppSettings.KEY_AUDIO_MUTED, PrefsMigration.DEFAULT_AUDIO_MUTED)) {
                store.putBoolean(SharedPrefsAppSettings.KEY_AUDIO_MUTED, false)
            }
        }

    /** 默认 true。 */
    var audioMuted: Boolean
        get() = store.getBoolean(SharedPrefsAppSettings.KEY_AUDIO_MUTED, PrefsMigration.DEFAULT_AUDIO_MUTED)
        set(value) = store.putBoolean(SharedPrefsAppSettings.KEY_AUDIO_MUTED, value)

    var rightRailExpanded: Boolean
        get() = store.getBoolean(SharedPrefsAppSettings.KEY_RIGHT_RAIL_EXPANDED, false)
        set(value) = store.putBoolean(SharedPrefsAppSettings.KEY_RIGHT_RAIL_EXPANDED, value)

    var previewProfile: PreviewProfile
        get() = PreviewProfile.values().getOrElse(store.getInt(SharedPrefsAppSettings.KEY_PREVIEW_PROFILE, 0)) { PreviewProfile.AUTO_CAP30 }
        set(value) = store.putInt(SharedPrefsAppSettings.KEY_PREVIEW_PROFILE, value.ordinal)

    var lastCamera: LastCamera?
        get() {
            val host = store.getString(SharedPrefsAppSettings.KEY_LAST_CAMERA_HOST, null) ?: return null
            if (host.isBlank()) return null
            return LastCamera(
                host = host,
                port = store.getInt(SharedPrefsAppSettings.KEY_LAST_CAMERA_PORT, 2222),
                deviceName = store.getString(SharedPrefsAppSettings.KEY_LAST_CAMERA_NAME, null),
                modelName = store.getString(SharedPrefsAppSettings.KEY_LAST_CAMERA_MODEL, null),
            )
        }
        set(value) {
            if (value == null) {
                store.remove(SharedPrefsAppSettings.KEY_LAST_CAMERA_HOST)
                store.remove(SharedPrefsAppSettings.KEY_LAST_CAMERA_PORT)
                store.remove(SharedPrefsAppSettings.KEY_LAST_CAMERA_NAME)
                store.remove(SharedPrefsAppSettings.KEY_LAST_CAMERA_MODEL)
            } else {
                store.putString(SharedPrefsAppSettings.KEY_LAST_CAMERA_HOST, value.host)
                store.putInt(SharedPrefsAppSettings.KEY_LAST_CAMERA_PORT, value.port)
                store.putString(SharedPrefsAppSettings.KEY_LAST_CAMERA_NAME, value.deviceName)
                store.putString(SharedPrefsAppSettings.KEY_LAST_CAMERA_MODEL, value.modelName)
            }
        }

    /** -1f 跟随系统；0.05..1.0 应用内覆盖（其余值按契约归一化）。 */
    var screenBrightness: Float
        get() = PrefsMigration.normalizeScreenBrightness(
            store.getFloat(SharedPrefsAppSettings.KEY_SCREEN_BRIGHTNESS, PrefsMigration.DEFAULT_SCREEN_BRIGHTNESS),
        )
        set(value) = store.putFloat(SharedPrefsAppSettings.KEY_SCREEN_BRIGHTNESS, PrefsMigration.normalizeScreenBrightness(value))

    var renderConfig: RenderConfig
        get() {
            val d = RenderConfig.DEFAULT
            return RenderConfig(
                peakingEnabled = store.getBoolean(SharedPrefsAppSettings.K_PEAKING_ENABLED, d.peakingEnabled),
                peakingColor = enumOf(store.getInt(SharedPrefsAppSettings.K_PEAKING_COLOR, d.peakingColor.ordinal), PeakingColor.values(), d.peakingColor),
                peakingSensitivity = enumOf(store.getInt(SharedPrefsAppSettings.K_PEAKING_SENS, d.peakingSensitivity.ordinal), PeakingSensitivity.values(), d.peakingSensitivity),
                peakingMonoBackground = store.getBoolean(SharedPrefsAppSettings.K_PEAKING_MONO, d.peakingMonoBackground),
                zebraEnabled = store.getBoolean(SharedPrefsAppSettings.K_ZEBRA_ENABLED, d.zebraEnabled),
                zebraHighThreshold = store.getFloat(SharedPrefsAppSettings.K_ZEBRA_HIGH, d.zebraHighThreshold),
                zebraMidEnabled = store.getBoolean(SharedPrefsAppSettings.K_ZEBRA_MID_ENABLED, d.zebraMidEnabled),
                zebraMidThreshold = store.getFloat(SharedPrefsAppSettings.K_ZEBRA_MID, d.zebraMidThreshold),
                falseColorEnabled = store.getBoolean(SharedPrefsAppSettings.K_FALSE_COLOR, d.falseColorEnabled),
                lutEnabled = store.getBoolean(SharedPrefsAppSettings.K_LUT_ENABLED, d.lutEnabled),
                frameGuideAspect = enumOf(store.getInt(SharedPrefsAppSettings.K_FRAME_GUIDE, d.frameGuideAspect.ordinal), FrameGuideAspect.values(), d.frameGuideAspect),
                frameMatteOpacity = store.getFloat(SharedPrefsAppSettings.K_MATTE_OPACITY, d.frameMatteOpacity),
                ruleOfThirdsEnabled = store.getBoolean(SharedPrefsAppSettings.K_THIRDS, d.ruleOfThirdsEnabled),
                centerCrossEnabled = store.getBoolean(SharedPrefsAppSettings.K_CENTER_CROSS, d.centerCrossEnabled),
                safeAreaEnabled = store.getBoolean(SharedPrefsAppSettings.K_SAFE_AREA, d.safeAreaEnabled),
                peakingMix = store.getFloat(SharedPrefsAppSettings.K_PEAKING_MIX, d.peakingMix),
                safeAreaAspectNum = store.getInt(SharedPrefsAppSettings.K_SAFE_AREA_NUM, d.safeAreaAspectNum),
                safeAreaAspectDen = store.getInt(SharedPrefsAppSettings.K_SAFE_AREA_DEN, d.safeAreaAspectDen),
                safeAreaWidthPercent = store.getFloat(SharedPrefsAppSettings.K_SAFE_AREA_WIDTH, d.safeAreaWidthPercent),
                rotation = enumOf(store.getInt(SharedPrefsAppSettings.K_ROTATION, d.rotation.ordinal), VideoRotation.values(), d.rotation),
                mirrorHorizontal = store.getBoolean(SharedPrefsAppSettings.K_MIRROR_H, d.mirrorHorizontal),
                flipVertical = store.getBoolean(SharedPrefsAppSettings.K_FLIP_V, d.flipVertical),
                // zoomScale / panOffset / scopeMode / isRecording / isSignalLost / isFullRangeYuv 为瞬态，不持久化
                zoomScale = d.zoomScale,
                panOffsetX = d.panOffsetX,
                panOffsetY = d.panOffsetY,
                scopeMode = ScopeMode.OFF,
                isRecording = false,
                isSignalLost = false,
                isFullRangeYuv = false,
            ).sanitized()
        }
        set(value) {
            val v = value.sanitized()
            store.putBoolean(SharedPrefsAppSettings.K_PEAKING_ENABLED, v.peakingEnabled)
            store.putInt(SharedPrefsAppSettings.K_PEAKING_COLOR, v.peakingColor.ordinal)
            store.putInt(SharedPrefsAppSettings.K_PEAKING_SENS, v.peakingSensitivity.ordinal)
            store.putBoolean(SharedPrefsAppSettings.K_PEAKING_MONO, v.peakingMonoBackground)
            store.putBoolean(SharedPrefsAppSettings.K_ZEBRA_ENABLED, v.zebraEnabled)
            store.putFloat(SharedPrefsAppSettings.K_ZEBRA_HIGH, v.zebraHighThreshold)
            store.putBoolean(SharedPrefsAppSettings.K_ZEBRA_MID_ENABLED, v.zebraMidEnabled)
            store.putFloat(SharedPrefsAppSettings.K_ZEBRA_MID, v.zebraMidThreshold)
            store.putBoolean(SharedPrefsAppSettings.K_FALSE_COLOR, v.falseColorEnabled)
            store.putBoolean(SharedPrefsAppSettings.K_LUT_ENABLED, v.lutEnabled)
            store.putInt(SharedPrefsAppSettings.K_FRAME_GUIDE, v.frameGuideAspect.ordinal)
            store.putFloat(SharedPrefsAppSettings.K_MATTE_OPACITY, v.frameMatteOpacity)
            store.putBoolean(SharedPrefsAppSettings.K_THIRDS, v.ruleOfThirdsEnabled)
            store.putBoolean(SharedPrefsAppSettings.K_CENTER_CROSS, v.centerCrossEnabled)
            store.putBoolean(SharedPrefsAppSettings.K_SAFE_AREA, v.safeAreaEnabled)
            store.putFloat(SharedPrefsAppSettings.K_PEAKING_MIX, v.peakingMix)
            store.putInt(SharedPrefsAppSettings.K_SAFE_AREA_NUM, v.safeAreaAspectNum)
            store.putInt(SharedPrefsAppSettings.K_SAFE_AREA_DEN, v.safeAreaAspectDen)
            store.putFloat(SharedPrefsAppSettings.K_SAFE_AREA_WIDTH, v.safeAreaWidthPercent)
            store.putInt(SharedPrefsAppSettings.K_ROTATION, v.rotation.ordinal)
            store.putBoolean(SharedPrefsAppSettings.K_MIRROR_H, v.mirrorHorizontal)
            store.putBoolean(SharedPrefsAppSettings.K_FLIP_V, v.flipVertical)
        }

    val prefsVersion: Int
        get() = store.getInt(PrefsMigration.KEY_PREFS_VERSION, PrefsMigration.PREFS_VERSION_CURRENT)

    val screenBrightnessResetOnce: Boolean
        get() = store.getBoolean(PrefsMigration.KEY_SCREEN_BRIGHTNESS_RESET_ONCE, false)

    private fun <T> enumOf(ordinal: Int, values: Array<T>, fallback: T): T =
        values.getOrElse(ordinal) { fallback }
}

/** SharedPreferences → [PrefsStore] 适配器（每次写入 apply() 立即更新内存缓存）。 */
private class SharedPrefsStore(private val prefs: SharedPreferences) : PrefsStore {
    override fun contains(key: String): Boolean = prefs.contains(key)
    override fun getInt(key: String, defaultValue: Int): Int = prefs.getInt(key, defaultValue)
    override fun getFloat(key: String, defaultValue: Float): Float = prefs.getFloat(key, defaultValue)
    override fun getBoolean(key: String, defaultValue: Boolean): Boolean = prefs.getBoolean(key, defaultValue)
    override fun getString(key: String, defaultValue: String?): String? = prefs.getString(key, defaultValue)
    override fun putInt(key: String, value: Int) { prefs.edit().putInt(key, value).apply() }
    override fun putFloat(key: String, value: Float) { prefs.edit().putFloat(key, value).apply() }
    override fun putBoolean(key: String, value: Boolean) { prefs.edit().putBoolean(key, value).apply() }
    override fun putString(key: String, value: String?) { prefs.edit().putString(key, value).apply() }
    override fun remove(key: String) { prefs.edit().remove(key).apply() }
    override fun commit() { /* apply() 已即时更新内存并异步落盘 */ }
}
