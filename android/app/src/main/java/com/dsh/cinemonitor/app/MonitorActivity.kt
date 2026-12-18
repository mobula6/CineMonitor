package com.dsh.cinemonitor.app

import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.Surface
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import com.dsh.cinemonitor.BuildConfig
import com.dsh.cinemonitor.protocol.SessionState
import com.dsh.cinemonitor.ui.LutPickerBridge
import com.dsh.cinemonitor.ui.MonitorUi
import com.dsh.cinemonitor.ui.UiAction
import com.dsh.cinemonitor.ui.UiModule

/**
 * 唯一 Activity（Launcher，Manifest 锁定 `sensorLandscape`，沉浸式全屏）。
 *
 * 职责（不直接持有协议/媒体/渲染对象，一切经 [SessionController]）：
 * - 创建 [MonitorUi]（[UiModule.create]）并绑定到进程级 [SessionController]；
 * - 生命周期：`onStart → session.onHostStart()`（恢复渲染）；`onStop → session.onHostStop()`（释放 EGL 瞬态 GPU）；
 *   `onTrimMemory → session.onTrimMemory()`；`onDestroy → detachUi + ui.release()`（会话仍由前台服务保活）；
 * - 屏幕常亮：仅会话处于 `CONNECTED/PREVIEWING` 时设置 `FLAG_KEEP_SCREEN_ON`，其余状态清除（对齐 iPad 仅监看期不熄屏）；
 * - 亮度：把 `settings.screenBrightness`（-1 跟随系统 / 0..1）应用到 `window.attributes.screenBrightness`（UI 亦同步应用）；
 * - 音量键：`VOLUME_UP/DOWN` 调节独立监听音量（0..1，步进 [VOLUME_KEY_STEP]），`VOLUME_MUTE` 切换静音；
 * - 运行时权限：API 33+ 申请 `POST_NOTIFICATIONS`（前台服务通知）；API 31+ 首次需要定位时申请 `ACCESS_FINE_LOCATION`
 *   （Android 10/API 29 上 NSD/mDNS 组播与 `localWifiIp()` 不需要运行时定位权限，故不弹窗；debug extra 可强制触发验证流程）；
 * - SAF LUT 结果转发：[onActivityResult] → [LutPickerBridge.onActivityResult]（`.cube` 导入闭环）；
 * - 外部 Intent：通知「断开」`action=com.dsh.cinemonitor.action.DISCONNECT` → [UiAction.RequestDisconnect]；
 *   debug-only extras 见 [DebugOptions]（`cm_rec_diag`、`cm_debug_host/pin/port` 等；release 构建全部忽略）。
 */
class MonitorActivity : Activity(), MonitorUi.Listener {

    private lateinit var session: SessionController
    private var ui: MonitorUi? = null
    private var permissionsRequested = false

    private val sessionStateListener: (SessionState) -> Unit = { state ->
        updateKeepScreenOn(state)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(null)
        applyImmersiveFullscreen()

        session = SessionController.get(application)
        session.addSessionStateListener(sessionStateListener)

        val debug = DebugOptions.parse(intent)
        if (debug != null) {
            session.applyDebugOptions(debug)
        }

        val created = UiModule.create(this, this)
        ui = created
        session.attachUi(created)
        updateKeepScreenOn(session.currentSessionState)
        applyConfiguredBrightness()
        handleExternalIntent(intent)
        requestRuntimePermissions(force = debug?.requestPermissions == true)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val debug = DebugOptions.parse(intent)
        if (debug != null) session.applyDebugOptions(debug)
        handleExternalIntent(intent)
    }

    private fun handleExternalIntent(intent: Intent?) {
        if (intent == null) return
        if (intent.action == ACTION_DISCONNECT) {
            session.logAppEvent("App", "external DISCONNECT intent")
            session.onUiAction(UiAction.RequestDisconnect)
            intent.action = null
        }
        if (BuildConfig.DEBUG && intent.getBooleanExtra(EXTRA_REC_DIAG, false)) {
            session.setMediaDiagEnabled(true)
        }
    }

    // =====================================================================
    // 生命周期
    // =====================================================================

    override fun onStart() {
        super.onStart()
        session.onHostStart()
        updateKeepScreenOn(session.currentSessionState)
        applyConfiguredBrightness()
    }

    override fun onResume() {
        super.onResume()
        applyImmersiveFullscreen()
        updateKeepScreenOn(session.currentSessionState)
        applyConfiguredBrightness()
    }

    override fun onStop() {
        session.onHostStop()
        super.onStop()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        session.onTrimMemory(level)
    }

    override fun onDestroy() {
        session.removeSessionStateListener(sessionStateListener)
        ui?.let {
            session.detachUi(it)
            it.release()
        }
        ui = null
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyImmersiveFullscreen()
    }

    // =====================================================================
    // 硬件按键：音量键 → 独立监听音量（对齐 iPad 监看监听音量，不改系统媒体音量）
    // =====================================================================

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        return when (keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP -> {
                session.adjustMonitorVolume(VOLUME_KEY_STEP)
                true
            }
            KeyEvent.KEYCODE_VOLUME_DOWN -> {
                session.adjustMonitorVolume(-VOLUME_KEY_STEP)
                true
            }
            KeyEvent.KEYCODE_VOLUME_MUTE -> {
                session.toggleAudioMuted()
                true
            }
            else -> super.onKeyDown(keyCode, event)
        }
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN ||
            keyCode == KeyEvent.KEYCODE_VOLUME_MUTE
        ) {
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    // =====================================================================
    // 窗口特性
    // =====================================================================

    /**
     * 仅连接监看期间保持屏幕常亮（CONNECTED / PREVIEWING）。
     * 注意：界面层 `activity_monitor.xml` 根视图带 `android:keepScreenOn="true"`（且 `MonitorUiImpl.attach()`
     * 无条件 `addFlags(FLAG_KEEP_SCREEN_ON)`）；Android 上 View.keepScreenOn 会重新把标志加回窗口，
     * 因此集成层在此同时清/设窗口标志与根视图 keepScreenOn，确保未连接时不阻止熄屏。
     */
    private fun updateKeepScreenOn(state: SessionState) {
        val keep = state == SessionState.CONNECTED || state == SessionState.PREVIEWING
        try {
            if (keep) {
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            } else {
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        } catch (_: Throwable) {
        }
        try {
            val content = findViewById<android.view.ViewGroup>(android.R.id.content)
            val root = content?.getChildAt(0)
            if (root != null && root.keepScreenOn != keep) root.keepScreenOn = keep
        } catch (_: Throwable) {
        }
    }

    private fun applyConfiguredBrightness() {
        try {
            val value = session.graph.settings.screenBrightness
            val attrs = window.attributes
            val next = if (value < 0f) {
                WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
            } else {
                value.coerceIn(0f, 1f)
            }
            if (attrs.screenBrightness != next) {
                attrs.screenBrightness = next
                window.attributes = attrs
            }
        } catch (_: Throwable) {
        }
    }

    // =====================================================================
    // 运行时权限
    // =====================================================================

    private fun requestRuntimePermissions(force: Boolean) {
        if (permissionsRequested && !force) return
        val missing = ArrayList<String>()
        val needLocation = force || Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
        val needNotification = force || Build.VERSION.SDK_INT >= 33
        if (needLocation && checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            missing.add(android.Manifest.permission.ACCESS_FINE_LOCATION)
        }
        if (needNotification && Build.VERSION.SDK_INT >= 33) {
            val perm = "android.permission.POST_NOTIFICATIONS"
            if (checkSelfPermission(perm) != PackageManager.PERMISSION_GRANTED) missing.add(perm)
        }
        if (missing.isEmpty()) return
        permissionsRequested = true
        session.logAppEvent("Perm", "requesting runtime permissions: ${missing.joinToString(",")} (force=$force)")
        try {
            requestPermissions(missing.toTypedArray(), REQUEST_PERMISSIONS)
        } catch (t: Throwable) {
            session.logAppEvent("Perm", "requestPermissions failed: ${t.message}")
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_PERMISSIONS) return
        val summary = permissions.indices.joinToString(", ") { i ->
            val g = grantResults.getOrNull(i) == PackageManager.PERMISSION_GRANTED
            "${permissions[i].substringAfterLast('.')}=${if (g) "granted" else "denied"}"
        }
        session.logAppEvent("Perm", "runtime permission result: $summary")
    }

    // =====================================================================
    // SAF .cube LUT 选择结果转发（界面层 LutPickerBridge）
    // =====================================================================

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (LutPickerBridge.onActivityResult(requestCode, resultCode, data)) return
        super.onActivityResult(requestCode, resultCode, data)
    }

    // =====================================================================
    // MonitorUi.Listener（主线程）
    // =====================================================================

    override fun onUiAction(action: UiAction) {
        session.onUiAction(action)
    }

    override fun onVideoSurfaceChanged(surface: Surface?, widthPx: Int, heightPx: Int) {
        session.onVideoSurfaceChanged(surface, widthPx, heightPx)
    }

    private fun applyImmersiveFullscreen() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
            window.insetsController?.let { controller ->
                controller.hide(WindowInsets.Type.systemBars())
                controller.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                )
        }
    }

    companion object {
        const val ACTION_DISCONNECT = "com.dsh.cinemonitor.action.DISCONNECT"
        const val EXTRA_REC_DIAG = DebugOptions.EXTRA_REC_DIAG
        const val REQUEST_PERMISSIONS = 4201
        /** 音量键每按一次调整独立监听音量的步长（20 档）。 */
        const val VOLUME_KEY_STEP = 0.05f
    }
}
