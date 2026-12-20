package com.dsh.cinemonitor.settings

/**
 * 极简偏好读写抽象（纯 JVM，无 Android 依赖）：[SharedPrefsAppSettings] 用 SharedPreferences 适配，
 * 单测用内存实现验证冷启动/升级/默认值行为（契约 §2.2 / §4.1）。
 */
interface PrefsStore {
    fun contains(key: String): Boolean
    fun getInt(key: String, defaultValue: Int): Int
    fun getFloat(key: String, defaultValue: Float): Float
    fun getBoolean(key: String, defaultValue: Boolean): Boolean
    fun getString(key: String, defaultValue: String?): String?
    fun putInt(key: String, value: Int)
    fun putFloat(key: String, value: Float)
    fun putBoolean(key: String, value: Boolean)
    fun putString(key: String, value: String?)
    fun remove(key: String)

    /** 刷写（SharedPreferences 用 apply() 已更新内存并异步落盘；内存实现为空操作）。 */
    fun commit()
}

/**
 * 偏好 schema 版本与一次性迁移（契约 §1.1 / §1.2 / §2.2）。
 *
 * v1 → v2（或无 version 键的旧版/全新安装）：
 * 1. `CM_ScreenBrightness = -1f`（亮度覆盖重置为跟随系统）；
 * 2. `CM_MonitorVolume = 0.0f`（监听音量默认 0）；
 * 3. `CM_AudioMuted = true`（默认静音）；
 * 4. `CM_ScreenBrightnessResetOnce = true`；
 * 5. `CM_PrefsVersion = 2`。
 *
 * `CM_AppLanguage` 永不重置（已存在旧选择升级后保留）。
 * 迁移只在 `storedVersion < 2` 时执行；写入 version 在最后，崩溃后重启会幂等重做。
 * `@Synchronized` 保证同进程多实例并发构造时只执行一次。
 */
object PrefsMigration {
    const val PREFS_VERSION_CURRENT = 2

    const val KEY_PREFS_VERSION = "CM_PrefsVersion"
    const val KEY_SCREEN_BRIGHTNESS_RESET_ONCE = "CM_ScreenBrightnessResetOnce"
    const val KEY_SCREEN_BRIGHTNESS = "CM_ScreenBrightness"
    const val KEY_MONITOR_VOLUME = "CM_MonitorVolume"
    const val KEY_AUDIO_MUTED = "CM_AudioMuted"

    const val DEFAULT_SCREEN_BRIGHTNESS = -1f
    const val DEFAULT_MONITOR_VOLUME = 0.0f
    const val DEFAULT_AUDIO_MUTED = true

    const val SCREEN_BRIGHTNESS_MIN = 0.05f
    const val SCREEN_BRIGHTNESS_MAX = 1.0f

    /** 返回是否实际执行了迁移（幂等）。 */
    @Synchronized
    fun migrateIfNeeded(store: PrefsStore): Boolean {
        val storedVersion = store.getInt(KEY_PREFS_VERSION, 0)
        if (storedVersion >= PREFS_VERSION_CURRENT) return false
        // 1) 一次性重置（无论此前是否存在键；语言 CM_AppLanguage 永不重置）
        store.putFloat(KEY_SCREEN_BRIGHTNESS, DEFAULT_SCREEN_BRIGHTNESS)
        store.putFloat(KEY_MONITOR_VOLUME, DEFAULT_MONITOR_VOLUME)
        store.putBoolean(KEY_AUDIO_MUTED, DEFAULT_AUDIO_MUTED)
        store.putBoolean(KEY_SCREEN_BRIGHTNESS_RESET_ONCE, true)
        // 2) Android 无 iPad 旧上次相机字典/旧键，跳过
        // 3) 新渲染键缺省走 RenderConfig 默认（safeArea 16/9/90、matte 0.5、peakingMix 1.0、辅助开关 false）
        // 4) 版本号最后写入（崩溃可幂等重做）
        store.putInt(KEY_PREFS_VERSION, PREFS_VERSION_CURRENT)
        store.commit()
        return true
    }

    /** 亮度归一化：< 0（含 NaN）→ 跟随系统 -1f；否则 clamp 0.05..1.0（契约 P1-2）。 */
    fun normalizeScreenBrightness(value: Float): Float =
        if (value.isNaN() || value < 0f) DEFAULT_SCREEN_BRIGHTNESS
        else value.coerceIn(SCREEN_BRIGHTNESS_MIN, SCREEN_BRIGHTNESS_MAX)
}
