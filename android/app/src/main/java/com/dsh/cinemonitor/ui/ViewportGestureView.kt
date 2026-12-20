package com.dsh.cinemonitor.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.os.SystemClock
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import kotlin.math.abs
import kotlin.math.hypot

/**
 * 16:9 监看视口手势层（位于 SurfaceView 之上、ScopeOverlayView 之下；透明不绘制）。
 * 对齐 iPad `CMMonitorViewController` 视口手势：
 * - 单击：先收起浮层或退出纯净模式，否则点按对焦 `TapFocus`；
 * - 双击：1.0x ↔ 2.0x 监看放大（以双击点为锚点），双击阈值 280ms；
 * - 纯净模式单指长按 0.35s 点对焦，三指长按 0.35s 开始或停止录制；
 * - 普通模式长按 0.45s：单次点测 `SingleShotAeAf`（显示绿色对焦/曝光框）；
 * - 双指捏合：1.0x–4.0x 连续监看缩放；放大后单指拖拽平移；
 * - 双指/拖动/长按均不会误触发单击。
 * 回调坐标均为视口归一化坐标 0..1；像素增量用于平移。
 */
class ViewportGestureView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    interface Callback {
        fun onViewportSingleTap(nx: Float, ny: Float)
        fun onViewportDoubleTap(nx: Float, ny: Float)
        fun onViewportLongPress(nx: Float, ny: Float)
        fun onViewportPinchBegin()
        fun onViewportPinch(scale: Float)
        fun onViewportPinchEnd()
        fun onViewportPanBegin()
        fun onViewportPan(dxPx: Float, dyPx: Float)
        fun onViewportPanEnd()
    }

    var callback: Callback? = null
    internal var recordingHud: CleanRecordingHud? = null
        set(value) {
            cancelCleanFocus()
            field?.cancelHold()
            if (mode == Mode.THREE) mode = Mode.SWALLOW
            field = value
        }
    internal var canFocus: ((Float, Float) -> Boolean)? = null
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val unit = resources.displayMetrics.density
    private var focusStart = 0L
    private var focusComplete = false

    fun cancelCleanFocus() {
        if (mode == Mode.UNDECIDED && recordingHud != null && focusStart != 0L) {
            handler.removeCallbacks(longPressRunnable)
            mode = Mode.SWALLOW
        }
        clearFocusRing()
    }

    private fun clearFocusRing() {
        if (focusStart == 0L) return
        focusStart = 0L
        focusComplete = false
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        cancelCleanFocus()
        recordingHud?.cancelHold()
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus) {
            cancelCleanFocus()
            resetTapHistory()
        }
    }

    private var pinchMoved = false

    private val handler = Handler(Looper.getMainLooper())
    private val slop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private val doubleTapSlop = CmTheme.dp(context, 40f)
    private val doubleTapTimeout = 300L
    private val longPressMs = 450L

    private enum class Mode { IDLE, UNDECIDED, DRAG, PINCH, THREE, SWALLOW }

    private var mode = Mode.IDLE
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var pinchStartDist = 1f
    private var longFired = false
    private var lastTapTime = 0L
    private var lastTapX = 0f
    private var lastTapY = 0f
    private var pendingSingleTap: Runnable? = null

    private val longPressRunnable = Runnable {
        if (mode == Mode.UNDECIDED) {
            longFired = true
            mode = Mode.SWALLOW
            val x = nx(downX)
            val y = ny(downY)
            if (recordingHud != null) {
                resetTapHistory()
                if (focusStart == 0L || !isShown || !hasWindowFocus() || canFocus?.invoke(x,y) != true) {
                    clearFocusRing()
                    return@Runnable
                }
                focusComplete = true
                invalidate()
            }
            callback?.onViewportLongPress(x, y)
        }
    }

    private fun nx(x: Float): Float = (x / width.coerceAtLeast(1)).coerceIn(0f, 1f)
    private fun ny(y: Float): Float = (y / height.coerceAtLeast(1)).coerceIn(0f, 1f)

    // The pending single belongs to the old coordinate system and tap action.
    fun resetTapHistory() {
        cancelPendingSingle()
        lastTapTime = 0L
    }

    private fun cancelPendingSingle() {
        pendingSingleTap?.let { handler.removeCallbacks(it) }
        pendingSingleTap = null
    }

    private fun pointerDistance(ev: MotionEvent): Float {
        if (ev.pointerCount < 2) return 1f
        val dx = ev.getX(0) - ev.getX(1)
        val dy = ev.getY(0) - ev.getY(1)
        return hypot(dx, dy).coerceAtLeast(1f)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (mode == Mode.THREE) {
            if (event.actionMasked == MotionEvent.ACTION_MOVE) {
                recordingHud?.checkMovement(event)
            } else {
                recordingHud?.cancelHold()
                mode = if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL)
                    Mode.IDLE else Mode.SWALLOW
            }
            return true
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                mode = Mode.UNDECIDED
                longFired = false
                downX = event.x
                downY = event.y
                lastX = event.x
                lastY = event.y
                handler.removeCallbacks(longPressRunnable)
                clearFocusRing()
                if (recordingHud != null) {
                    cancelPendingSingle()
                    if (canFocus?.invoke(nx(downX), ny(downY)) == true) {
                        focusStart = SystemClock.uptimeMillis()
                        postInvalidateDelayed(80L)
                    }
                    handler.postDelayed(longPressRunnable, RecordProtectionAnimator.HOLD_MS)
                } else handler.postDelayed(longPressRunnable, longPressMs)
                return true
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                clearFocusRing()
                if (mode == Mode.SWALLOW) return true
                if (event.pointerCount == 3 && recordingHud != null) {
                    val canArm = mode == Mode.PINCH && !pinchMoved
                    if (mode == Mode.PINCH) callback?.onViewportPinchEnd()
                    handler.removeCallbacks(longPressRunnable)
                    resetTapHistory()
                    mode = Mode.THREE
                    if (canArm) recordingHud?.beginHold(event)
                    return true
                }
                if (event.pointerCount == 2) {
                    pinchMoved = mode == Mode.DRAG
                    handler.removeCallbacks(longPressRunnable)
                    cancelPendingSingle()
                    if (mode == Mode.DRAG) callback?.onViewportPanEnd()
                    mode = Mode.PINCH
                    pinchStartDist = pointerDistance(event)
                    callback?.onViewportPinchBegin()
                }
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                when (mode) {
                    Mode.UNDECIDED -> {
                        val dx = event.x - downX
                        val dy = event.y - downY
                        if (hypot(dx, dy) > slop) {
                            handler.removeCallbacks(longPressRunnable)
                            clearFocusRing()
                            mode = Mode.DRAG
                            lastX = event.x
                            lastY = event.y
                            callback?.onViewportPanBegin()
                        }
                    }
                    Mode.DRAG -> {
                        val dx = event.x - lastX
                        val dy = event.y - lastY
                        lastX = event.x
                        lastY = event.y
                        if (dx != 0f || dy != 0f) callback?.onViewportPan(dx, dy)
                    }
                    Mode.PINCH -> {
                        if (event.pointerCount >= 2) {
                            val d = pointerDistance(event)
                            if (!pinchMoved) {
                                if (abs(d-pinchStartDist) <= slop) return true
                                pinchMoved = true
                            }
                            val scale = (d / pinchStartDist).coerceIn(0.1f, 10f)
                            callback?.onViewportPinch(scale)
                        }
                    }
                    else -> Unit
                }
                return true
            }

            MotionEvent.ACTION_POINTER_UP -> {
                if (mode == Mode.PINCH) {
                    callback?.onViewportPinchEnd()
                    mode = Mode.SWALLOW
                    cancelPendingSingle()
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                handler.removeCallbacks(longPressRunnable)
                if (!focusComplete) clearFocusRing()
                when (mode) {
                    Mode.DRAG -> {
                        callback?.onViewportPanEnd()
                        mode = Mode.IDLE
                    }
                    Mode.PINCH -> {
                        callback?.onViewportPinchEnd()
                        mode = Mode.IDLE
                    }
                    Mode.UNDECIDED -> {
                        mode = Mode.IDLE
                        if (!longFired) {
                            val x = event.x
                            val y = event.y
                            val now = android.os.SystemClock.uptimeMillis()
                            val isDouble = now - lastTapTime <= doubleTapTimeout &&
                                hypot(x - lastTapX, y - lastTapY) <= doubleTapSlop
                            if (isDouble) {
                                cancelPendingSingle()
                                lastTapTime = 0L
                                callback?.onViewportDoubleTap(nx(x), ny(y))
                            } else {
                                lastTapTime = now
                                lastTapX = x
                                lastTapY = y
                                cancelPendingSingle()
                                val runnable = Runnable {
                                    pendingSingleTap = null
                                    callback?.onViewportSingleTap(nx(x), ny(y))
                                }
                                pendingSingleTap = runnable
                                handler.postDelayed(runnable, doubleTapTimeout)
                            }
                        }
                    }
                    else -> mode = Mode.IDLE
                }
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                resetTapHistory()
                clearFocusRing()
                handler.removeCallbacks(longPressRunnable)
                when (mode) {
                    Mode.DRAG -> callback?.onViewportPanEnd()
                    Mode.PINCH -> callback?.onViewportPinchEnd()
                    else -> Unit
                }
                mode = Mode.IDLE
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onDetachedFromWindow() {
        handler.removeCallbacks(longPressRunnable)
        cancelPendingSingle()
        clearFocusRing()
        recordingHud?.cancelHold()
        mode = Mode.IDLE
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        if (focusStart == 0L) return
        val elapsed = SystemClock.uptimeMillis() - focusStart
        if (elapsed < 80L) {
            postInvalidateDelayed(80L - elapsed)
            return
        }
        val hold = RecordProtectionAnimator.HOLD_MS
        val fade = if (focusComplete) ((elapsed-hold-180)/180f).coerceIn(0f,1f) else 0f
        if (fade >= 1f) return clearFocusRing()
        val radius = 30f * unit
        ring.color = 0x99000000.toInt()
        ring.alpha = (153*(1-fade)).toInt()
        ring.strokeWidth = 5f*unit
        canvas.drawCircle(downX, downY, radius, ring)
        ring.color = android.graphics.Color.WHITE
        ring.alpha = (255*(1-fade)).toInt()
        ring.strokeWidth = 2.5f*unit
        val sweep = if (focusComplete) 360f else 360f*((elapsed-80).toFloat()/(hold-80)).coerceIn(0f,1f)
        canvas.drawArc(downX-radius, downY-radius, downX+radius, downY+radius, -90f, sweep, false, ring)
        postInvalidateOnAnimation()
    }

    /** 供测试/调试判断当前是否有手势进行中。 */
    val isGestureActive: Boolean get() = mode == Mode.DRAG || mode == Mode.PINCH
}
