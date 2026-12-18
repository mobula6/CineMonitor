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
    val monitorVolume: Float = 1.0f,
    val audioMuted: Boolean = false,
    val rightRailExpanded: Boolean = false,
    val previewProfile: PreviewProfile = PreviewProfile.AUTO_CAP30,
    val lastCamera: LastCamera? = null,
    val screenBrightness: Float = -1f,
    val renderConfig: RenderConfig = RenderConfig.DEFAULT,
)

/**
 * 应用偏好契约（实现方：设置工程师；默认实现 [SharedPrefsAppSettings]）。
 *
 * 偏好键沿用 iPad 版 `CMMonitorViewController.m:202-217` 的命名：
 * `CM_AppLanguage`、`CM_AutoConnect`、`CM_AutoReconnect`、`CM_RecordSafetyLock`、`CM_MonitorVolume`、
 * `CM_AudioMuted`、`CM_RightRailExpanded`、`CM_PreviewProfile`、以及 `CM_LastCamera*` / 渲染辅助键。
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

    /** 0.0..1.0 */
    var monitorVolume: Float
    var audioMuted: Boolean
    var rightRailExpanded: Boolean
    var previewProfile: PreviewProfile
    var lastCamera: LastCamera?

    /** -1f = 跟随系统；0.0..1.0 = 应用内屏幕亮度（window.attributes.screenBrightness）。 */
    var screenBrightness: Float
    var renderConfig: RenderConfig

    fun addListener(listener: (UiSettingsSnapshot) -> Unit)
    fun removeListener(listener: (UiSettingsSnapshot) -> Unit)
}
