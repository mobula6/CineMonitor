package com.dsh.cinemonitor.ui

import com.dsh.cinemonitor.protocol.CameraLens
import com.dsh.cinemonitor.protocol.CameraLensKind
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
        set(value) {
            if (field == value) return
            programmaticAnim?.cancel()
            field = value
            lastLayoutAxis = 0
            scroll = scrollForZoom(currentZoom)
            invalidate()
        }
    var embeddedInTray = false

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
    private var hasPendingRange = false
    private var pendingMinZoom = 0.5f
    private var pendingMaxZoom = 15f
    private var pendingStops: List<Float> = listOf(0.5f, 1f)
    private var scaleLabels = opticalStops.map(::ScaleLabel)
    private class ScaleLabel(value: Float) {
        val text = LensNaming.zoomBadge(value).replace('x','×')
        val above = "↑$text"
        val below = "↓$text"
    }
    private var mainLensStop: Float? = null
    private var mainLensBadgeText: String = ""

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.SQUARE
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        textAlign = Paint.Align.CENTER
    }
    // Optical positions and digital reference labels remain fixed for a range.
    private val referenceStops = floatArrayOf(.5f, 1f, 1.5f, 2f, 3f, 4f, 5f, 7f, 10f, 15f, 20f, 30f, 50f)
    private val referenceText = referenceStops.map { LensNaming.zoomBadge(it) }
    private val clipPath = Path()
    private val rectF = RectF()
    private val badgeRect = RectF()

    constructor(context: Context, orientation: Orientation) : super(context) {
        this.orientation = orientation
    }

    @JvmOverloads
    constructor(context: Context, attrs: AttributeSet? = null) : super(context, attrs)

    private fun dp(v: Float) = v * density

    private val trackLength: Float
        get() = if (orientation == Orientation.HORIZONTAL) dp(960f) else dp(680f)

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
        return raw.coerceIn(lo, hi)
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

    /**
     * 配置缩放范围/镜头档位。契约 P1-13：交互期间只缓存 pendingRange，不 clamp 当前 currentZoom；
     * 交互结束后（或下一次非交互 configure）再应用。
     */
    fun configureMinZoom(newMinZoom: Float, newMaxZoom: Float, stops: List<Float>) {
        val lo = max(0.25f, newMinZoom)
        val hi = max(lo + 0.05f, newMaxZoom)
        val normalizedStops = if (stops.isEmpty()) listOf(lo) else stops
        if (isInteracting) {
            hasPendingRange = true
            pendingMinZoom = lo
            pendingMaxZoom = hi
            pendingStops = normalizedStops
            return
        }
        applyRange(lo, hi, normalizedStops)
    }

    /**
     * 标记真实广角主摄的光学档位（全局倍率，由 CameraLens.opticalBaseGlobalZoom 得出）。
     * 传 null 隐藏；不假设主摄一定为 1×，也不代表相机自动切镜阈值。
     */
    fun setMainLensStop(factor: Float?) {
        if (factor == null || !factor.isFinite() || factor <= 0f) {
            if (mainLensStop != null || mainLensBadgeText.isNotEmpty()) {
                mainLensStop = null
                mainLensBadgeText = ""
                invalidate()
            }
            return
        }
        val badgeText = L10n.string(context, "lens.short_wide") + " " +
            LensNaming.zoomBadge(factor).replace('x', '×')
        val previous = mainLensStop
        if (previous != null && abs(previous - factor) < 0.0005f && mainLensBadgeText == badgeText) return
        mainLensStop = factor
        mainLensBadgeText = badgeText
        invalidate()
    }

    private fun applyRange(lo: Float, hi: Float, stops: List<Float>) {
        if (abs(lo - minZoom) <= 0.01f && abs(hi - maxZoom) <= 0.01f && stops == opticalStops) return
        minZoom = lo
        maxZoom = hi
        opticalStops = stops
        scaleLabels = stops.map(::ScaleLabel)
        currentZoom = currentZoom.coerceIn(lo, hi)
        scroll = scrollForZoom(currentZoom)
        invalidate()
    }

    /** 幂等结束交互（松手/取消/detach/GONE/切纯净/onStop 均由 UI 层调用）。 */
    fun endInteractionIfNeeded() {
        finishInteraction()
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

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (changedView === this && visibility != VISIBLE && isInteracting) {
            finishInteraction()
        }
    }

    override fun onDetachedFromWindow() {
        if (isInteracting) finishInteraction()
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
                // P1-13：纯点击（DOWN→UP 无移动）或取消也以当前值提交并立即结束交互（幂等恰一次）。
                if (cancelled || !moved) {
                    finishInteraction()
                    return true
                }
                if (abs(velocity) < dp(150f)) {
                    snapToNearestStop()
                } else {
                    // 手指沿轴正方向移动 → scroll 减小；OverScroller 的速度方向与坐标增长方向一致
                    val coast = (-velocity * .031f).coerceIn(-dp(14f), dp(14f))
                    val end = (scroll + coast).coerceIn(0f, trackLength)
                    animatingByUser = true
                    scroller.startScroll(0, scroll.roundToInt(), 0, end.roundToInt() - scroll.roundToInt(), 95)
                    postInvalidateOnAnimation()
                }
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    /** 低速/松手：磁吸到最近光学变焦点（4dp 阈值）或当前量化缩放位置，并平滑落定。 */
    private fun snapToNearestStop() {
        val rawTarget = scrollForZoom(currentZoom)
        var target = rawTarget
        val threshold = dp(4f)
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
            scroller.startScroll(0, scroll.roundToInt(), 0, delta.roundToInt(), 95)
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
        if (hasPendingRange) {
            hasPendingRange = false
            applyRange(pendingMinZoom, pendingMaxZoom, pendingStops)
            scroll = scrollForZoom(currentZoom)
        }
        onEndInteraction?.invoke(currentZoom)
        invalidate()
    }

    // ---------------------------------------------------------------- 绘制

    private fun labelWouldOverlapBadge(centerX: Float, baseline: Float, textWidth: Float): Boolean {
        if (badgeRect.left >= badgeRect.right) return false
        val textTop = baseline + textPaint.ascent()
        val textBottom = baseline + textPaint.descent()
        val margin = dp(2f)
        return badgeRect.left - margin < centerX + textWidth * 0.5f &&
            badgeRect.right + margin > centerX - textWidth * 0.5f &&
            badgeRect.top - margin < textBottom &&
            badgeRect.bottom + margin > textTop
    }

    /** 预计算主摄标识位置，避开横向倍率读数、固定游标和其他刻度文字。 */
    private fun layoutMainBadge(w: Float, h: Float, stopPos: Float): Boolean {
        if (mainLensBadgeText.isEmpty()) return false
        textPaint.typeface = CmTheme.sansBold
        textPaint.textSize = 10.5f * scaledDensity
        val textWidth = textPaint.measureText(mainLensBadgeText)
        val padX = dp(4.5f)
        val padY = dp(1.5f)
        val badgeWidth = textWidth + padX * 2f
        val badgeHeight = textPaint.descent() - textPaint.ascent() + padY * 2f
        val edge = dp(1.5f)
        if (badgeWidth > w - edge * 2f || badgeHeight > h - edge * 2f) return false

        if (stopPos < 0f || stopPos > w) return false
        val top = h - dp(0.5f) - badgeHeight
        if (top < 0f) return false
        val centerX = w * 0.5f
        val halfWidth = badgeWidth * 0.5f
        val minCenter = edge + halfWidth
        val maxCenter = w - edge - halfWidth
        if (minCenter > maxCenter) return false
        val readoutBottom = h * 0.5f + dp(1f)
        val exclusionHalf = if (top < readoutBottom) {
            min(w * 0.5f, dp(40f)) + dp(3f)
        } else {
            dp(3f)
        }
        val exclusionLeft = centerX - exclusionHalf
        val exclusionRight = centerX + exclusionHalf
        val desiredCenter = stopPos.coerceIn(minCenter, maxCenter)
        var badgeCenter = desiredCenter
        if (badgeCenter + halfWidth > exclusionLeft && badgeCenter - halfWidth < exclusionRight) {
            val leftCenter = exclusionLeft - halfWidth
            val rightCenter = exclusionRight + halfWidth
            val leftFits = leftCenter >= minCenter
            val rightFits = rightCenter <= maxCenter
            badgeCenter = when {
                leftFits && rightFits -> {
                    if (abs(desiredCenter - leftCenter) <= abs(desiredCenter - rightCenter)) leftCenter else rightCenter
                }
                leftFits -> leftCenter
                rightFits -> rightCenter
                else -> return false
            }
        }
        badgeRect.set(badgeCenter - halfWidth, top, badgeCenter + halfWidth, top + badgeHeight)
        return true
    }

    // The tick axis stays aligned with the focus wheel. Clear just the
    // footprint of each number, without translating the scale to one side.
    private fun drawRailStop(canvas: Canvas, text: String, y: Float, baseline: Float) {
        val x = width - dp(5f)
        fillPaint.color = CmTheme.CHROME_BG
        canvas.drawRect(x-textPaint.measureText(text)-dp(2f), y-dp(7f), x, y+dp(7f), fillPaint)
        canvas.drawText(text, x, y+baseline, textPaint)
    }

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
        val totalTicks = (len / dp(8f)).roundToInt()
        val minorColor = CmTheme.withAlpha(CmTheme.TEXT_SECONDARY, 0.50f)
        val majorColor = CmTheme.withAlpha(CmTheme.TEXT_PRIMARY, 0.85f)
        val mainStop = mainLensStop
        val mainStopInRange = mainStop != null &&
            mainStop >= minZoom - 0.01f && mainStop <= maxZoom + 0.01f
        val mainStopPos = if (mainStopInRange) zoomPos(mainStop!!) - scroll else Float.NaN
        val showMainBadge = horizontal && mainStopInRange &&
            layoutMainBadge(w, h, mainStopPos)

        val tickCenter = w * .5f
        // 刻度
        for (i in 0..totalTicks) {
            val pos = lead + len * i / totalTicks - scroll
            val major = i % 5 == 0
            if (horizontal) {
                if (pos < -dp(4f) || pos > w + dp(4f)) continue
                val tickH = if (major) h * 0.35f else h * 0.19f
                strokePaint.color = if (major) majorColor else minorColor
                strokePaint.strokeWidth = if (major) dp(1.5f) else dp(1f)
                canvas.drawLine(pos, h - dp(3f) - tickH, pos, h - dp(3f), strokePaint)
            } else {
                if (pos < -dp(4f) || pos > h + dp(4f)) continue
                val tickW = if (major) w * .52f else w * .28f
                strokePaint.color = if (major) majorColor else minorColor
                strokePaint.strokeWidth = if (major) dp(1.5f) else dp(1f)
                canvas.drawLine(tickCenter - tickW/2, pos, tickCenter + tickW/2, pos, strokePaint)
            }
        }

        // 真实光学变焦点高亮
        strokePaint.color = CmTheme.TEXT_PRIMARY
        strokePaint.strokeWidth = dp(2f)
        textPaint.typeface = CmTheme.sans
        textPaint.textSize = if (horizontal) dp(13f) else 9.5f * scaledDensity
        textPaint.color = CmTheme.TEXT_PRIMARY
        var nextAbove = -Float.MAX_VALUE
        var nextBelow = Float.MAX_VALUE
        var upper = -1
        var lower = -1
        val margin = dp(10f)
        var firstLabel = h
        var lastLabel = 0f
        var bottomLabel = 0f
        if (!horizontal) {
            textPaint.textAlign = Paint.Align.RIGHT
            textPaint.typeface = CmTheme.sansBold
            textPaint.textSize = min(12f*scaledDensity,dp(13f))
        }
        val baseline = -(textPaint.ascent()+textPaint.descent())/2
        for (index in opticalStops.indices) {
            val stop = opticalStops[index]
            if (stop < minZoom - 0.01f || stop > maxZoom + 0.01f) continue
            val pos = zoomPos(stop) - scroll
            if (horizontal) {
                if (pos < -dp(20f) || pos > w + dp(20f)) continue
                canvas.drawLine(pos, h - h * 0.42f - dp(3f), pos, h - dp(3f), strokePaint)
                val isMainStop = showMainBadge && abs(stop - mainStop) < 0.0005f
                if (!isMainStop && (embeddedInTray || abs(pos - w / 2) > dp(58f))) {
                    val label = scaleLabels[index].text
                    if (!showMainBadge || !labelWouldOverlapBadge(pos, dp(16f), textPaint.measureText(label))) {
                        canvas.drawText(label, pos, dp(16f), textPaint)
                    }
                }
            } else {
                canvas.drawLine(dp(6f),pos,w-dp(38f),pos,strokePaint)
                if (pos < margin) {
                    if (pos > nextAbove) { nextAbove = pos; upper = index }
                } else if (pos > h-margin) {
                    if (pos < nextBelow) { nextBelow = pos; lower = index }
                } else if (abs(pos-lastLabel)>=dp(16f) || lastLabel == 0f) {
                    drawRailStop(canvas, scaleLabels[index].text, pos, baseline)
                    firstLabel = min(firstLabel,pos)
                    bottomLabel = max(bottomLabel,pos)
                    lastLabel = pos
                }
            }
        }
        // Edge arrows indicate the nearest off-screen stop, never an extra tick.
        if (!horizontal) {
            textPaint.color = CmTheme.TEXT_SECONDARY
            if (upper >= 0 && firstLabel-margin >= dp(16f))
                drawRailStop(canvas, scaleLabels[upper].above, margin, baseline)
            if (lower >= 0 && h-margin-bottomLabel >= dp(16f))
                drawRailStop(canvas, scaleLabels[lower].below, h-margin, baseline)
            textPaint.textAlign = Paint.Align.CENTER
        }

        if (horizontal) {
            textPaint.color = CmTheme.TEXT_SECONDARY
            strokePaint.color = CmTheme.TEXT_SECONDARY
            strokePaint.strokeWidth = dp(1f)
            var previous = -Float.MAX_VALUE
            for (i in referenceStops.indices) {
                val z = referenceStops[i]
                if (z < minZoom || z > maxZoom) continue
                val pos = zoomPos(z) - scroll
                if (pos - previous < dp(56f) || opticalStops.any {
                        it in minZoom..maxZoom && abs(pos + scroll - zoomPos(it)) < dp(56f)
                    }) continue
                previous = pos
                if (pos < dp(18f) || pos > w - dp(18f) || abs(pos - w/2) < dp(58f)) continue
                val label = referenceText[i]
                if (showMainBadge && labelWouldOverlapBadge(pos, dp(16f), textPaint.measureText(label))) continue
                canvas.drawText(label,pos,dp(16f),textPaint)
                canvas.drawLine(pos,h * .60f,pos,h - dp(3f),strokePaint)
            }
        }

        if (showMainBadge) {
            val radius = dp(3f)
            fillPaint.color = CmTheme.SURFACE_HIGHLIGHT
            canvas.drawRoundRect(badgeRect, radius, radius, fillPaint)
            strokePaint.color = CmTheme.withAlpha(CmTheme.TEXT_PRIMARY, 0.65f)
            strokePaint.strokeWidth = dp(0.75f)
            canvas.drawRoundRect(badgeRect, radius, radius, strokePaint)
            textPaint.typeface = CmTheme.sansBold
            textPaint.textSize = 10.5f * scaledDensity
            textPaint.color = CmTheme.TEXT_PRIMARY
            val baseline = badgeRect.centerY() - (textPaint.ascent() + textPaint.descent()) * 0.5f
            canvas.drawText(mainLensBadgeText, badgeRect.centerX(), baseline, textPaint)
        }

        // 固定中心游标
        fillPaint.color = if ((horizontal && !embeddedInTray) || isInteracting) CmTheme.PARAM_AMBER else CmTheme.TEXT_PRIMARY
        if (horizontal) {
            val cx = floor(w * 0.5f) - dp(1f)
            canvas.drawRect(cx, h*.50f, cx + dp(2f), h - dp(4f), fillPaint)
        } else {
            val cy = floor(h * 0.5f) - dp(1f)
            canvas.drawRect(dp(3f), cy, w - dp(35f), cy + dp(2f), fillPaint)
        }
        canvas.restore()

        // 边框（拖动中琥珀高亮）
        strokePaint.color = if (isInteracting) CmTheme.PARAM_AMBER else CmTheme.HAIRLINE
        strokePaint.strokeWidth = dp(1f)
        rectF.set(dp(0.5f), dp(0.5f), w - dp(0.5f), h - dp(0.5f))
        canvas.drawRoundRect(rectF, r, r, strokePaint)
    }
}

/**
 * 仅从可用后置物理镜头的 WIDE_MAIN 光学基点解析主摄档位。
 * 前摄或无明确主摄元数据时返回 null，不推测 1×，也不把自动切镜阈值当作物理档位。
 */
internal fun resolveMainLensStop(
    lenses: List<CameraLens>,
    activeCameraId: String?,
    frontActive: Boolean,
): Float? {
    if (frontActive) return null
    var activeWideStop: Float? = null
    var firstWideStop: Float? = null
    for (lens in lenses) {
        if (lens.isFront || lens.isAutoLens || !lens.isUsable) continue
        if (lens.lensKind != CameraLensKind.WIDE_MAIN) continue
        val stop = lens.opticalBaseGlobalZoom
        if (!stop.isFinite() || stop <= 0f) continue
        if (firstWideStop == null) firstWideStop = stop
        if (lens.cameraId == activeCameraId) activeWideStop = stop
    }
    return activeWideStop ?: firstWideStop
}
