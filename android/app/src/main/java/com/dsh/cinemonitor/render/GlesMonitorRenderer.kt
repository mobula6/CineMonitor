package com.dsh.cinemonitor.render

import android.content.res.Resources
import android.opengl.EGL14
import android.opengl.GLES30
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.util.Log
import android.view.Surface
import com.dsh.cinemonitor.media.VideoFrame
import com.dsh.cinemonitor.ui.CmMotion
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * GLES 3.0 监看渲染器（对齐 iPad 版 `CMMetalRenderer` + `CMMetalShaders` + `CMRenderConfig`）。
 *
 * 线程模型：
 * - 构造后启动专用渲染线程 `cm-render`（`THREAD_PRIORITY_DISPLAY`），持有 EGL（ES 3.0）上下文；
 *   所有 EGL/GL 调用仅在该线程执行；
 * - `onVideoFrame`（媒体/解码线程）只做「交接最新帧引用 + 唤醒渲染线程」，不阻塞、不做 CPU 拷贝；
 *   旧的未渲染帧立即 `release()`；渲染线程完成上传/示波器计算后在 `finally` 中 `release()`；
 * - 主线程 API（attach/updateSize/detach/config/render/setInteractive/LUT/reset/release）投递到渲染线程；
 * - [Listener] 回调统一投递到主线程；示波器数据 ≤30Hz。
 *
 * 渲染管线：单 Pass 融合片元着色器（YUV→RGB Rec.709 → 3D LUT → luma → 伪色/斑马 → Sobel 峰值 →
 * 画幅遮罩 → 信号丢失压暗/待机彩条）＋ 辅助线叠层 Pass；示波器为界面线程外 CPU 4×4 降采样
 * （精确对齐 Metal compute kernel 的采样点与分桶，见 [ScopeComputer]）。
 */
class GlesMonitorRenderer(initialListener: MonitorRenderer.Listener? = null) :
    MonitorRenderer, OesVideoInput {

    // ------------------------------------------------------------------
    // 主线程可见状态
    // ------------------------------------------------------------------

    override var listener: MonitorRenderer.Listener? = initialListener
        set(value) {
            field = value
            if (Looper.myLooper() == Looper.getMainLooper()) {
                deliverPendingState(value)
            } else {
                mainHandler.post { deliverPendingState(field) }
            }
        }

    @Volatile
    override var config: RenderConfig = RenderConfig.DEFAULT
        private set

    @Volatile
    override var loadedLutName: String? = null
        private set

    @Volatile
    override var isReady: Boolean = false
        private set

    private val mainHandler = Handler(Looper.getMainLooper())
    private val renderThread = HandlerThread("cm-render", Process.THREAD_PRIORITY_DISPLAY).apply { start() }
    private val handler = Handler(renderThread.looper)

    @Volatile
    private var released = false

    /** 主线程在 attachSurface 后置 true、detach/transient 后置 false；onVideoFrame 据此决定是否接收帧。 */
    @Volatile
    private var surfaceRequested = false

    @Volatile
    private var interactive = false

    /**
     * 是否由 GL 叠层绘制辅助线（三分线/中心十字/安全框/画幅框）。
     * 默认 false：接口契约规定辅助线由 UI 自定义 View（iOS `CMScopeOverlayView` 的移植）叠加，
     * 渲染器只负责片元着色器内的画幅遮罩压暗；若 UI 层不绘制，可调用
     * [setGuideOverlayInGl] 启用内置 GL 叠层（几何与颜色对齐 iOS，见 [RenderMath.buildGuideTriangles]）。
     */
    @Volatile
    private var guideOverlayInGl = false

    @Volatile
    private var currentSurface: Surface? = null

    @Volatile
    private var requestedW = 0
    @Volatile
    private var requestedH = 0

    @Volatile
    private var externalVideoWidth = 1920
    @Volatile
    private var externalVideoHeight = 1080

    // 待渲染帧（单槽最新帧优先；解码线程写入，渲染线程取走）
    private val pendingFrame = AtomicReference<VideoFrame?>(null)
    private val renderPending = AtomicBoolean(false)
    private val oesFramePending = AtomicBoolean(false)

    // 主线程状态通知（listener 尚未设置时暂存最近一次状态）
    private var pendingState: Pair<Boolean, String?>? = null

    // 统计（渲染线程写，任意线程读）
    @Volatile
    private var lastRenderMs = 0.0
    @Volatile
    private var avgRenderMs = 0.0
    @Volatile
    private var framesRendered = 0L
    @Volatile
    private var debugLastUploadMs = 0.0
    @Volatile
    private var debugLastDrawMs = 0.0
    @Volatile
    private var debugLastSwapMs = 0.0

    private val density: Float = try {
        Resources.getSystem().displayMetrics.density.coerceAtLeast(1f)
    } catch (_: Throwable) {
        2f
    }

    // ------------------------------------------------------------------
    // 仅渲染线程访问的状态
    // ------------------------------------------------------------------

    private val egl = EglEnv()
    private val scene = GlScene()
    private var sceneInitialized = false
    private var surfaceAttached = false
    private var hasVideo = false
    private var sourceIsOes = false
    private var videoWidth = 0
    private var videoHeight = 0
    private var videoPixelFormat = FrameReader.PIXEL_FORMAT_NV12_RG
    private val oesMatrix = FloatArray(16)
    private var frameCounter = 0
    private var notifiedReady = false
    private var resizeSettleAttempts = 0

    private var activeLut: CubeLut? = null
    private var pendingLut: CubeLut? = null
    private var pendingLutName: String? = null

    private var guidesDirty = true
    private var gAspect: FrameGuideAspect? = null
    private var gThirds = false
    private var gCross = false
    private var gSafe = false
    private var gOverlay = false
    private var gVw = -1f
    private var gVh = -1f
    private var gSafeNum = Int.MIN_VALUE
    private var gSafeDen = Int.MIN_VALUE
    private var gSafePct = Float.NaN
    private var gVideoAspect = -1f

    // P2-2 渲染动效（峰值混合/径向揭示/伪色/斑马淡入淡出；时间轴 token 统一取自 CmMotion）
    private val fxAnimator = RenderFxAnimator(
        RenderFxAnimator.Timing(
            peakMixInMs = CmMotion.MOTION_PEAK_MIX_IN_MS,
            peakMixOutMs = CmMotion.MOTION_PEAK_MIX_OUT_MS,
            revealInMs = CmMotion.MOTION_REVEAL_IN_MS,
            revealOutMs = CmMotion.MOTION_REVEAL_OUT_MS,
            fxFadeInMs = CmMotion.MOTION_FX_FADE_IN_MS,
            fxFadeOutMs = CmMotion.MOTION_FX_FADE_OUT_MS,
        )
    )
    @Volatile
    private var fxState = fxAnimator.state
    private var fxTickScheduled = false
    private val fxTickRunnable = object : Runnable {
        override fun run() {
            fxTickScheduled = false
            if (released || !isReady || !surfaceAttached || !egl.hasWindow || !sceneInitialized) return
            renderNow()
        }
    }

    private var lastScopeNanos = 0L
    private val scopeScratch = ScopeComputer.Scratch()
    private val histWork = IntArray(ScopeComputer.HISTOGRAM_BINS)
    private val waveWork = IntArray(ScopeComputer.WAVEFORM_SIZE)

    private var nextInteractiveTickNanos = 0L

    private val interactiveTick = object : Runnable {
        override fun run() {
            if (released || !interactive || !surfaceAttached || !egl.hasWindow || !isReady) return
            val t0 = System.nanoTime()
            renderNow()
            val t1 = System.nanoTime()
            if (nextInteractiveTickNanos == 0L || t1 - nextInteractiveTickNanos > FRAME_INTERVAL_NANOS) {
                nextInteractiveTickNanos = t1
            }
            nextInteractiveTickNanos += FRAME_INTERVAL_NANOS
            val delayMs = ((nextInteractiveTickNanos - System.nanoTime()) / 1_000_000L).coerceIn(1L, 16L)
            if (interactive && !released && surfaceAttached) handler.postDelayed(this, delayMs)
        }
    }

    init {
        handler.post { ensureInitialized() }
    }

    // ------------------------------------------------------------------
    // MonitorRenderer：Surface 生命周期
    // ------------------------------------------------------------------

    override fun attachSurface(surface: Surface, widthPx: Int, heightPx: Int) {
        if (released) return
        currentSurface = surface
        requestedW = widthPx.coerceAtLeast(1)
        requestedH = heightPx.coerceAtLeast(1)
        surfaceRequested = true
        handler.post { handleAttach() }
    }

    override fun updateSurfaceSize(widthPx: Int, heightPx: Int) {
        if (released) return
        val w = widthPx.coerceAtLeast(1)
        val h = heightPx.coerceAtLeast(1)
        if (requestedW == w && requestedH == h) return
        requestedW = w
        requestedH = h
        handler.post {
            if (released) return@post
            resizeSettleAttempts = 2
            guidesDirty = true
            if (surfaceAttached && egl.hasWindow && isReady) {
                renderNow()
            } else if (surfaceRequested && currentSurface != null) {
                handleAttach()
            }
        }
    }

    override fun detachSurface() {
        surfaceRequested = false
        currentSurface = null
        if (released) return
        handler.post { handleDetach() }
    }

    override fun releaseTransientResources() {
        surfaceRequested = false
        currentSurface = null
        interactive = false
        if (released) return
        handler.post {
            if (released) return@post
            handler.removeCallbacks(interactiveTick)
            handler.removeCallbacks(fxTickRunnable)
            fxTickScheduled = false
            fxAnimator.reset()
            fxState = fxAnimator.state
            releasePendingFrame()
            oesFramePending.set(false)
            if (surfaceAttached) {
                egl.destroyWindow()
                surfaceAttached = false
            }
            if (sceneInitialized) scene.destroyVideoTextures()
            hasVideo = false
            sourceIsOes = false
            videoWidth = 0
            videoHeight = 0
            guideKeyReset()
        }
    }

    // ------------------------------------------------------------------
    // MonitorRenderer：配置 / 重绘 / 交互
    // ------------------------------------------------------------------

    override fun applyConfig(config: RenderConfig) {
        if (released) return
        this.config = config
        scheduleRender()
    }

    override fun renderCurrentFrame() {
        scheduleRender()
    }

    override fun setInteractive(active: Boolean) {
        if (released) return
        if (this.interactive == active) return
        this.interactive = active
        if (active) {
            handler.post {
                nextInteractiveTickNanos = 0L
                if (released || !interactive || !surfaceAttached) return@post
                handler.removeCallbacks(interactiveTick)
                handler.post(interactiveTick)
            }
        } else {
            handler.post { handler.removeCallbacks(interactiveTick) }
        }
    }

    // ------------------------------------------------------------------
    // MonitorRenderer：视频帧（解码线程回调，不阻塞）
    // ------------------------------------------------------------------

    override fun onVideoFrame(frame: VideoFrame) {
        if (released || !isReady || !surfaceRequested) {
            frame.release()
            return
        }
        val prev = pendingFrame.getAndSet(frame)
        if (prev != null && prev !== frame) prev.release()
        scheduleRender()
    }

    // ------------------------------------------------------------------
    // MonitorRenderer：LUT
    // ------------------------------------------------------------------

    override fun loadCubeLutFile(name: String, file: File): Boolean {
        if (released) {
            notifyLutFailed("渲染器已释放")
            return false
        }
        val lut = try {
            CubeLut.parse(file)
        } catch (e: CubeLutException) {
            notifyLutFailed(e.message ?: "无效的 .cube 文件")
            return false
        } catch (t: Throwable) {
            notifyLutFailed("LUT 读取失败：${t.message ?: "未知错误"}")
            return false
        }
        val displayName = displayNameFrom(name, file)
        handler.post {
            if (released) return@post
            pendingLut = lut
            pendingLutName = displayName
            if (isReady && sceneInitialized) uploadPendingLut()
            renderIfAttached()
        }
        return true
    }

    override fun clearLut() {
        if (released) return
        handler.post {
            pendingLut = null
            pendingLutName = null
            activeLut = null
            loadedLutName = null
            if (sceneInitialized) scene.destroyLut()
            renderIfAttached()
        }
    }

    // ------------------------------------------------------------------
    // MonitorRenderer：帧重置 / 释放 / 统计
    // ------------------------------------------------------------------

    override fun resetVideoFrame() {
        if (released) return
        handler.post {
            releasePendingFrame()
            oesFramePending.set(false)
            if (hasVideo) {
                hasVideo = false
                sourceIsOes = false
                videoWidth = 0
                videoHeight = 0
            }
            renderIfAttached()
        }
    }

    override fun release() {
        if (released) return
        released = true
        surfaceRequested = false
        interactive = false
        currentSurface = null
        if (Looper.myLooper() == renderThread.looper) {
            cleanupOnRenderThread()
        } else {
            val latch = CountDownLatch(1)
            val posted = handler.post {
                try {
                    cleanupOnRenderThread()
                } finally {
                    latch.countDown()
                }
            }
            if (posted) latch.await(900, TimeUnit.MILLISECONDS)
        }
        renderThread.quitSafely()
        if (Looper.myLooper() != renderThread.looper) {
            try {
                renderThread.join(400)
            } catch (_: InterruptedException) {
            }
        }
        releasePendingFrame()
        isReady = false
    }

    override fun stats(): RenderStats =
        RenderStats(
            lastRenderMs = lastRenderMs,
            avgRenderMs = avgRenderMs,
            framesRendered = framesRendered,
            isReady = isReady,
        )

    // ------------------------------------------------------------------
    // OesVideoInput（可选零拷贝路径）
    // ------------------------------------------------------------------

    override fun createVideoSurface(widthHint: Int, heightHint: Int): Surface? {
        if (released) return null
        val latch = CountDownLatch(1)
        val result = AtomicReference<Surface?>(null)
        val posted = handler.post {
            try {
                if (!released && ensureInitialized()) {
                    val st = scene.createOes(widthHint, heightHint)
                    if (st != null) {
                        st.setOnFrameAvailableListener { onOesFrameAvailable() }
                        if (widthHint > 0 && heightHint > 0) {
                            externalVideoWidth = widthHint
                            externalVideoHeight = heightHint
                        }
                        result.set(Surface(st))
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "createVideoSurface failed: ${t.message}")
            } finally {
                latch.countDown()
            }
        }
        if (!posted) return null
        latch.await(800, TimeUnit.MILLISECONDS)
        return result.get()
    }

    override fun updateExternalVideoSize(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        externalVideoWidth = width
        externalVideoHeight = height
        if (!released && surfaceRequested) scheduleRender()
    }

    override fun releaseVideoSurface() {
        if (released) return
        handler.post {
            if (released) return@post
            scene.releaseOes()
            oesFramePending.set(false)
            if (sourceIsOes) {
                hasVideo = false
                sourceIsOes = false
            }
            renderIfAttached()
        }
    }

    private fun onOesFrameAvailable() {
        if (released || !surfaceRequested) return
        if (oesFramePending.compareAndSet(false, true)) {
            scheduleRender()
        }
    }

    // ------------------------------------------------------------------
    // 内部：渲染线程初始化 / 销毁
    // ------------------------------------------------------------------

    private fun ensureInitialized(): Boolean {
        if (released) return false
        if (isReady && sceneInitialized) return true
        if (sceneInitialized) {
            scene.destroy()
            sceneInitialized = false
        }
        egl.destroy()
        isReady = false
        val e = egl.init()
        if (e != null) {
            failInit(e)
            return false
        }
        val major = IntArray(1)
        GLES30.glGetIntegerv(GLES30.GL_MAJOR_VERSION, major, 0)
        if (major[0] < 3) {
            egl.destroy()
            failInit("设备不支持 OpenGL ES 3.0（当前 ${major[0]}.x）")
            return false
        }
        val se = scene.init()
        if (se != null) {
            egl.destroy()
            failInit(se)
            return false
        }
        sceneInitialized = true
        isReady = true
        guidesDirty = true
        notifiedReady = true
        notifyState(true, null)
        // 上下文重建后恢复 LUT（内存中保留了解析后的数据）
        if (pendingLut != null) {
            uploadPendingLut()
        } else if (activeLut != null) {
            val lut = activeLut
            activeLut = null
            pendingLut = lut
            pendingLutName = loadedLutName
            uploadPendingLut()
        }
        return true
    }

    private fun failInit(err: String) {
        Log.w(TAG, "init failed: $err")
        notifiedReady = false
        isReady = false
        notifyState(false, err)
    }

    private fun cleanupOnRenderThread() {
        handler.removeCallbacks(interactiveTick)
        handler.removeCallbacks(fxTickRunnable)
        fxTickScheduled = false
        fxAnimator.reset()
        fxState = fxAnimator.state
        releasePendingFrame()
        oesFramePending.set(false)
        if (sceneInitialized) {
            scene.destroy()
            sceneInitialized = false
        }
        egl.destroy()
        surfaceAttached = false
        hasVideo = false
        sourceIsOes = false
        activeLut = null
        pendingLut = null
        pendingLutName = null
        loadedLutName = null
        isReady = false
        notifiedReady = false
    }

    // ------------------------------------------------------------------
    // 内部：Surface 绑定 / 解绑
    // ------------------------------------------------------------------

    private fun handleAttach() {
        if (released) return
        val surf = currentSurface ?: return
        if (!ensureInitialized()) return
        val err = egl.createWindowSurface(surf, requestedW.coerceAtLeast(1), requestedH.coerceAtLeast(1))
        if (err != null) {
            Log.w(TAG, err)
            notifiedReady = false
            notifyState(false, err)
            return
        }
        surfaceAttached = true
        resizeSettleAttempts = 2
        guidesDirty = true
        if (!notifiedReady) {
            notifiedReady = true
            notifyState(true, null)
        }
        if (interactive) {
            handler.removeCallbacks(interactiveTick)
            nextInteractiveTickNanos = 0L
            handler.post(interactiveTick)
        }
        renderNow()
    }

    private fun handleDetach() {
        releasePendingFrame()
        if (surfaceAttached || egl.hasWindow) {
            egl.destroyWindow()
            surfaceAttached = false
        }
    }

    private fun releasePendingFrame() {
        val f = pendingFrame.getAndSet(null)
        if (f != null) f.release()
    }

    private fun renderIfAttached() {
        if (!released && isReady && surfaceAttached && egl.hasWindow && sceneInitialized) {
            renderNow()
        }
    }

    // ------------------------------------------------------------------
    // 内部：调度与渲染
    // ------------------------------------------------------------------

    private fun scheduleRender() {
        if (released) return
        if (!renderPending.compareAndSet(false, true)) return
        val posted = handler.post {
            renderPending.set(false)
            if (released) return@post
            if (surfaceAttached && egl.hasWindow && isReady && sceneInitialized) {
                renderNow()
            } else {
                releasePendingFrame()
            }
        }
        if (!posted) renderPending.set(false)
    }

    private fun renderNow() {
        if (released || !isReady || !surfaceAttached || !egl.hasWindow || !sceneInitialized) return
        val t0 = System.nanoTime()
        val cfg = config
        processPendingFrame(cfg)
        processPendingOes()
        val t1 = System.nanoTime()
        drawScene(cfg, (frameCounter++) and 0xFFFF)
        // P2-2：动效未结束时按 ~16ms 自调度重绘，动画完成后自动停止（无帧冻结时不再空转）
        if (fxState.animating) scheduleFxTick()
        // 统计口径对齐 iOS lastRenderDurationMs：帧上传 + 示波器 + GL 指令提交耗时，
        // 不含 eglSwapBuffers 的垂直同步等待（swapInterval=1 时可能阻塞至下一个 vsync）。
        val t2 = System.nanoTime()
        val submitMs = (t2 - t0) / 1_000_000.0
        val err = egl.swapBuffers()
        val t3 = System.nanoTime()
        if (err != EGL14.EGL_SUCCESS) {
            handleSurfaceError(err)
        } else if (egl.hasWindow &&
            (egl.width != requestedW || egl.height != requestedH) &&
            resizeSettleAttempts > 0
        ) {
            // 首个 swap 后驱动会切到新尺寸 back buffer；补一帧让静态测试图和视频恢复原生分辨率。
            resizeSettleAttempts--
            handler.post { renderIfAttached() }
        }
        debugLastUploadMs = (t1 - t0) / 1_000_000.0
        debugLastDrawMs = (t2 - t1) / 1_000_000.0
        debugLastSwapMs = (t3 - t2) / 1_000_000.0
        lastRenderMs = submitMs
        avgRenderMs = if (avgRenderMs <= 0.001) submitMs else avgRenderMs * 0.90 + submitMs * 0.10
        framesRendered++
    }

    private fun processPendingFrame(cfg: RenderConfig) {
        val frame = pendingFrame.getAndSet(null) ?: return
        try {
            if (frame.width <= 0 || frame.height <= 0) return
            val reader = FrameReader(frame)
            if (!reader.isValid) {
                Log.w(TAG, "invalid VideoFrame (size=${frame.width}x${frame.height}, format=${frame.format})")
                return
            }
            if (scene.uploadFrame(reader)) {
                hasVideo = true
                sourceIsOes = false
                videoWidth = reader.width
                videoHeight = reader.height
                videoPixelFormat = scene.uploadedPixelFormat
                maybeUpdateScopes(reader, cfg)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "frame upload failed: ${t.javaClass.simpleName}: ${t.message}")
        } finally {
            frame.release()
        }
    }

    private fun processPendingOes() {
        if (!oesFramePending.getAndSet(false)) return
        val st = scene.surfaceTexture ?: return
        try {
            st.updateTexImage()
            st.getTransformMatrix(oesMatrix)
            hasVideo = true
            sourceIsOes = true
            videoWidth = externalVideoWidth
            videoHeight = externalVideoHeight
            // OES 源无 CPU 可读平面：不产出直方图/波形（见《接口-渲染.md》差异与限制）
        } catch (t: Throwable) {
            Log.w(TAG, "updateTexImage failed: ${t.message}")
        }
    }

    private fun maybeUpdateScopes(reader: FrameReader, cfg: RenderConfig) {
        val mode = cfg.scopeMode
        if (mode == ScopeMode.OFF) return
        val now = System.nanoTime()
        if (lastScopeNanos != 0L && now - lastScopeNanos < ScopeComputer.MIN_INTERVAL_NANOS) return
        val w = reader.width
        val h = reader.height
        scopeScratch.ensure(w, h)
        when (mode) {
            ScopeMode.HISTOGRAM_LUMA, ScopeMode.HISTOGRAM_RGB -> {
                // 整行 bulk copy 到复用数组后在数组上 4×4 采样（规避逐点 DirectByteBuffer.get JNI 开销）
                reader.copyYTo(scopeScratch.y)
                reader.copyChromaTo(scopeScratch.cb, scopeScratch.cr, scopeScratch.row)
                val bins = ScopeComputer.computeHistogramPlanes(
                    w, h, scopeScratch.y, scopeScratch.cb, scopeScratch.cr, cfg.isFullRangeYuv, histWork,
                )
                val copy = bins.copyOf()
                lastScopeNanos = now
                mainHandler.post {
                    if (!released) listener?.onHistogramUpdated(copy)
                }
            }
            ScopeMode.WAVEFORM_LUMA -> {
                reader.copyYTo(scopeScratch.y)
                val grid = ScopeComputer.computeWaveformPlane(w, h, scopeScratch.y, cfg.isFullRangeYuv, waveWork)
                val copy = grid.copyOf()
                lastScopeNanos = now
                mainHandler.post {
                    if (!released) listener?.onWaveformUpdated(copy)
                }
            }
            else -> {}
        }
    }

    private fun scheduleFxTick() {
        if (fxTickScheduled || released) return
        if (!surfaceAttached || !egl.hasWindow || !isReady || !sceneInitialized) return
        fxTickScheduled = true
        if (!handler.postDelayed(fxTickRunnable, FX_TICK_INTERVAL_MS)) fxTickScheduled = false
    }

    private fun drawScene(cfg: RenderConfig, counter: Int, nowNs: Long = System.nanoTime()) {
        // P2-2：推进渲染动效；关闭中的特性在淡出完成前保持有效 flag，之后才撤销（避免硬切）
        val fx = fxAnimator.update(cfg, nowNs)
        fxState = fx
        val effPeaking = cfg.peakingEnabled || fx.peakingActive
        val effFalseColor = cfg.falseColorEnabled || fx.falseColorActive
        val effZebra = cfg.zebraEnabled || fx.zebraActive
        val effZebraMid = effZebra && (cfg.zebraMidEnabled || fx.zebraMidActive)
        val effCfg = if (effPeaking != cfg.peakingEnabled || effFalseColor != cfg.falseColorEnabled ||
            effZebra != cfg.zebraEnabled || effZebraMid != cfg.zebraMidEnabled
        ) {
            cfg.copy(
                peakingEnabled = effPeaking,
                falseColorEnabled = effFalseColor,
                zebraEnabled = effZebra,
                zebraMidEnabled = effZebraMid,
            )
        } else {
            cfg
        }
        // glViewport 必须与当前 EGL drawable（而非尚在滞后的 Surface 回调尺寸）一致。
        if (egl.width != requestedW || egl.height != requestedH) {
            egl.refreshWindowSize()
        }
        val vw = egl.width.toFloat()
        val vh = egl.height.toFloat()
        val vidW = if (hasVideo) videoWidth.toFloat() else 1920f
        val vidH = if (hasVideo) videoHeight.toFloat() else 1080f
        val uv = RenderMath.buildUvTransform(vidW, vidH, vw, vh, cfg)
        val hasLut = activeLut != null
        val flags = RenderMath.buildFlags(effCfg, hasVideo, hasLut)
        val lutSize = if ((flags and ShaderFlags.LUT) != 0) (activeLut?.size ?: 0).toFloat() else 0f
        val params = MainPassParams(
            uvTransform = uv,
            peakingColor = RenderMath.peakingColorRgb(cfg.peakingColor),
            peakingThreshold = cfg.peakingThreshold,
            zebraHighThreshold = cfg.zebraHighThreshold,
            zebraMidThreshold = cfg.zebraMidThreshold,
            frameMatteOpacity = cfg.frameMatteOpacity.coerceIn(0f, 1f),
            targetAspectRatio = RenderMath.frameGuideRatio(cfg.frameGuideAspect),
            viewportAspectRatio = if (vh > 0f) vw / vh else (16f / 9f),
            peakingMix = fx.peakingMix,
            reveal = fx.reveal,
            falseColorMix = fx.falseColorMix,
            zebraMix = fx.zebraMix,
            lutSize = lutSize,
            flags = flags,
            frameCounter = counter,
            texelX = if (vidW > 0f) 1f / vidW else 0f,
            texelY = if (vidH > 0f) 1f / vidH else 0f,
            pixelFormat = videoPixelFormat,
            viewportW = vw,
            viewportH = vh,
            hasVideo = hasVideo,
            sourceIsOes = hasVideo && sourceIsOes,
            oesMatrix = oesMatrix,
        )
        scene.drawMain(params)
        updateGuidesIfNeeded(effCfg, vw, vh)
        scene.drawGuides(vw, vh)
    }

    private fun guideKeyReset() {
        guidesDirty = true
    }

    private fun updateGuidesIfNeeded(cfg: RenderConfig, vw: Float, vh: Float) {
        val videoAspect = if (hasVideo) {
            RenderMath.effectiveVideoAspect(videoWidth.toFloat(), videoHeight.toFloat(), cfg.rotation)
        } else {
            0f
        }
        if (!guidesDirty &&
            gAspect == cfg.frameGuideAspect &&
            gThirds == cfg.ruleOfThirdsEnabled &&
            gCross == cfg.centerCrossEnabled &&
            gSafe == cfg.safeAreaEnabled &&
            gSafeNum == cfg.safeAreaAspectNum &&
            gSafeDen == cfg.safeAreaAspectDen &&
            gSafePct == cfg.safeAreaWidthPercent &&
            gVideoAspect == videoAspect &&
            gOverlay == guideOverlayInGl &&
            gVw == vw && gVh == vh
        ) {
            return
        }
        guidesDirty = false
        gAspect = cfg.frameGuideAspect
        gThirds = cfg.ruleOfThirdsEnabled
        gCross = cfg.centerCrossEnabled
        gSafe = cfg.safeAreaEnabled
        gSafeNum = cfg.safeAreaAspectNum
        gSafeDen = cfg.safeAreaAspectDen
        gSafePct = cfg.safeAreaWidthPercent
        gVideoAspect = videoAspect
        gOverlay = guideOverlayInGl
        gVw = vw
        gVh = vh
        val tris = if (guideOverlayInGl) {
            RenderMath.buildGuideTriangles(vw, vh, cfg, density, videoAspect)
        } else {
            FloatArray(0)
        }
        scene.updateGuides(tris)
    }

    /**
     * 启用/关闭内置 GL 辅助线叠层（默认关闭，由 UI 自定义 View 绘制以对齐 iPad `CMScopeOverlayView`）。
     * 不属于冻结的 [MonitorRenderer] 契约；集成层按 UI 是否自带辅助线叠层决定是否调用。
     */
    fun setGuideOverlayInGl(enabled: Boolean) {
        if (released || guideOverlayInGl == enabled) return
        guideOverlayInGl = enabled
        handler.post {
            guidesDirty = true
            renderIfAttached()
        }
    }

    /** 调试钩子：查询内置 GL 辅助线叠层开关。 */
    internal fun debugIsGuideOverlayInGl(): Boolean = guideOverlayInGl

    private fun handleSurfaceError(err: Int) {
        val msg = "EGL 交换缓冲失败 (0x${Integer.toHexString(err)})"
        Log.w(TAG, msg)
        notifiedReady = false
        surfaceAttached = false
        handler.removeCallbacks(fxTickRunnable)
        fxTickScheduled = false
        fxAnimator.reset()
        fxState = fxAnimator.state
        isReady = false
        if (sceneInitialized) {
            scene.destroy()
            sceneInitialized = false
        }
        egl.destroy()
        val surf = currentSurface
        if (!released && surfaceRequested && surf != null) {
            if (ensureInitialized()) {
                val e = egl.createWindowSurface(surf, requestedW.coerceAtLeast(1), requestedH.coerceAtLeast(1))
                if (e == null) {
                    surfaceAttached = true
                    guidesDirty = true
                    return
                }
                notifiedReady = false
                notifyState(false, "$msg；重建失败：$e")
            }
        } else {
            notifyState(false, msg)
        }
    }

    // ------------------------------------------------------------------
    // 内部：LUT
    // ------------------------------------------------------------------

    private fun uploadPendingLut() {
        if (!sceneInitialized) return
        val lut = pendingLut ?: return
        val name = pendingLutName
        pendingLut = null
        pendingLutName = null
        if (scene.uploadLut(lut)) {
            activeLut = lut
            loadedLutName = name
        } else {
            notifyLutFailed("LUT 上传 GPU 失败（纹理内存不足或格式不受支持）")
        }
    }

    private fun displayNameFrom(name: String, file: File): String {
        val base = name.substringAfterLast('/').ifBlank { file.name }
        val dot = base.lastIndexOf('.')
        return if (dot > 0) base.substring(0, dot) else base
    }

    private fun notifyLutFailed(message: String) {
        mainHandler.post { listener?.onLutLoadFailed(message) }
    }

    // ------------------------------------------------------------------
    // 内部：主线程状态通知
    // ------------------------------------------------------------------

    private fun notifyState(ready: Boolean, error: String?) {
        mainHandler.post {
            val l = listener
            if (l != null) {
                l.onRendererStateChanged(ready, error)
            } else {
                pendingState = ready to error
            }
        }
    }

    private fun deliverPendingState(l: MonitorRenderer.Listener?) {
        val st = pendingState ?: return
        if (l == null) return
        pendingState = null
        l.onRendererStateChanged(st.first, st.second)
    }

    // ------------------------------------------------------------------
    // 调试/验证钩子（internal，仅供本模块单测/真机探针使用）
    // ------------------------------------------------------------------

    /**
     * 在渲染线程读取待处理帧并重绘当前画面，随后 `glReadPixels` 回读默认帧缓冲（BACK），
     * 以 ARGB_8888（`0xFFRRGGBB`，行 0 = 顶部）形式回调主线程。不调用 `eglSwapBuffers`。
     * 仅用于真机渲染探针验证，业务代码不应调用。
     */
    internal fun debugCaptureFrame(callback: (pixels: IntArray?, width: Int, height: Int) -> Unit) {
        if (released) {
            mainHandler.post { callback(null, 0, 0) }
            return
        }
        handler.post {
            if (released || !isReady || !surfaceAttached || !egl.hasWindow || !sceneInitialized) {
                mainHandler.post { callback(null, 0, 0) }
                return@post
            }
            val cfg = config
            processPendingFrame(cfg)
            processPendingOes()
            drawScene(cfg, (frameCounter++) and 0xFFFF)
            val w = egl.width
            val h = egl.height
            val buf = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
            GLES30.glPixelStorei(GLES30.GL_PACK_ALIGNMENT, 1)
            GLES30.glReadPixels(0, 0, w, h, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, buf)
            val raw = ByteArray(w * h * 4)
            buf.position(0)
            buf.get(raw)
            val pixels = IntArray(w * h)
            for (y in 0 until h) {
                val srcRow = h - 1 - y
                var src = srcRow * w * 4
                var dst = y * w
                for (x in 0 until w) {
                    val r = raw[src].toInt() and 0xFF
                    val g = raw[src + 1].toInt() and 0xFF
                    val b = raw[src + 2].toInt() and 0xFF
                    pixels[dst + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                    src += 4
                }
            }
            mainHandler.post { callback(pixels, w, h) }
        }
    }

    /** 调试钩子：当前是否持有窗口 EGLSurface（验证 release/detach 行为）。 */
    internal fun debugIsSurfaceAttached(): Boolean = surfaceAttached

    /** 调试钩子：最近一帧耗时分解 [lastRenderMs, uploadMs, drawMs, swapMs]。 */
    internal fun debugPerfSnapshot(): DoubleArray =
        doubleArrayOf(lastRenderMs, debugLastUploadMs, debugLastDrawMs, debugLastSwapMs)

    /** 调试钩子：P2-2 当前动效 uniform 快照 [peakingMix, reveal, falseColorMix, zebraMix]。 */
    internal fun debugFxUniforms(): FloatArray =
        floatArrayOf(fxState.peakingMix, fxState.reveal, fxState.falseColorMix, fxState.zebraMix)

    /** 调试钩子：P2-2 动效是否仍在进行（关闭动画完成后 false，渲染器停止自调度）。 */
    internal fun debugFxAnimating(): Boolean = fxState.animating

    /** 调试钩子：在最简纯色着色器下做微基准，返回 [提交 ms/帧, 含 glFinish ms/帧, swap ms/帧]。 */
    internal fun debugBenchmarkSolidQuad(iterations: Int, withSwap: Boolean = false): DoubleArray {
        if (released || !isReady || !sceneInitialized || !egl.hasWindow) return doubleArrayOf(-1.0, -1.0, -1.0)
        val latch = CountDownLatch(1)
        var result = doubleArrayOf(-1.0, -1.0, -1.0)
        handler.post {
            try {
                val swapFn: (() -> Unit)? = if (withSwap) { { egl.swapBuffers() } } else null
                result = scene.debugBenchmarkSolidQuad(egl.width.toFloat(), egl.height.toFloat(), iterations, swapFn)
            } finally {
                latch.countDown()
            }
        }
        latch.await(3, TimeUnit.SECONDS)
        return result
    }

    /**
     * 调试钩子：在当前配置与最近一帧纹理下，不调用 eglSwapBuffers 连续重绘 N 次，
     * 返回 [提交 ms/帧, 含 glFinish ms/帧]（排除 BufferQueue/vsync 节流，反映真实 GPU+CPU 渲染成本）。
     */
    internal fun debugBenchmarkMainPass(iterations: Int): DoubleArray {
        if (released || !isReady || !sceneInitialized || !egl.hasWindow) return doubleArrayOf(-1.0, -1.0)
        val latch = CountDownLatch(1)
        var result = doubleArrayOf(-1.0, -1.0)
        handler.post {
            try {
                val cfg = config
                GLES30.glFinish()
                val t0 = System.nanoTime()
                for (i in 0 until iterations) {
                    drawScene(cfg, (frameCounter++) and 0xFFFF)
                }
                val t1 = System.nanoTime()
                GLES30.glFinish()
                val t2 = System.nanoTime()
                result = doubleArrayOf((t1 - t0) / 1e6 / iterations, (t2 - t0) / 1e6 / iterations)
            } finally {
                latch.countDown()
            }
        }
        latch.await(4, TimeUnit.SECONDS)
        return result
    }

    companion object {
        private const val TAG = "CMRender"
        private const val FRAME_INTERVAL_NANOS = 16_666_667L
        private const val FX_TICK_INTERVAL_MS = 16L
    }
}
