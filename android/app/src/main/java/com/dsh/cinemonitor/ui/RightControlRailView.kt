package com.dsh.cinemonitor.ui

import com.dsh.cinemonitor.R

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.SystemClock
import android.text.TextUtils
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.ScrollView
import com.dsh.cinemonitor.protocol.CameraState
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** 垂直物理刻度跟焦滚轮（对齐 iPad `CMVerticalFocusWheel`）：拖动灵敏度 0.0028（），琥珀中心线。 */
class FocusWheelView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    var value: Float = 0.5f
        set(v) {
            val nv = v.coerceIn(0f, 1f)
            if (abs(nv - field) < 0.0005f) return
            field = nv
            invalidate()
        }
    var onValueChanged: ((Float) -> Unit)? = null
    var onInteractionChanged: ((Boolean) -> Unit)? = null

    val isDragging: Boolean get() = dragging
    private var dragging = false
    private var lastTouchY = 0f
    private val density = resources.displayMetrics.density
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.SQUARE
    }
    private val clipPath = Path()
    private val rectF = RectF()

    private fun dp(v: Float) = v * density

    override fun sendAccessibilityEventUnchecked(event: android.view.accessibility.AccessibilityEvent) {
        val t = event.eventType
        if (t == android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED || t == android.view.accessibility.AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED) return
        super.sendAccessibilityEventUnchecked(event)
    }

    /** 幂等结束拖动（GONE/detach/切纯净/onStop 由 UI 层调用）。 */
    fun endInteractionIfNeeded() {
        if (!dragging) return
        dragging = false
        invalidate()
        onInteractionChanged?.invoke(false)
    }

    override fun onDetachedFromWindow() {
        endInteractionIfNeeded()
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (changedView === this && visibility != VISIBLE) endInteractionIfNeeded()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                lastTouchY = event.y
                dragging = true
                invalidate()
                onInteractionChanged?.invoke(true)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val curY = event.y
                val dy = lastTouchY - curY
                lastTouchY = curY
                // 与 iPad 基点一致：以 dp（pt）为单位的拖动量 × 灵敏度（0.0028）
                val dyDp = dy / density
                val sensitivity = 0.0028f
                val next = (value + dyDp * sensitivity).coerceIn(0f, 1f)
                if (abs(next - value) > 1e-5f) {
                    value = next
                    onValueChanged?.invoke(next)
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (dragging) {
                    dragging = false
                    invalidate()
                    onInteractionChanged?.invoke(false)
                }
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 2f || h <= 2f) return
        val midY = h * 0.5f
        val r = dp(4f)
        clipPath.reset()
        clipPath.addRoundRect(0f, 0f, w, h, r, r, Path.Direction.CW)
        canvas.save()
        canvas.clipPath(clipPath)
        canvas.drawColor(CmTheme.SURFACE)

        val spacing = dp(8f)
        val origin = midY - dp(value / 0.0028f)
        var tickIdx = kotlin.math.ceil(-origin / spacing).toInt()
        while (true) {
            val y = origin + tickIdx * spacing
            if (y >= h) break
            val major = tickIdx % 5 == 0
            val distNorm = abs(y - midY) / (h * 0.5f)
            val alpha = max(0.15f, 1f - distNorm * 0.78f)
            strokePaint.color = if (major) CmTheme.withAlpha(CmTheme.TEXT_PRIMARY, alpha) else CmTheme.withAlpha(CmTheme.TEXT_SECONDARY, alpha * 0.7f)
            strokePaint.strokeWidth = if (major) dp(1.5f) else dp(1f)
            val tickW = if (major) w * 0.52f else w * 0.28f
            canvas.drawLine((w - tickW) * 0.5f, y, (w + tickW) * 0.5f, y, strokePaint)
            tickIdx++
        }
        fillPaint.color = CmTheme.TEXT_PRIMARY
        canvas.drawRect(dp(2f), midY - dp(1f), w - dp(2f), midY + dp(1f), fillPaint)
        canvas.restore()

        strokePaint.color = if (dragging) CmTheme.TEXT_PRIMARY else CmTheme.HAIRLINE
        strokePaint.strokeWidth = dp(1f)
        rectF.set(dp(0.5f), dp(0.5f), w - dp(0.5f), h - dp(0.5f))
        canvas.drawRoundRect(rectF, r, r, strokePaint)
    }
}

/** Fixed REC and view controls live outside the scrollable camera rail.
 * Both rulers share the remaining height and never shrink below 64 dp. */
internal data class CameraRailMetrics(
    val pad: Int, val gap: Int, val key: Int, val readout: Int,
    val ruler: Int, val focus: Int, val content: Int
) {
    companion object {
        fun fit(height: Int, density: Float): CameraRailMetrics {
            fun px(dp: Int) = (dp * density).roundToInt()
            val tall = height >= px(376)
            val key = px(44)
            val gap = px(if (tall) 6 else 4)
            val pad = px(if (tall) 8 else 5)
            val label = px(if (tall) 32 else 28)
            val fixed = 2 * pad + label + key + 3 * gap
            val free = max(px(128), height - fixed)
            return CameraRailMetrics(pad, gap, key, label, free/2, free-free/2, fixed+free)
        }
    }
}

class RightControlRailView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : FrameLayout(context, attrs) {

    interface Listener {
        fun onRailBeginZoom()
        fun onRailUpdateZoomTarget(globalZoom: Float)
        fun onRailEndZoom(finalZoom: Float)
        fun onRailFocusChanged(focusValue: Float)
        fun onRailToggleAutoFocus(autoFocus: Boolean)
    }

    var listener: Listener? = null

    /** P1-13：ZoomController.isTargetAuthoritative；为 true 时跳过变焦回读覆盖（仍更新标尺范围）。 */
    var zoomTargetAuthoritative: Boolean = false

    var autoFocusEnabled = true
        set(value) {
            if (field != value) {
                field = value
                updateAFMFAppearance()
            }
        }
    var currentZoomFactor = 1f
        set(value) {
            field = value
            zoomValueLabel.setTextIfChanged(String.format(java.util.Locale.US, "%.2f×", value))
        }
    var currentFocusNormalized = 0.5f
        set(value) {
            val nv = value.coerceIn(0f, 1f)
            if (abs(nv - field) < 0.0005f) return
            field = nv
            focusWheel.value = field
            updateAFMFAppearance()
        }

    val isZoomInteracting: Boolean get() = zoomRuler.isInteracting
    val isFocusInteracting: Boolean get() = focusWheel.isDragging

    private val density = resources.displayMetrics.density
    private val scrollView = ScrollView(context).apply {
        isVerticalScrollBarEnabled = false
        overScrollMode = OVER_SCROLL_NEVER
        isFillViewport = false
    }
    private val content = object : FrameLayout(context) {
        var desiredHeightPx: Int = 0

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), max(1, desiredHeightPx))
        }

        override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
            layoutContent(width)
        }
    }
    private val leftDivider = View(context).apply { setBackgroundColor(CmTheme.HAIRLINE) }
    private val zoomValueLabel = makeLabel(context, 14f, CmTheme.TEXT_PRIMARY, CmTheme.sansBold).apply {
        id = R.id.rail_zoom_value
        CmTheme.tabular(this)
        gravity = Gravity.CENTER
    }
    private val zoomRuler = ZoomRulerView(context, ZoomRulerView.Orientation.VERTICAL).apply {
        id = R.id.rail_zoom_ruler
    }
    private val afmfButton = makeLabel(context, 13f, CmTheme.TEXT_PRIMARY, CmTheme.sansBold).apply {
        id = R.id.rail_afmf_btn
        CmTheme.tabular(this)
        setAutoSizeTextTypeUniformWithConfiguration(11,13,1,TypedValue.COMPLEX_UNIT_SP)
        background = roundedBox(CmTheme.SURFACE,CmTheme.HAIRLINE,dp(4f).toFloat(),dp(1f).toFloat())
        gravity = Gravity.CENTER
        letterSpacing = 0.05f
    }
    private val focusWheel = FocusWheelView(context).apply { id = R.id.rail_focus_wheel }
    // 状态
    private var focusMoved = false
    private var focusReleaseUntil = 0L
    private var metrics = CameraRailMetrics.fit(0,density)

    init {
        background = CmTheme.finish(CmTheme.Finish.RAIL)
        isClickable = true
        setOnClickListener { }
        content.addView(leftDivider)
        content.addView(zoomValueLabel)
        content.addView(zoomRuler)
        content.addView(afmfButton)
        content.addView(focusWheel)
        scrollView.addView(content, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(scrollView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        attachTap(afmfButton) {
            focusReleaseUntil = 0L
            autoFocusEnabled = !autoFocusEnabled
            listener?.onRailToggleAutoFocus(autoFocusEnabled)
        }
        zoomRuler.onBeginInteraction = { listener?.onRailBeginZoom() }
        zoomRuler.onZoomChanged = { z ->
            currentZoomFactor = z
            zoomRuler.contentDescription = "${L10n.string(context, "rail.zoom")} ${String.format(java.util.Locale.US, "%.2f", z)}x"
            listener?.onRailUpdateZoomTarget(z)
        }
        zoomRuler.onEndInteraction = { z ->
            currentZoomFactor = z
            listener?.onRailEndZoom(z)
            updateZoomA11y()
        }

        focusWheel.onValueChanged = { v ->
            currentFocusNormalized = v
            if (autoFocusEnabled) {
                autoFocusEnabled = false
            }
            focusMoved = true
            listener?.onRailFocusChanged(v)
        }
        focusWheel.onInteractionChanged = { active ->
            if (active) focusMoved = false
            if (!active && focusMoved) {
                focusMoved = false
                focusReleaseUntil = SystemClock.uptimeMillis() + 300L
                listener?.onRailFocusChanged(currentFocusNormalized)
            }
        }

        refreshLanguage()
    }

    /** 幂等结束本轨所有进行中的交互（进入纯净/onStop/detach 时 A4 可调用）。 */
    fun finishInteractions() {
        zoomRuler.endInteractionIfNeeded()
        focusWheel.endInteractionIfNeeded()
    }

    override fun onDetachedFromWindow() {
        finishInteractions()
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (changedView === this && visibility != VISIBLE) finishInteractions()
    }

    fun refreshLanguage() {
        updateAFMFAppearance()
        updateZoomA11y()
    }

    private fun updateZoomA11y() {
        zoomRuler.contentDescription = "${L10n.string(context, "rail.zoom")} ${String.format(java.util.Locale.US, "%.2f", currentZoomFactor)}x"
        focusWheel.contentDescription = "${L10n.string(context, "x.focus_wheel_a11y")} ${String.format(java.util.Locale.US, "%.2f", currentFocusNormalized)}"
    }

    private fun updateAFMFAppearance() {
        val reading = String.format(java.util.Locale.US,"%.2f",currentFocusNormalized)
        afmfButton.setTextIfChanged((if(autoFocusEnabled) "AF" else "MF")+"  "+reading)
        val mode = L10n.string(context, if(autoFocusEnabled) "rail.af" else "rail.mf")
        afmfButton.contentDescription = L10n.string(context,"rail.focus")+" "+mode+" "+reading
    }

    private var lastSyncedCamera: CameraState? = null
    private var lastSyncedAuthoritative = false
    private var lastSyncedMinZoom = -1f
    private var lastSyncedMaxZoom = -1f

    /** 有效全局变焦范围（P1-13：锁镜/前摄时来自 ZoomState.effectiveMin/MaxGlobalZoom；<=0 时回退 CameraState）。 */
    var zoomRangeMin: Float = 0f
    var zoomRangeMax: Float = 0f

    /**
     * 相机状态同步（单一事实源 CMCameraState；拖动/结算中不覆盖用户读数）。
     * P1-13：`zoomTargetAuthoritative` 时跳过 zoom 回写（仅更新标尺范围）；否则只调用一次带 animate=true 的
     * `setZoomFromCamera(value, true)`。A4 可先设 [zoomTargetAuthoritative] 或直接调用带布尔参数的重载。
     */
    fun syncWithCameraState(state: CameraState) {
        syncWithCameraStateInternal(state, zoomTargetAuthoritative)
    }

    /** 重载：A4 直接传入 `state.zoomState.isTargetAuthoritative`。 */
    fun syncWithCameraState(state: CameraState, targetAuthoritative: Boolean) {
        zoomTargetAuthoritative = targetAuthoritative
        syncWithCameraStateInternal(state, targetAuthoritative)
    }

    private fun syncWithCameraStateInternal(state: CameraState, authoritative: Boolean) {
        val minZ = if (zoomRangeMin > 0f && zoomRangeMax >= zoomRangeMin) zoomRangeMin else state.currentZoomMin
        val maxZ = if (zoomRangeMin > 0f && zoomRangeMax >= zoomRangeMin) zoomRangeMax else state.currentZoomMax
        if (state == lastSyncedCamera && lastSyncedAuthoritative == authoritative &&
            lastSyncedMinZoom == minZ && lastSyncedMaxZoom == maxZ
        ) return
        lastSyncedCamera = state
        lastSyncedAuthoritative = authoritative
        lastSyncedMinZoom = minZ
        lastSyncedMaxZoom = maxZ
        val stops = if (state.isFrontCameraActive) listOf(1f) else state.rearOpticalZoomStops.ifEmpty { listOf(1f) }
        zoomRuler.configureMinZoom(minZ, maxZ, stops)

        if (!focusWheel.isDragging && SystemClock.uptimeMillis() >= focusReleaseUntil) {
            autoFocusEnabled = state.focusAuto
            currentFocusNormalized = state.focusValue
        }

        if (authoritative) {
            // 交互或结算期间不覆盖本地变焦读数。
            updateZoomA11y()
            return
        }

        if (!zoomRuler.isInteracting && state.zoomFactor > 0.1f) {
            currentZoomFactor = state.zoomFactor
            zoomRuler.setZoomFromCamera(state.zoomFactor, true)
        }

        updateZoomA11y()
    }

    /** 顶部变焦标尺拖动时，镜像更新右侧轨读数与标尺。 */
    fun mirrorLiveZoomFromPeer(zoomFactor: Float) {
        if (zoomRuler.isInteracting) return
        currentZoomFactor = zoomFactor
        zoomRuler.setZoomFromUserAction(zoomFactor, false)
        updateZoomA11y()
    }

    private fun place(child: View, x: Int, y: Int, w: Int, h: Int) {
        val ww = max(w, 0)
        val hh = max(h, 0)
        child.measure(MeasureSpec.makeMeasureSpec(ww, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(hh, MeasureSpec.EXACTLY))
        child.layout(x, y, x + ww, y + hh)
    }

    private fun dp(v: Float) = (v * density).roundToInt()

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        val W = width
        val H = height
        if (W <= 0 || H <= 0) return
        metrics=CameraRailMetrics.fit(H,density)
        content.desiredHeightPx = if(W>=dp(320f)) H else metrics.content
        content.forceLayout()
        scrollView.forceLayout()
        place(scrollView, 0, 0, W, H)
    }

    /** 由 content.onLayout 调用；高度为 content 自身高度（回退时大于视口）。 */
    private fun layoutTray(w: Int, h: Int) {
        val gap = dp(8f)
        val key = (h - 3 * gap) / 2
        val row2 = key + gap * 2
        val end = w
        val start = dp(80f)
        fun axis(view: View, y: Int, right: Int) {
            val length = right - gap - start
            view.rotation = 90f
            place(view, start + (length - key) / 2, y + (key - length) / 2, key, length)
        }
        place(leftDivider,0,0,w,max(1,dp(.5f)))
        place(zoomValueLabel,dp(4f),gap,start-gap,key)
        place(afmfButton,dp(4f),row2,start-gap,key)
        zoomRuler.orientation = ZoomRulerView.Orientation.HORIZONTAL
        zoomRuler.embeddedInTray = true
        place(zoomRuler,start,gap,end-gap-start,key)
        axis(focusWheel,row2,end)
    }

    private fun layoutContent(w:Int) {
        val h=content.height
        if(w>=dp(320f)) {
            layoutTray(w,h)
            return
        }
        zoomRuler.orientation = ZoomRulerView.Orientation.VERTICAL
        zoomRuler.embeddedInTray = false
        focusWheel.rotation=0f
        val m=metrics
        val inset=dp(8f)
        val inner=w-2*inset
        var y=m.pad
        fun row(view:View, height:Int) {
            place(view,inset,y,inner,height)
            y += height+m.gap
        }
        place(leftDivider,0,0,max(1,dp(.5f)),h)
        row(zoomValueLabel,m.readout)
        row(zoomRuler,m.ruler)
        row(afmfButton,m.key)
        row(focusWheel,m.focus)
    }
}
