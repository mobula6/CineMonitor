package com.dsh.cinemonitor.settings

import com.dsh.cinemonitor.protocol.PreviewProfile
import com.dsh.cinemonitor.render.FrameGuideAspect
import com.dsh.cinemonitor.render.PeakingColor
import com.dsh.cinemonitor.render.RenderConfig
import com.dsh.cinemonitor.render.VideoRotation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 偏好迁移 / 默认值 JVM 单测（契约 §1.1 / §1.2 / §1.3 / §2.2）。
 * 使用内存 [PrefsStore] 模拟 SharedPreferences 的冷启动与升级路径；不依赖 Android 运行时。
 */
class SettingsMigrationTest {

    private class FakePrefsStore(initial: Map<String, Any> = emptyMap()) : PrefsStore {
        private val map = HashMap<String, Any>(initial)
        var commitCount = 0

        override fun contains(key: String): Boolean = map.containsKey(key)
        override fun getInt(key: String, defaultValue: Int): Int = map[key] as? Int ?: defaultValue
        override fun getFloat(key: String, defaultValue: Float): Float = map[key] as? Float ?: defaultValue
        override fun getBoolean(key: String, defaultValue: Boolean): Boolean = map[key] as? Boolean ?: defaultValue
        override fun getString(key: String, defaultValue: String?): String? = map[key] as? String ?: defaultValue
        override fun putInt(key: String, value: Int) { map[key] = value }
        override fun putFloat(key: String, value: Float) { map[key] = value }
        override fun putBoolean(key: String, value: Boolean) { map[key] = value }
        override fun putString(key: String, value: String?) {
            if (value == null) map.remove(key) else map[key] = value
        }
        override fun remove(key: String) { map.remove(key) }
        override fun commit() { commitCount++ }

        fun raw(key: String): Any? = map[key]
    }

    @Test
    fun freshInstallDefaultsAndMigrationMarker() {
        val store = FakePrefsStore()
        val core = SettingsPrefsCore(store)

        // 全新安装：默认跟随系统亮度 -1、音量 0、静音 true、语言 zh-Hans
        assertEquals(-1f, core.screenBrightness, 0f)
        assertEquals(0f, core.monitorVolume, 0f)
        assertTrue(core.audioMuted)
        assertEquals(AppLanguage.ZH_HANS, core.language)
        assertTrue(core.screenBrightnessResetOnce)
        assertEquals(2, core.prefsVersion)

        // 其余偏好默认
        assertFalse(core.autoConnect)
        assertTrue(core.autoReconnect)
        assertTrue(core.recordSafetyLock)
        assertFalse(core.rightRailExpanded)
        assertEquals(PreviewProfile.AUTO_CAP30, core.previewProfile)
        assertNull(core.lastCamera)

        // 落盘键
        assertEquals(-1f, store.raw("CM_ScreenBrightness"))
        assertEquals(0f, store.raw("CM_MonitorVolume"))
        assertEquals(true, store.raw("CM_AudioMuted"))
        assertEquals(true, store.raw("CM_ScreenBrightnessResetOnce"))
        assertEquals(2, store.raw("CM_PrefsVersion"))
        assertEquals(1, store.commitCount)
    }

    @Test
    fun upgradeFromLegacyResetsBrightnessVolumeMuteAndPreservesLanguageAndOtherKeys() {
        val store = FakePrefsStore(
            mapOf(
                "CM_ScreenBrightness" to 0.24f,
                "CM_MonitorVolume" to 0.7f,
                "CM_AudioMuted" to false,
                "CM_AppLanguage" to 1,
                "CM_AutoConnect" to true,
                "CM_SafeArea" to true,
                "CM_PeakingMix" to 0.5f,
            ),
        )
        val core = SettingsPrefsCore(store)

        assertEquals(-1f, core.screenBrightness, 0f)
        assertEquals(0f, core.monitorVolume, 0f)
        assertTrue(core.audioMuted)
        assertTrue(core.screenBrightnessResetOnce)
        assertEquals(2, core.prefsVersion)
        // 语言升级保留旧选择（1=English）
        assertEquals(AppLanguage.EN, core.language)
        assertEquals(1, store.raw("CM_AppLanguage"))
        // 非重置键保留
        assertTrue(core.autoConnect)
        assertTrue(core.renderConfig.safeAreaEnabled)
        assertEquals(0.5f, core.renderConfig.peakingMix, 0f)

        // 原始键值确实被重置
        assertEquals(-1f, store.raw("CM_ScreenBrightness"))
        assertEquals(0f, store.raw("CM_MonitorVolume"))
        assertEquals(true, store.raw("CM_AudioMuted"))
        assertEquals(true, store.raw("CM_ScreenBrightnessResetOnce"))
        assertEquals(2, store.raw("CM_PrefsVersion"))
    }

    @Test
    fun upgradeFromVersion1Migrates() {
        val store = FakePrefsStore(
            mapOf(
                "CM_PrefsVersion" to 1,
                "CM_ScreenBrightness" to 0.30f,
                "CM_MonitorVolume" to 1.0f,
                "CM_AudioMuted" to false,
                "CM_AppLanguage" to 0,
            ),
        )
        val core = SettingsPrefsCore(store)
        assertEquals(-1f, core.screenBrightness, 0f)
        assertEquals(0f, core.monitorVolume, 0f)
        assertTrue(core.audioMuted)
        assertEquals(2, core.prefsVersion)
        assertEquals(AppLanguage.ZH_HANS, core.language)
    }

    @Test
    fun migrationRunsOnlyOnceAcrossColdStarts() {
        val store = FakePrefsStore(
            mapOf(
                "CM_ScreenBrightness" to 0.24f,
                "CM_MonitorVolume" to 0.7f,
                "CM_AudioMuted" to false,
            ),
        )
        val first = SettingsPrefsCore(store)
        assertEquals(-1f, first.screenBrightness, 0f)
        // 用户在 v2 下重新设置偏好
        first.screenBrightness = 0.40f
        first.monitorVolume = 0.50f
        first.audioMuted = true
        first.language = AppLanguage.EN

        // 冷启动第二次：不得再次重置
        val second = SettingsPrefsCore(store)
        assertEquals(0.40f, second.screenBrightness, 0f)
        assertEquals(0.50f, second.monitorVolume, 0f)
        assertTrue(second.audioMuted)
        assertTrue(second.screenBrightnessResetOnce)
        assertEquals(2, second.prefsVersion)
        assertEquals(AppLanguage.EN, second.language)

        second.screenBrightness = 0.65f
        val third = SettingsPrefsCore(store)
        assertEquals(0.65f, third.screenBrightness, 0f)
        assertEquals(0.50f, third.monitorVolume, 0f)
        assertEquals(AppLanguage.EN, third.language)
    }

    @Test
    fun version2StoreIsNeverResetEvenIfValuesAreLegacy() {
        val store = FakePrefsStore(
            mapOf(
                "CM_PrefsVersion" to 2,
                "CM_ScreenBrightness" to 0.24f,
                "CM_MonitorVolume" to 0.7f,
                "CM_AudioMuted" to false,
                "CM_ScreenBrightnessResetOnce" to false,
            ),
        )
        val core = SettingsPrefsCore(store)
        assertEquals(0.24f, core.screenBrightness, 0f)
        assertEquals(0.7f, core.monitorVolume, 0f)
        assertFalse(core.audioMuted)
        assertFalse(core.screenBrightnessResetOnce)
    }

    @Test
    fun migrateIfNeededIsIdempotent() {
        val store = FakePrefsStore()
        assertTrue(PrefsMigration.migrateIfNeeded(store))
        assertEquals(2, store.raw("CM_PrefsVersion"))
        assertFalse(PrefsMigration.migrateIfNeeded(store))
        assertEquals(1, store.commitCount)
    }

    @Test
    fun volumeAboveZeroAutoUnmutesButZeroDoesNotMute() {
        val store = FakePrefsStore()
        val core = SettingsPrefsCore(store)
        assertTrue(core.audioMuted)

        // 音量为 0 写入不改变静音标志
        core.monitorVolume = 0f
        assertTrue(core.audioMuted)
        assertEquals(0f, core.monitorVolume, 0f)

        // 写入 >0 自动解除静音
        core.monitorVolume = 0.35f
        assertFalse(core.audioMuted)
        assertEquals(0.35f, core.monitorVolume, 0f)
        assertEquals(false, store.raw("CM_AudioMuted"))

        // 手动静音后，再次写入 >0 自动解除
        core.audioMuted = true
        assertTrue(core.audioMuted)
        core.monitorVolume = 1.0f
        assertFalse(core.audioMuted)

        // 调回 0 不自动静音
        core.monitorVolume = 0f
        assertFalse(core.audioMuted)
        assertEquals(0f, core.monitorVolume, 0f)

        // clamp 到 0..1；NaN 归 0
        core.audioMuted = true
        core.monitorVolume = -2f
        assertTrue(core.audioMuted)
        assertEquals(0f, core.monitorVolume, 0f)
        core.monitorVolume = 3f
        assertFalse(core.audioMuted)
        assertEquals(1f, core.monitorVolume, 0f)
    }

    @Test
    fun screenBrightnessNormalizationAndRange() {
        val store = FakePrefsStore()
        val core = SettingsPrefsCore(store)

        core.screenBrightness = -0.5f
        assertEquals(-1f, core.screenBrightness, 0f)
        core.screenBrightness = 0.01f
        assertEquals(0.05f, core.screenBrightness, 0f)
        core.screenBrightness = 1.5f
        assertEquals(1.0f, core.screenBrightness, 0f)
        core.screenBrightness = 0.3f
        assertEquals(0.3f, core.screenBrightness, 0f)
        core.screenBrightness = Float.NaN
        assertEquals(-1f, core.screenBrightness, 0f)
        core.screenBrightness = 0.0f
        assertEquals(0.05f, core.screenBrightness, 0f)
    }

    @Test
    fun renderConfigDefaultsMatchContract() {
        val core = SettingsPrefsCore(FakePrefsStore())
        val c = core.renderConfig
        assertEquals(RenderConfig.DEFAULT, c)
        assertEquals(1.0f, c.peakingMix, 0f)
        assertEquals(16, c.safeAreaAspectNum)
        assertEquals(9, c.safeAreaAspectDen)
        assertEquals(90.0f, c.safeAreaWidthPercent, 0f)
        assertEquals(0.5f, c.frameMatteOpacity, 0f)
        assertFalse(c.safeAreaEnabled)
        assertFalse(c.ruleOfThirdsEnabled)
        assertFalse(c.centerCrossEnabled)
        assertEquals(FrameGuideAspect.NONE, c.frameGuideAspect)
    }

    @Test
    fun renderConfigRoundTripAndSanitization() {
        val store = FakePrefsStore()
        val core = SettingsPrefsCore(store)
        core.renderConfig = RenderConfig(
            peakingEnabled = true,
            peakingColor = PeakingColor.BLUE,
            zebraEnabled = true,
            zebraHighThreshold = 0.85f,
            zebraMidEnabled = true,
            zebraMidThreshold = 0.65f,
            falseColorEnabled = true,
            lutEnabled = true,
            frameGuideAspect = FrameGuideAspect.RATIO_239,
            frameMatteOpacity = 0.75f,
            ruleOfThirdsEnabled = true,
            centerCrossEnabled = true,
            safeAreaEnabled = true,
            peakingMix = 0.5f,
            safeAreaAspectNum = 0,
            safeAreaAspectDen = 1,
            safeAreaWidthPercent = 85f,
            rotation = VideoRotation.ROTATION_90,
            mirrorHorizontal = true,
            flipVertical = true,
        )

        // 新实例（冷启动）读取持久化值
        val r = SettingsPrefsCore(store).renderConfig
        assertTrue(r.peakingEnabled)
        assertEquals(PeakingColor.BLUE, r.peakingColor)
        assertTrue(r.zebraEnabled)
        assertEquals(0.85f, r.zebraHighThreshold, 0f)
        assertTrue(r.zebraMidEnabled)
        assertEquals(0.65f, r.zebraMidThreshold, 0f)
        assertTrue(r.falseColorEnabled)
        assertTrue(r.lutEnabled)
        assertEquals(FrameGuideAspect.RATIO_239, r.frameGuideAspect)
        assertEquals(0.75f, r.frameMatteOpacity, 0f)
        assertTrue(r.ruleOfThirdsEnabled)
        assertTrue(r.centerCrossEnabled)
        assertTrue(r.safeAreaEnabled)
        assertEquals(0.5f, r.peakingMix, 0f)
        assertEquals(0, r.safeAreaAspectNum)
        assertEquals(1, r.safeAreaAspectDen)
        assertEquals(85f, r.safeAreaWidthPercent, 0f)
        assertEquals(VideoRotation.ROTATION_90, r.rotation)
        assertTrue(r.mirrorHorizontal)
        assertTrue(r.flipVertical)
        // 瞬态字段不持久化
        assertEquals(1.0f, r.zoomScale, 0f)
        assertEquals(0f, r.panOffsetX, 0f)
        assertEquals(0f, r.panOffsetY, 0f)

        // 落盘键名
        assertEquals(0.5f, store.raw("CM_PeakingMix"))
        assertEquals(0, store.raw("CM_SafeAreaAspectNum"))
        assertEquals(1, store.raw("CM_SafeAreaAspectDen"))
        assertEquals(85f, store.raw("CM_SafeAreaWidthPercent"))

        // 越界值规整
        core.renderConfig = RenderConfig(
            safeAreaAspectNum = -3,
            safeAreaAspectDen = 0,
            safeAreaWidthPercent = 200f,
            peakingMix = 2f,
            frameMatteOpacity = 0.8f,
        )
        val s = core.renderConfig
        assertEquals(0, s.safeAreaAspectNum)
        assertEquals(1, s.safeAreaAspectDen)
        assertEquals(100f, s.safeAreaWidthPercent, 0f)
        assertEquals(1f, s.peakingMix, 0f)
        assertEquals(0.75f, s.frameMatteOpacity, 0f)
    }

    @Test
    fun lastCameraRoundTripAndClear() {
        val store = FakePrefsStore()
        val core = SettingsPrefsCore(store)
        assertNull(core.lastCamera)
        core.lastCamera = LastCamera("192.0.2.6", 2222, "Xiaomi", "TestCamera")
        val again = SettingsPrefsCore(store).lastCamera
        assertEquals(LastCamera("192.0.2.6", 2222, "Xiaomi", "TestCamera"), again)
        assertEquals("192.0.2.6", store.raw("CM_LastCameraHost"))
        assertEquals(2222, store.raw("CM_LastCameraPort"))
        assertEquals("Xiaomi", store.raw("CM_LastCameraDeviceName"))
        assertEquals("TestCamera", store.raw("CM_LastCameraModelName"))
        core.lastCamera = null
        assertNull(core.lastCamera)
        assertNull(store.raw("CM_LastCameraHost"))
    }

    @Test
    fun snapshotDefaultsMatchContract() {
        val snap = UiSettingsSnapshot()
        assertEquals(0f, snap.monitorVolume, 0f)
        assertTrue(snap.audioMuted)
        assertEquals(-1f, snap.screenBrightness, 0f)
        assertEquals(AppLanguage.ZH_HANS, snap.language)
        assertFalse(snap.autoConnect)
        assertTrue(snap.autoReconnect)
        assertTrue(snap.recordSafetyLock)
        assertEquals(RenderConfig.DEFAULT, snap.renderConfig)
    }
}
