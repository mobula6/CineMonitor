package com.dsh.cinemonitor.ui

import com.dsh.cinemonitor.R

import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.os.SystemClock
import android.text.TextUtils
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.OverScroller
import android.widget.TextView
import com.dsh.cinemonitor.protocol.CameraState
import com.dsh.cinemonitor.protocol.CameraLens
import com.dsh.cinemonitor.protocol.CameraLensKind
import com.dsh.cinemonitor.protocol.ShutterDisplayMode
import com.dsh.cinemonitor.protocol.ShootingFrameRateOption
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/** 拖动面抓取反馈（契约 §2.5：scale 0.97，90ms 进入 / 180ms 过冲回弹；不改变 alpha 与触摸拦截）。 */
internal fun animateGrabFeedback(view: View, pressed: Boolean) {
    val anim = view.animate()
    anim.cancel()
    if (pressed) {
        anim.scaleX(CmMotion.PRESS_GRAB_SCALE)
            .scaleY(CmMotion.PRESS_GRAB_SCALE)
            .setDuration(CmMotion.MOTION_PRESS_IN_MS)
            .setInterpolator(CmMotion.pressInInterpolator())
            .start()
    } else {
        anim.scaleX(1f)
            .scaleY(1f)
            .setDuration(CmMotion.MOTION_PRESS_OUT_MS)
            .setInterpolator(CmMotion.pressOutInterpolator())
            .start()
    }
}

/**
 * 快门连续标尺映射纯逻辑（契约 P1-7；可 JVM 单测）：
 * - 角度：11.25°–360°，步进 0.5°，显示 1 位小数（11.25 最小边界单列）；
 * - 速度：分母 1..8000 对数连续映射，显示 `1/x`（提交取 `roundToInt()`）。
 */
object ShutterScaleMath {
    const val ANGLE_MIN = 11.25
    const val ANGLE_MAX = 360.0
    const val ANGLE_STEP = 0.5
    const val SPEED_MIN_DEN = 1.0
    const val SPEED_MAX_DEN = 8000.0

    val SPEED_TICKS = intArrayOf(1, 2, 4, 8, 15, 24, 30, 48, 50, 60, 100, 120, 250, 500, 1000, 2000, 4000, 8000)
    val ANGLE_LABELS = doubleArrayOf(11.25, 45.0, 90.0, 180.0, 270.0, 360.0)

    fun clampAngle(angle: Double, minAngle: Double = ANGLE_MIN, maxAngle: Double = ANGLE_MAX): Double {
        val lo = min(minAngle, maxAngle).coerceIn(ANGLE_MIN, ANGLE_MAX)
        val hi = max(minAngle, maxAngle).coerceIn(ANGLE_MIN, ANGLE_MAX)
        return angle.coerceIn(lo, hi)
    }

    /** 角度步进 0.5°（允许最小边界值 11.25）。 */
    fun quantizeAngle(angle: Double, minAngle: Double = ANGLE_MIN, maxAngle: Double = ANGLE_MAX): Double {
        val lo = min(minAngle, maxAngle).coerceIn(ANGLE_MIN, ANGLE_MAX)
        val hi = max(minAngle, maxAngle).coerceIn(ANGLE_MIN, ANGLE_MAX)
        val c = angle.coerceIn(lo, hi)
        if (c < lo + 0.25) return lo
        val q = floor(c / ANGLE_STEP + 0.5) * ANGLE_STEP
        return when {
            q < lo -> lo
            q > hi -> hi
            else -> q
        }
    }

    fun formatAngle(angle: Double): String = String.format(Locale.US, "%.1f°", angle)

    fun clampDen(den: Double, minDen: Double = SPEED_MIN_DEN, maxDen: Double = SPEED_MAX_DEN): Double {
        val lo = min(minDen, maxDen).coerceIn(1.0, SPEED_MAX_DEN)
        val hi = max(minDen, maxDen).coerceIn(1.0, SPEED_MAX_DEN)
        return den.coerceIn(lo, hi)
    }

    /** 分母 → 对数归一化位置 0..1。 */
    fun denNorm(den: Double, minDen: Double = SPEED_MIN_DEN, maxDen: Double = SPEED_MAX_DEN): Double {
        val lo = min(minDen, maxDen).coerceIn(1.0, SPEED_MAX_DEN)
        val hi = max(minDen, maxDen).coerceIn(1.0, SPEED_MAX_DEN)
        if (hi <= lo * 1.000001) return 0.0
        val c = den.coerceIn(lo, hi)
        return (ln(c / lo) / ln(hi / lo)).coerceIn(0.0, 1.0)
    }

    /** 归一化位置 0..1 → 分母（连续）。 */
    fun denForNorm(t: Double, minDen: Double = SPEED_MIN_DEN, maxDen: Double = SPEED_MAX_DEN): Double {
        val lo = min(minDen, maxDen).coerceIn(1.0, SPEED_MAX_DEN)
        val hi = max(minDen, maxDen).coerceIn(1.0, SPEED_MAX_DEN)
        val n = t.coerceIn(0.0, 1.0)
        if (hi <= lo * 1.000001) return lo
        return (lo * (hi / lo).pow(n)).coerceIn(lo, hi)
    }

    fun formatDen(den: Double): String {
        val d = den.roundToInt().coerceAtLeast(1)
        return "1/$d"
    }
}

/** Camera minimums such as 34 are valid endpoints, not the origin of the ISO grid. */
internal object IsoScale {
    fun snap(value: Double, lo: Double, hi: Double, step: Double): Double {
        val grid = (value / step).roundToInt() * step
        if (value - lo <= abs(value - grid)) return lo
        if (hi - value <= abs(value - grid)) return hi
        return grid.coerceIn(lo, hi)
    }
}

/** 水平刻度滚轮（ISO / WB / Tint）：中心固定游标 + 可选渐变条（WB 色温/色调）+ 220ms 扫光。 */
class TickRulerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    enum class RulerGradient { NONE, CCT, TINT }

    var minValue: Double = 50.0
    var maxValue: Double = 3200.0
    var stepValue: Double = 50.0
    var currentValue: Double = 800.0

    var gradientMode: RulerGradient = RulerGradient.NONE
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    /** 渐变模式刻度标签间隔（tick 数）：CCT 20（1000K@step50），TINT 25（25@step1）；0 不标。 */
    var labelEveryTicks: Int = 0

    /** 相互作用总开关（范围未就绪时禁用拖动）。 */
    var interactionEnabled: Boolean = true
        set(value) {
            if (field != value) {
                field = value
                isEnabled = value
                if (!value && (dragging || settling)) finishInteraction()
                invalidate()
            }
        }

    var onValueChanging: ((Double) -> Unit)? = null
    var onValueSettled: ((Double) -> Unit)? = null
    var onDragStarted: (() -> Unit)? = null

    val isDragging: Boolean get() = dragging || settling

    private val density = resources.displayMetrics.density
    private val tickSpacing = 12f * density
    private var offsetPx = 0f
    private val scroller = OverScroller(context)
    private var dragging = false
    private var settling = false
    private var velocityTracker: VelocityTracker? = null
    private var activePointerId = -1
    private var lastTouchX = 0f
    private var programmatic = false
    private var sweepProgress = -1f
    private var sweepAnimator: ValueAnimator? = null

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.SQUARE
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = CmTheme.sans
        textAlign = Paint.Align.CENTER
    }
    private val triPath = Path()
    private val clipPath = Path()
    private val rectF = RectF()

    private fun dp(v: Float) = v * density

    /** WB 渐变条高：标准 10dp / short 8dp（契约 P2-2）。 */
    private fun barHeightPx(viewH: Float): Float = if (viewH < dp(24f)) dp(8f) else dp(10f)

    private val steps: Int
        get() = max(1, ((maxValue - minValue) / stepValue).roundToInt())

    private val maxOffset: Float
        get() = ((maxValue-minValue)/stepValue*tickSpacing).toFloat()

    private fun offsetForValue(value: Double): Float {
        if (stepValue <= 0.0) return 0f
        val idx = ((value - minValue) / stepValue).coerceIn(0.0, (maxValue-minValue)/stepValue)
        return (idx * tickSpacing).toFloat()
    }

    private fun valueForOffset(offset: Float): Double {
        if (gradientMode == RulerGradient.NONE) {
            return IsoScale.snap(minValue + offset/tickSpacing*stepValue, minValue, maxValue, stepValue)
        }
        val idx = (offset / tickSpacing).roundToInt().coerceIn(0, steps)
        return (minValue + idx * stepValue).coerceIn(minValue, maxValue)
    }

    fun configure(minV: Double, maxV: Double, step: Double, value: Double) {
        val lo = min(minV, maxV)
        val hi = max(minV, maxV)
        minValue = lo
        maxValue = if (hi > lo) hi else lo + max(step, 1.0)
        stepValue = if (step > 0.0) step else 1.0
        currentValue = value.coerceIn(minValue, maxValue)
        settling = false
        programmatic = false
        offsetPx = offsetForValue(currentValue)
        invalidate()
    }

    fun setValue(value: Double, animate: Boolean) {
        val v = value.coerceIn(minValue, maxValue)
        if (animate && v == currentValue && (programmatic || abs(offsetPx-offsetForValue(v)) < .5f)) return
        currentValue = v
        val target = offsetForValue(v)
        settling = false
        if (!animate || !isAttachedToWindow || dragging) {
            programmatic = false
            offsetPx = target
            invalidate()
            return
        }
        programmatic = true
        settling = true
        scroller.forceFinished(true)
        scroller.startScroll(0, offsetPx.roundToInt(), 0, (target - offsetPx).roundToInt(), 140)
        postInvalidateOnAnimation()
    }

    /** 220ms 扫光（WB 打开/切换子模时由 ParameterWheelView 调用）。 */
    fun startWbSweep() {
        sweepAnimator?.cancel()
        sweepProgress = 0f
        val anim = ValueAnimator.ofFloat(0f, 1f)
        anim.duration = CmMotion.MOTION_WB_SWEEP_MS
        anim.addUpdateListener {
            sweepProgress = it.animatedValue as Float
            invalidate()
        }
        anim.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: android.animation.Animator) {
                sweepProgress = -1f
                invalidate()
            }

            override fun onAnimationCancel(animation: android.animation.Animator) {
                sweepProgress = -1f
            }
        })
        sweepAnimator = anim
        anim.start()
        invalidate()
    }

    /** 交互强制结束（视图 detach/GONE 或范围失效）：停拖并把当前值作为最终提交一次。 */
    fun finishInteraction() {
        val wasActive = dragging || settling
        if (!wasActive) return
        val wasProgrammatic = programmatic
        dragging = false
        settling = false
        programmatic = false
        scroller.forceFinished(true)
        velocityTracker?.recycle()
        velocityTracker = null
        activePointerId = -1
        offsetPx = offsetForValue(currentValue)
        if (!wasProgrammatic) onValueSettled?.invoke(currentValue)
        invalidate()
    }

    override fun onDetachedFromWindow() {
        sweepAnimator?.cancel()
        sweepAnimator = null
        if (dragging || settling) finishInteraction()
        scroller.forceFinished(true)
        velocityTracker?.recycle()
        velocityTracker = null
        super.onDetachedFromWindow()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!interactionEnabled) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                programmatic = false
                settling = false
                scroller.forceFinished(true)
                velocityTracker?.recycle()
                velocityTracker = VelocityTracker.obtain()
                activePointerId = event.getPointerId(0)
                lastTouchX = event.x
                dragging = true
                velocityTracker?.addMovement(event)
                onDragStarted?.invoke()
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val idx = event.findPointerIndex(activePointerId)
                if (idx < 0) return true
                val curX = event.getX(idx)
                val dx = curX - lastTouchX
                lastTouchX = curX
                velocityTracker?.addMovement(event)
                offsetPx = (offsetPx - dx).coerceIn(0f, maxOffset)
                val v = valueForOffset(offsetPx)
                if (abs(v - currentValue) > 1e-6) {
                    currentValue = v
                    onValueChanging?.invoke(v)
                }
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val cancelled = event.actionMasked == MotionEvent.ACTION_CANCEL
                var velocity = 0f
                velocityTracker?.addMovement(event)
                velocityTracker?.computeCurrentVelocity(1000)
                velocity = velocityTracker?.xVelocity ?: 0f
                velocityTracker?.recycle()
                velocityTracker = null
                dragging = false
                activePointerId = -1
                settling = true
                programmatic = false
                if (!cancelled && abs(velocity) > dp(180f)) {
                    scroller.fling(0, offsetPx.roundToInt(), -velocity.roundToInt(), 0, 0, maxOffset.roundToInt(), 0, 0)
                } else {
                    val target = offsetForValue(currentValue)
                    scroller.startScroll(0, offsetPx.roundToInt(), 0, (target - offsetPx).roundToInt(), 140)
                }
                postInvalidateOnAnimation()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun computeScroll() {
        if (scroller.computeScrollOffset()) {
            offsetPx = scroller.currX.toFloat().coerceIn(0f, maxOffset)
            if (!dragging && !programmatic) {
                val v = valueForOffset(offsetPx)
                if (abs(v - currentValue) > 1e-6) {
                    currentValue = v
                    onValueChanging?.invoke(v)
                }
            }
            invalidate()
            postInvalidateOnAnimation()
        } else if (settling) {
            val wasProgrammatic = programmatic
            settling = false
            programmatic = false
            offsetPx = offsetForValue(currentValue)
            if (!wasProgrammatic) onValueSettled?.invoke(currentValue)
            invalidate()
        }
    }

    // ---------------------------------------------------------------- 绘制

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 2f || h <= 2f) return
        val r = dp(3f)
        clipPath.reset()
        clipPath.addRoundRect(0f, 0f, w, h, r, r, Path.Direction.CW)
        canvas.save()
        canvas.clipPath(clipPath)
        canvas.drawColor(CmTheme.CHROME_BG)

        val centerX = w * 0.5f
        val count = steps + 1
        val firstIdx = floor(((offsetPx - centerX) / tickSpacing).toDouble()).toInt().coerceAtLeast(0)
        val lastIdx = ((offsetPx + (w - centerX)) / tickSpacing).toInt().coerceAtMost(count - 1)
        val gradient = gradientMode != RulerGradient.NONE

        if (gradient) {
            drawGradient(canvas, w, h, centerX)
        }

        val barH = barHeightPx(h)
        val barTop = h*.44f
        val barBottom = barTop + barH
        val tickTop = barBottom-dp(3f)
        val tickBottom = barBottom

        val origin = if (gradient) 0.0 else minValue/stepValue
        val from = if (gradient) firstIdx else ceil(origin+max(0f,offsetPx-centerX)/tickSpacing).toInt()
        val to = if (gradient) lastIdx else floor(origin+min(maxOffset,offsetPx+centerX)/tickSpacing).toInt()
        for (i in from..to) {
            val x = centerX+(i-origin).toFloat()*tickSpacing-offsetPx
            val major = i%5 == 0
            strokePaint.color = if (major) CmTheme.TEXT_PRIMARY else CmTheme.withAlpha(CmTheme.TEXT_SECONDARY,.58f)
            strokePaint.strokeWidth = dp(if (major) 1.5f else 1f)
            if (gradient) {
                canvas.drawLine(x,tickTop,x,tickBottom,strokePaint)
            } else {
                val tickH = if (major) h*.35f else h*.19f
                if (major && abs(x-centerX) > dp(67f) && x > dp(22f) && x < w-dp(22f)) {
                    textPaint.textSize = dp(13f)
                    textPaint.color = CmTheme.TEXT_SECONDARY
                    canvas.drawText((i*stepValue).roundToInt().toString(),x,h*.25f+dp(4f),textPaint)
                }
                canvas.drawLine(x,h-tickH-dp(4f),x,h-dp(4f),strokePaint)
            }
        }

        if (gradient) {
            // 扫光（白色渐变 alpha 0.25 → 0，从左到右一次）
            if (sweepProgress in 0f..1f) {
                val bandW = w * 0.38f
                val bandX = sweepProgress * (w + bandW) - bandW
                val a = (0.25f * (1f - sweepProgress)).coerceIn(0f, 1f)
                fillPaint.shader = LinearGradient(
                    bandX, 0f, bandX + bandW, 0f,
                    intArrayOf(CmTheme.withAlpha(Color.WHITE, 0f), CmTheme.withAlpha(Color.WHITE, a), CmTheme.withAlpha(Color.WHITE, 0f)),
                    floatArrayOf(0f, 0.5f, 1f),
                    Shader.TileMode.CLAMP,
                )
                canvas.drawRect(0f, barTop, w, barBottom, fillPaint)
                fillPaint.shader = null
            }
            // 拖动微亮
            if (dragging) {
                fillPaint.color = CmTheme.withAlpha(Color.WHITE, 0.12f)
                canvas.drawRect(0f, barTop, w, barBottom, fillPaint)
            }
            // Keep captions below the temperature and tint scales.
            val every = labelEveryTicks
            if (every > 0) {
                textPaint.textSize = dp(11f)
                textPaint.color = CmTheme.TEXT_SECONDARY
                for (i in firstIdx..lastIdx) {
                    if (i % every != 0 && i != count - 1) continue
                    val x = centerX + i * tickSpacing - offsetPx
                    if (x < -dp(30f) || x > w + dp(30f)) continue
                    val v = (minValue + i * stepValue).coerceIn(minValue, maxValue)
                    canvas.drawText(gradientLabel(v), x, h - dp(2f), textPaint)
                }
            }
            // 顶部小三角 + 指针竖线 2dp
            val pColor = if (dragging) CmTheme.PARAM_AMBER else CmTheme.TEXT_PRIMARY
            triPath.reset()
            triPath.moveTo(centerX - dp(4f), barTop - dp(3f))
            triPath.lineTo(centerX + dp(4f), barTop - dp(3f))
            triPath.lineTo(centerX, barTop + dp(2f))
            triPath.close()
            fillPaint.color = pColor
            canvas.drawPath(triPath, fillPaint)
            canvas.drawRect(centerX - dp(1f), barTop - dp(2f), centerX + dp(1f), min(h - dp(1f), barBottom + dp(4f)), fillPaint)
        } else {
            // Keep the fixed pointer below the live value.
            fillPaint.color = CmTheme.PARAM_AMBER
            val nx = floor(centerX) - 1f
            canvas.drawRect(nx, h*.65f-dp(7f), nx + dp(2f), h - dp(3f), fillPaint)
        }
        canvas.restore()

        strokePaint.color = if (dragging) CmTheme.PARAM_AMBER else CmTheme.HAIRLINE
        strokePaint.strokeWidth = dp(1f)
        rectF.set(dp(0.5f), dp(0.5f), w - dp(0.5f), h - dp(0.5f))
        canvas.drawRoundRect(rectF, r, r, strokePaint)
    }

    private fun drawGradient(canvas: Canvas, w: Float, h: Float, centerX: Float) {
        val xMin = centerX + offsetForValue(minValue) - offsetPx
        val xMax = centerX + offsetForValue(maxValue) - offsetPx
        if (xMax - xMin < 1f) return
        val spec = gradientStops() ?: return
        val cols = spec.first
        val stops = spec.second
        val barH = barHeightPx(h)
        val barTop = h*.44f
        val shader = LinearGradient(xMin, 0f, xMax, 0f, cols, stops, Shader.TileMode.CLAMP)
        fillPaint.shader = shader
        rectF.set(xMin, barTop, xMax, barTop + barH)
        val radius = dp(3f)
        canvas.save()
        canvas.clipRect(0f, barTop, w, barTop + barH)
        canvas.drawRoundRect(rectF, radius, radius, fillPaint)
        canvas.restore()
        fillPaint.shader = null
    }

    private fun gradientLabel(v: Double): String = when (gradientMode) {
        RulerGradient.CCT -> String.format(Locale.US, "%.0fK", v)
        RulerGradient.TINT -> {
            val iv = v.roundToInt()
            if (iv > 0) "+$iv" else iv.toString()
        }
        RulerGradient.NONE -> ""
    }

    private fun gradientStops(): Pair<IntArray, FloatArray>? {
        val stopVals: DoubleArray
        val stopColors: IntArray
        when (gradientMode) {
            RulerGradient.CCT -> {
                stopVals = doubleArrayOf(2500.0, 4000.0, 5500.0, 6500.0, 10000.0)
                stopColors = intArrayOf(
                    0xFFFF9D4D.toInt(), 0xFFFFD1A3.toInt(), 0xFFFFF6E8.toInt(),
                    0xFFEAF2FF.toInt(), 0xFF9EC5FF.toInt(),
                )
            }
            RulerGradient.TINT -> {
                stopVals = doubleArrayOf(-50.0, 0.0, 50.0)
                stopColors = intArrayOf(0xFF7BE38A.toInt(), 0xFFE8EBF0.toInt(), 0xFFE97BD8.toInt())
            }
            RulerGradient.NONE -> return null
        }
        val lo = minValue
        val hi = maxValue
        if (hi <= lo) return null
        val ts = ArrayList<Float>()
        val cs = ArrayList<Int>()
        fun push(t: Float, c: Int) {
            val tt = t.coerceIn(0f, 1f)
            if (ts.isEmpty() || tt > ts[ts.size - 1] + 1e-4f) {
                ts.add(tt)
                cs.add(c)
            }
        }
        push(0f, colorAtValue(lo, stopVals, stopColors))
        for (i in stopVals.indices) {
            val v = stopVals[i]
            if (v > lo + 1e-6 && v < hi - 1e-6) {
                push(((v - lo) / (hi - lo)).toFloat(), stopColors[i])
            }
        }
        push(1f, colorAtValue(hi, stopVals, stopColors))
        if (ts.size < 2) return null
        return Pair(cs.toIntArray(), ts.toFloatArray())
    }

    private fun colorAtValue(v: Double, stopVals: DoubleArray, stopColors: IntArray): Int {
        if (v <= stopVals[0]) return stopColors[0]
        if (v >= stopVals[stopVals.size - 1]) return stopColors[stopColors.size - 1]
        for (i in 0 until stopVals.size - 1) {
            val a = stopVals[i]
            val b = stopVals[i + 1]
            if (v >= a && v <= b) {
                val t = ((v - a) / (b - a)).toFloat()
                val ca = stopColors[i]
                val cb = stopColors[i + 1]
                val alpha = (Color.alpha(ca) + (Color.alpha(cb) - Color.alpha(ca)) * t).roundToInt()
                val red = (Color.red(ca) + (Color.red(cb) - Color.red(ca)) * t).roundToInt()
                val green = (Color.green(ca) + (Color.green(cb) - Color.green(ca)) * t).roundToInt()
                val blue = (Color.blue(ca) + (Color.blue(cb) - Color.blue(ca)) * t).roundToInt()
                return Color.argb(alpha, red, green, blue)
            }
        }
        return stopColors[stopColors.size - 1]
    }
}

/**
 * 连续快门标尺（P1-7）：
 * - 角度模式：11.25°–360° 线性、步进 0.5°、显示 1 位小数；主刻度 45° 倍数 + 最小边界，标 11.3°/45.0°/90.0°/180.0°/270.0°/360.0°；
 * - 速度模式：分母 [minDen, maxDen]（默认 1..8000）对数连续，主刻度标 1/1, 1/2, …, 1/8000；
 * - 中心固定指针 + 松手提交（onValueCommitted）一次；无惯性；点击无移动也提交当前值。
 */
class ShutterRulerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    var angleMode: Boolean = true
        private set
    var minAngle: Double = ShutterScaleMath.ANGLE_MIN
        private set
    var maxAngle: Double = ShutterScaleMath.ANGLE_MAX
        private set
    var minDen: Double = ShutterScaleMath.SPEED_MIN_DEN
        private set
    var maxDen: Double = ShutterScaleMath.SPEED_MAX_DEN
        private set
    var value: Double = 180.0
        private set

    var interactionEnabled: Boolean = true
        set(v) {
            field = v
            isEnabled = v
            if (!v && dragging) finishInteraction(true)
            invalidate()
        }

    var onInteractionStart: (() -> Unit)? = null
    var onValueChanging: ((Double) -> Unit)? = null
    var onValueCommitted: ((Double) -> Unit)? = null

    val isDragging: Boolean get() = dragging

    private val density = resources.displayMetrics.density
    private var trackLenPx = 0f
    private var offsetPx = 0f
    private var dragging = false
    private var activePointerId = -1
    private var lastTouchX = 0f

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.SQUARE
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = CmTheme.sans
        textAlign = Paint.Align.CENTER
    }
    private val clipPath = Path()
    private val rectF = RectF()
    private val triPath = Path()

    private fun dp(v: Float) = v * density

    private fun ensureTrack(): Float {
        if (trackLenPx <= 0f) trackLenPx = dp(1400f)
        return trackLenPx
    }

    private fun normForValue(v: Double): Float {
        return if (angleMode) {
            val lo = min(minAngle, maxAngle)
            val hi = max(minAngle, maxAngle)
            if (hi <= lo) 0f else ((v.coerceIn(lo, hi) - lo) / (hi - lo)).toFloat()
        } else {
            ShutterScaleMath.denNorm(v, minDen, maxDen).toFloat()
        }
    }

    private fun valueForNorm(norm: Float): Double {
        val n = norm.coerceIn(0f, 1f).toDouble()
        return if (angleMode) {
            val lo = min(minAngle, maxAngle)
            val hi = max(minAngle, maxAngle)
            ShutterScaleMath.quantizeAngle(lo + n * (hi - lo), lo, hi)
        } else {
            ShutterScaleMath.denForNorm(n, minDen, maxDen)
        }
    }

    private fun offsetForValue(v: Double): Float = normForValue(v) * ensureTrack()

    private fun valueForOffset(offset: Float): Double {
        val len = ensureTrack()
        if (len <= 1f) return value
        return valueForNorm((offset / len).coerceIn(0f, 1f))
    }

    fun configure(
        angleMode: Boolean,
        value: Double,
        minAngle: Double,
        maxAngle: Double,
        minDen: Double,
        maxDen: Double,
    ) {
        applyRange(angleMode, minAngle, maxAngle, minDen, maxDen)
        this.value = clampValue(value)
        if (!dragging) offsetPx = offsetForValue(this.value)
        invalidate()
    }

    fun configureRange(angleMode: Boolean, minAngle: Double, maxAngle: Double, minDen: Double, maxDen: Double) {
        applyRange(angleMode, minAngle, maxAngle, minDen, maxDen)
        if (!dragging) {
            this.value = clampValue(this.value)
            offsetPx = offsetForValue(this.value)
        }
        invalidate()
    }

    private fun applyRange(angleMode: Boolean, minAngle: Double, maxAngle: Double, minDen: Double, maxDen: Double) {
        val alo = min(minAngle, maxAngle).coerceIn(ShutterScaleMath.ANGLE_MIN, ShutterScaleMath.ANGLE_MAX)
        val ahi = max(minAngle, maxAngle).coerceIn(alo, ShutterScaleMath.ANGLE_MAX)
        val upperAngle = if (ahi > alo) ahi else ShutterScaleMath.ANGLE_MAX
        val dlo = min(minDen, maxDen).coerceIn(1.0, ShutterScaleMath.SPEED_MAX_DEN)
        val dhi = max(minDen, maxDen).coerceIn(dlo, ShutterScaleMath.SPEED_MAX_DEN)
        val upperDen = if (dhi > dlo) dhi else ShutterScaleMath.SPEED_MAX_DEN
        if (this.angleMode != angleMode || this.minAngle != alo || this.maxAngle != upperAngle ||
            this.minDen != dlo || this.maxDen != upperDen) ticks.clear()
        this.angleMode = angleMode
        this.minAngle = alo
        this.maxAngle = upperAngle
        this.minDen = dlo
        this.maxDen = upperDen
    }

    fun setValue(v: Double) {
        if (dragging) return
        value = clampValue(v)
        offsetPx = offsetForValue(value)
        invalidate()
    }

    private fun clampValue(v: Double): Double = if (angleMode) {
        ShutterScaleMath.quantizeAngle(v, min(minAngle, maxAngle), max(minAngle, maxAngle))
    } else {
        ShutterScaleMath.clampDen(v, minDen, maxDen)
    }

    fun finishInteraction(commit: Boolean) {
        if (!dragging) return
        dragging = false
        activePointerId = -1
        offsetPx = offsetForValue(value)
        if (commit) onValueCommitted?.invoke(value)
        invalidate()
    }

    override fun onDetachedFromWindow() {
        if (dragging) finishInteraction(true)
        super.onDetachedFromWindow()
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        ensureTrack()
        if (!dragging) offsetPx = offsetForValue(value)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!interactionEnabled) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                activePointerId = event.getPointerId(0)
                lastTouchX = event.x
                dragging = true
                offsetPx = offsetForValue(value)
                onInteractionStart?.invoke()
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val idx = event.findPointerIndex(activePointerId)
                if (idx < 0) return true
                val curX = event.getX(idx)
                val dx = curX - lastTouchX
                lastTouchX = curX
                if (abs(dx) > 0.0001f) {
                    offsetPx = (offsetPx - dx).coerceIn(0f, ensureTrack())
                    val nv = valueForOffset(offsetPx)
                    if (abs(nv - value) > 1e-6) {
                        value = nv
                        onValueChanging?.invoke(value)
                    }
                    invalidate()
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                finishInteraction(true)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 2f || h <= 2f) return
        val r = dp(3f)
        clipPath.reset()
        clipPath.addRoundRect(0f, 0f, w, h, r, r, Path.Direction.CW)
        canvas.save()
        canvas.clipPath(clipPath)
        canvas.drawColor(CmTheme.CHROME_BG)

        val centerX = w * 0.5f
        val track = ensureTrack()
        val tall = h >= dp(76f)
        val base = h - dp(5f)
        val majorH = h * if (tall) .40f else .35f
        val labelY = if (tall) base-majorH-dp(8f) else (base-majorH)/2+dp(4f)
        textPaint.textSize = dp(if (tall) 14f else 13f)
        textPaint.color = CmTheme.TEXT_SECONDARY
        if (ticks.isEmpty() || ticksTrack != track) buildTicks(track)
        for (tick in ticks) {
            val x = centerX + tick.position - offsetPx
            if (x < dp(2f) || x > w-dp(2f)) continue
            strokePaint.color = if (tick.major) CmTheme.TEXT_PRIMARY else CmTheme.withAlpha(CmTheme.TEXT_SECONDARY, .58f)
            strokePaint.strokeWidth = dp(if (tick.major) 1.5f else 1f)
            canvas.drawLine(x, base - if (tick.major) majorH else majorH*.52f, x, base, strokePaint)
            if (tick.label.isEmpty()) continue
            val half = textPaint.measureText(tick.label)*.5f
            if (x < half || x > w-half || (!tall && abs(x-centerX) < half+dp(49f))) continue
            canvas.drawText(tick.label, x, labelY, textPaint)
        }
        fillPaint.color = CmTheme.PARAM_AMBER
        canvas.drawRect(centerX-dp(1f),base-majorH-dp(3f),centerX+dp(1f),base+dp(1f),fillPaint)
        canvas.restore()

        strokePaint.color = if (dragging) CmTheme.PARAM_AMBER else CmTheme.HAIRLINE
        strokePaint.strokeWidth = dp(1f)
        rectF.set(dp(0.5f), dp(0.5f), w - dp(0.5f), h - dp(0.5f))
        canvas.drawRoundRect(rectF, r, r, strokePaint)
    }

    private class Tick(val position: Float, val major: Boolean, val label: String)
    private val ticks = ArrayList<Tick>()
    private var ticksTrack = 0f

    // Cache the scale in track coordinates. Only the viewport moves during a drag.
    private fun buildTicks(track: Float) {
        ticks.clear()
        ticksTrack = track
        val lo = if (angleMode) minAngle else minDen
        val hi = if (angleMode) maxAngle else maxDen
        fun label(v: Double) = if (angleMode) ShutterScaleMath.formatAngle(v) else ShutterScaleMath.formatDen(v)
        ticks.add(Tick(0f, true, label(lo)))
        var last = 0f
        val preferred = intArrayOf(25,50,60,100,120,250,500,1000,2000,4000,8000)
        fun anchor(v: Double) {
            if (v <= lo || v > hi) return
            val x = normForValue(v)*track
            val spacing = dp(if (v >= 1000) 68f else 51f)
            if (!angleMode && v < hi) {
                val next = preferred.firstOrNull { it >= v }
                if (next != null && next > v && next <= hi && normForValue(next.toDouble())*track-x < spacing) return
            }
            if (v < hi && (x-last < spacing || track-x < spacing)) return
            val n = max(1, ((x-last)/dp(11f)).roundToInt())
            for (j in 1 until n) ticks.add(Tick(last+(x-last)*j/n,false,""))
            ticks.add(Tick(x,true,if (x-last >= spacing) label(v) else ""))
            last = x
        }
        if (angleMode) {
            for (v in 15..360 step 15) if (v < hi) anchor(v.toDouble())
        } else {
            val extra = intArrayOf(3,5,6,10,12,20,25,40,70,80,90,144,160,180,200,240,300,350,400,450,
                600,700,800,900,1200,1500,1800,2500,3000,3500,5000,6000,7000)
            for (v in (ShutterScaleMath.SPEED_TICKS + extra).sortedArray()) if (v < hi) anchor(v.toDouble())
        }
        anchor(hi)
    }
}

/**
 * 顶部原位参数调节面板（对齐 iPad `CMParameterWheelView`，契约 P1-5/1-6/1-7/1-14/P2-2）：
 * - 主读数对齐游标，模式和操作列共享行高。
 * - ISO：预设动态区间芯片（水平滚动）+ TickRulerView；
 * - WB：左列 [色温|色调] 分段，右列动态预设芯片 + 2500K–10000K 冷暖渐变条/Tint 绿-中性-品红渐变条 + TickRulerView（220ms 扫光、数值滚动）；
 * - SHUTTER：左列 [角度|速度] 分段 + 快速 chips，右列连续 ShutterRulerView（角度 11.25–360 步进 0.5°；速度 1..8000 对数）；约 30Hz 节流，松手补发 onWheelCommit；
 * - LENS：左列镜头芯片 + 实时倍率/镜头徽标，右列水平 ZoomRulerView；
 * - DISCRETE_FPS：离散档位芯片 + 录像中禁用提示；
 */
class ParameterWheelView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : FrameLayout(context, attrs) {

    interface Listener {
        fun onWheelValue(slot: TopParamSlot, value: Double, label: String, isAuto: Boolean)
        fun onWheelCommit(slot: TopParamSlot, value: Double, isAuto: Boolean) {}
        fun onWheelAuto(slot: TopParamSlot, isAuto: Boolean)
        fun onWheelDismiss()
        fun onWheelSelectLens(cameraId: String, lockLens: Boolean)
        fun onWheelEnableAutoLens()
        fun onWheelBeginZoom()
        fun onWheelUpdateZoomTarget(globalZoom: Float)
        fun onWheelEndZoom(finalZoom: Float)
        fun onWheelSelectShootingFps(num: Int, den: Int)
        fun onWheelShutterModeChanged(mode: ShutterDisplayMode)
        fun onWheelSelectShutterSpeedDen(den: Int, isAuto: Boolean)
        fun onWheelSelectShutterAngle(angle: Float, isAuto: Boolean)
    }

    var listener: Listener? = null
    var activeSlot: TopParamSlot? = null
        private set
    val isZoomInteracting: Boolean get() = mode == Mode.LENS && zoomRuler.isInteracting

    /** 契约 §4.3 D：任何连续拖动/滑行 settle 中为 true；commit 后 false。 */
    val isDragging: Boolean
        get() = when (mode) {
            Mode.STANDARD -> tickRuler.isDragging
            Mode.DUAL_SHUTTER -> shutterRuler.isDragging
            Mode.LENS -> zoomRuler.isInteracting
            else -> false
        }

    /** WB 子模：true = 色调（Tint），false = 色温（CCT）。A4 据此解释 value 单位（tint 整数 vs Kelvin 整数）。 */
    val isWbTintMode: Boolean get() = mode == Mode.STANDARD && activeSlot == TopParamSlot.WB && wbTintMode

    /** 当前范围是否不可用（showRangeUnavailable）。 */
    val isRangeUnavailable: Boolean get() = rangeUnavailable

    private enum class Mode { NONE, STANDARD, DISCRETE_FPS, DUAL_SHUTTER, LENS }

    private val density = resources.displayMetrics.density
    private var mode = Mode.NONE
    private var rangeUnavailable = false

    // 共享状态
    private var isAuto = false
    private var supportsAuto = false
    private var currentValue = 0.0
    private var minValue = 0.0
    private var maxValue = 100.0
    private var stepValue = 1.0
    private var presetValues: List<Double> = emptyList()
    private var presetTitles: List<String> = emptyList()
    private var lastEmitTime = 0L

    // 最近相机确认值（写失败回滚）
    private var confirmedIso = 0.0
    private var confirmedIsoAuto = false
    private var confirmedWbKelvin = 0.0
    private var confirmedWbAuto = false
    private var confirmedTint = 0.0
    private var confirmedTintAuto = false
    private var confirmedShutterAngle = 180.0
    private var confirmedShutterDen = 48.0
    private var confirmedShutterAuto = false

    // WB 子模缓存
    private var wbTintMode = false
    private var wbKelvinMin = 0
    private var wbKelvinMax = 0
    private var wbKelvin = 0
    private var wbKelvinAuto = false
    private var wbKelvinStep = 50.0
    private var wbKelvinPresets: List<Double> = emptyList()
    private var wbKelvinPresetTitles: List<String> = emptyList()
    private var tintMin = 0
    private var tintMax = 0
    private var tintValue = 0
    private var tintAuto = false

    // 镜头 / 变焦
    private var dynamicLenses: List<CameraLens> = emptyList()
    private var activeLensCameraId: String? = null
    private var isLensLocked = false
    private var hasAutoChip = false
    private var opticalStops: List<Float> = listOf(0.5f, 1f)

    // 帧率
    private var fpsOptions: List<ShootingFrameRateOption> = emptyList()
    private var fpsRecordingLocked = false

    // 快门
    private var shutterMode = ShutterDisplayMode.ANGLE
    private var currentShutterSpeedDen = 48
    private var currentShutterAngle = 180.0
    private var shutterPresetsExpanded = false
    private var shutterSpeedOptions: List<Int> = emptyList()
    private var shutterAngleOptions: List<Float> = emptyList()
    private var feasibleMinDen = 1.0
    private var feasibleMaxDen = 8000.0
    private var feasibleMinAngle = ShutterScaleMath.ANGLE_MIN
    private var feasibleMaxAngle = ShutterScaleMath.ANGLE_MAX

    // 数值滚动（WB）
    private var valueRollAnimator: ValueAnimator? = null
    private var displayedLiveValue = 0.0

    private val titleLabel = makeLabel(context, 13f, CmTheme.TEXT_SECONDARY, CmTheme.sansBold).apply {
        id = R.id.wheel_title
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
        letterSpacing = 0.09f
        ellipsize = TextUtils.TruncateAt.END
    }
    private val liveValueLabel = makeLabel(context, 16f, CmTheme.PARAM_AMBER, CmTheme.mono).apply {
        id = R.id.wheel_live_value
        CmTheme.tabular(this)
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
        isSingleLine = true
        ellipsize = TextUtils.TruncateAt.END
    }
    private val autoButton = makeLabel(context, 15f, CmTheme.TEXT_SECONDARY, CmTheme.sansBold).apply {
        id = R.id.wheel_auto_btn
        gravity = Gravity.CENTER
        letterSpacing = 0.05f
    }
    private val presetsScroll = HorizontalScrollView(context).apply {
        id = R.id.wheel_presets
        isHorizontalFadingEdgeEnabled = true
        setFadingEdgeLength(dpInt(30f))
        isHorizontalScrollBarEnabled = false
        overScrollMode = OVER_SCROLL_NEVER
        clipToPadding = false
    }
    private val presetsRow = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    private val presetButtons = ArrayList<TextView>()
    private var revealPreset = false
    private val tickRuler = TickRulerView(context).apply { id = R.id.wheel_tick_ruler }
    private val shutterRuler = ShutterRulerView(context).apply {
        id = R.id.wheel_shutter_ruler
        visibility = GONE
    }
    private val zoomReadout = makeLabel(context, 18f, CmTheme.PARAM_AMBER, CmTheme.sansBold).apply {
        id = R.id.wheel_zoom_readout
        CmTheme.tabular(this)
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
        ellipsize = TextUtils.TruncateAt.END
    }
    private val zoomLensBadge = makeLabel(context, 10f, CmTheme.TEXT_SECONDARY, CmTheme.sansMedium).apply {
        id = R.id.wheel_zoom_lens_badge
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
        ellipsize = TextUtils.TruncateAt.END
    }
    private val zoomRuler = ZoomRulerView(context, ZoomRulerView.Orientation.HORIZONTAL).apply {
        id = R.id.wheel_zoom_ruler
        visibility = GONE
    }
    private val shutterAngleBtn = makeLabel(context, 14f, CmTheme.TEXT_SECONDARY, CmTheme.sansBold).apply {
        id = R.id.wheel_shutter_angle_btn
        gravity = Gravity.CENTER
        visibility = GONE
    }
    private val shutterSpeedBtn = makeLabel(context, 14f, CmTheme.TEXT_SECONDARY, CmTheme.sansBold).apply {
        id = R.id.wheel_shutter_speed_btn
        gravity = Gravity.CENTER
        visibility = GONE
    }
    private val wbTempBtn = makeLabel(context, 14f, CmTheme.TEXT_SECONDARY, CmTheme.sansBold).apply {
        id = R.id.wheel_wb_temp_btn
        gravity = Gravity.CENTER
        visibility = GONE
    }
    private val wbTintBtn = makeLabel(context, 14f, CmTheme.TEXT_SECONDARY, CmTheme.sansBold).apply {
        id = R.id.wheel_wb_tint_btn
        gravity = Gravity.CENTER
        visibility = GONE
    }
    private val discreteHint = makeLabel(context, 10f, CmTheme.TEXT_SECONDARY, CmTheme.sansMedium).apply {
        id = R.id.wheel_discrete_hint
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
        visibility = GONE
    }
    private val doneButton = makeLabel(context, 15f, CmTheme.TEXT_PRIMARY, CmTheme.sansBold).apply {
        id = R.id.wheel_done_btn
        gravity = Gravity.CENTER
        letterSpacing = 0.05f
    }
    private val bottomDivider = View(context).apply { setBackgroundColor(CmTheme.HAIRLINE) }

    init {
        background = CmTheme.finish(CmTheme.Finish.PANEL, stroke = 1)
        isClickable = true
        setOnClickListener { listener?.onWheelDismiss() }
        presetsScroll.addView(presetsRow, FrameLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT))
        addView(titleLabel)
        addView(autoButton)
        addView(presetsScroll)
        addView(tickRuler)
        addView(shutterRuler)
        addView(zoomLensBadge)
        addView(zoomRuler)
        addView(liveValueLabel)
        addView(zoomReadout)
        liveValueLabel.gravity = Gravity.CENTER
        titleLabel.gravity = Gravity.CENTER
        zoomReadout.gravity = Gravity.CENTER
        zoomLensBadge.gravity = Gravity.CENTER
        zoomLensBadge.isSingleLine = false
        zoomLensBadge.maxLines = 2
        zoomReadout.setBackgroundColor(CmTheme.CHROME_BG)
        addView(shutterAngleBtn)
        addView(shutterSpeedBtn)
        addView(wbTempBtn)
        addView(wbTintBtn)
        addView(discreteHint)
        addView(doneButton)
        addView(bottomDivider)

        attachTap(autoButton) { handleAutoTap() }
        attachTap(doneButton) {
            listener?.onWheelDismiss()
        }
        attachTap(shutterAngleBtn) { setShutterMode(ShutterDisplayMode.ANGLE) }
        attachTap(shutterSpeedBtn) { setShutterMode(ShutterDisplayMode.SPEED) }
        attachTap(wbTempBtn) { switchWbSubMode(false) }
        attachTap(wbTintBtn) { switchWbSubMode(true) }

        tickRuler.onDragStarted = {
            updatePresetHighlights()
            cancelValueRoll()
            if (isAuto && supportsAuto) {
                isAuto = false
                updateAutoButtonStyle()
            }
        }
        tickRuler.onValueChanging = { v -> onRulerValueChanging(v) }
        tickRuler.onValueSettled = { v -> onRulerValueSettled(v) }

        shutterRuler.onInteractionStart = {
            if (isAuto) {
                isAuto = false
                updateAutoButtonStyle()
            }
        }
        shutterRuler.onValueChanging = { v -> onShutterValueChanging(v) }
        shutterRuler.onValueCommitted = { v -> onShutterCommitted(v) }

        zoomRuler.onBeginInteraction = {
            updateZoomReadout()
            listener?.onWheelBeginZoom()
        }
        zoomRuler.onZoomChanged = { z ->
            currentValue = z.toDouble()
            updateZoomReadout()
            listener?.onWheelUpdateZoomTarget(z)
        }
        zoomRuler.onEndInteraction = { z ->
            currentValue = z.toDouble()
            updateZoomReadout()
            listener?.onWheelEndZoom(z)
        }

        refreshLanguage()
        applyModeVisibility()
    }

    private fun dp(v: Float) = v * density
    private fun dpInt(v: Float): Int = (v * density).roundToInt()

    private fun cancelValueRoll() {
        valueRollAnimator?.cancel()
        valueRollAnimator = null
    }

    // ---------------------------------------------------------------- 语言刷新

    fun refreshLanguage() {
        doneButton.text = L10n.string(context, "wheel.done")
        styleTile(doneButton, CmTheme.SURFACE_HIGHLIGHT, CmTheme.HAIRLINE, CmTheme.TEXT_PRIMARY)
        shutterAngleBtn.text = L10n.string(context, "shutter.mode_angle")
        shutterSpeedBtn.text = L10n.string(context, "shutter.mode_speed")
        wbTempBtn.text = L10n.string(context, "x.wheel.wb_temp")
        wbTintBtn.text = L10n.string(context, "x.wheel.wb_tint")
        discreteHint.text = L10n.string(context, "wheel.fps_locked_recording")
        updateAutoButtonStyle()
        updateShutterModeStyles()
        updateWbModeStyles()
        when (mode) {
            Mode.LENS -> {
                titleLabel.text = titleForStandardSlot(TopParamSlot.LENS)
                rebuildPresetButtons()
                updateZoomReadout()
            }
            Mode.DISCRETE_FPS -> {
                titleLabel.text = L10n.string(context, "wheel.title_record_fps")
                rebuildPresetButtons()
            }
            Mode.DUAL_SHUTTER -> rebuildShutterPresetList()
            Mode.STANDARD -> {
                val slot = activeSlot
                if (slot != null) titleLabel.text = titleForStandardSlot(slot)
                rebuildPresetButtons()
                updateLiveValueText()
            }
            Mode.NONE -> Unit
        }
        requestLayout()
    }

    private fun titleForStandardSlot(slot: TopParamSlot): String = when (slot) {
        TopParamSlot.FPS -> L10n.string(context, "wheel.title_fps")
        TopParamSlot.SHUTTER -> L10n.string(context, "wheel.title_shutter")
        TopParamSlot.LENS -> L10n.string(context, "wheel.title_lens")
        TopParamSlot.ISO -> L10n.string(context, "wheel.title_iso")
        TopParamSlot.WB -> L10n.string(context, "wheel.title_wb")
    }

    // ---------------------------------------------------------------- 配置入口

    /**
     * ISO / WB 标准配置（P1-14 冻结签名）：范围/步进/预设全部来自相机回报，禁止硬编码回退范围。
     * Tint 为 WB 子模（slot=WB，value 为 tint 整数）。
     */
    fun configureForSlot(
        slot: TopParamSlot,
        currentValue: Double,
        auto: Boolean,
        minValue: Double,
        maxValue: Double,
        stepValue: Double,
        presetValues: List<Double>,
        presetTitles: List<String>,
    ) {
        if (slot != TopParamSlot.ISO && slot != TopParamSlot.WB) return
        cancelValueRoll()
        activeSlot = slot
        mode = Mode.STANDARD
        rangeUnavailable = false
        if (slot == TopParamSlot.WB) wbTintMode = false
        if (slot == TopParamSlot.ISO) {
            confirmedIso = currentValue
            confirmedIsoAuto = auto
        } else {
            confirmedWbKelvin = currentValue
            confirmedWbAuto = auto
            wbKelvinMin = minValue.roundToInt()
            wbKelvinMax = maxValue.roundToInt()
            wbKelvin = currentValue.roundToInt()
            wbKelvinAuto = auto
            wbKelvinStep = if (stepValue > 0) stepValue else 50.0
            wbKelvinPresets = presetValues
            wbKelvinPresetTitles = presetTitles
        }
        applyStandardConfig(slot, currentValue, auto, minValue, maxValue, stepValue, presetValues, presetTitles, animate = true)
        requestLayout()
    }

    @Deprecated("Use configureForSlot with camera-reported range (P1-14)")
    fun configureForSlot(slot: TopParamSlot, currentValue: Double, auto: Boolean) {
        // 不再使用硬编码范围：未传范围时显式标记不可用，等待 A4 收到相机范围后重新 configureForSlot。
        showRangeUnavailable(slot)
    }

    private fun applyStandardConfig(
        slot: TopParamSlot,
        value: Double,
        auto: Boolean,
        minV: Double,
        maxV: Double,
        step: Double,
        presets: List<Double>,
        presetTitlesIn: List<String>,
        animate: Boolean,
    ) {
        rangeUnavailable = false
        activeSlot = slot
        mode = Mode.STANDARD
        supportsAuto = true
        isAuto = auto
        minValue = min(minV, maxV)
        maxValue = max(minV, maxV)
        if (maxValue <= minValue) maxValue = minValue + 1.0
        stepValue = if (step > 0.0) step else 1.0
        presetValues = presets
        presetTitles = presetTitlesIn
        currentValue = if (auto && slot == TopParamSlot.ISO) value else value.coerceIn(minValue, maxValue)
        titleLabel.text = titleForStandardSlot(slot)
        tickRuler.interactionEnabled = true
        tickRuler.gradientMode = if (slot == TopParamSlot.WB && !wbTintMode) {
            TickRulerView.RulerGradient.CCT
        } else if (slot == TopParamSlot.WB) {
            TickRulerView.RulerGradient.TINT
        } else {
            TickRulerView.RulerGradient.NONE
        }
        tickRuler.labelEveryTicks = if (slot == TopParamSlot.WB) (if (wbTintMode) 25 else 20) else 0
        val rulerValue = currentValue.coerceIn(minValue, maxValue)
        tickRuler.configure(minValue, maxValue, stepValue, rulerValue)
        applyModeVisibility()
        updateAutoButtonStyle()
        setInteractionEnabled(true)
        updateShutterModeStyles()
        updateWbModeStyles()
        rebuildPresetButtons()
        displayedLiveValue = currentValue
        updateLiveValueText(animateRoll = animate && slot == TopParamSlot.WB && !wbTintMode)
        if (animate && slot == TopParamSlot.WB && !wbTintMode) tickRuler.startWbSweep()
    }

    /** 离散拍摄帧率档位（与监看预览帧率解耦）；录像中禁用并提示。 */
    fun configureForDiscreteFPS(
        options: List<ShootingFrameRateOption>,
        currentNum: Int,
        currentDen: Int,
        isRecording: Boolean,
    ) {
        cancelValueRoll()
        activeSlot = TopParamSlot.FPS
        mode = Mode.DISCRETE_FPS
        rangeUnavailable = false
        supportsAuto = false
        isAuto = false
        setInteractionEnabled(true)
        fpsRecordingLocked = isRecording
        fpsOptions = options
        val den = if (currentDen > 0) currentDen else 1
        val curFps = if (den > 0) currentNum.toDouble() / den.toDouble() else currentNum.toDouble()
        currentValue = curFps
        presetTitles = options.map { it.displayLabel }
        presetValues = options.map { it.value }
        titleLabel.text = L10n.string(context, "wheel.title_record_fps")
        discreteHint.text = L10n.string(context, "wheel.fps_locked_recording")
        applyModeVisibility()
        updateAutoButtonStyle()
        rebuildPresetButtons()
        applyFpsChipLock()
        updateLiveValueText()
        requestLayout()
    }

    private fun applyFpsChipLock() {
        val lock = mode == Mode.DISCRETE_FPS && fpsRecordingLocked
        if (mode != Mode.DISCRETE_FPS) return
        for (b in presetButtons) {
            b.isEnabled = !lock
            b.alpha = if (lock) 0.45f else 1f
        }
    }

    /**
     * 快门双模式（P1-7）：角度 11.25–360 步进 0.5 显示 1 位小数；速度 [feasibleMinDen, feasibleMaxDen] 对数连续。
     * availableSpeedDens / availableAngles 来自相机可用集合；minDen/maxDen 可选传入相机快门范围（0 = 由可用集合推导，空则 1..8000）。
     */
    fun configureForShutter(
        mode: ShutterDisplayMode,
        speedDen: Int,
        angle: Float,
        auto: Boolean,
        availableSpeedDens: List<Int>,
        availableAngles: List<Float>,
        minDen: Int = 0,
        maxDen: Int = 0,
    ) {
        cancelValueRoll()
        activeSlot = TopParamSlot.SHUTTER
        this.mode = Mode.DUAL_SHUTTER
        rangeUnavailable = false
        supportsAuto = true
        isAuto = auto
        shutterMode = mode
        val dens = availableSpeedDens.filter { it > 0 }
        feasibleMinDen = when {
            minDen > 0 -> minDen.toDouble()
            dens.isNotEmpty() -> dens.min().toDouble()
            else -> 1.0
        }.coerceIn(1.0, 8000.0)
        feasibleMaxDen = when {
            maxDen > 0 -> maxDen.toDouble()
            dens.isNotEmpty() -> dens.max().toDouble()
            else -> 8000.0
        }.coerceIn(feasibleMinDen, 8000.0)
        feasibleMinAngle = if (availableAngles.isNotEmpty()) {
            availableAngles.min().toDouble().coerceIn(ShutterScaleMath.ANGLE_MIN, ShutterScaleMath.ANGLE_MAX)
        } else {
            ShutterScaleMath.ANGLE_MIN
        }
        feasibleMaxAngle = if (availableAngles.isNotEmpty()) {
            availableAngles.max().toDouble().coerceIn(feasibleMinAngle, ShutterScaleMath.ANGLE_MAX)
        } else {
            ShutterScaleMath.ANGLE_MAX
        }
        currentShutterSpeedDen = if (speedDen > 0) speedDen else 48
        currentShutterAngle = ShutterScaleMath.quantizeAngle(
            if (angle > 0.1f) angle.toDouble() else 180.0,
            feasibleMinAngle,
            feasibleMaxAngle,
        )
        shutterSpeedOptions = availableSpeedDens.ifEmpty { listOf(24, 30, 48, 50, 60, 100, 120, 250, 500) }
            .filter { it.toDouble() in feasibleMinDen..feasibleMaxDen }
        shutterAngleOptions = availableAngles.ifEmpty { listOf(11.25f, 22.5f, 45f, 90f, 144f, 172.8f, 180f, 270f, 360f) }
        confirmedShutterDen = currentShutterSpeedDen.toDouble()
        confirmedShutterAngle = currentShutterAngle
        confirmedShutterAuto = auto
        if (shutterRuler.isDragging) {
            // 用户拖动中：不覆盖当前实时值，仅缓存新范围（松手提交后由回读为准）。
            shutterRuler.configureRange(
                shutterMode == ShutterDisplayMode.ANGLE,
                feasibleMinAngle, feasibleMaxAngle, feasibleMinDen, feasibleMaxDen,
            )
        } else {
            val targetValue = if (shutterMode == ShutterDisplayMode.SPEED) {
                currentShutterSpeedDen.toDouble().coerceIn(feasibleMinDen, feasibleMaxDen).also { currentShutterSpeedDen = it.roundToInt() }
            } else {
                currentShutterAngle
            }
            currentValue = targetValue
            shutterRuler.configure(
                shutterMode == ShutterDisplayMode.ANGLE,
                targetValue,
                feasibleMinAngle, feasibleMaxAngle, feasibleMinDen, feasibleMaxDen,
            )
        }
        tickRuler.gradientMode = TickRulerView.RulerGradient.NONE
        discreteHint.visibility = GONE
        updateShutterModeStyles()
        rebuildShutterPresetList()
        applyModeVisibility()
        updateAutoButtonStyle()
        setInteractionEnabled(true)
        updateLiveValueText()
        requestLayout()
    }

    fun configureForLensPicker(
        lenses: List<CameraLens>,
        activeCameraId: String?,
        lensLocked: Boolean,
        zoomFactor: Float,
        zoomMin: Float,
        zoomMax: Float,
        opticalStops: List<Float>,
    ) {
        cancelValueRoll()
        activeSlot = TopParamSlot.LENS
        mode = Mode.LENS
        rangeUnavailable = false
        isAuto = false
        supportsAuto = false
        isLensLocked = lensLocked
        setInteractionEnabled(true)
        dynamicLenses = lenses
        activeLensCameraId = activeCameraId
        this.opticalStops = opticalStops
        val activeLens = lenses.firstOrNull { !activeCameraId.isNullOrEmpty() && it.cameraId == activeCameraId }
            ?: lenses.firstOrNull()
        val frontActive = activeLens?.isFront == true ||
            (activeLens == null && isFrontCameraId(activeCameraId))
        zoomRuler.setMainLensStop(resolveMainLensStop(lenses, activeCameraId, frontActive))

        val titles = ArrayList<String>()
        val vals = ArrayList<Double>()
        if (lenses.isEmpty()) {
            titles.add(L10n.string(context, "hud.no_camera"))
            vals.add(0.0)
        }
        hasAutoChip = lenses.size > 1
        if (hasAutoChip) {
            titles.add(L10n.string(context, "lens.auto_switch_chip"))
            vals.add(0.0)
        }
        for (lens in lenses) {
            titles.add(LensNaming.displayName(context, lens))
            vals.add((if (lens.opticalZoomFactor > 0.05f) lens.opticalZoomFactor else 1f).toDouble())
        }
        presetTitles = titles
        presetValues = vals

        zoomRuler.configureMinZoom(zoomMin, zoomMax, opticalStops)
        currentValue = zoomFactor.coerceIn(zoomMin, max(zoomMin + 0.05f, zoomMax)).toDouble()
        zoomRuler.setZoomFromUserAction(currentValue.toFloat(), false)

        applyModeVisibility()
        updateAutoButtonStyle()
        rebuildPresetButtons()
        if (lenses.isEmpty()) presetButtons.firstOrNull()?.isEnabled = false
        updateZoomReadout()
        requestLayout()
    }

    /** 相机回读同步进已打开的镜头/变焦面板（拖动中自动忽略）。 */
    fun syncLensStateFromCamera(
        state: CameraState,
        lensLocked: Boolean,
        effectiveMinZoom: Float = 0f,
        effectiveMaxZoom: Float = 0f,
    ) {
        if (mode != Mode.LENS) return
        val changed = isLensLocked != lensLocked || activeLensCameraId != state.activeCameraId
        isLensLocked = lensLocked
        activeLensCameraId = state.activeCameraId
        val zoomMin = if (effectiveMinZoom > 0f && effectiveMaxZoom >= effectiveMinZoom) effectiveMinZoom else state.currentZoomMin
        val zoomMax = if (effectiveMinZoom > 0f && effectiveMaxZoom >= effectiveMinZoom) effectiveMaxZoom else state.currentZoomMax
        if (state.availableLenses != dynamicLenses && !zoomRuler.isInteracting) {
            configureForLensPicker(state.availableLenses, state.activeCameraId, lensLocked,
                state.zoomFactor, zoomMin, zoomMax,
                if (state.isFrontCameraActive) listOf(1f) else state.rearOpticalZoomStops.ifEmpty { listOf(1f) })
            return
        }
        zoomRuler.configureMinZoom(
            zoomMin,
            zoomMax,
            if (state.isFrontCameraActive) listOf(1f) else state.rearOpticalZoomStops.ifEmpty { listOf(1f) },
        )
        zoomRuler.setMainLensStop(
            resolveMainLensStop(state.availableLenses, state.activeCameraId, state.isFrontCameraActive),
        )
        if (!changed && abs(currentValue-state.zoomFactor) < .0001) return
        if (!zoomRuler.isInteracting && state.zoomFactor > 0.1f) {
            currentValue = state.zoomFactor.toDouble()
            zoomRuler.setZoomFromCamera(state.zoomFactor, true)
        }
        updateZoomReadout()
        if (changed) updatePresetHighlights()
    }

    private fun isFrontCameraId(cameraId: String?): Boolean {
        val lower = cameraId?.lowercase(Locale.ROOT) ?: return false
        return lower.contains("front") || lower.contains("selfie")
    }

    // ---------------------------------------------------------------- 相机回读同步（P1-14）

    fun syncIsoStateFromCamera(min: Int, max: Int, iso: Int, auto: Boolean) {
        if (min <= 0 || max < min) {
            if (mode == Mode.STANDARD && activeSlot == TopParamSlot.ISO) showRangeUnavailable(TopParamSlot.ISO)
            return
        }
        if (mode != Mode.STANDARD || activeSlot != TopParamSlot.ISO) return
        confirmedIso = iso.toDouble()
        confirmedIsoAuto = auto
        if (isDragging) return
        val lo = min.toDouble()
        val hi = max.toDouble()
        val step = if (max <= 1600) 10.0 else if (max <= 6400) 25.0 else 50.0
        val presets = listOf(lo, 100.0, 200.0, 400.0, 800.0, 1600.0, 3200.0, 6400.0, hi)
            .filter { it >= lo && it <= hi }.distinct().sorted()
        val titles = presets.map { it.roundToInt().toString() }
        val rangeChanged = rangeUnavailable || minValue != lo || maxValue != hi ||
            abs(stepValue - step) > 1e-6 || presetValues != presets
        if (rangeChanged) {
            cancelValueRoll()
            applyStandardConfig(TopParamSlot.ISO, iso.toDouble(), auto, lo, hi, step, presets, titles, animate = false)
            requestLayout()
        } else {
            isAuto = auto
            currentValue = if (auto) iso.toDouble() else iso.toDouble().coerceIn(minValue, maxValue)
            updateAutoButtonStyle()
            setInteractionEnabled(true)
            updatePresetHighlights()
            tickRuler.setValue(currentValue.coerceIn(minValue, maxValue), true)
            displayedLiveValue = currentValue
            updateLiveValueText()
        }
    }

    fun syncWbStateFromCamera(kelvinMin: Int, kelvinMax: Int, kelvin: Int, auto: Boolean) {
        if (kelvinMin <= 0 || kelvinMax < kelvinMin) {
            if (mode == Mode.STANDARD && activeSlot == TopParamSlot.WB && !wbTintMode) showRangeUnavailable(TopParamSlot.WB)
            return
        }
        wbKelvinMin = kelvinMin
        wbKelvinMax = kelvinMax
        wbKelvin = kelvin
        wbKelvinAuto = auto
        confirmedWbKelvin = kelvin.toDouble()
        confirmedWbAuto = auto
        if (mode != Mode.STANDARD || activeSlot != TopParamSlot.WB || wbTintMode) {
            updateWbModeStyles()
            return
        }
        if (isDragging) return
        val lo = kelvinMin.toDouble()
        val hi = kelvinMax.toDouble()
        val step = if (hi - lo > 4000) 50.0 else 25.0
        val presets = listOf(3200.0, 4300.0, 5000.0, 5600.0, 6500.0, 7500.0)
            .filter { it >= lo && it <= hi }.ifEmpty { listOf(lo, hi) }
        val titles = presets.map { "${it.roundToInt()}K" }
        wbKelvinStep = step
        wbKelvinPresets = presets
        wbKelvinPresetTitles = titles
        val rangeChanged = rangeUnavailable || minValue != lo || maxValue != hi ||
            abs(stepValue - step) > 1e-6 || presetValues != presets
        if (rangeChanged) {
            cancelValueRoll()
            applyStandardConfig(TopParamSlot.WB, kelvin.toDouble(), auto, lo, hi, step, presets, titles, animate = false)
            requestLayout()
        } else {
            isAuto = auto
            currentValue = kelvin.toDouble().coerceIn(minValue, maxValue)
            updateAutoButtonStyle()
            setInteractionEnabled(true)
            updatePresetHighlights()
            tickRuler.setValue(currentValue, true)
            displayedLiveValue = currentValue
            updateLiveValueText()
        }
    }

    fun syncTintStateFromCamera(tintMin: Int, tintMax: Int, tint: Int, auto: Boolean) {
        val valid = tintMin < tintMax || tintMin != 0 || tintMax != 0
        this.tintMin = tintMin
        this.tintMax = tintMax
        this.tintValue = tint
        this.tintAuto = auto
        if (valid) {
            confirmedTint = tint.toDouble()
            confirmedTintAuto = auto
        }
        updateWbModeStyles()
        if (mode != Mode.STANDARD || activeSlot != TopParamSlot.WB) return
        if (!valid) {
            // 颜色范围未收到 → Tint 子模禁用；若当前在 Tint 则切回色温。
            if (wbTintMode) {
                wbTintMode = false
                if (wbKelvinMin > 0 && wbKelvinMax >= wbKelvinMin) {
                    applyWbKelvinInternal(animate = false)
                    requestLayout()
                } else {
                    showRangeUnavailable(TopParamSlot.WB)
                }
            }
            return
        }
        if (!wbTintMode || isDragging) return
        val lo = min(tintMin, tintMax).toDouble()
        val hi = max(tintMin, tintMax).toDouble()
        val presets = listOf(-50.0, -25.0, 0.0, 25.0, 50.0).filter { it >= lo && it <= hi }.ifEmpty { listOf(lo, hi) }
        val titles = presets.map { tintText(it) }
        val rangeChanged = rangeUnavailable || minValue != lo || maxValue != hi || presetValues != presets
        if (rangeChanged) {
            applyStandardConfig(TopParamSlot.WB, tint.toDouble().coerceIn(lo, hi), auto, lo, hi, 1.0, presets, titles, animate = false)
            tickRuler.gradientMode = TickRulerView.RulerGradient.TINT
            tickRuler.labelEveryTicks = 25
            requestLayout()
        } else {
            isAuto = auto
            currentValue = tint.toDouble().coerceIn(minValue, maxValue)
            updateAutoButtonStyle()
            updatePresetHighlights()
            tickRuler.setValue(currentValue, true)
            displayedLiveValue = currentValue
            updateLiveValueText()
        }
    }

    /** 未收到相机范围时：标题/实时值 "--"，标尺/预设/AUTO 禁用（alpha 0.4，不响应拖动/点击）。 */
    fun showRangeUnavailable(slot: TopParamSlot) {
        cancelValueRoll()
        activeSlot = slot
        rangeUnavailable = true
        if (slot == TopParamSlot.WB) wbTintMode = false
        mode = when (slot) {
            TopParamSlot.FPS -> Mode.DISCRETE_FPS
            TopParamSlot.SHUTTER -> Mode.DUAL_SHUTTER
            TopParamSlot.LENS -> Mode.LENS
            else -> Mode.STANDARD
        }
        isAuto = false
        supportsAuto = slot == TopParamSlot.ISO || slot == TopParamSlot.WB || slot == TopParamSlot.SHUTTER
        presetValues = emptyList()
        presetTitles = emptyList()
        currentValue = 0.0
        titleLabel.text = titleForStandardSlot(slot)
        tickRuler.gradientMode = TickRulerView.RulerGradient.NONE
        discreteHint.visibility = GONE
        applyModeVisibility()
        updateAutoButtonStyle()
        updateShutterModeStyles()
        updateWbModeStyles()
        rebuildPresetButtons()
        displayedLiveValue = 0.0
        liveValueLabel.setTextIfChanged("--")
        setInteractionEnabled(false)
        requestLayout()
    }

    /** 写失败/回滚辅助：恢复到最近一次相机确认值（A4 在收到 WriteFailureInfo 回滚后调用；不触发任何写回调）。 */
    fun rollbackToConfirmed() {
        cancelValueRoll()
        when {
            mode == Mode.DUAL_SHUTTER -> {
                if (shutterRuler.isDragging) shutterRuler.finishInteraction(false)
                isAuto = confirmedShutterAuto
                if (shutterMode == ShutterDisplayMode.ANGLE) {
                    currentValue = confirmedShutterAngle
                    currentShutterAngle = confirmedShutterAngle
                } else {
                    currentValue = confirmedShutterDen
                    currentShutterSpeedDen = confirmedShutterDen.roundToInt()
                }
                shutterRuler.setValue(currentValue)
                updateAutoButtonStyle()
                updateLiveValueText()
                updatePresetHighlights()
            }
            mode == Mode.STANDARD && activeSlot == TopParamSlot.ISO -> {
                if (tickRuler.isDragging) tickRuler.finishInteraction()
                isAuto = confirmedIsoAuto
                currentValue = confirmedIso
                updateAutoButtonStyle()
                tickRuler.setValue(currentValue.coerceIn(minValue, maxValue), false)
                displayedLiveValue = currentValue
                updateLiveValueText()
                updatePresetHighlights()
            }
            mode == Mode.STANDARD && activeSlot == TopParamSlot.WB -> {
                if (tickRuler.isDragging) tickRuler.finishInteraction()
                if (wbTintMode) {
                    isAuto = confirmedTintAuto
                    currentValue = confirmedTint.coerceIn(minValue, maxValue)
                } else {
                    isAuto = confirmedWbAuto
                    currentValue = confirmedWbKelvin.coerceIn(minValue, maxValue)
                }
                updateAutoButtonStyle()
                tickRuler.setValue(currentValue, false)
                displayedLiveValue = currentValue
                updateLiveValueText()
                updatePresetHighlights()
            }
            else -> Unit
        }
    }

    // ---------------------------------------------------------------- WB 子模

    private fun wbTintAvailable(): Boolean = tintMin < tintMax || tintMin != 0 || tintMax != 0

    private fun tintText(v: Double): String {
        val iv = v.roundToInt()
        return if (iv > 0) "+$iv" else iv.toString()
    }

    private fun applyWbKelvinInternal(animate: Boolean) {
        val lo = wbKelvinMin.toDouble()
        val hi = wbKelvinMax.toDouble()
        if (lo <= 0 || hi < lo) {
            showRangeUnavailable(TopParamSlot.WB)
            return
        }
        val step = if (hi - lo > 4000) 50.0 else 25.0
        val presets = wbKelvinPresets.ifEmpty {
            listOf(3200.0, 4300.0, 5000.0, 5600.0, 6500.0, 7500.0).filter { it >= lo && it <= hi }.ifEmpty { listOf(lo, hi) }
        }
        val titles = wbKelvinPresetTitles.ifEmpty { presets.map { "${it.roundToInt()}K" } }
        applyStandardConfig(
            TopParamSlot.WB, wbKelvin.toDouble().coerceIn(lo, hi), wbKelvinAuto,
            lo, hi, step, presets, titles, animate = false,
        )
        tickRuler.gradientMode = TickRulerView.RulerGradient.CCT
        tickRuler.labelEveryTicks = 20
        if (animate) tickRuler.startWbSweep()
    }

    private fun applyWbTintInternal(animate: Boolean) {
        if (!wbTintAvailable()) return
        val lo = min(tintMin, tintMax).toDouble()
        val hi = max(tintMin, tintMax).toDouble()
        val presets = listOf(-50.0, -25.0, 0.0, 25.0, 50.0).filter { it >= lo && it <= hi }.ifEmpty { listOf(lo, hi) }
        val titles = presets.map { tintText(it) }
        applyStandardConfig(
            TopParamSlot.WB, tintValue.toDouble().coerceIn(lo, hi), tintAuto,
            lo, hi, 1.0, presets, titles, animate = false,
        )
        tickRuler.gradientMode = TickRulerView.RulerGradient.TINT
        tickRuler.labelEveryTicks = 25
        if (animate) tickRuler.startWbSweep()
    }

    private fun switchWbSubMode(tint: Boolean) {
        if (mode != Mode.STANDARD || activeSlot != TopParamSlot.WB) return
        if (wbTintMode == tint) return
        if (tint && !wbTintAvailable()) return
        if (rangeUnavailable) return
        cancelValueRoll()
        if (tickRuler.isDragging) tickRuler.finishInteraction()
        wbTintMode = tint
        if (tint) applyWbTintInternal(animate = true) else applyWbKelvinInternal(animate = true)
        updateWbModeStyles()
        updateAutoButtonStyle()
        requestLayout()
        tickRuler.startWbSweep()
    }

    // ---------------------------------------------------------------- 模式可见性/样式

    private fun applyModeVisibility() {
        val lens = mode == Mode.LENS
        val discreteOnly = mode == Mode.DISCRETE_FPS
        val dual = mode == Mode.DUAL_SHUTTER
        val wb = mode == Mode.STANDARD && activeSlot == TopParamSlot.WB
        titleLabel.visibility = VISIBLE
        if (lens) titleLabel.text = titleForStandardSlot(TopParamSlot.LENS)
        liveValueLabel.visibility = if (lens) GONE else VISIBLE
        autoButton.visibility = if (lens || !supportsAuto) GONE else VISIBLE
        presetsScroll.visibility = if (mode == Mode.NONE) GONE else VISIBLE
        tickRuler.visibility = if (mode == Mode.STANDARD) VISIBLE else GONE
        shutterRuler.visibility = if (dual) VISIBLE else GONE
        zoomReadout.visibility = if (lens) VISIBLE else GONE
        zoomLensBadge.visibility = if (lens) VISIBLE else GONE
        zoomRuler.visibility = if (lens) VISIBLE else GONE
        shutterAngleBtn.visibility = if (dual) VISIBLE else GONE
        shutterSpeedBtn.visibility = if (dual) VISIBLE else GONE
        wbTempBtn.visibility = if (wb) VISIBLE else GONE
        wbTintBtn.visibility = if (wb) VISIBLE else GONE
        discreteHint.visibility = if (discreteOnly && fpsRecordingLocked) VISIBLE else GONE
    }

    private fun setInteractionEnabled(enabled: Boolean) {
        tickRuler.interactionEnabled = enabled && mode == Mode.STANDARD
        tickRuler.alpha = if (enabled) 1f else 0.4f
        shutterRuler.interactionEnabled = enabled && mode == Mode.DUAL_SHUTTER
        shutterRuler.alpha = if (enabled) 1f else 0.4f
        presetsScroll.alpha = if (enabled) 1f else 0.4f
        for (b in presetButtons) {
            b.isEnabled = enabled
            if (!enabled) b.alpha = 0.4f
        }
        autoButton.isEnabled = enabled
        autoButton.alpha = if (enabled) 1f else 0.4f
        shutterAngleBtn.isEnabled = enabled
        shutterSpeedBtn.isEnabled = enabled
        shutterAngleBtn.alpha = if (enabled) 1f else 0.4f
        shutterSpeedBtn.alpha = if (enabled) 1f else 0.4f
        if (mode == Mode.DISCRETE_FPS) applyFpsChipLock()
    }

    // ---------------------------------------------------------------- 值格式化与渲染

    private fun formattedValue(v: Double): String = when (activeSlot) {
        TopParamSlot.FPS -> if (abs(v - Math.round(v)) < 0.02) String.format(Locale.US, "%.0f", v) else String.format(Locale.US, "%.2f", v)
        TopParamSlot.SHUTTER -> when (shutterMode) {
            ShutterDisplayMode.SPEED -> ShutterScaleMath.formatDen(v)
            ShutterDisplayMode.ANGLE -> ShutterScaleMath.formatAngle(v)
        }
        TopParamSlot.LENS -> String.format(Locale.US, "%.2fx", v)
        TopParamSlot.ISO -> when {
            rangeUnavailable -> "--"
            isAuto -> if (v > 0.0) "A ${v.roundToInt()}" else "AUTO"
            else -> String.format(Locale.US, "%.0f", v)
        }
        TopParamSlot.WB -> when {
            rangeUnavailable -> "--"
            wbTintMode -> tintText(v)
            else -> String.format(Locale.US, "%.0fK", v)
        }
        null -> "--"
    }

    private fun updateLiveValueText(animateRoll: Boolean = false) {
        if (rangeUnavailable) {
            cancelValueRoll()
            liveValueLabel.setTextIfChanged("--")
            return
        }
        if (animateRoll && activeSlot == TopParamSlot.WB && !wbTintMode && mode == Mode.STANDARD && isAttachedToWindow) {
            cancelValueRoll()
            val from = if (abs(displayedLiveValue - currentValue) > 1e-6) displayedLiveValue else (displayedLiveValue - 150.0)
            val target = currentValue
            val anim = ValueAnimator.ofFloat(from.toFloat(), target.toFloat())
            anim.duration = CmMotion.MOTION_WB_SWEEP_MS
            anim.addUpdateListener {
                val v = (it.animatedValue as Float).toDouble()
                displayedLiveValue = v
                liveValueLabel.setTextIfChanged(formattedValue(v))
            }
            anim.addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    displayedLiveValue = target
                    liveValueLabel.setTextIfChanged(formattedValue(target))
                }
            })
            valueRollAnimator = anim
            anim.start()
            return
        }
        cancelValueRoll()
        displayedLiveValue = currentValue
        liveValueLabel.setTextIfChanged(if (activeSlot == TopParamSlot.ISO) "ISO ${formattedValue(currentValue)}" else formattedValue(currentValue))
    }

    private fun updateAutoButtonStyle() {
        autoButton.text = L10n.string(context, "wheel.auto")
        autoButton.isSelected = isAuto
        styleTile(
            autoButton,
            if (isAuto) CmTheme.SURFACE_HIGHLIGHT else CmTheme.SURFACE,
            if (isAuto) CmTheme.SELECTED_INK else CmTheme.HAIRLINE,
            if (isAuto) CmTheme.SELECTED_INK else CmTheme.TEXT_SECONDARY,
            2.5f,
        )
        autoButton.isEnabled = !rangeUnavailable && supportsAuto
        autoButton.alpha = if (rangeUnavailable) 0.4f else 1f
        autoButton.contentDescription = autoButton.text
    }

    private fun updateShutterModeStyles() {
        if (mode != Mode.DUAL_SHUTTER) return
        val angleSel = shutterMode == ShutterDisplayMode.ANGLE
        val marker = if (shutterPresetsExpanded) " ▴" else " ▾"
        fun modeLabel(view: TextView, key: String, selected: Boolean) {
            val name = L10n.string(context, key)
            val room = (width * .15f).coerceIn(dpInt(62f).toFloat(), dpInt(116f).toFloat())
            val show = selected && view.paint.measureText(name + marker) + dpInt(8f) <= room
            view.setTextIfChanged(if (show) name + marker else name)
        }
        modeLabel(shutterAngleBtn, "shutter.mode_angle", angleSel)
        modeLabel(shutterSpeedBtn, "shutter.mode_speed", !angleSel)
        val enabled = !rangeUnavailable
        styleTile(shutterAngleBtn, if (angleSel) CmTheme.SURFACE_HIGHLIGHT else CmTheme.SURFACE, if (angleSel) CmTheme.SELECTED_INK else CmTheme.HAIRLINE, if (angleSel) CmTheme.SELECTED_INK else CmTheme.TEXT_SECONDARY, 2.5f)
        styleTile(shutterSpeedBtn, if (!angleSel) CmTheme.SURFACE_HIGHLIGHT else CmTheme.SURFACE, if (!angleSel) CmTheme.SELECTED_INK else CmTheme.HAIRLINE, if (!angleSel) CmTheme.SELECTED_INK else CmTheme.TEXT_SECONDARY, 2.5f)
        shutterAngleBtn.isEnabled = enabled
        shutterSpeedBtn.isEnabled = enabled
        shutterAngleBtn.alpha = if (enabled) 1f else 0.4f
        shutterSpeedBtn.alpha = if (enabled) 1f else 0.4f
    }

    private fun updateWbModeStyles() {
        if (mode != Mode.STANDARD || activeSlot != TopParamSlot.WB) return
        val tintSel = wbTintMode
        val tintOk = wbTintAvailable()
        styleTile(wbTempBtn, if (!tintSel) CmTheme.SURFACE_HIGHLIGHT else CmTheme.SURFACE, if (!tintSel) CmTheme.SELECTED_INK else CmTheme.HAIRLINE, if (!tintSel) CmTheme.SELECTED_INK else CmTheme.TEXT_SECONDARY, 2.5f)
        styleTile(wbTintBtn, if (tintSel) CmTheme.SURFACE_HIGHLIGHT else CmTheme.SURFACE, if (tintSel) CmTheme.SELECTED_INK else CmTheme.HAIRLINE, if (tintSel) CmTheme.SELECTED_INK else if (tintOk) CmTheme.TEXT_SECONDARY else CmTheme.TEXT_DISABLED, 2.5f)
        wbTempBtn.alpha = if (rangeUnavailable) 0.4f else 1f
        wbTintBtn.isEnabled = tintOk && !rangeUnavailable
        wbTintBtn.alpha = if (!tintOk || rangeUnavailable) 0.4f else 1f
    }

    private fun setShutterMode(newMode: ShutterDisplayMode) {
        if (rangeUnavailable) return
        if (shutterMode == newMode) {
            shutterPresetsExpanded = !shutterPresetsExpanded
            updateShutterModeStyles()
            rebuildShutterPresetList()
            requestLayout()
            return
        }
        if (shutterRuler.isDragging) shutterRuler.finishInteraction(false)
        shutterMode = newMode
        val target = if (shutterMode == ShutterDisplayMode.SPEED) {
            currentShutterSpeedDen.toDouble().coerceIn(feasibleMinDen, feasibleMaxDen)
        } else {
            ShutterScaleMath.quantizeAngle(currentShutterAngle, feasibleMinAngle, feasibleMaxAngle)
        }
        currentValue = target
        if (shutterMode == ShutterDisplayMode.SPEED) currentShutterSpeedDen = target.roundToInt() else currentShutterAngle = target
        shutterRuler.configure(
            shutterMode == ShutterDisplayMode.ANGLE,
            target, feasibleMinAngle, feasibleMaxAngle, feasibleMinDen, feasibleMaxDen,
        )
        updateShutterModeStyles()
        rebuildShutterPresetList()
        updateAutoButtonStyle()
        updateLiveValueText()
        requestLayout()
        listener?.onWheelShutterModeChanged(newMode)
    }

    private fun rebuildShutterPresetList() {
        val titles = ArrayList<String>()
        val vals = ArrayList<Double>()
        titleLabel.text = L10n.string(
            context,
            if (shutterMode == ShutterDisplayMode.SPEED) "shutter.mode.speed" else "wheel.title_shutter",
        )
        // Keep the full-height scale until the selected mode is tapped again.
        if (shutterPresetsExpanded && shutterMode == ShutterDisplayMode.SPEED) {
            val count = minOf(9, shutterSpeedOptions.size)
            for (i in 0 until count) {
                val d = shutterSpeedOptions[i]
                titles.add(ShutterScaleMath.formatDen(d.toDouble()))
                vals.add(d.toDouble())
            }
        } else if (shutterPresetsExpanded) {
            val count = minOf(8, shutterAngleOptions.size)
            for (i in 0 until count) {
                val a = shutterAngleOptions[i].toDouble()
                titles.add(ShutterScaleMath.formatAngle(a))
                vals.add(a)
            }
        }
        presetTitles = titles
        presetValues = vals
        rebuildPresetButtons()
        updateLiveValueText()
    }

    /** 预设随编辑器一起展开，不单独启动动画。 */
    private fun rebuildPresetButtons() {
        revealPreset = true
        presetsRow.removeAllViews()
        presetButtons.clear()
        val ids = intArrayOf(
            R.id.wheel_preset_0, R.id.wheel_preset_1, R.id.wheel_preset_2, R.id.wheel_preset_3, R.id.wheel_preset_4,
            R.id.wheel_preset_5, R.id.wheel_preset_6, R.id.wheel_preset_7, R.id.wheel_preset_8,
        )
        val gap = dpInt(4f)
        val minW = when (mode) {
            Mode.LENS -> dpInt(54f)
            Mode.DUAL_SHUTTER -> dpInt(46f)
            Mode.DISCRETE_FPS -> dpInt(48f)
            else -> dpInt(40f)
        }
        val textSp = if (mode == Mode.DISCRETE_FPS) 17f else if (resources.configuration.screenWidthDp >= 720) 15f else 13f
        for (i in presetTitles.indices) {
            val idx = i
            val b = TextView(context).apply {
                if (i < ids.size) id = ids[i]
                gravity = Gravity.CENTER
                includeFontPadding = false
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
                setTextSize(TypedValue.COMPLEX_UNIT_SP, textSp)
                typeface = CmTheme.sansMedium
                fontFeatureSettings = "tnum"
                text = presetTitles[i]
                contentDescription = presetTitles[i]
            }
            val measured = ceil(b.paint.measureText(presetTitles[i])).toInt() + dpInt(16f)
            val chipW = max(minW, measured)
            val lp = LinearLayout.LayoutParams(chipW, LayoutParams.MATCH_PARENT)
            lp.marginEnd = gap
            presetsRow.addView(b, lp)
            attachTap(b) { handlePresetTap(idx) }
            presetButtons.add(b)
        }
        updatePresetHighlights()
    }

    private fun stylePreset(button: TextView, active: Boolean) {
        if (button.background != null && button.isSelected == active) return
        button.isSelected = active
        styleTile(button, if (active) CmTheme.SURFACE_HIGHLIGHT else CmTheme.SURFACE,
            if (active) CmTheme.TEXT_PRIMARY else CmTheme.HAIRLINE,
            if (active) CmTheme.SELECTED_INK else CmTheme.TEXT_PRIMARY, 3f)
    }

    private fun updatePresetHighlights() {
        val enabled = !rangeUnavailable
        when (mode) {
            Mode.LENS -> {
                val offset = if (hasAutoChip) 1 else 0
                if (hasAutoChip && presetButtons.isNotEmpty()) {
                    val autoOn = !isLensLocked
                    styleTile(
                        presetButtons[0],
                        CmTheme.CHROME_BG,
                        if (autoOn) CmTheme.SELECTED_INK else CmTheme.HAIRLINE,
                        if (autoOn) CmTheme.SELECTED_INK else CmTheme.TEXT_SECONDARY,
                        2.5f,
                    )
                }
                for (i in dynamicLenses.indices) {
                    val bi = i + offset
                    if (bi >= presetButtons.size) break
                    val lens = dynamicLenses[i]
                    val match = !activeLensCameraId.isNullOrEmpty() && lens.cameraId == activeLensCameraId
                    stylePreset(presetButtons[bi], match)
                }
                return
            }
            Mode.DISCRETE_FPS -> {
                for (i in presetButtons.indices) {
                    if (i >= fpsOptions.size) break
                    val opt = fpsOptions[i]
                    val match = abs(opt.value - currentValue) < 0.015
                    stylePreset(presetButtons[i], match)
                }
                applyFpsChipLock()
                return
            }
            Mode.DUAL_SHUTTER -> {
                val tol = if (shutterMode == ShutterDisplayMode.SPEED) 1.5 else 1.0
                for (i in presetButtons.indices) {
                    if (i >= presetValues.size) break
                    val pv = presetValues[i]
                    val match = !isAuto && abs(pv - currentValue) <= tol
                    stylePreset(presetButtons[i], match)
                }
                return
            }
            Mode.STANDARD -> {
                for (i in presetButtons.indices) {
                    if (i >= presetValues.size) break
                    val pv = presetValues[i]
                    val match = enabled && !tickRuler.isDragging && !isAuto && abs(pv - currentValue) <= stepValue * 0.45
                    stylePreset(presetButtons[i], match)
                    presetButtons[i].alpha = if (enabled) 1f else 0.4f
                    presetButtons[i].isEnabled = enabled
                }
            }
            Mode.NONE -> Unit
        }
    }

    private fun updateZoomReadout() {
        zoomReadout.setTextIfChanged(String.format(Locale.US, "%.2fx", currentValue))
        var activeLens: CameraLens? = null
        val id = activeLensCameraId
        if (!id.isNullOrEmpty()) {
            for (l in dynamicLenses) {
                if (l.cameraId == id) {
                    activeLens = l
                    break
                }
            }
        }
        val lensDesc: String = when {
            activeLens == null -> "--"
            activeLens.isFront -> L10n.string(context, "lens.front_camera")
            else -> {
                val kindName = when (activeLens.lensKind) {
                    CameraLensKind.ULTRA_WIDE -> L10n.string(context, "lens.ultra_wide")
                    CameraLensKind.TELEPHOTO -> L10n.string(context, "lens.tele")
                    else -> L10n.string(context, "lens.wide")
                }
                if (activeLens.focalLengthMm > 0) {
                    val focal = "${activeLens.focalLengthMm}mm"
                    val full = "$focal · $kindName"
                    if (zoomLensBadge.paint.measureText(full) <= zoomLensBadge.width) full else focal
                } else kindName
            }
        }
        val modeTag = if (activeLens != null && activeLens.isFront) "" else "\n" + L10n.string(context, if (isLensLocked) "lens.mode_locked" else "lens.mode_auto")
        zoomLensBadge.setTextIfChanged("$lensDesc$modeTag")
    }

    // ---------------------------------------------------------------- 交互

    private fun handlePresetTap(tag: Int) {
        if (tag < 0 || rangeUnavailable) return
        cancelValueRoll()
        when (mode) {
            Mode.LENS -> {
                if (hasAutoChip && tag == 0) {
                    isLensLocked = false
                    updateZoomReadout()
                    updatePresetHighlights()
                    listener?.onWheelEnableAutoLens()
                    return
                }
                val lensIdx = tag - (if (hasAutoChip) 1 else 0)
                if (lensIdx < 0 || lensIdx >= dynamicLenses.size) return
                val lens = dynamicLenses[lensIdx]
                activeLensCameraId = lens.cameraId
                isLensLocked = !lens.isFront
                updateZoomReadout()
                updatePresetHighlights()
                listener?.onWheelSelectLens(lens.cameraId, !lens.isFront)
            }
            Mode.DISCRETE_FPS -> {
                if (fpsRecordingLocked || tag >= fpsOptions.size) return
                val opt = fpsOptions[tag]
                currentValue = opt.value
                updateLiveValueText()
                updatePresetHighlights()
                listener?.onWheelSelectShootingFps(opt.num, opt.den)
            }
            Mode.DUAL_SHUTTER -> {
                if (tag >= presetValues.size) return
                val value = presetValues[tag]
                isAuto = false
                currentValue = value
                updateAutoButtonStyle()
                updateLiveValueText()
                updatePresetHighlights()
                if (shutterMode == ShutterDisplayMode.SPEED) {
                    currentShutterSpeedDen = value.roundToInt()
                    shutterRuler.setValue(currentShutterSpeedDen.toDouble())
                    listener?.onWheelSelectShutterSpeedDen(currentShutterSpeedDen, false)
                } else {
                    currentShutterAngle = value
                    shutterRuler.setValue(currentShutterAngle)
                    listener?.onWheelSelectShutterAngle(currentShutterAngle.toFloat(), false)
                }
            }
            Mode.STANDARD -> {
                if (tag >= presetValues.size) return
                currentValue = presetValues[tag]
                if (isAuto && supportsAuto) {
                    isAuto = false
                    updateAutoButtonStyle()
                }
                updateLiveValueText()
                updatePresetHighlights()
                tickRuler.setValue(currentValue, true)
                listener?.onWheelCommit(activeSlot ?: return, currentValue, false)
            }
            Mode.NONE -> Unit
        }
    }

    private fun handleAutoTap() {
        if (rangeUnavailable) return
        isAuto = !isAuto
        updateAutoButtonStyle()
        val slot = activeSlot ?: return
        listener?.onWheelAuto(slot, isAuto)
    }

    private fun currentStandardSlotOrNull(): TopParamSlot? {
        if (mode != Mode.STANDARD || rangeUnavailable) return null
        val slot = activeSlot ?: return null
        if (slot != TopParamSlot.ISO && slot != TopParamSlot.WB) return null
        return slot
    }

    private fun onRulerValueChanging(v: Double) {
        val slot = currentStandardSlotOrNull() ?: return
        val clamped = v.coerceIn(minValue, maxValue)
        if (abs(clamped - currentValue) < 1e-6) return
        currentValue = clamped
        if (isAuto && supportsAuto) {
            isAuto = false
            updateAutoButtonStyle()
        }
        updateLiveValueText()
        val now = SystemClock.uptimeMillis()
        if (now - lastEmitTime >= CmMotion.PARAM_WRITE_THROTTLE_MS) {
            lastEmitTime = now
            listener?.onWheelValue(slot, currentValue, formattedValue(currentValue), isAuto)
        }
    }

    private fun onRulerValueSettled(v: Double) {
        val slot = currentStandardSlotOrNull() ?: return
        currentValue = v.coerceIn(minValue, maxValue)
        if (isAuto && supportsAuto) {
            isAuto = false
            updateAutoButtonStyle()
        }
        updateLiveValueText()
        updatePresetHighlights()
        lastEmitTime = 0L
        listener?.onWheelCommit(slot, currentValue, isAuto)
    }

    private fun onShutterValueChanging(v: Double) {
        if (mode != Mode.DUAL_SHUTTER || rangeUnavailable) return
        currentValue = v
        if (shutterMode == ShutterDisplayMode.ANGLE) {
            currentShutterAngle = ShutterScaleMath.quantizeAngle(v, feasibleMinAngle, feasibleMaxAngle)
        } else {
            currentShutterSpeedDen = ShutterScaleMath.clampDen(v, feasibleMinDen, feasibleMaxDen).roundToInt()
        }
        updateLiveValueText()
        val now = SystemClock.uptimeMillis()
        if (now - lastEmitTime >= CmMotion.SHUTTER_EMIT_INTERVAL_MS) {
            lastEmitTime = now
            listener?.onWheelValue(TopParamSlot.SHUTTER, currentValue, formattedValue(currentValue), isAuto)
        }
    }

    private fun onShutterCommitted(v: Double) {
        if (mode != Mode.DUAL_SHUTTER || rangeUnavailable) return
        val finalValue = if (shutterMode == ShutterDisplayMode.ANGLE) {
            ShutterScaleMath.quantizeAngle(v, feasibleMinAngle, feasibleMaxAngle)
        } else {
            ShutterScaleMath.clampDen(v, feasibleMinDen, feasibleMaxDen)
        }
        currentValue = finalValue
        if (shutterMode == ShutterDisplayMode.ANGLE) {
            currentShutterAngle = finalValue
        } else {
            currentShutterSpeedDen = finalValue.roundToInt()
        }
        lastEmitTime = 0L
        updateLiveValueText()
        updatePresetHighlights()
        listener?.onWheelCommit(TopParamSlot.SHUTTER, finalValue, isAuto)
    }

    // ---------------------------------------------------------------- 动画

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (changedView !== this) return
        if (visibility == GONE || visibility == INVISIBLE) {
            shutterPresetsExpanded = false
            cancelValueRoll()
            if (tickRuler.isDragging) tickRuler.finishInteraction()
            if (shutterRuler.isDragging) shutterRuler.finishInteraction(true)
        }
    }

    override fun onDetachedFromWindow() {
        cancelValueRoll()
        if (tickRuler.isDragging) tickRuler.finishInteraction()
        if (shutterRuler.isDragging) shutterRuler.finishInteraction(true)
        super.onDetachedFromWindow()
    }

    // ---------------------------------------------------------------- 布局

    private fun place(child: View, x: Int, y: Int, w: Int, h: Int) {
        val ww = max(w, 0)
        val hh = max(h, 0)
        child.measure(
            MeasureSpec.makeMeasureSpec(ww, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(hh, MeasureSpec.EXACTLY),
        )
        child.layout(x, y, x + ww, y + hh)
    }

    /**
     * 预设芯片在可容纳时均分整段宽度，在窄屏下保持自然宽度并交给 HorizontalScrollView 横向滚动。
     * 只更新布局参数，不改变点击、选中态和入场动画。
     */
    private fun layoutPresetButtons(viewportW: Int, chipH: Int, gap: Int) {
        val count = presetButtons.size
        if (count == 0) return
        val minChip = dpInt(
            when (mode) {
                Mode.LENS -> 50f
                Mode.DUAL_SHUTTER -> 46f
                Mode.DISCRETE_FPS -> 48f
                else -> 40f
            },
        )
        val natural = IntArray(count)
        var totalNatural = 0
        for (i in 0 until count) {
            val b = presetButtons[i]
            val title = b.text?.toString() ?: presetTitles.getOrElse(i) { "" }
            val measured = ceil(b.paint.measureText(title)).toInt() + dpInt(16f)
            natural[i] = max(minChip, measured)
            totalNatural += natural[i]
        }
        val totalGaps = gap * max(0, count - 1)
        val available = viewportW - totalGaps
        val fits = totalNatural <= available
        val extra = max(0, available - totalNatural)
        val extraPerButton = if (fits) extra / count else 0
        val remainder = if (fits) extra - extraPerButton * count else 0
        for (i in 0 until count) {
            val b = presetButtons[i]
            val lp = b.layoutParams as? LinearLayout.LayoutParams
                ?: LinearLayout.LayoutParams(natural[i], chipH)
            val desiredW = natural[i] + extraPerButton + if (i < remainder) 1 else 0
            val desiredMargin = if (i == count - 1) 0 else gap
            if (lp.width != desiredW || lp.height != chipH || lp.marginEnd != desiredMargin) {
                lp.width = desiredW
                lp.height = chipH
                lp.marginEnd = desiredMargin
                b.layoutParams = lp
            }
        }
    }

    private fun placePresets(x: Int, y: Int, w: Int, h: Int, gap: Int) {
        val ww = max(w, 0)
        val hh = max(h, 0)
        layoutPresetButtons(ww, hh, gap)
        place(presetsScroll, x, y, ww, hh)
        val maxScroll = max(0, presetsRow.measuredWidth - ww)
        if (revealPreset && ww > dpInt(40f) && hh > 0) {
            val index = when (mode) {
                Mode.DISCRETE_FPS -> fpsOptions.indexOfFirst { abs(it.value - currentValue) < .015 }
                Mode.LENS -> {
                    val active = dynamicLenses.indexOfFirst { it.cameraId == activeLensCameraId }
                    if (active >= 0 && hasAutoChip) active + 1 else active
                }
                else -> -1
            }
            val chip = presetButtons.getOrNull(index)
            presetsScroll.scrollTo(if (chip == null) 0 else
                ((chip.left + chip.right - ww) / 2).coerceIn(0, maxScroll), 0)
            // During the slot morph the panel width still changes.
            if (width == (parent as? View)?.width) revealPreset = false
        }
        if (presetsScroll.scrollX > maxScroll) presetsScroll.scrollTo(maxScroll, 0)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        val W = width
        val H = height
        if (W <= 0 || H <= 0) return
        val dividerH = max(2, dpInt(1.5f))
        val wide = W >= dpInt(720f)
        val padX = dpInt(if (wide) 12f else 8f)
        val gapX = dpInt(if (wide) 10f else 6f)
        val gapY = dpInt(8f)
        val inset = ((H-dpInt(96f))/2).coerceIn(dpInt(3f), dpInt(8f))
        val usable = (H - 2*inset).coerceAtLeast(0)
        val row = max(0, (usable-gapY)/2)
        val lower = inset+row+gapY
        val side = (W*.15f).roundToInt().coerceIn(dpInt(62f),dpInt(116f))
        val actionX = W-padX-side
        val fps = mode == Mode.DISCRETE_FPS
        val lens = mode == Mode.LENS
        val shutter = mode == Mode.DUAL_SHUTTER
        val wb = mode == Mode.STANDARD && activeSlot == TopParamSlot.WB
        val fpsTitle = fps && W >= dpInt(820f) && titleLabel.paint.measureText(titleLabel.text.toString()) <= side
        val start = if (wb || shutter || fpsTitle) padX+side+gapX else padX
        val span = max(0,actionX-gapX-start)
        val hint = if (fps && discreteHint.visibility == VISIBLE) dpInt(22f) else 0
        val chipH = if (fps) min(dpInt(66f),max(0,usable-hint)) else row
        val chipY = if (fps) (H-chipH-hint)/2 else inset
        val fullScale = shutter && presetButtons.isEmpty()
        place(bottomDivider,0,H-dividerH,W,dividerH)
        place(autoButton,actionX,inset,side,row)
        place(doneButton,actionX,if (fps) chipY else lower,side,chipH)
        place(titleLabel,padX,H/2-dpInt(25f),if (fpsTitle) side else 0,dpInt(20f))
        if (!fullScale) placePresets(start,chipY,span,chipH,if (wide) dpInt(8f) else dpInt(5f))
        else place(presetsScroll,0,0,0,0)
        val size = if (fullScale) 23f else if (wb) 15f else if (span >= dpInt(235f)) 18f else 16f
        if (liveValueLabel.textSize != dpInt(size).toFloat()) liveValueLabel.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX,dpInt(size).toFloat())
        when {
            fps -> {
                place(liveValueLabel,padX,H/2-dpInt(4f),if (fpsTitle) side else 0,dpInt(26f))
                place(discreteHint,start,chipY+chipH,span,hint)
            }
            lens -> {
                val sizeChanged = zoomLensBadge.width != side
                place(zoomLensBadge,actionX,inset,side,row)
                if (sizeChanged) updateZoomReadout()
                place(zoomRuler,start,lower,span,row)
                val readoutW = min(span,dpInt(80f))
                place(zoomReadout,start+(span-readoutW)/2,lower+dpInt(1f),readoutW,row/2)
            }
            else -> {
                if (shutter || wb) {
                    place(if (wb) wbTempBtn else shutterAngleBtn,padX,inset,side,row)
                    place(if (wb) wbTintBtn else shutterSpeedBtn,padX,lower,side,row)
                }
                val y = if (fullScale) inset else lower
                place(if (shutter) shutterRuler else tickRuler,start,y,span,if (fullScale) usable else row)
                place(liveValueLabel,start,y,span,if (fullScale) dpInt(30f) else if (wb) row*2/5 else row/2)
            }
        }
    }
}
