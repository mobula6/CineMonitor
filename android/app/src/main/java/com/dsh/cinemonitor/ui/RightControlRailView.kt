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
import android.widget.ImageView
import android.widget.TextView
import com.dsh.cinemonitor.protocol.CameraLensKind
import com.dsh.cinemonitor.protocol.CameraState
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.roundToInt

/** 垂直物理刻度跟焦滚轮（对齐 iPad `CMVerticalFocusWheel`）：拖动灵敏度 0.0028（精调 0.0008），琥珀中心线。 */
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
    var fineMode: Boolean = false
        set(v) {
            if (field != v) {
                field = v
                invalidate()
            }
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
                // 与 iPad 基点一致：以 dp（pt）为单位的拖动量 × 灵敏度（0.0028 / 精调 0.0008）
                val dyDp = dy / density
                val sensitivity = if (fineMode) 0.0008f else 0.0028f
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
        val phase = (value * 400f) % spacing
        val baseIndex = floor(value * 400f / spacing).toInt()
        var y = phase
        while (y < h) {
            val tickIdx = baseIndex + Math.round((midY - y) / spacing)
            val major = tickIdx % 5 == 0
            val distNorm = abs(y - midY) / (h * 0.5f)
            val alpha = max(0.15f, 1f - distNorm * 0.78f)
            strokePaint.color = if (major) CmTheme.withAlpha(CmTheme.TEXT_PRIMARY, alpha) else CmTheme.withAlpha(CmTheme.TEXT_SECONDARY, alpha * 0.7f)
            strokePaint.strokeWidth = if (major) dp(1.5f) else dp(1f)
            val tickW = if (major) w * 0.52f else w * 0.28f
            canvas.drawLine((w - tickW) * 0.5f, y, (w + tickW) * 0.5f, y, strokePaint)
            y += spacing
        }
        fillPaint.color = CmTheme.PARAM_AMBER
        canvas.drawRect(dp(2f), midY - dp(1f), w - dp(2f), midY + dp(1f), fillPaint)
        canvas.restore()

        strokePaint.color = if (dragging) CmTheme.PARAM_AMBER else CmTheme.HAIRLINE
        strokePaint.strokeWidth = dp(1f)
        rectF.set(dp(0.5f), dp(0.5f), w - dp(0.5f), h - dp(0.5f))
        canvas.drawRoundRect(rectF, r, r, strokePaint)
    }
}

/**
 * 右侧 88dp 高频控制轨（对齐 iPad `CMRightControlRail`，适配 392dp 高度紧凑布局）：
 * - 顶部纯净模式键 + 大号 REC 键（58dp；防误触锁开启时停录需长按 0.35s）；
 * - 前后摄切换键（仅同时存在前/后摄时可用）；
 * - 实时变焦读数 + 当前镜头短徽标（超广/主摄/长焦/前置）+ 垂直对数变焦标尺 + 光学变焦点快切（0.5x/1x/2x…）；
 * - 对焦区：AF/MF 切换（自动合焦绿 / 手动对焦琥珀）+ 对焦值 + 物理刻度跟焦轮 + 精调开关（青）。
 */
class RightControlRailView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : FrameLayout(context, attrs) {

    interface Listener {
        fun onRailRecordTap()
        fun onRailRecordHold()
        fun onRailToggleFrontRear()
        fun onRailBeginZoom()
        fun onRailUpdateZoomTarget(globalZoom: Float)
        fun onRailEndZoom(finalZoom: Float)
        fun onRailJumpToZoom(globalZoom: Float)
        fun onRailFocusChanged(focusValue: Float)
        fun onRailToggleAutoFocus(autoFocus: Boolean)
        fun onRailCleanTap()
    }

    var listener: Listener? = null

    var isRecording = false
        set(value) {
            if (field != value) {
                field = value
                recordButton.setRecording(value)
            }
        }
    var recordSafetyLockEnabled = true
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
            if (!zoomRuler.isInteracting) {
                zoomRuler.setZoomFromCamera(value, false)
                zoomValueLabel.setTextIfChanged(String.format(java.util.Locale.US, "%.2fx", value))
            }
            updateQuickStopHighlights()
        }
    var currentFocusNormalized = 0.5f
        set(value) {
            val nv = value.coerceIn(0f, 1f)
            if (abs(nv - field) < 0.0005f) return
            field = nv
            focusWheel.value = field
            focusValueLabel.setTextIfChanged(String.format(java.util.Locale.US, "%.2f", field))
        }

    val isZoomInteracting: Boolean get() = zoomRuler.isInteracting
    val isFocusInteracting: Boolean get() = focusWheel.isDragging

    private val density = resources.displayMetrics.density
    private val leftDivider = View(context).apply { setBackgroundColor(CmTheme.HAIRLINE) }
    private val cleanButton = ImageView(context).apply {
        id = R.id.rail_clean_btn
        scaleType = ImageView.ScaleType.CENTER
        isClickable = true
        isFocusable = true
    }
    private val recordButton = RecordButtonView(context).apply { id = R.id.rail_record_btn }
    private val frontRearButton = makeLabel(context, 10f, CmTheme.ASSIST_CYAN, CmTheme.sansBold).apply {
        id = R.id.rail_front_rear_btn
        gravity = Gravity.CENTER
        letterSpacing = 0.05f
    }
    private val zoomValueLabel = makeLabel(context, 16f, CmTheme.PARAM_AMBER, CmTheme.sansBold).apply {
        id = R.id.rail_zoom_value
        CmTheme.tabular(this)
        gravity = Gravity.CENTER
    }
    private val lensBadge = makeLabel(context, 10f, CmTheme.TEXT_SECONDARY, CmTheme.sansBold).apply {
        id = R.id.rail_lens_badge
        gravity = Gravity.CENTER
        letterSpacing = 0.05f
    }
    private val zoomRuler = ZoomRulerView(context, ZoomRulerView.Orientation.VERTICAL).apply {
        id = R.id.rail_zoom_ruler
    }
    private val quickStops = RowLayout(context).apply {
        id = R.id.rail_quick_stops
        gapPx = CmTheme.dp(context, 4f).toInt()
    }
    private val focusHeader = makeLabel(context, 9.5f, CmTheme.TEXT_SECONDARY, CmTheme.sansBold).apply {
        id = R.id.rail_focus_header
        gravity = Gravity.CENTER
        letterSpacing = 0.09f
    }
    private val afmfButton = makeLabel(context, 10f, CmTheme.SAFE_GREEN, CmTheme.sansBold).apply {
        id = R.id.rail_afmf_btn
        gravity = Gravity.CENTER
        letterSpacing = 0.05f
    }
    private val focusValueLabel = makeLabel(context, 11f, CmTheme.TEXT_PRIMARY, CmTheme.sansMedium).apply {
        id = R.id.rail_focus_value
        CmTheme.tabular(this)
        gravity = Gravity.CENTER
    }
    private val focusWheel = FocusWheelView(context).apply { id = R.id.rail_focus_wheel }
    private val fineButton = makeLabel(context, 10f, CmTheme.TEXT_SECONDARY, CmTheme.sansBold).apply {
        id = R.id.rail_fine_btn
        gravity = Gravity.CENTER
        letterSpacing = 0.05f
    }

    // 状态
    private var isFrontActive = false
    private var canFlipFrontRear = false
    private var activeLensKind = CameraLensKind.UNKNOWN
    private var opticalStops: List<Float> = listOf(0.5f, 1f)
    private val quickStopButtons = ArrayList<TextView>()
    private var lastFocusDispatch = 0L

    init {
        setBackgroundColor(CmTheme.CHROME_BG)
        isClickable = true
        setOnClickListener { }
        addView(leftDivider)
        addView(cleanButton)
        addView(recordButton)
        addView(frontRearButton)
        addView(zoomValueLabel)
        addView(lensBadge)
        addView(zoomRuler)
        addView(quickStops)
        addView(focusHeader)
        addView(afmfButton)
        addView(focusValueLabel)
        addView(focusWheel)
        addView(fineButton)

        attachTap(cleanButton) { listener?.onRailCleanTap() }
        attachTapAndHold(
            recordButton,
            holdMs = 350L,
            onTap = { listener?.onRailRecordTap() },
            onHold = { listener?.onRailRecordHold() },
        )
        attachTap(frontRearButton) { listener?.onRailToggleFrontRear() }
        attachTap(afmfButton) {
            autoFocusEnabled = !autoFocusEnabled
            listener?.onRailToggleAutoFocus(autoFocusEnabled)
        }
        attachTap(fineButton) {
            focusWheel.fineMode = !focusWheel.fineMode
            updateFineAppearance()
        }

        zoomRuler.onBeginInteraction = { listener?.onRailBeginZoom() }
        zoomRuler.onZoomChanged = { z ->
            currentZoomFactor = z
            zoomValueLabel.setTextIfChanged(String.format(java.util.Locale.US, "%.2fx", z))
            updateQuickStopHighlights()
            zoomRuler.contentDescription = "${L10n.string(context, "rail.zoom")} ${String.format(java.util.Locale.US, "%.2f", z)}x"
            listener?.onRailUpdateZoomTarget(z)
        }
        zoomRuler.onEndInteraction = { z ->
            currentZoomFactor = z
            zoomValueLabel.setTextIfChanged(String.format(java.util.Locale.US, "%.2fx", z))
            updateQuickStopHighlights()
            listener?.onRailEndZoom(z)
        }

        focusWheel.onValueChanged = { v ->
            currentFocusNormalized = v
            focusValueLabel.setTextIfChanged(String.format(java.util.Locale.US, "%.2f", v))
            if (autoFocusEnabled) {
                autoFocusEnabled = false
            }
            val now = SystemClock.uptimeMillis()
            if (now - lastFocusDispatch >= 66L) {
                lastFocusDispatch = now
                listener?.onRailFocusChanged(v)
            }
        }
        focusWheel.onInteractionChanged = { active ->
            if (!active) listener?.onRailFocusChanged(currentFocusNormalized)
        }

        rebuildQuickStopButtons()
        refreshLanguage()
    }

    fun refreshLanguage() {
        cleanButton.setImageDrawable(tintedIcon(context, R.drawable.ic_cm_clean_feed, CmTheme.TEXT_PRIMARY))
        cleanButton.background = roundedBox(CmTheme.SURFACE, CmTheme.HAIRLINE, CmTheme.dp(context, 3f), CmTheme.dp(context, 0.75f))
        cleanButton.contentDescription = L10n.string(context, "tool.clean")
        recordButton.setLabelStrings(L10n.string(context, "x.rec_start"), L10n.string(context, "x.rec_stop"))
        focusHeader.text = L10n.string(context, "rail.focus")
        fineButton.text = L10n.string(context, "rail.fine")
        updateFineAppearance()
        updateFrontRearAppearance()
        updateLensShortBadge()
        updateAFMFAppearance()
        updateZoomA11y()
    }

    private fun updateZoomA11y() {
        zoomRuler.contentDescription = "${L10n.string(context, "rail.zoom")} ${String.format(java.util.Locale.US, "%.2f", currentZoomFactor)}x"
        focusWheel.contentDescription = "${L10n.string(context, "x.focus_wheel_a11y")} ${String.format(java.util.Locale.US, "%.2f", currentFocusNormalized)}"
    }

    private fun updateFrontRearAppearance() {
        val title = if (isFrontActive) L10n.string(context, "lens.front") else L10n.string(context, "lens.rear")
        frontRearButton.text = title
        frontRearButton.contentDescription = title
        val col = if (isFrontActive) CmTheme.PARAM_AMBER else CmTheme.ASSIST_CYAN
        frontRearButton.setTextColor(col)
        frontRearButton.background = roundedBox(CmTheme.SURFACE, CmTheme.withAlpha(col, 0.75f), CmTheme.dp(context, 3f), CmTheme.dp(context, 0.75f))
    }

    private fun updateLensShortBadge() {
        when {
            isFrontActive || activeLensKind == CameraLensKind.FRONT -> {
                lensBadge.text = L10n.string(context, "lens.front")
                lensBadge.setTextColor(CmTheme.PARAM_AMBER)
            }
            activeLensKind == CameraLensKind.ULTRA_WIDE -> {
                lensBadge.text = L10n.string(context, "lens.short_ultra_wide")
                lensBadge.setTextColor(CmTheme.ASSIST_CYAN)
            }
            activeLensKind == CameraLensKind.TELEPHOTO -> {
                lensBadge.text = L10n.string(context, "lens.short_tele")
                lensBadge.setTextColor(CmTheme.TEXT_PRIMARY)
            }
            else -> {
                lensBadge.text = L10n.string(context, "lens.short_wide")
                lensBadge.setTextColor(CmTheme.TEXT_SECONDARY)
            }
        }
    }

    private fun updateAFMFAppearance() {
        if (autoFocusEnabled) {
            afmfButton.text = L10n.string(context, "rail.af")
            afmfButton.setTextColor(CmTheme.SAFE_GREEN)
            afmfButton.background = roundedBox(CmTheme.SURFACE, CmTheme.withAlpha(CmTheme.SAFE_GREEN, 0.6f), CmTheme.dp(context, 3f), CmTheme.dp(context, 0.75f))
        } else {
            afmfButton.text = L10n.string(context, "rail.mf")
            afmfButton.setTextColor(CmTheme.PARAM_AMBER)
            afmfButton.background = roundedBox(CmTheme.SURFACE, CmTheme.withAlpha(CmTheme.PARAM_AMBER, 0.6f), CmTheme.dp(context, 3f), CmTheme.dp(context, 0.75f))
        }
        afmfButton.contentDescription = afmfButton.text
    }

    private fun updateFineAppearance() {
        val on = focusWheel.fineMode
        styleTile(fineButton, CmTheme.SURFACE, if (on) CmTheme.ASSIST_CYAN else CmTheme.HAIRLINE, if (on) CmTheme.ASSIST_CYAN else CmTheme.TEXT_SECONDARY)
    }

    private fun rebuildQuickStopButtons() {
        quickStops.removeAllViews()
        quickStopButtons.clear()
        val ids = intArrayOf(R.id.rail_quick_stop_0, R.id.rail_quick_stop_1, R.id.rail_quick_stop_2)
        val count = minOf(3, opticalStops.size)
        for (i in 0 until count) {
            val stop = opticalStops[i]
            val b = TextView(context).apply {
                id = ids[i]
                gravity = Gravity.CENTER
                includeFontPadding = false
                isSingleLine = true
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                typeface = CmTheme.sansBold
                fontFeatureSettings = "tnum"
                text = LensNaming.zoomBadge(stop)
                contentDescription = text
                setOnClickListener { listener?.onRailJumpToZoom(stop) }
                setOnTouchListener { v, ev ->
                    when (ev.actionMasked) {
                        MotionEvent.ACTION_DOWN -> animateFeedback(v, true)
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> animateFeedback(v, false)
                    }
                    false
                }
            }
            quickStops.addView(b)
            quickStopButtons.add(b)
        }
        updateQuickStopHighlights()
        requestLayout()
    }

    private fun updateQuickStopHighlights() {
        for (i in quickStopButtons.indices) {
            if (i >= opticalStops.size) break
            val stop = opticalStops[i]
            val sel = abs(currentZoomFactor - stop) < 0.12f
            styleTile(
                quickStopButtons[i],
                CmTheme.SURFACE,
                if (sel) CmTheme.PARAM_AMBER else CmTheme.HAIRLINE,
                if (sel) CmTheme.PARAM_AMBER else CmTheme.TEXT_PRIMARY,
                2.5f,
            )
        }
    }

    private var lastSyncedCamera: CameraState? = null

    /** 相机状态同步（单一事实源 CMCameraState；拖动中不覆盖用户读数）。 */
    fun syncWithCameraState(state: CameraState) {
        if (state == lastSyncedCamera) return
        lastSyncedCamera = state
        val frontChanged = isFrontActive != state.isFrontCameraActive
        isFrontActive = state.isFrontCameraActive
        canFlipFrontRear = state.hasFrontCamera && state.hasRearCamera
        frontRearButton.isEnabled = canFlipFrontRear
        frontRearButton.alpha = if (canFlipFrontRear) 1f else 0.45f
        updateFrontRearAppearance()

        activeLensKind = state.activeLens?.lensKind ?: CameraLensKind.UNKNOWN
        updateLensShortBadge()

        val stops = if (isFrontActive) listOf(1f) else state.rearOpticalZoomStops.ifEmpty { listOf(1f) }
        zoomRuler.configureMinZoom(state.currentZoomMin, state.currentZoomMax, stops)

        if (!zoomRuler.isInteracting && state.zoomFactor > 0.1f) {
            currentZoomFactor = state.zoomFactor
            zoomRuler.setZoomFromCamera(state.zoomFactor, true)
            zoomValueLabel.setTextIfChanged(String.format(java.util.Locale.US, "%.2fx", state.zoomFactor))
            updateQuickStopHighlights()
        }

        val newStops = state.rearOpticalZoomStops.ifEmpty { listOf(1f) }
        if (newStops != opticalStops) {
            opticalStops = newStops
            rebuildQuickStopButtons()
        } else if (frontChanged) {
            requestLayout()
        }

        autoFocusEnabled = state.focusAuto
        if (!focusWheel.isDragging) {
            currentFocusNormalized = state.focusValue
        }
        updateZoomA11y()
    }

    /** 顶部变焦标尺拖动时，镜像更新右侧轨读数与标尺。 */
    fun mirrorLiveZoomFromPeer(zoomFactor: Float) {
        if (zoomRuler.isInteracting) return
        currentZoomFactor = zoomFactor
        zoomValueLabel.setTextIfChanged(String.format(java.util.Locale.US, "%.2fx", zoomFactor))
        zoomRuler.setZoomFromUserAction(zoomFactor, false)
        updateQuickStopHighlights()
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
        val pad = dp(9f)
        val innerW = W - pad * 2
        val hairline = max(1, (0.5f * density).toInt())
        place(leftDivider, 0, 0, hairline, H)

        // 60Hz 设备紧凑 392dp 高度布局
        place(cleanButton, pad, dp(8f), innerW, dp(24f))
        val recSize = dp(50f)
        place(recordButton, (W - recSize) / 2, dp(36f), recSize, recSize)
        place(frontRearButton, pad, dp(90f), innerW, dp(24f))
        place(zoomValueLabel, dp(2f), dp(117f), W - dp(4f), dp(16f))
        place(lensBadge, dp(4f), dp(133f), W - dp(8f), dp(12f))

        val rulerStart = dp(147f)
        val stopsH = if (quickStopButtons.size > 1 && !isFrontActive) dp(20f) else 0
        val fixedBelow = dp(4f) + stopsH + (if (stopsH > 0) dp(4f) else 0) + dp(11f) + dp(22f) + dp(12f) + dp(4f) + dp(22f) + dp(6f)
        val available = (H - rulerStart - fixedBelow).coerceAtLeast(dp(90f))
        val rulerH = (available * 0.60f).roundToInt().coerceIn(dp(56f), dp(148f))
        val wheelH = (available - rulerH).coerceAtLeast(dp(40f))

        place(zoomRuler, pad + dp(2f), rulerStart, innerW - dp(4f), rulerH)
        var y = rulerStart + rulerH + dp(4f)
        if (stopsH > 0) {
            quickStops.visibility = VISIBLE
            place(quickStops, pad, y, innerW, stopsH)
            y += stopsH + dp(4f)
        } else {
            quickStops.visibility = GONE
        }
        place(focusHeader, dp(4f), y, W - dp(8f), dp(11f)); y += dp(11f)
        place(afmfButton, pad, y, innerW, dp(22f)); y += dp(22f)
        place(focusValueLabel, dp(4f), y, W - dp(8f), dp(12f)); y += dp(12f)
        place(focusWheel, pad + dp(2f), y, innerW - dp(4f), wheelH); y += wheelH + dp(4f)
        place(fineButton, pad, y, innerW, dp(22f))
    }
}
