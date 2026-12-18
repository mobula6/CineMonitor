package com.dsh.cinemonitor.ui

import android.view.Surface
import com.dsh.cinemonitor.protocol.PreviewProfile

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
 * 布局基线（MatePad 10.4 横屏 1000×600dp @2x；iPad 常量来自 CMTheme.h：顶栏 28+76=104dp，底栏 104dp，
 * 右轨 88dp，快捷设置面板 368×418dp）：
 * - 顶栏 104dp + 底栏 104dp → 中部视口区高 392dp；无右轨时 16:9 画面 696×392dp 居中；
 * - 右轨展开 88dp 时按 iPad `viewDidLayoutSubviews` 算法仍为 696×392dp 居中（不是按宽等比缩小）；
 * - iOS 18pt 底部防误触带在 Android 可省略或减为 8dp；需处理手势导航/刘海 safe insets。
 */
interface MonitorUi {

    interface Listener {
        fun onUiAction(action: UiAction)

        /** 视频输出 Surface 变化；`surface == null` 表示销毁。主线程。 */
        fun onVideoSurfaceChanged(surface: Surface?, widthPx: Int, heightPx: Int)
    }

    /** 创建并绑定根视图（activity.setContentView）。Activity onCreate 调用一次。 */
    fun attach()

    /** 推送最新完整状态（主线程；App 保证合并高频更新，≥1Hz 必刷）。 */
    fun render(state: MonitorUiState)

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

    /** 预览档位切换完成（成功/回滚失败），UI 据此更新高亮或弹提示。 */
    fun notifyPreviewSwitchCompleted(profile: PreviewProfile, success: Boolean, reason: String?)

    /** 示波器直方图数据（1024 桶，见 [com.dsh.cinemonitor.render.HistogramData]）；主线程 ≤30Hz。 */
    fun updateHistogram(bins: IntArray)

    /** 示波器亮度波形数据（256×128 密度网格）；主线程 ≤30Hz。 */
    fun updateWaveform(grid: IntArray)

    /** Activity onDestroy 时解绑（不负责断连；会话生命周期由 App 管理）。 */
    fun release()
}
