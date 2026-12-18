package com.dsh.cinemonitor.render

import android.view.Surface
import com.dsh.cinemonitor.media.VideoFrameSink
import java.io.File

/**
 * 渲染层对外契约（GLES 3.0；实现方：渲染工程师）。
 *
 * 线程模型：
 * - [attachSurface] / [updateSurfaceSize] / [detachSurface] / [applyConfig] / [renderCurrentFrame] /
 *   [setInteractive] / [loadCubeLutFile] / [clearLut] / [resetVideoFrame] /
 *   [releaseTransientResources] / [release]：主线程调用。实现内部可 post 到专用渲染线程（EGL 上下文线程）。
 * - [onVideoFrame]（继承自 [VideoFrameSink]）：在媒体/解码线程调用，不得阻塞；实现可直接在该线程上传 YUV 纹理
 *   （与 iPad 版 pushYUV420P 同口径），上传完成后必须调用 `frame.release()`。
 * - [Listener] 回调：主线程，示波器数据 ≤30Hz。
 *
 * 与 iPad 版对应：`CineMonitor/Render/CMMetalRenderer.h/.m` + `CMMetalShaders.h`。
 */
interface MonitorRenderer : VideoFrameSink {

    interface Listener {
        /** 直方图数据（1024 桶，见 [HistogramData]）。主线程 ≤30Hz。 */
        fun onHistogramUpdated(bins: IntArray) {}

        /** 亮度波形数据（256×128，见 [WaveformData]）。主线程 ≤30Hz。 */
        fun onWaveformUpdated(grid: IntArray) {}

        /** `.cube` 解析/上传失败（中文原因可直接 toast）。 */
        fun onLutLoadFailed(message: String) {}

        /** EGL 初始化/丢失/恢复状态。 */
        fun onRendererStateChanged(ready: Boolean, error: String?) {}
    }

    var listener: Listener?

    val isReady: Boolean
    val loadedLutName: String?
    val config: RenderConfig

    /**
     * SurfaceView 的 Surface 就绪/变化时调用。实现负责创建 EGLSurface 并开始渲染循环；
     * 同一时刻只应持有一个 Surface。
     */
    fun attachSurface(surface: Surface, widthPx: Int, heightPx: Int)

    /** Surface 尺寸变化（如右轨展开/收起导致视口变化）。 */
    fun updateSurfaceSize(widthPx: Int, heightPx: Int)

    /** Surface 销毁（Activity onStop / SurfaceHolder.surfaceDestroyed）；释放 EGLSurface，保留线程与 LUT/配置。 */
    fun detachSurface()

    /** 更新辅助渲染配置并重绘当前帧。 */
    fun applyConfig(config: RenderConfig)

    /** 用当前配置重绘最近一帧（或待机彩条）。交互缩放/平移时由 App/UI 触发（60Hz 设备用 Choreographer）。 */
    fun renderCurrentFrame()

    /** 手势进行中（缩放/平移/滚轮）时的重绘节奏提示；设备仅 60Hz，实现应节流到 vsync。 */
    fun setInteractive(active: Boolean)

    /**
     * 解析并加载标准 `.cube` 3D LUT（17³ 或 33³）到 GL_TEXTURE_3D。
     * @param name 显示名（例如 "Kodak_2383.cube"）
     * @param file 已复制到应用私有目录的 .cube 文件
     * @return 成功返回 true；失败时通过 [Listener.onLutLoadFailed] 给出原因并返回 false。
     */
    fun loadCubeLutFile(name: String, file: File): Boolean

    /** 卸载当前 3D LUT。 */
    fun clearLut()

    /** 清空最近一帧缓存（断连/切档重协商时调用），之后显示待机彩条或遮罩。 */
    fun resetVideoFrame()

    /** Activity onStop：释放瞬态 GPU 纹理/缓存的帧与 EGLSurface，保留配置与线程（回前台可恢复）。 */
    fun releaseTransientResources()

    /** 进程退出前彻底释放（含渲染线程退出、GL 资源删除）。 */
    fun release()

    fun stats(): RenderStats
}
