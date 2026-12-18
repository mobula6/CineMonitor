package com.dsh.cinemonitor.app

import android.content.Intent
import com.dsh.cinemonitor.BuildConfig

/**
 * Debug-only Intent extras（替代 iOS `CM_REC_DIAG` / `CM_DEBUG_*` 环境变量）。
 *
 * **仅 `BuildConfig.DEBUG` 生效**：release 构建中 [parse] 恒返回 null，所有 extra 被忽略。
 * 示例：
 * ```
 * adb shell am start -n com.dsh.cinemonitor/.app.MonitorActivity \
 *   --ez cm_rec_diag true \
 *   --es cm_debug_host 192.168.1.50 --ei cm_debug_port 2222 --es cm_debug_pin 123456
 * ```
 * `cm_debug_pin` 仅存在于 Intent 参数，不写入诊断日志、不落盘（[SessionController] 直接传给协议层）。
 */
data class DebugOptions(
    /** 对应 `CM_REC_DIAG=1`：打开媒体诊断计数 + 1Hz `[PERF]/[DIAG]` 落盘 `filesDir/cinemonitor_perf.log`。 */
    val recDiag: Boolean = false,
    /** 对应 `CM_DEBUG_HOST` / `CM_DEBUG_PORT` / `CM_DEBUG_PIN`：启动即自动连接（跳过发现/自动连接/连接页）。 */
    val debugHost: String? = null,
    val debugPort: Int = 2222,
    val debugPin: String? = null,
    /** H.265 重排槽/等待窗口（对应 `CM_REORDER_SLOTS` / `CM_REORDER_MS`，调用 nativeSetDebugConfig）。 */
    val reorderSlots: Int? = null,
    val reorderMs: Int? = null,
    /** 对应 `CM_DEBUG_VERIFY_LENS_ZOOM=1`：连接后自动跑镜头/变焦验证序列并写日志。 */
    val verifyLensZoom: Boolean = false,
    /** 对应 `CM_DEBUG_VERIFY_V042=1`：连接后自动跑 v0.4.4 档位/快门/帧率验证序列并写日志。 */
    val verifyV042: Boolean = false,
    /** 对应 `CM_DEBUG_RECORD_DIAG=1`：进入 PREVIEWING 后自动执行录制 25s 安全停录诊断序列。 */
    val recordDiag: Boolean = false,
    /** 调试：立即触发系统运行时权限申请流程（在 API 29 设备上验证权限回调链路）。 */
    val requestPermissions: Boolean = false,
    /** 调试：不经相机直接启动前台服务，用于验证通知/保活/断开入口。 */
    val fgService: Boolean = false,
    /** 调试：主动抛出未捕获异常，用于验证 [com.dsh.cinemonitor.diag.CrashReporter] 落盘。 */
    val crash: Boolean = false,
    /** 调试：600ms 后调用 `Runtime.exit(0)`（见 `SessionController.kt:356-360`），用于验证 JVM shutdown hook 的优雅退场路径（[SessionController.shutdownCleanlyForProcessExit]）。 */
    val exit: Boolean = false,
) {
    val hasDebugConnect: Boolean get() = !debugHost.isNullOrBlank() && !debugPin.isNullOrBlank()

    companion object {
        const val EXTRA_REC_DIAG = "cm_rec_diag"
        const val EXTRA_DEBUG_HOST = "cm_debug_host"
        const val EXTRA_DEBUG_PORT = "cm_debug_port"
        const val EXTRA_DEBUG_PIN = "cm_debug_pin"
        const val EXTRA_REORDER_SLOTS = "cm_reorder_slots"
        const val EXTRA_REORDER_MS = "cm_reorder_ms"
        const val EXTRA_VERIFY_LENS_ZOOM = "cm_debug_verify_lens_zoom"
        const val EXTRA_VERIFY_V042 = "cm_debug_verify_v042"
        const val EXTRA_RECORD_DIAG = "cm_debug_record_diag"
        const val EXTRA_REQUEST_PERMISSIONS = "cm_debug_request_permissions"
        const val EXTRA_FG_SERVICE = "cm_debug_fg_service"
        const val EXTRA_CRASH = "cm_debug_crash"
        const val EXTRA_EXIT = "cm_debug_exit"

        /** release 始终返回 null；debug 下无相关 extra 返回 null。 */
        fun parse(intent: Intent?): DebugOptions? {
            if (!BuildConfig.DEBUG || intent == null) return null
            val host = intent.getStringExtra(EXTRA_DEBUG_HOST)?.trim()?.takeIf { it.isNotEmpty() }
            val pin = intent.getStringExtra(EXTRA_DEBUG_PIN)?.takeIf { it.isNotEmpty() }
            val portRaw = intent.getIntExtra(EXTRA_DEBUG_PORT, 2222)
            val slots = if (intent.hasExtra(EXTRA_REORDER_SLOTS)) intent.getIntExtra(EXTRA_REORDER_SLOTS, 0) else 0
            val ms = if (intent.hasExtra(EXTRA_REORDER_MS)) intent.getIntExtra(EXTRA_REORDER_MS, 0) else 0
            val opts = DebugOptions(
                recDiag = intent.getBooleanExtra(EXTRA_REC_DIAG, false),
                debugHost = host,
                debugPort = if (portRaw in 1..65535) portRaw else 2222,
                debugPin = pin,
                reorderSlots = slots.takeIf { it > 0 },
                reorderMs = ms.takeIf { it > 0 },
                verifyLensZoom = intent.getBooleanExtra(EXTRA_VERIFY_LENS_ZOOM, false),
                verifyV042 = intent.getBooleanExtra(EXTRA_VERIFY_V042, false),
                recordDiag = intent.getBooleanExtra(EXTRA_RECORD_DIAG, false),
                requestPermissions = intent.getBooleanExtra(EXTRA_REQUEST_PERMISSIONS, false),
                fgService = intent.getBooleanExtra(EXTRA_FG_SERVICE, false),
                crash = intent.getBooleanExtra(EXTRA_CRASH, false),
                exit = intent.getBooleanExtra(EXTRA_EXIT, false),
            )
            return if (opts == DebugOptions()) null else opts
        }
    }
}
