package com.dsh.cinemonitor.settings

import com.dsh.cinemonitor.protocol.PreviewProfile
import com.dsh.cinemonitor.render.RenderConfig

/** 界面语言（默认简体中文，可在 App 内实时切换 English）。 */
enum class AppLanguage { ZH_HANS, EN }

/** 上次连接的相机（用于自动连接与「上次连接」标记）。 */
data class LastCamera(
    val host: String,
    val port: Int = 2222,
    val deviceName: String? = null,
    val modelName: String? = null,
)

/** 供 UI/App 一次性读取的偏好快照（不可变）。 */
data class UiSettingsSnapshot(
    val language: AppLanguage = AppLanguage.ZH_HANS,
    val autoConnect: Boolean = false,
    val autoReconnect: Boolean = true,
    val recordSafetyLock: Boolean = true,
    /** 监听音量默认 0（契约 §1.2；`CM_MonitorVolume`）。 */
    val monitorVolume: Float = 0.0f,
    /** 监听默认静音（契约 §1.2；`CM_AudioMuted`）。 */
    val audioMuted: Boolean = true,
    val rightRailExpanded: Boolean = false,
    val previewProfile: PreviewProfile = PreviewProfile.AUTO_CAP30,
    val lastCamera: LastCamera? = null,
    /** -1f = 跟随系统（默认，契约 §1.1；`CM_ScreenBrightness`）。 */
    val screenBrightness: Float = -1f,
    val renderConfig: RenderConfig = RenderConfig.DEFAULT,
)

/**
 * 应用偏好契约（实现方：设置工程师；默认实现 [SharedPrefsAppSettings]）。
 *
 * 偏好键沿用 iPad 版 `CMMonitorViewController.m:202-217` 的命名：
 * `CM_AppLanguage`、`CM_AutoConnect`、`CM_AutoReconnect`、`CM_RecordSafetyLock`、`CM_MonitorVolume`、
 * `CM_AudioMuted`、`CM_RightRailExpanded`、`CM_PreviewProfile`、以及 `CM_LastCamera*` / 渲染辅助键。
 * 契约 v2 新增：`CM_PrefsVersion`、`CM_ScreenBrightnessResetOnce`、`CM_PeakingMix`、
 * `CM_SafeAreaAspectNum`、`CM_SafeAreaAspectDen`、`CM_SafeAreaWidthPercent`。
 * 首次构造时执行一次 [PrefsMigration.migrateIfNeeded]：亮度→跟随系统、音量→0、静音→true，语言保留。
 *
 * 线程模型：所有 getter/setter 可在任意线程调用；[addListener] 注册的回调在主线程触发。
 * 写入后立即反映在 [snapshot] 中（SharedPreferences 内存缓存语义）。
 */
interface AppSettings {
    fun snapshot(): UiSettingsSnapshot

    var language: AppLanguage
    var autoConnect: Boolean
    var autoReconnect: Boolean
    var recordSafetyLock: Boolean

    /** 0.0..1.0；默认 0.0f。写入 > 0 时自动解除静音（契约 §1.2）。 */
    var monitorVolume: Float
    /** 默认 true；独立开关，音量调 0 不自动静音。 */
    var audioMuted: Boolean
    var rightRailExpanded: Boolean
    var previewProfile: PreviewProfile
    var lastCamera: LastCamera?

    /** -1f = 跟随系统（默认）；0.05..1.0 = 应用内屏幕亮度（window.attributes.screenBrightness）。 */
    var screenBrightness: Float
    var renderConfig: RenderConfig

    /** 当前偏好 schema 版本（`CM_PrefsVersion`，迁移后恒为 2）。 */
    val prefsVersion: Int get() = PrefsMigration.PREFS_VERSION_CURRENT
    /** 亮度覆盖是否已完成一次性迁移重置（`CM_ScreenBrightnessResetOnce`）。 */
    val screenBrightnessResetOnce: Boolean get() = true

    fun addListener(listener: (UiSettingsSnapshot) -> Unit)
    fun removeListener(listener: (UiSettingsSnapshot) -> Unit)
}
