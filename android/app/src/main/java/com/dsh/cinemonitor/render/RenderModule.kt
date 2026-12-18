package com.dsh.cinemonitor.render

/**
 * 渲染模块工厂（唯一装配点）。
 * 已切换为真实 GLES 3.0 实现 [GlesMonitorRenderer]；[StubMonitorRenderer] 保留为无 EGL 的参考实现。
 */
object RenderModule {
    fun createRenderer(listener: MonitorRenderer.Listener? = null): MonitorRenderer =
        GlesMonitorRenderer(listener)
}
