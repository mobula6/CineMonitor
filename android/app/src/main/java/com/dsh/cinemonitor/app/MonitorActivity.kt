package com.dsh.cinemonitor.app

import android.app.Activity
import android.app.AlertDialog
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
import android.widget.Toast
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import com.dsh.cinemonitor.BuildConfig
import com.dsh.cinemonitor.protocol.SessionState
import com.dsh.cinemonitor.protocol.WriteFailureInfo
import com.dsh.cinemonitor.ui.BackGestureHost
import com.dsh.cinemonitor.ui.L10n
import com.dsh.cinemonitor.ui.LutPickerBridge
import com.dsh.cinemonitor.ui.MonitorUi
import com.dsh.cinemonitor.ui.UiAction
import com.dsh.cinemonitor.ui.UiModule
import com.dsh.cinemonitor.ui.attachPressFeedback
import java.util.Locale

/**
 * 唯一 Activity（Launcher，Manifest 锁定 `sensorLandscape`，沉浸式全屏）。
 *
 * 职责（不直接持有协议/媒体/渲染对象，一切经 [SessionController]）：
 * - 创建 [MonitorUi]（[UiModule.create]）并绑定到进程级 [SessionController]；
 * - 生命周期：`onStart → session.onHostStart()`（UI 主动重 attach Surface + 恢复渲染）；`onStop → session.onHostStop()`；
 *   `onTrimMemory → session.onTrimMemory()`；`onDestroy → detachUi + ui.release()`（会话仍由前台服务保活）；
 * - 返回手势（P0-1 / P1-15）：API 33+ 注册 `OnBackInvokedDispatcher`；API<33 覆写 `onBackPressed()`；
 *   两条路径统一 [handleBackGesture]：先 `ui.handleBack()`（浮层/纯净模式消费）→ 录制中提示 → 已连接/连接中确认断开退出 → 未连接最小化；
 * - 亮度由系统管理，不对窗口设置亮度覆盖。
 * - 屏幕常亮唯一 owner（EXTRA-1）：仅会话处于 `CONNECTED/PREVIEWING` 时设置 `FLAG_KEEP_SCREEN_ON` 与根视图 keepScreenOn；
 * - 音量键：`VOLUME_UP/DOWN` 调节独立监听音量（0..1，步进 [VOLUME_KEY_STEP]，>0 自动解除静音），`VOLUME_MUTE` 切换静音；
 * - 运行时权限：API 33+ 申请 `POST_NOTIFICATIONS`；局域网发现不读取位置；
 * - 安全区（P1-15）：API 30+ `WindowInsets.Type.systemBars() or displayCutout()`，API 29 回退 `systemWindowInset*`，记录诊断；
 * - SAF LUT 结果转发：[onActivityResult] → [LutPickerBridge.onActivityResult]（`.cube` 导入闭环）；
 * - 外部 Intent：通知「断开」`action=com.dsh.cinemonitor.action.DISCONNECT` → [UiAction.RequestDisconnect]；
 *   debug-only extras 见 [DebugOptions]（`cm_rec_diag`、`cm_debug_host/pin/port` 等；release 构建全部忽略）。
 */
class MonitorActivity : Activity(), MonitorUi.Listener, BackGestureHost {

    private lateinit var session: SessionController
    private var ui: MonitorUi? = null
    private var permissionsRequested = false
    private var backCallback: Any? = null
    private var backConfirmShowing = false

    private val sessionStateListener: (SessionState) -> Unit = { state ->
        updateKeepScreenOn(state)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(null)

        session = SessionController.get(application)
        session.addSessionStateListener(sessionStateListener)
        setupInsetsListener()

        val debug = DebugOptions.parse(intent)
        if (debug != null) {
            session.applyDebugOptions(debug)
        }

        val created = UiModule.create(this, this)
        ui = created
        session.attachUi(created)
        // 内容视图安装后再应用沉浸式全屏（Android 16 上 DecorView 未安装时 window.insetsController 会 NPE）
        applyImmersiveFullscreen()
        updateKeepScreenOn(session.currentSessionState)
        registerBackCallback()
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
        applyImmersiveFullscreen()
        session.onHostStart()
        updateKeepScreenOn(session.currentSessionState)
    }

    override fun onResume() {
        super.onResume()
        applyImmersiveFullscreen()
        updateKeepScreenOn(session.currentSessionState)
    }

    override fun onStop() {
        ui?.onHostStop()
        session.onHostStop()
        super.onStop()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        session.onTrimMemory(level)
    }

    override fun onDestroy() {
        unregisterBackCallback()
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
        if (hasFocus) {
            applyImmersiveFullscreen()
        }
    }

    // =====================================================================
    // 返回手势（P0-1：API 33+ OnBackInvokedDispatcher；API<33 onBackPressed；统一 handleBackGesture）
    // =====================================================================

    override fun handleBackGesture() {
        if (ui?.handleBack() == true) return
        val state = session.currentSessionState
        if (session.currentCameraState.isRecording) {
            Toast.makeText(this, L10n.string(this, "toast.back_recording"), Toast.LENGTH_SHORT).show()
            return
        }
        if (state == SessionState.CONNECTED || state == SessionState.PREVIEWING ||
            state == SessionState.CONNECTING || state == SessionState.AUTHENTICATING ||
            state == SessionState.NEGOTIATING || state == SessionState.RECONNECTING
        ) {
            showBackConfirmDialog()
            return
        }
        // 未连接：退到后台（不 finish，保留会话与前台服务语义）
        moveTaskToBack(true)
    }

    @Deprecated("API<33 返回键入口；API 33+ 由 OnBackInvokedDispatcher 调用 handleBackGesture")
    override fun onBackPressed() {
        handleBackGesture()
    }

    private fun registerBackCallback() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            try {
                val cb = OnBackInvokedCallback { handleBackGesture() }
                backCallback = cb
                onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, cb)
            } catch (t: Throwable) {
                session.logAppEvent("App", "register OnBackInvokedCallback failed: ${t.message}")
            }
        }
    }

    private fun unregisterBackCallback() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            try {
                (backCallback as? OnBackInvokedCallback)?.let {
                    onBackInvokedDispatcher.unregisterOnBackInvokedCallback(it)
                }
            } catch (_: Throwable) {
            }
        }
        backCallback = null
    }

    private fun showBackConfirmDialog() {
        if (backConfirmShowing || isFinishing) return
        backConfirmShowing = true
        try {
            val dialog = AlertDialog.Builder(this)
                .setTitle(L10n.string(this, "toast.back_confirm_title"))
                .setMessage(L10n.string(this, "toast.back_confirm_msg"))
                .setNegativeButton(L10n.string(this, "common.cancel")) { d, _ -> d.dismiss() }
                .setPositiveButton(L10n.string(this, "common.disconnect_exit")) { d, _ ->
                    d.dismiss()
                    session.onUiAction(UiAction.RequestDisconnect)
                    finish()
                }
                .setOnDismissListener { backConfirmShowing = false }
                .create()
            dialog.show()
            // P1-8：对话框按钮同样使用统一 90/180ms 按压反馈
            try {
                dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.let { attachPressFeedback(it) }
                dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.let { attachPressFeedback(it) }
            } catch (_: Throwable) {
            }
        } catch (t: Throwable) {
            backConfirmShowing = false
            session.logAppEvent("App", "back confirm dialog failed: ${t.message}")
            moveTaskToBack(true)
        }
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
     * 仅连接监看期间保持屏幕常亮（CONNECTED / PREVIEWING）——屏幕常亮唯一 owner（EXTRA-1）：
     * 同时清/设窗口标志与根视图 keepScreenOn（XML 不再声明 keepScreenOn，UI 层不再无条件 addFlags）。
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

    private fun requestRuntimePermissions(force: Boolean) {
        if (permissionsRequested && !force) return
        val missing = ArrayList<String>()
        val needNotification = force || Build.VERSION.SDK_INT >= 33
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

    override fun notifyParameterWriteFailed(info: WriteFailureInfo) {
        // 契约 §4.3 D 兼容入口：保持与协议层失败回调相同的处理路径（写计数/只读标记/回滚 Toast）。
        session.onParameterWriteFailed(info)
    }

    override fun notifyParameterWriteFailed(reason: String) {
        ui?.notifyParameterWriteFailed(reason)
    }

    private fun applyImmersiveFullscreen() {
        try {
            val attrs = window.attributes
            val cutoutMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            else WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            if (attrs.layoutInDisplayCutoutMode != cutoutMode) {
                attrs.layoutInDisplayCutoutMode = cutoutMode
                window.attributes = attrs
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                window.setDecorFitsSystemWindows(false)
                // Android 16 (API 36) 上 PhoneWindow.getInsetsController() 在 DecorView/WindowInsetsController
                // 未就绪时会抛 NPE（实测启动崩溃）；逐级降级并全部 catch，失败不影响启动。
                val controller: WindowInsetsController? = try {
                    window.insetsController
                } catch (_: Throwable) {
                    null
                } ?: try {
                    window.decorView.windowInsetsController
                } catch (_: Throwable) {
                    null
                }
                if (controller != null) {
                    try {
                        controller.hide(WindowInsets.Type.systemBars())
                        controller.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                    } catch (_: Throwable) {
                    }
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
        } catch (t: Throwable) {
            try {
                if (::session.isInitialized) session.logAppEvent("App", "applyImmersiveFullscreen failed: ${t.javaClass.simpleName}: ${t.message}")
            } catch (_: Throwable) {
            }
        }
    }

    /** P1-15：安全区 insets 适配（API 30+ 新 API；API 29 回退 systemWindowInset*），结果记录诊断。 */
    private fun setupInsetsListener() {
        try {
            window.decorView.setOnApplyWindowInsetsListener { _, insets ->
                applySafeAreaInsets(insets)
                insets
            }
        } catch (t: Throwable) {
            session.logAppEvent("Insets", "setOnApplyWindowInsetsListener failed: ${t.message}")
        }
    }

    private fun applySafeAreaInsets(insets: WindowInsets) {
        val l: Int
        val t: Int
        val r: Int
        val b: Int
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val sys = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            l = sys.left
            t = sys.top
            r = sys.right
            b = sys.bottom
        } else {
            @Suppress("DEPRECATION")
            l = insets.systemWindowInsetLeft
            @Suppress("DEPRECATION")
            t = insets.systemWindowInsetTop
            @Suppress("DEPRECATION")
            r = insets.systemWindowInsetRight
            @Suppress("DEPRECATION")
            b = insets.systemWindowInsetBottom
        }
        lastSafeAreaActive = true
        val summary = "$l,$t,$r,$b"
        if (summary != lastInsetsSummary) {
            lastInsetsSummary = summary
            if (::session.isInitialized) {
                val path = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) "WindowInsets.Type(systemBars|displayCutout)" else "systemWindowInsets"
                session.logAppEvent("Insets", "safeArea l,t,r,b=$summary via $path")
            }
        }
        // Edge to edge: keep decoder, overlays and touch coordinates in the
        // same window. Reserving the entire cutout strip creates a black bar.
    }

    companion object {
        const val ACTION_DISCONNECT = "com.dsh.cinemonitor.action.DISCONNECT"
        const val EXTRA_REC_DIAG = DebugOptions.EXTRA_REC_DIAG
        const val REQUEST_PERMISSIONS = 4201
        /** 音量键每按一次调整独立监听音量的步长（20 档）。 */
        const val VOLUME_KEY_STEP = 0.05f

        /** P1-15 诊断：是否收到并处理了安全区 insets。 */
        @Volatile
        var lastSafeAreaActive: Boolean = false

        /** 最近一次安全区 insets（l,t,r,b）。 */
        @Volatile
        var lastInsetsSummary: String = ""
    }
}
