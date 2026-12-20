package com.dsh.cinemonitor.ui

import android.view.Surface
import com.dsh.cinemonitor.protocol.PreviewProfile
import com.dsh.cinemonitor.protocol.WriteFailureInfo

/**
 * 界面层对外契约（实现方：界面工程师；默认占位 [StubMonitorUi]）。
 * 对齐 iPad 版 `CMMonitorViewController` + 12 个自绘 UI 组件（全部纯 Android View/Canvas，不引入 Compose/Material）。
 *
 * 线程模型（冻结）：
 * - [attach] / [render] / [showToast] / [showPinPrompt] / [notify*] / [release]：主线程调用。
 * - [Listener.onUiAction]：主线程调用（手势/点击/滚轮 → UiAction）。
 * - [Listener.onVideoSurfaceChanged]：主线程调用；UI 拥有 SurfaceView，Surface 就绪/变化/销毁时上报，
 *   由 App 转交 [com.dsh.cinemonitor.render.MonitorRenderer.attachSurface] / updateSurfaceSize / detachSurface。
 *
 * 布局基线（MatePad 10.4 横屏 1000×600dp @2x，契约 v2：short 档 88/88 顶底栏，中部 424dp，
 * 16:9 视口 753×424dp 居中）：
 * - 顶栏/底栏高度与参数行几何由基础层 [ParamStripMetrics.preview] 唯一计算；
 * - 参数编辑器覆盖顶栏，开合不改变监看视口矩形。
 */
interface MonitorUi {

    interface Listener {
        fun onUiAction(action: UiAction)

        /** 视频输出 Surface 变化；`surface == null` 表示销毁。主线程。 */
        fun onVideoSurfaceChanged(surface: Surface?, widthPx: Int, heightPx: Int)

        /**
         * 参数写失败（P1-14 / 契约 §4.3 D）：协议层给出结构化失败信息，App 层转交 UI 选择文案并回滚。
         * 旧 `MonitorUi.notifyParameterWriteFailed(reason: String)` 保留兼容。
         */
        fun notifyParameterWriteFailed(info: WriteFailureInfo) {
            notifyParameterWriteFailed(info.reason)
        }

        /** 旧字符串失败回调（保留兼容）。 */
        fun notifyParameterWriteFailed(reason: String) {}
    }

    /** 创建并绑定根视图（activity.setContentView）。Activity onCreate 调用一次。 */
    fun attach()

    /** Activity onStart：HUD 回前台后主动重 attach Surface（EXTRA-1：onHostStop 释放瞬态 GPU 后恢复输出）。 */
    fun onHostStart() {}

    /** Activity onStop：结束进行中的连续变焦/对焦交互（P1-13：onStop 幂等结束交互并提交当前目标）。 */
    fun onHostStop() {}

    /** 推送最新完整状态（主线程；App 保证合并高频更新，≥1Hz 必刷）。 */
    fun render(state: MonitorUiState)

    /**
     * 系统返回键统一入口（契约 P0-1）：先由浮层协调器 `dismissTop()` 消费；纯净模式退出；
     * 返回 true 表示 UI 已消费，false 交回 Activity 语义（录制提示 / 退出确认 / moveTaskToBack）。
     */
    fun handleBack(): Boolean = false

    /** 非阻塞 toast 横幅（isError=true 红色，否则琥珀色）。 */
    fun showToast(message: String, isError: Boolean)

    /** 弹出 PIN 输入弹窗（配对/重新配对/自动连接缺 PIN）；errorMessage 非空时显示红色错误。 */
    fun showPinPrompt(host: String, port: Int, deviceName: String?, errorMessage: String?)

    /** PIN 认证失败（错误 PIN -100，不自动重连）：在 PIN 弹窗内显示错误并停留。 */
    fun notifyPinAuthFailed(message: String?)

    /** 连接失败：显示错误横幅与「重试连接 / 重新配对」入口。 */
    fun notifyConnectionFailed(reason: String, host: String, port: Int, deviceName: String?)

    /** 参数写失败（已回读真实值）：弹 toast 并刷新 HUD（state 已含真实值）。 */
    fun notifyParameterWriteFailed(reason: String)

    /** 参数写失败（结构化信息，P1-14）：按 errorCode 选择 range/readonly/timeout 文案并回滚编辑器。 */
    fun notifyParameterWriteFailed(info: WriteFailureInfo) {
        notifyParameterWriteFailed(info.reason)
    }

    /** 预览档位切换完成（成功/回滚失败），UI 据此更新高亮或弹提示。 */
    fun notifyPreviewSwitchCompleted(profile: PreviewProfile, success: Boolean, reason: String?)

    /** 示波器直方图数据（1024 桶，见 [com.dsh.cinemonitor.render.HistogramData]）；主线程 ≤30Hz。 */
    fun updateHistogram(bins: IntArray)

    /** 示波器亮度波形数据（256×128 密度网格）；主线程 ≤30Hz。 */
    fun updateWaveform(grid: IntArray)

    /** Activity onDestroy 时解绑（不负责断连；会话生命周期由 App 管理）。 */
    fun release()
}
