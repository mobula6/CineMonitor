package com.dsh.cinemonitor.app

import android.app.Application
import android.os.Build
import com.dsh.cinemonitor.BuildConfig
import com.dsh.cinemonitor.diag.CrashReporter

/**
 * 应用入口：
 * 1. 安装 [AppGraph]（进程级 DI）并预热进程级 [SessionController]（构造协议/媒体/渲染/发现线程）；
 * 2. 安装 [CrashReporter] 未捕获异常捕获（落盘 `filesDir/diagnostics/crash-*.txt` + 诊断日志，随后交还系统默认处理）；
 * 3. 注册 JVM shutdown hook（对齐 iPad `AppDelegate` SIGTERM 处理）：退出前尽力执行
 *    [SessionController.shutdownCleanlyForProcessExit]（`protocol.disconnect(clean=true)` → DisconnectEvent→150ms→关 DC→
 *    100ms→关 PC → 释放 GPU/媒体/协议）。注意：Android 上 `am force-stop` / `kill -9` 无法拦截，系统强杀时
 *    相机端可能残留单控制器占用，需用户在相机端重新开关 Remote Camera（与 iPad 版 2.4 限制同类）；
 * 4. `onTrimMemory` 转发给 [SessionController]（后台/低内存释放瞬态 GPU 资源，保留会话与前台服务）。
 */
class CineMonitorApp : Application() {

    override fun onCreate() {
        super.onCreate()
        val graph = AppGraph.install(this)
        CrashReporter.install(this, graph.diagnostics)
        val session = SessionController.get(this)
        session.logAppEvent(
            "App",
            "CineMonitor v${BuildConfig.VERSION_NAME} process start (debug=${BuildConfig.DEBUG}, " +
                "Android ${Build.VERSION.RELEASE}, ${Build.MODEL ?: "unknown"}, sdk=${Build.VERSION.SDK_INT})",
        )
        installShutdownHook(session)
    }

    private fun installShutdownHook(session: SessionController) {
        try {
            Runtime.getRuntime().addShutdownHook(
                Thread({
                    try {
                        session.shutdownCleanlyForProcessExit()
                    } catch (_: Throwable) {
                    }
                }, "cm-shutdown"),
            )
        } catch (t: Throwable) {
            session.logAppEvent("App", "shutdown hook install failed: ${t.message}")
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        try {
            SessionController.get(this).onTrimMemory(level)
        } catch (_: Throwable) {
        }
    }
}
