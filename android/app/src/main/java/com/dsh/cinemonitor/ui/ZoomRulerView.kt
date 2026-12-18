package com.dsh.cinemonitor.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.widget.OverScroller
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * 对数连续变焦标尺（对齐 iPad `CMZoomRulerView`，水平/垂直两种朝向）：
 * - 对数映射在 0.5x–3x 区间高精度；微步 0.02x（<2x）/0.05x（2–4x）/0.1x（>4x）；
 * - 72 根预计算刻度（每 5 根主刻度）+ 真实光学变焦点琥珀高亮（水平带 0.5x/1x/2x 标签）+ 中心琥珀游标；
 * - 拖动跟手、松手惯性减速（OverScroller，按设备刷新率 vsync 驱动；MatePad 60Hz，iPad 基线 120Hz ProMotion），
 *   低速时磁吸到最近光学变焦点（阈值 7.5dp）；
 * - 用户拖动期间严格忽略相机回读，避免跳回；回调 onBeginInteraction / onZoomChanged / onEndInteraction。
 */
class ZoomRulerView : View {

    enum class Orientation { HORIZONTAL, VERTICAL }

    var orientation: Orientation = Orientation.HORIZONTAL

    var minZoom: Float = 0.5f
        private set
    var maxZoom: Float = 15f
        private set
    var currentZoom: Float = 1f
        private set
    var isInteracting: Boolean = false
        private set

    private var opticalStops: List<Float> = listOf(0.5f, 1f)

    var onBeginInteraction: (() -> Unit)? = null
    var onZoomChanged: ((Float) -> Unit)? = null
    var onEndInteraction: ((Float) -> Unit)? = null

    private val density = resources.displayMetrics.density
    private val scaledDensity = resources.displayMetrics.scaledDensity

    private var scroll = 0f // 内容滚动量（0..trackLength），中心游标对应的内容位置 = scroll + leadPadding
    private val scroller = OverScroller(context)
    private var velocityTracker: VelocityTracker? = null
    private var activePointerId = -1
    private var lastTouchAxis = 0f
    private var moved = false
    private var animatingByUser = false
    private var programmaticAnim: ValueAnimator? = null
    private var lastLayoutAxis = 0

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.SQUARE
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        textAlign = Paint.Align.CENTER
    }
    private val clipPath = Path()
    private val rectF = RectF()

    constructor(context: Context, orientation: Orientation) : super(context) {
        this.orientation = orientation
    }

    @JvmOverloads
    constructor(context: Context, attrs: AttributeSet? = null) : super(context, attrs)

    private fun dp(v: Float) = v * density

    private val trackLength: Float
        get() = if (orientation == Orientation.HORIZONTAL) dp(580f) else dp(260f)

    private val leadPadding: Float
        get() = if (orientation == Orientation.HORIZONTAL) width * 0.5f else height * 0.5f


    override fun sendAccessibilityEventUnchecked(event: android.view.accessibility.AccessibilityEvent) {
        val t = event.eventType
        if (t == android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED || t == android.view.accessibility.AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED) return
        super.sendAccessibilityEventUnchecked(event)
    }

    // ---------------------------------------------------------------- 对数映射（与 iPad 逐式一致）

    private fun normalizedForZoom(z: Float): Float {
        val lo = max(0.25f, minZoom)
        val hi = max(lo + 0.05f, maxZoom)
        val c = z.coerceIn(lo, hi)
        return (ln(c / lo) / ln(hi / lo)).toFloat()
    }

    private fun zoomForNormalized(norm: Float): Float {
        val lo = max(0.25f, minZoom)
        val hi = max(lo + 0.05f, maxZoom)
        val t = norm.coerceIn(0f, 1f)
        val raw = lo * (hi / lo).toDouble().pow(t.toDouble()).toFloat()
        val step = if (raw < 2.0f) 50f else if (raw < 4.0f) 20f else 10f
        return (Math.round(raw * step) / step).coerceIn(lo, hi)
    }

    /** 缩放 → 内容位置（内容坐标系，中心游标对应位置）。 */
    private fun zoomPos(z: Float): Float {
        val norm = normalizedForZoom(z)
        val frac = if (orientation == Orientation.HORIZONTAL) norm else 1f - norm
        return leadPadding + frac * trackLength
    }

    /** 滚动量 → 缩放。 */
    private fun zoomForScroll(s: Float): Float {
        if (trackLength <= 1f) return minZoom
        val frac = (s / trackLength).coerceIn(0f, 1f)
        val norm = if (orientation == Orientation.HORIZONTAL) frac else 1f - frac
        return zoomForNormalized(norm)
    }

    private fun scrollForZoom(z: Float): Float {
        var s = zoomPos(z) - leadPadding
        s = s.coerceIn(0f, trackLength)
        return s
    }

    // ---------------------------------------------------------------- 对外 API

    fun configureMinZoom(newMinZoom: Float, newMaxZoom: Float, stops: List<Float>) {
        val lo = max(0.25f, newMinZoom)
        val hi = max(lo + 0.05f, newMaxZoom)
        val normalizedStops = if (stops.isEmpty()) listOf(lo) else stops
        if (abs(lo - minZoom) <= 0.01f && abs(hi - maxZoom) <= 0.01f && normalizedStops == opticalStops) return
        minZoom = lo
        maxZoom = hi
        opticalStops = normalizedStops
        currentZoom = currentZoom.coerceIn(lo, hi)
        if (!isInteracting) scroll = scrollForZoom(currentZoom)
        invalidate()
    }

    fun setZoomFromCamera(zoom: Float, animated: Boolean) {
        if (isInteracting) return // 用户拖动期间绝不与手指抢控制权
        val clamped = zoom.coerceIn(minZoom, maxZoom)
        if (abs(clamped - currentZoom) < 0.02f) return
        currentZoom = clamped
        scrollToZoom(clamped, animated)
    }

    fun setZoomFromUserAction(zoom: Float, animated: Boolean) {
        val clamped = zoom.coerceIn(minZoom, maxZoom)
        currentZoom = clamped
        scrollToZoom(clamped, animated)
    }

    private fun scrollToZoom(zoom: Float, animated: Boolean) {
        val target = scrollForZoom(zoom)
        programmaticAnim?.cancel()
        if (!animated || abs(target - scroll) < 0.5f) {
            scroll = target
            invalidate()
            return
        }
        val start = scroll
        programmaticAnim = ValueAnimator.ofFloat(start, target).apply {
            duration = 160
            addUpdateListener {
                scroll = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        val axis = if (orientation == Orientation.HORIZONTAL) width else height
        if (axis != lastLayoutAxis && axis > 0) {
            lastLayoutAxis = axis
            if (!isInteracting) scroll = scrollForZoom(currentZoom)
        }
    }

    override fun onDetachedFromWindow() {
        programmaticAnim?.cancel()
        velocityTracker?.recycle()
        velocityTracker = null
        scroller.forceFinished(true)
        super.onDetachedFromWindow()
    }

    // ---------------------------------------------------------------- 触摸 + 惯性减速

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val ax = if (orientation == Orientation.HORIZONTAL) event.x else event.y
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                scroller.forceFinished(true)
                programmaticAnim?.cancel()
                velocityTracker?.recycle()
                velocityTracker = VelocityTracker.obtain()
                activePointerId = event.getPointerId(0)
                lastTouchAxis = ax
                moved = false
                isInteracting = true
                scroll = scroll.coerceIn(0f, trackLength)
                velocityTracker?.addMovement(event)
                onBeginInteraction?.invoke()
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val idx = event.findPointerIndex(activePointerId)
                if (idx < 0) return true
                val cur = if (orientation == Orientation.HORIZONTAL) event.getX(idx) else event.getY(idx)
                val delta = cur - lastTouchAxis
                lastTouchAxis = cur
                if (abs(delta) > 0.001f) moved = true
                velocityTracker?.addMovement(event)
                if (moved) {
                    scroll = (scroll - delta).coerceIn(0f, trackLength)
                    val z = zoomForScroll(scroll)
                    if (abs(z - currentZoom) >= 0.001f) {
                        currentZoom = z
                        onZoomChanged?.invoke(z)
                    }
                    invalidate()
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val idx = event.findPointerIndex(activePointerId)
                var velocity = 0f
                if (velocityTracker != null) {
                    velocityTracker?.addMovement(event)
                    velocityTracker?.computeCurrentVelocity(1000)
                    velocity = if (orientation == Orientation.HORIZONTAL) {
                        velocityTracker?.xVelocity ?: 0f
                    } else {
                        velocityTracker?.yVelocity ?: 0f
                    }
                }
                velocityTracker?.recycle()
                velocityTracker = null
                activePointerId = -1
                val cancelled = event.actionMasked == MotionEvent.ACTION_CANCEL
                if (!moved || cancelled || abs(velocity) < dp(260f)) {
                    snapToNearestStop()
                } else {
                    // 手指沿轴正方向移动 → scroll 减小；OverScroller 的速度方向与坐标增长方向一致
                    val minV = -velocity
                    animatingByUser = true
                    scroller.fling(0, scroll.roundToInt(), 0, minV.roundToInt(), 0, 0, 0, trackLength.roundToInt())
                    postInvalidateOnAnimation()
                }
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    /** 低速/松手：磁吸到最近光学变焦点（7.5dp 阈值）或当前量化缩放位置，并平滑落定。 */
    private fun snapToNearestStop() {
        val rawTarget = scrollForZoom(currentZoom)
        var target = rawTarget
        val threshold = dp(7.5f)
        for (stop in opticalStops) {
            if (stop < minZoom - 0.01f || stop > maxZoom + 0.01f) continue
            val stopScroll = scrollForZoom(stop)
            if (abs(rawTarget - stopScroll) <= threshold) {
                target = stopScroll
                break
            }
        }
        animatingByUser = true
        val delta = target - scroll
        if (abs(delta) < 0.5f) {
            scroll = target
            animatingByUser = false
            finishInteraction()
        } else {
            scroller.startScroll(0, scroll.roundToInt(), 0, delta.roundToInt(), 160)
            postInvalidateOnAnimation()
        }
    }

    override fun computeScroll() {
        if (scroller.computeScrollOffset()) {
            val s = scroller.currY.toFloat().coerceIn(0f, trackLength)
            if (abs(s - scroll) >= 0.01f) {
                scroll = s
                val z = zoomForScroll(scroll)
                if (abs(z - currentZoom) >= 0.001f) {
                    currentZoom = z
                    onZoomChanged?.invoke(z)
                }
                invalidate()
            }
            postInvalidateOnAnimation()
        } else if (animatingByUser) {
            animatingByUser = false
            scroll = scroll.coerceIn(0f, trackLength)
            finishInteraction()
        }
    }

    private fun finishInteraction() {
        if (!isInteracting) return
        isInteracting = false
        onEndInteraction?.invoke(currentZoom)
        invalidate()
    }

    // ---------------------------------------------------------------- 绘制

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 2f || h <= 2f) return

        // 背景 + 圆角裁剪
        val r = dp(3f)
        clipPath.reset()
        clipPath.addRoundRect(0f, 0f, w, h, r, r, Path.Direction.CW)
        canvas.save()
        canvas.clipPath(clipPath)
        canvas.drawColor(CmTheme.CHROME_BG)

        val horizontal = orientation == Orientation.HORIZONTAL
        val len = trackLength
        val lead = leadPadding
        val totalTicks = 72
        val minorColor = CmTheme.withAlpha(CmTheme.TEXT_SECONDARY, 0.50f)
        val majorColor = CmTheme.withAlpha(CmTheme.TEXT_PRIMARY, 0.85f)

        // 刻度
        for (i in 0..totalTicks) {
            val pos = lead + len * i / totalTicks - scroll
            val major = i % 5 == 0
            if (horizontal) {
                if (pos < -dp(4f) || pos > w + dp(4f)) continue
                val tickH = if (major) h * 0.48f else h * 0.26f
                strokePaint.color = if (major) majorColor else minorColor
                strokePaint.strokeWidth = if (major) dp(1.5f) else dp(1f)
                canvas.drawLine(pos, h - dp(3f) - tickH, pos, h - dp(3f), strokePaint)
            } else {
                if (pos < -dp(4f) || pos > h + dp(4f)) continue
                val tickW = if (major) w * 0.46f else w * 0.24f
                strokePaint.color = if (major) majorColor else minorColor
                strokePaint.strokeWidth = if (major) dp(1.5f) else dp(1f)
                canvas.drawLine((w - tickW) * 0.5f, pos, (w + tickW) * 0.5f, pos, strokePaint)
            }
        }

        // 真实光学变焦点高亮
        strokePaint.color = CmTheme.PARAM_AMBER
        strokePaint.strokeWidth = dp(2f)
        textPaint.typeface = CmTheme.sans
        textPaint.textSize = 9.5f * scaledDensity
        textPaint.color = CmTheme.PARAM_AMBER
        for (stop in opticalStops) {
            if (stop < minZoom - 0.01f || stop > maxZoom + 0.01f) continue
            val pos = zoomPos(stop) - scroll
            if (horizontal) {
                if (pos < -dp(20f) || pos > w + dp(20f)) continue
                canvas.drawLine(pos, h - h * 0.60f - dp(3f), pos, h - dp(3f), strokePaint)
                val label = LensNaming.zoomBadge(stop)
                canvas.drawText(label, pos, dp(12f), textPaint)
            } else {
                if (pos < -dp(4f) || pos > h + dp(4f)) continue
                val tickW = w * 0.68f
                canvas.drawLine((w - tickW) * 0.5f, pos, (w + tickW) * 0.5f, pos, strokePaint)
            }
        }

        // 固定中心游标
        fillPaint.color = CmTheme.PARAM_AMBER
        if (horizontal) {
            val cx = floor(w * 0.5f) - dp(1f)
            canvas.drawRect(cx, dp(2f), cx + dp(2f), h - dp(2f), fillPaint)
        } else {
            val cy = floor(h * 0.5f) - dp(1f)
            canvas.drawRect(dp(2f), cy, w - dp(2f), cy + dp(2f), fillPaint)
        }
        canvas.restore()

        // 边框（拖动中琥珀高亮）
        strokePaint.color = if (isInteracting) CmTheme.PARAM_AMBER else CmTheme.HAIRLINE
        strokePaint.strokeWidth = dp(1f)
        rectF.set(dp(0.5f), dp(0.5f), w - dp(0.5f), h - dp(0.5f))
        canvas.drawRoundRect(rectF, r, r, strokePaint)
    }
}
