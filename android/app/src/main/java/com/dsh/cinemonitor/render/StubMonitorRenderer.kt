package com.dsh.cinemonitor.render

import com.dsh.cinemonitor.media.VideoFrame

/**
 * 占位渲染器：不创建 EGL/GL 上下文，不显示视频；收到帧后立即 release，避免媒体层池耗尽。
 * 渲染工程师用真实 GLES 3.0 实现替换 [RenderModule.createRenderer] 的返回即可，无需改动其他模块。
 */
class StubMonitorRenderer(
    override var listener: MonitorRenderer.Listener? = null,
) : MonitorRenderer {

    @Volatile
    override var config: RenderConfig = RenderConfig.DEFAULT

    override val isReady: Boolean get() = false
    override val loadedLutName: String? get() = null

    private var surfaceAttached = false
    private var interactive = false
    private var frames = 0L

    override fun attachSurface(surface: android.view.Surface, widthPx: Int, heightPx: Int) {
        surfaceAttached = true
    }

    override fun updateSurfaceSize(widthPx: Int, heightPx: Int) = Unit

    override fun detachSurface() {
        surfaceAttached = false
    }

    override fun applyConfig(config: RenderConfig) {
        this.config = config
    }

    override fun renderCurrentFrame() {
        frames++
    }

    override fun setInteractive(active: Boolean) {
        interactive = active
    }

    override fun loadCubeLutFile(name: String, file: java.io.File): Boolean {
        listener?.onLutLoadFailed("LUT 渲染未接入（占位渲染器）")
        return false
    }

    override fun clearLut() = Unit

    override fun resetVideoFrame() = Unit

    override fun releaseTransientResources() = Unit

    override fun release() {
        surfaceAttached = false
    }

    override fun stats(): RenderStats =
        RenderStats(lastRenderMs = 0.0, avgRenderMs = 0.0, framesRendered = frames, isReady = isReady)

    /** 媒体/解码线程回调：占位实现直接释放帧所有权。 */
    override fun onVideoFrame(frame: VideoFrame) {
        frame.release()
    }
}
