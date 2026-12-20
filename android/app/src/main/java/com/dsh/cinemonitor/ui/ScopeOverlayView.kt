package com.dsh.cinemonitor.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import com.dsh.cinemonitor.render.RenderConfig
import com.dsh.cinemonitor.render.RenderMath
import com.dsh.cinemonitor.render.ScopeMode
import com.dsh.cinemonitor.render.VideoRotation
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min

/**
 * 视口叠加层（对齐 iPad `CMScopeOverlayView`）：
 * - 矢量画幅辅助线（2.39/2.00/1.85/9:16 裁切框、三分线、中心十字、90% 安全框）；
 * - 录制中 2dp 红色 Tally 边框；伪色 18dp IRE 图例；焦点缩放 96×54dp PiP + 「监看放大 x.x」徽标；
 * - 可拖拽并四角吸附的 240×124dp 浮动示波器窗口（直方图亮度/RGB 与 256×128 亮度波形磷光网格，对数增益）；
 * - 顶部横幅：「正在切换监看帧率…」/「画面已冻结 · 正在重新连接」；等待相机/正在连接提示；
 * - 长按点测/点按对焦的 56dp 绿色对焦框（0.18s 缩放落定 + 1.2s 后淡出）。
 * 触摸只拦截浮动示波器窗口区域，其余触摸穿透给下层 [ViewportGestureView]。
 */
class ScopeOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private val density = resources.displayMetrics.density
    private val scaledDensity = resources.displayMetrics.scaledDensity

    private var config: RenderConfig = RenderConfig.DEFAULT
    private var switchingFps = false
    private var showFrozen = false
    private var waitingMode = 0 // 0 无; 1 等待相机信号; 2 正在连接
    private var waitingDetail: String? = null

    /**
     * 视频原始尺寸（编码宽高，px）；用于安全框可见区域 AspectFit（契约 §1.4 步骤 1）。
     * 未知（<=0）时可见区域按整个视口处理。
     */
    var videoWidth: Int = 0
        set(value) {
            val v = max(0, value)
            if (field != v) {
                field = v
                invalidate()
            }
        }

    var videoHeight: Int = 0
        set(value) {
            val v = max(0, value)
            if (field != v) {
                field = v
                invalidate()
            }
        }

    /**
     * 纯净模式（P1-9）：为 true 时本视图不绘制任何辅助层（辅助线/安全框/伪色图例/示波器/PiP/Tally/横幅/准星），
     * 且不拦截触摸。A4 同时将视图置 INVISIBLE 并传入 clean 配置副本；本开关作为双保险并便于退出恢复。
     */
    var cleanFeed: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                if (value) {
                    reticleVisible = false
                    reticleFade?.let { handler.removeCallbacks(it) }
                    reticleFade = null
                    reticleScaleAnim?.cancel()
                    reticleAlphaAnim?.cancel()
                }
                invalidate()
            }
        }

    private var scopeGrabScale = 1f
    private var scopeGrabAnim: ValueAnimator? = null

    private val histBins = IntArray(1024)
    private var hasHist = false
    private val wavePixels = IntArray(256 * 128)
    private var waveBitmap: Bitmap? = null
    private var hasWave = false

    private var scopeCustomX = 0f
    private var scopeCustomY = 0f
    private var scopeManuallyPositioned = false
    private var scopeDragStartX = 0f
    private var scopeDragStartY = 0f
    private var scopeOriginX = 0f
    private var scopeOriginY = 0f
    private var scopeSnapAnim: ValueAnimator? = null

    private var reticleX = 0f
    private var reticleY = 0f
    private var reticleAlpha = 0f
    private var reticleScale = 1f
    private var reticleVisible = false
    private val handler = Handler(Looper.getMainLooper())
    private var reticleFade: Runnable? = null
    private var reticleScaleAnim: ValueAnimator? = null
    private var reticleAlphaAnim: ValueAnimator? = null

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.SQUARE
        strokeJoin = Paint.Join.MITER
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
    }
    private val path = Path()
    private val rect = RectF()
    private val histPath = Path()
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)

    // Only the draggable scope uses the lower letterbox. All camera coordinates
    // remain in the original video rectangle, with no change to the GL surface.
    var scopeGutter = 0
    private val scopeW get() = min(dp(if (scopeGutter > 0) 354f else 240f), max(0f, width - dp(28f)))
    private val scopeBottomGap get() = dp(if (scopeGutter > 0) 12f else 56f)
    private val scopeH get() = min(dp(if (scopeGutter >= dp(178f)) 156f else 124f), max(0f, height - scopeBottomGap - dp(12f)))

    private fun dp(v: Float) = v * density
    private fun sp(v: Float) = v * scaledDensity

    /** 更新视频尺寸（A4 在 cameraState 更新时调用；未知传 0）。 */
    fun setVideoSize(width: Int, height: Int) {
        videoWidth = width
        videoHeight = height
    }

    /** 设置纯净模式辅助层抑制开关（P1-9）；退出纯净后恢复绘制（等价直接赋值 [cleanFeed]）。 */
    fun applyCleanFeed(enabled: Boolean) {
        cleanFeed = enabled
    }

    fun applyState(
        renderConfig: RenderConfig,
        switchingPreviewFps: Boolean,
        frozen: Boolean,
        waiting: Int,
        detail: String?,
        videoWidth: Int = this.videoWidth,
        videoHeight: Int = this.videoHeight,
        cleanFeed: Boolean = this.cleanFeed,
    ) {
        var changed = false
        if (config != renderConfig) {
            config = renderConfig
            changed = true
        }
        if (switchingFps != switchingPreviewFps) {
            switchingFps = switchingPreviewFps
            changed = true
        }
        if (showFrozen != frozen) {
            showFrozen = frozen
            changed = true
        }
        if (waitingMode != waiting) {
            waitingMode = waiting
            changed = true
        }
        if (waitingDetail != detail) {
            waitingDetail = detail
            changed = true
        }
        val vw = max(0, videoWidth)
        val vh = max(0, videoHeight)
        if (this.videoWidth != vw) {
            this.videoWidth = vw
            changed = true
        }
        if (this.videoHeight != vh) {
            this.videoHeight = vh
            changed = true
        }
        if (this.cleanFeed != cleanFeed) {
            this.cleanFeed = cleanFeed
            changed = true
        }
        if (changed) invalidate()
    }

    fun updateHistogramBins(bins: IntArray) {
        if (cleanFeed) return
        val n = min(bins.size, histBins.size)
        if (n <= 0) return
        System.arraycopy(bins, 0, histBins, 0, n)
        hasHist = true
        if (config.scopeMode == ScopeMode.HISTOGRAM_LUMA || config.scopeMode == ScopeMode.HISTOGRAM_RGB) {
            invalidate()
        }
    }

    fun updateWaveformGrid(grid: IntArray) {
        if (cleanFeed) return
        if (grid.size < 256 * 128) return
        for (row in 0 until 128) {
            val imgRow = 127 - row
            val srcBase = row * 256
            val dstBase = imgRow * 256
            for (col in 0 until 256) {
                val count = grid[srcBase + col]
                if (count <= 0) {
                    wavePixels[dstBase + col] = 0
                } else {
                    val intensity = min(1f, log2(count.toFloat() + 1f) * 0.24f)
                    val g = (intensity * 255f).toInt().coerceIn(0, 255)
                    val r = (intensity * 130f).toInt().coerceIn(0, 255)
                    val b = (intensity * 210f).toInt().coerceIn(0, 255)
                    val a = (min(1f, intensity + 0.25f) * 255f).toInt().coerceIn(0, 255)
                    wavePixels[dstBase + col] = (a shl 24) or (r shl 16) or (g shl 8) or b
                }
            }
        }
        var bmp = waveBitmap
        if (bmp == null) {
            bmp = Bitmap.createBitmap(256, 128, Bitmap.Config.ARGB_8888)
            waveBitmap = bmp
        }
        bmp.setPixels(wavePixels, 0, 256, 0, 0, 256, 128)
        hasWave = true
        if (config.scopeMode == ScopeMode.WAVEFORM_LUMA) invalidate()
    }

    /** 显示 56dp 对焦/点测框（视口像素坐标）。纯净模式不绘制辅助层。 */
    fun showReticle(xPx: Float, yPx: Float) {
        if (cleanFeed) return
        reticleX = xPx
        reticleY = yPx
        reticleVisible = true
        reticleAlpha = 1f
        reticleScale = 1.25f
        reticleFade?.let { handler.removeCallbacks(it) }
        reticleScaleAnim?.cancel()
        reticleAlphaAnim?.cancel()
        reticleScaleAnim = ValueAnimator.ofFloat(1.25f, 1f).apply {
            duration = 180
            addUpdateListener { reticleScale = it.animatedValue as Float; invalidate() }
            start()
        }
        val fade = Runnable {
            reticleAlphaAnim?.cancel()
            reticleAlphaAnim = ValueAnimator.ofFloat(1f, 0f).apply {
                duration = 250
                addUpdateListener { reticleAlpha = it.animatedValue as Float; invalidate() }
                addListener(object : android.animation.AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: android.animation.Animator) {
                        reticleVisible = false
                        invalidate()
                    }
                })
                start()
            }
        }
        reticleFade = fade
        handler.postDelayed(fade, 1200L)
    }

    fun clearReticle() {
        reticleFade?.let { handler.removeCallbacks(it) }
        reticleFade = null
        reticleVisible = false
        invalidate()
    }

    override fun onDetachedFromWindow() {
        reticleFade?.let { handler.removeCallbacks(it) }
        reticleScaleAnim?.cancel()
        reticleAlphaAnim?.cancel()
        scopeSnapAnim?.cancel()
        scopeGrabAnim?.cancel()
        super.onDetachedFromWindow()
    }

    // ---------------------------------------------------------------- 几何

    private fun currentScopeRect(): RectF {
        val w = scopeW
        val h = scopeH
        return if (!scopeManuallyPositioned) {
            RectF(dp(14f), height - h - scopeBottomGap, dp(14f) + w, height - scopeBottomGap)
        } else {
            val x = scopeCustomX.coerceIn(dp(8f), max(dp(8f), width - w - dp(8f)))
            val y = scopeCustomY.coerceIn(dp(8f), max(dp(8f), height - h - scopeBottomGap))
            RectF(x, y, x + w, y + h)
        }
    }

    /** 拖动抓取反馈（契约 §2.5）：按下 90ms scale→0.97 + 边框高亮；松开 180ms 回弹。 */
    private fun animateScopeGrab(pressed: Boolean) {
        scopeGrabAnim?.cancel()
        val target = if (pressed) CmMotion.PRESS_GRAB_SCALE else 1f
        if (scopeGrabScale == target) return
        scopeGrabAnim = ValueAnimator.ofFloat(scopeGrabScale, target).apply {
            duration = if (pressed) CmMotion.MOTION_PRESS_IN_MS else CmMotion.MOTION_PRESS_OUT_MS
            interpolator = if (pressed) CmMotion.pressInInterpolator() else CmMotion.pressOutInterpolator()
            addUpdateListener {
                scopeGrabScale = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    // ---------------------------------------------------------------- 触摸（仅浮动示波器窗口）

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (cleanFeed) return false
        if (config.scopeMode == ScopeMode.OFF) return false
        val r = currentScopeRect()
        val inside = event.x >= r.left - dp(6f) && event.x <= r.right + dp(6f) &&
            event.y >= r.top - dp(6f) && event.y <= r.bottom + dp(6f)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (!inside) return false
                scopeSnapAnim?.cancel()
                val cur = currentScopeRect()
                scopeOriginX = cur.left
                scopeOriginY = cur.top
                scopeCustomX = cur.left
                scopeCustomY = cur.top
                scopeManuallyPositioned = true
                scopeDragStartX = event.x
                scopeDragStartY = event.y
                animateScopeGrab(true)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val nx = scopeOriginX + (event.x - scopeDragStartX)
                val ny = scopeOriginY + (event.y - scopeDragStartY)
                scopeCustomX = nx.coerceIn(dp(8f), max(dp(8f), width - scopeW - dp(8f)))
                scopeCustomY = ny.coerceIn(dp(8f), max(dp(8f), height - scopeH - scopeBottomGap))
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                animateScopeGrab(false)
                val cx = scopeCustomX + scopeW * 0.5f
                val cy = scopeCustomY + scopeH * 0.5f
                val targetX = if (cx < width * 0.5f) dp(14f) else max(dp(14f), width - scopeW - dp(14f))
                val targetY = if (cy < height * 0.5f) dp(14f) else max(dp(12f), height - scopeH - scopeBottomGap)
                val startX = scopeCustomX
                val startY = scopeCustomY
                scopeSnapAnim?.cancel()
                scopeSnapAnim = ValueAnimator.ofFloat(0f, 1f).apply {
                    duration = 200
                    addUpdateListener {
                        val t = it.animatedValue as Float
                        scopeCustomX = startX + (targetX - startX) * t
                        scopeCustomY = startY + (targetY - startY) * t
                        invalidate()
                    }
                    start()
                }
                return true
            }
        }
        return false
    }

    // ---------------------------------------------------------------- 绘制

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        // P1-9：纯净模式不绘制任何辅助层（辅助线/安全框/示波器/PiP/Tally/横幅/准星）
        if (cleanFeed) return
        val w = width.toFloat()
        val h = (height - scopeGutter).toFloat()
        if (w <= 1f || h <= 1f) return

        drawGuides(canvas, w, h)
        if (config.isRecording) drawTallyBorder(canvas, w, h)
        if (config.falseColorEnabled) drawFalseColorLegend(canvas, h)
        if (config.scopeMode != ScopeMode.OFF) drawScopeWindow(canvas)
        if (config.zoomScale > 1.05f) drawZoomPip(canvas, w)
        drawBanners(canvas, w)
        if (waitingMode != 0) drawWaiting(canvas, w, h)
        if (reticleVisible) drawReticle(canvas)
    }

    /**
     * 辅助线绘制（契约 §1.4 / P1-10 / P1-11，几何唯一来源 [RenderMath]）：
     * - 画幅参考框：1dp 实线 #F2F4F7 alpha 0.55；
     * - 三分线 / 中心十字：1px alpha 0.55；中心十字臂长 14dp（共享常量）；
     * - 安全框：1dp 实线 #F2F4F7 alpha 0.90，基于视频可见区域（AspectFit）经
     *   [RenderMath.aspectFitRect] + [RenderMath.safeAreaRect] 计算（与 GL 叠层 `buildGuideTriangles` 同源）。
     */
    private fun drawGuides(canvas: Canvas, w: Float, h: Float) {
        // 1) 画幅参考框（1dp）
        val frame = RenderMath.frameGuideRect(w, h, config.frameGuideAspect)
        if (frame != null) {
            path.reset()
            path.addRect(frame.left, frame.top, frame.right, frame.bottom, Path.Direction.CW)
            strokePaint.color = CmTheme.withAlpha(0xFFF7FBFD.toInt(), RenderMath.GUIDE_A)
            strokePaint.strokeWidth = dp(1f)
            canvas.drawPath(path, strokePaint)
        }

        // 2) 三分线 + 中心十字（1px）
        path.reset()
        if (config.ruleOfThirdsEnabled) {
            for (i in 1..2) {
                val x = w * i / 3f
                val y = h * i / 3f
                path.moveTo(x, 0f); path.lineTo(x, h)
                path.moveTo(0f, y); path.lineTo(w, y)
            }
        }
        if (config.centerCrossEnabled) {
            val cx = w * 0.5f
            val cy = h * 0.5f
            val arm = dp(RenderConfig.SAFE_AREA_CENTER_CROSS_ARM_DP)
            path.moveTo(cx - arm, cy); path.lineTo(cx + arm, cy)
            path.moveTo(cx, cy - arm); path.lineTo(cx, cy + arm)
        }
        if (!path.isEmpty) {
            strokePaint.color = CmTheme.withAlpha(0xFFF7FBFD.toInt(), RenderMath.GUIDE_A)
            strokePaint.strokeWidth = 1f
            canvas.drawPath(path, strokePaint)
        }

        // 3) 安全框（1dp，alpha 0.90）：基于视频可见区域（非整个视口）
        if (config.safeAreaEnabled) {
            val visible = visibleVideoRect(w, h)
            val safe = RenderMath.safeAreaRect(
                visible,
                config.safeAreaAspectNum,
                config.safeAreaAspectDen,
                config.safeAreaWidthPercent,
            )
            if (safe.right - safe.left > 0.5f && safe.bottom - safe.top > 0.5f) {
                strokePaint.color = CmTheme.withAlpha(0xFFF7FBFD.toInt(), RenderMath.SAFE_AREA_ALPHA)
                strokePaint.strokeWidth = dp(1f)
                canvas.drawRect(safe, strokePaint)
            }
        }
    }

    /** 视频可见矩形（AspectFit contain；尺寸未知时 = 整个视口）。 */
    private fun visibleVideoRect(w: Float, h: Float): RectF {
        val vw = videoWidth.toFloat()
        val vh = videoHeight.toFloat()
        if (vw <= 0f || vh <= 0f) {
            val full = RectF()
            full.set(0f, 0f, w, h)
            return full
        }
        val swap = config.rotation == VideoRotation.ROTATION_90 || config.rotation == VideoRotation.ROTATION_270
        val effW = if (swap) vh else vw
        val effH = if (swap) vw else vh
        val aspect = if (effH > 0f) effW / effH else 0f
        return RenderMath.aspectFitRect(w, h, aspect)
    }

    private fun drawTallyBorder(canvas: Canvas, w: Float, h: Float) {
        strokePaint.color = CmTheme.RECORD_RED
        strokePaint.strokeWidth = dp(2f)
        val inset = dp(1f)
        canvas.drawRect(inset, inset, w - inset, h - inset, strokePaint)
    }

    private fun drawFalseColorLegend(canvas: Canvas, h: Float) {
        val colors = intArrayOf(
            Color.rgb(242, 26, 26),   // 100
            Color.rgb(250, 128, 20),  // 95
            Color.rgb(242, 217, 38),  // 85
            Color.rgb(191, 191, 191), // 70
            Color.rgb(242, 140, 173), // 55 Skin
            Color.rgb(38, 199, 64),   // 42 Mid Gray
            Color.rgb(89, 89, 89),    // 25
            Color.rgb(0, 140, 217),   // 10
            Color.rgb(0, 46, 217),    // 4
            Color.rgb(82, 0, 140),    // 0
        )
        val legH = min(dp(260f), h - dp(40f))
        if (legH <= 1f) return
        val left = dp(8f)
        val top = (h - legH) * 0.5f
        val widthPx = dp(18f)
        fillPaint.color = CmTheme.OVERLAY_BG
        canvas.drawRoundRect(RectF(left, top, left + widthPx, top + legH), dp(2f), dp(2f), fillPaint)
        val segH = legH / colors.size
        for (i in colors.indices) {
            fillPaint.color = colors[i]
            canvas.drawRect(left + dp(2f), top + i * segH + dp(1f), left + widthPx - dp(2f), top + (i + 1) * segH, fillPaint)
        }
    }

    private fun drawScopeWindow(canvas: Canvas) {
        val base = currentScopeRect()
        val r: RectF = if (scopeGrabScale == 1f) {
            base
        } else {
            // 抓取态：仅面板外框以中心缩放（0.97），内容坐标保持稳定
            val cx = base.left + base.width() * 0.5f
            val cy = base.top + base.height() * 0.5f
            val hw = base.width() * 0.5f * scopeGrabScale
            val hh = base.height() * 0.5f * scopeGrabScale
            val scaled = RectF()
            scaled.set(cx - hw, cy - hh, cx + hw, cy + hh)
            scaled
        }
        fillPaint.color = CmTheme.OVERLAY_BG
        canvas.drawRoundRect(r, dp(3f), dp(3f), fillPaint)
        strokePaint.color = if (scopeGrabScale < 0.999f) CmTheme.SELECTED_INK else CmTheme.HAIRLINE
        strokePaint.strokeWidth = dp(1f)
        canvas.drawRoundRect(r, dp(3f), dp(3f), strokePaint)

        val header = when (config.scopeMode) {
            ScopeMode.HISTOGRAM_LUMA -> L10n.string(context, "scope.hist_luma")
            ScopeMode.HISTOGRAM_RGB -> L10n.string(context, "scope.hist_rgb")
            ScopeMode.WAVEFORM_LUMA -> L10n.string(context, "scope.wave_ire")
            else -> "SCOPE"
        }
        textPaint.typeface = CmTheme.sansBold
        textPaint.textSize = sp(10f)
        textPaint.textAlign = Paint.Align.LEFT
        textPaint.color = CmTheme.TEXT_SECONDARY
        canvas.drawText(header, base.left + dp(8f), base.top + dp(15f), textPaint)

        val plot = RectF(base.left + dp(6f), base.top + dp(20f), base.right - dp(6f), base.bottom - dp(6f))
        if (plot.width() <= dp(10f) || plot.height() <= dp(10f)) return

        // 0 / 25 / 50 / 75 / 100 IRE 网格
        strokePaint.color = CmTheme.withAlpha(0xFF5D7684.toInt(), 0.8f)
        strokePaint.strokeWidth = dp(0.5f).coerceAtLeast(1f)
        for (i in 0..4) {
            val y = plot.top + plot.height() * (i / 4f)
            canvas.drawLine(plot.left, y, plot.right, y, strokePaint)
        }

        when (config.scopeMode) {
            ScopeMode.WAVEFORM_LUMA -> {
                val bmp = waveBitmap
                if (hasWave && bmp != null) {
                    canvas.drawBitmap(bmp, null, plot, bitmapPaint)
                }
            }
            ScopeMode.HISTOGRAM_LUMA -> {
                if (hasHist) {
                    drawHistogramChannel(canvas, plot, 768, CmTheme.withAlpha(0xFFF7FBFD.toInt(), 0.82f))
                }
            }
            ScopeMode.HISTOGRAM_RGB -> {
                if (hasHist) {
                    drawHistogramChannel(canvas, plot, 0, Color.argb(166, 242, 56, 56))
                    drawHistogramChannel(canvas, plot, 256, Color.argb(166, 46, 217, 97))
                    drawHistogramChannel(canvas, plot, 512, Color.argb(166, 51, 158, 255))
                }
            }
            else -> Unit
        }
    }

    private fun drawHistogramChannel(canvas: Canvas, plot: RectF, offset: Int, color: Int) {
        var maxVal = 1
        for (i in 2 until 254) {
            val v = histBins[offset + i]
            if (v > maxVal) maxVal = v
        }
        val logMax = log2(maxVal.toDouble() + 1.0)
        histPath.reset()
        histPath.moveTo(plot.left, plot.bottom)
        for (i in 0 until 256) {
            val x = plot.left + (i / 255f) * plot.width()
            val raw = histBins[offset + i].coerceAtLeast(0).toDouble()
            val norm = min(1.0, log2(raw + 1.0) / logMax).toFloat()
            val y = plot.bottom - norm * plot.height()
            histPath.lineTo(x, y)
        }
        histPath.lineTo(plot.right, plot.bottom)
        histPath.close()
        fillPaint.color = color
        canvas.drawPath(histPath, fillPaint)
    }

    private fun drawZoomPip(canvas: Canvas, w: Float) {
        val z = max(1f, config.zoomScale)
        val pipW = dp(96f)
        val pipH = dp(54f)
        val left = w - pipW - dp(14f)
        val top = dp(14f)
        rect.set(left, top, left + pipW, top + pipH)
        fillPaint.color = CmTheme.OVERLAY_BG
        canvas.drawRect(rect, fillPaint)
        strokePaint.color = CmTheme.HAIRLINE
        strokePaint.strokeWidth = dp(1f)
        canvas.drawRect(rect, strokePaint)

        val boxW = pipW / z
        val boxH = pipH / z
        val cx = pipW * (0.5f + config.panOffsetX)
        val cy = pipH * (0.5f + config.panOffsetY)
        val bx = (cx - boxW * 0.5f).coerceIn(0f, pipW - boxW)
        val by = (cy - boxH * 0.5f).coerceIn(0f, pipH - boxH)
        rect.set(left + bx, top + by, left + bx + boxW, top + by + boxH)
        fillPaint.color = CmTheme.withAlpha(CmTheme.TEXT_PRIMARY, 0.15f)
        canvas.drawRect(rect, fillPaint)
        strokePaint.color = CmTheme.TEXT_PRIMARY
        strokePaint.strokeWidth = dp(1.5f)
        canvas.drawRect(rect, strokePaint)

        // 徽标
        val bw = dp(104f)
        val bh = dp(22f)
        val bx0 = w - bw - dp(14f)
        val by0 = top + pipH + dp(6f)
        rect.set(bx0, by0, bx0 + bw, by0 + bh)
        fillPaint.color = CmTheme.TEXT_PRIMARY
        canvas.drawRoundRect(rect, dp(2f), dp(2f), fillPaint)
        textPaint.typeface = CmTheme.sansMedium
        textPaint.textSize = sp(11f)
        textPaint.textAlign = Paint.Align.CENTER
        textPaint.color = CmTheme.CANVAS_BLACK
        val label = L10n.string(context, "viewport.monitor_zoom_badge", z)
        val baseline = by0 + bh * 0.5f - (textPaint.descent() + textPaint.ascent()) * 0.5f
        canvas.drawText(label, bx0 + bw * 0.5f, baseline, textPaint)
    }

    private fun drawBanners(canvas: Canvas, w: Float) {
        val y = dp(16f)
        if (switchingFps) {
            val bw = dp(240f)
            val bh = dp(30f)
            val x = (w - bw) * 0.5f
            rect.set(x, y, x + bw, y + bh)
            fillPaint.color = CmTheme.OVERLAY_BG
            canvas.drawRoundRect(rect, dp(3f), dp(3f), fillPaint)
            strokePaint.color = CmTheme.SELECTED_INK
            strokePaint.strokeWidth = dp(1f)
            canvas.drawRoundRect(rect, dp(3f), dp(3f), strokePaint)
            textPaint.typeface = CmTheme.sansBold
            textPaint.textSize = sp(13f)
            textPaint.textAlign = Paint.Align.CENTER
            textPaint.color = CmTheme.TEXT_PRIMARY
            val label = L10n.string(context, "viewport.switching_fps_banner")
            val baseline = y + bh * 0.5f - (textPaint.descent() + textPaint.ascent()) * 0.5f
            canvas.drawText(label, w * 0.5f, baseline, textPaint)
        } else if (showFrozen) {
            val bw = dp(280f)
            val bh = dp(30f)
            val x = (w - bw) * 0.5f
            rect.set(x, y, x + bw, y + bh)
            fillPaint.color = CmTheme.withAlpha(CmTheme.WARN_ORANGE, 0.92f)
            canvas.drawRoundRect(rect, dp(3f), dp(3f), fillPaint)
            textPaint.typeface = CmTheme.sansBold
            textPaint.textSize = sp(13f)
            textPaint.textAlign = Paint.Align.CENTER
            textPaint.color = CmTheme.CANVAS_BLACK
            val label = L10n.string(context, "viewport.frozen_banner")
            val baseline = y + bh * 0.5f - (textPaint.descent() + textPaint.ascent()) * 0.5f
            canvas.drawText(label, w * 0.5f, baseline, textPaint)
        }
    }

    private fun drawWaiting(canvas: Canvas, w: Float, h: Float) {
        if (w < dp(172f) || h < dp(76f)) return
        val cx = w * 0.5f
        val cy = h * 0.5f
        if (waitingMode == 2) {
            textPaint.typeface = CmTheme.sansBold
            textPaint.textSize = sp(16f)
            textPaint.textAlign = Paint.Align.CENTER
            textPaint.color = CmTheme.WARN_ORANGE
            val label = L10n.string(context, "hud.status_connecting")
            canvas.drawText(label, cx, cy + (textPaint.descent() - textPaint.ascent()) * 0.2f, textPaint)
            val detail = waitingDetail
            if (!detail.isNullOrBlank()) {
                textPaint.typeface = CmTheme.sans
                textPaint.textSize = sp(11f)
                textPaint.color = CmTheme.TEXT_SECONDARY
                canvas.drawText(detail, cx, cy + sp(24f), textPaint)
            }
            return
        }
        // waitingMode == 1：等待相机信号
        textPaint.typeface = CmTheme.sansBold
        textPaint.textSize = sp(17f)
        textPaint.textAlign = Paint.Align.CENTER
        textPaint.color = CmTheme.TEXT_PRIMARY
        val title = L10n.string(context, "viewport.waiting_title")
        canvas.drawText(title, cx, cy - (textPaint.ascent() + textPaint.descent()) / 2f, textPaint)
    }

    private fun drawReticle(canvas: Canvas) {
        val half = dp(28f) * reticleScale
        val alpha = reticleAlpha.coerceIn(0f, 1f)
        if (alpha <= 0.01f) return
        strokePaint.color = CmTheme.withAlpha(CmTheme.TEXT_PRIMARY, alpha)
        strokePaint.strokeWidth = dp(1.5f)
        canvas.drawRect(reticleX - half, reticleY - half, reticleX + half, reticleY + half, strokePaint)
    }
}
