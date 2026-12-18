package com.dsh.cinemonitor.render

import android.view.Surface

/**
 * 可选扩展能力：OES 外部纹理（SurfaceTexture / MediaCodec 直出 Surface）零拷贝输入路径。
 *
 * 由 [GlesMonitorRenderer] 实现，不属于冻结的 [MonitorRenderer] 契约，媒体/集成层可按需
 * `renderer as? OesVideoInput` 使用：
 *
 * ```kotlin
 * val surface = (renderer as? OesVideoInput)?.createVideoSurface(1920, 1080)
 * mediaCodec.configure(..., surface, ...)   // 解码输出直连 GPU，不经 CPU 拷帧
 * (renderer as? OesVideoInput)?.updateExternalVideoSize(1920, 1080)
 * ```
 *
 * 注意：
 * - 主路径仍为 `VideoFrameSink.onVideoFrame`（YUV420_PLANAR / NV12 / NV21 平面纹理，零 CPU 色彩转换）；
 * - OES 路径由驱动在采样时完成 YUV→RGB，支持全部监看辅助与示波器以外的功能；
 *   **OES 源当前不产出直方图/波形数据**（无 CPU 可读的 Y 平面，见《接口-渲染.md》差异记录）；
 * - OES 帧到达顺序与 `VideoFrame` 共用同一渲染线程，最后一次到达的源生效；两者不要混用。
 */
interface OesVideoInput {

    /**
     * 在渲染线程创建 OES 纹理 + `SurfaceTexture` 并返回可交给 `MediaCodec.setOutputSurface` 的
     * [Surface]。失败（渲染器未就绪/已释放）返回 null。主线程/任意线程可调用（内部同步等待 ≤800ms）。
     * @param widthHint/heightHint > 0 时设置 SurfaceTexture 默认缓冲尺寸与视频可见尺寸
     */
    fun createVideoSurface(widthHint: Int = 0, heightHint: Int = 0): Surface?

    /** 更新外部 OES 视频流的可见宽高（用于等比适配、画幅遮罩与峰值 texel 步长）。 */
    fun updateExternalVideoSize(width: Int, height: Int)

    /** 释放 OES 纹理与 SurfaceTexture（切回 VideoFrame 路径或退出时调用）。 */
    fun releaseVideoSurface()
}
