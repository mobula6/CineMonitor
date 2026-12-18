package com.dsh.cinemonitor.ui

import com.dsh.cinemonitor.R

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.os.SystemClock
import android.text.TextUtils
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.widget.FrameLayout
import android.widget.OverScroller
import android.widget.TextView
import com.dsh.cinemonitor.protocol.CameraState
import com.dsh.cinemonitor.protocol.CameraLens
import com.dsh.cinemonitor.protocol.CameraLensKind
import com.dsh.cinemonitor.protocol.ShutterDisplayMode
import com.dsh.cinemonitor.protocol.ShootingFrameRateOption
import java.util.Locale
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.roundToInt

/** 水平阻尼刻度滚轮（ISO / WB / 通用参数）：12dp 刻度间距、每 5 根主刻度、中央琥珀游标、低速吸附步进。 */
class TickRulerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    var minValue: Double = 50.0
    var maxValue: Double = 3200.0
    var stepValue: Double = 50.0
    var currentValue: Double = 800.0

    var onValueChanging: ((Double) -> Unit)? = null
    var onValueSettled: ((Double) -> Unit)? = null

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

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.SQUARE
    }
    private val clipPath = Path()
    private val rectF = RectF()

    private fun dp(v: Float) = v * density

    private val steps: Int
        get() = max(1, ((maxValue - minValue) / stepValue).roundToInt())

    private val maxOffset: Float
        get() = steps * tickSpacing

    private fun offsetForValue(value: Double): Float {
        if (stepValue <= 0.0) return 0f
        val idx = ((value - minValue) / stepValue).coerceIn(0.0, steps.toDouble())
        return (idx * tickSpacing).toFloat()
    }

    private fun valueForOffset(offset: Float): Double {
        val idx = (offset / tickSpacing).roundToInt().coerceIn(0, steps)
        return (minValue + idx * stepValue).coerceIn(minValue, maxValue)
    }

    fun configure(minV: Double, maxV: Double, step: Double, value: Double) {
        minValue = minV
        maxValue = maxV
        stepValue = step
        currentValue = value.coerceIn(minV, maxV)
        offsetPx = offsetForValue(currentValue)
        invalidate()
    }

    fun setValue(value: Double, animate: Boolean) {
        val v = value.coerceIn(minValue, maxValue)
        currentValue = v
        val target = offsetForValue(v)
        if (!animate || !isAttachedToWindow) {
            offsetPx = target
            invalidate()
            return
        }
        programmatic = true
        scroller.forceFinished(true)
        scroller.startScroll(0, offsetPx.roundToInt(), 0, (target - offsetPx).roundToInt(), 140)
        postInvalidateOnAnimation()
    }

    override fun onDetachedFromWindow() {
        scroller.forceFinished(true)
        velocityTracker?.recycle()
        velocityTracker = null
        super.onDetachedFromWindow()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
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
                var velocity = 0f
                velocityTracker?.addMovement(event)
                velocityTracker?.computeCurrentVelocity(1000)
                velocity = velocityTracker?.xVelocity ?: 0f
                velocityTracker?.recycle()
                velocityTracker = null
                dragging = false
                activePointerId = -1
                settling = true
                if (abs(velocity) > dp(180f)) {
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
            if (!dragging) {
                val v = valueForOffset(offsetPx)
                if (abs(v - currentValue) > 1e-6) {
                    currentValue = v
                    onValueChanging?.invoke(v)
                }
            }
            invalidate()
            postInvalidateOnAnimation()
        } else if (settling) {
            settling = false
            programmatic = false
            offsetPx = offsetForValue(currentValue)
            onValueSettled?.invoke(currentValue)
            invalidate()
        }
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
        val count = steps + 1
        val firstIdx = floor(((offsetPx - centerX) / tickSpacing).toDouble()).toInt().coerceAtLeast(0)
        val lastIdx = ((offsetPx + (w - centerX)) / tickSpacing).toInt().coerceAtMost(count - 1)
        for (i in firstIdx..lastIdx) {
            val x = centerX + i * tickSpacing - offsetPx
            val major = i % 5 == 0
            strokePaint.color = if (major) CmTheme.TEXT_PRIMARY else CmTheme.TEXT_SECONDARY
            strokePaint.strokeWidth = if (major) dp(1.5f) else dp(1f)
            val tickH = if (major) h * 0.56f else h * 0.30f
            canvas.drawLine(x, h - tickH - dp(4f), x, h - dp(4f), strokePaint)
        }
        canvas.restore()

        strokePaint.color = if (dragging) CmTheme.PARAM_AMBER else CmTheme.HAIRLINE
        strokePaint.strokeWidth = dp(1f)
        rectF.set(dp(0.5f), dp(0.5f), w - dp(0.5f), h - dp(0.5f))
        canvas.drawRoundRect(rectF, r, r, strokePaint)

        // 中央游标
        fillPaint.color = CmTheme.PARAM_AMBER
        val nx = floor(centerX) - 1f
        canvas.drawRect(nx, dp(1f), nx + dp(2f), h - dp(1f), fillPaint)
    }
}

/**
 * 顶部原位参数调节面板（对齐 iPad `CMParameterWheelView`，锚定于 y=28dp、高 110dp）：
 * - 标准参数（ISO / WB）：预设档位快选 + 12dp 刻度阻尼滚轮 + 自动/手动切换；
 * - 拍摄帧率（DISCRETE_FPS）：离散档位按钮，录像中禁用并提示 `wheel.fps_locked_recording`；
 * - 快门（DUAL_SHUTTER）：角度/速度双模式 + 过滤后的离散档位；
 * - 镜头/变焦（LENS）：物理镜头芯片 +「自动切镜」+ 大号实时倍率读数 + 水平 120Hz 对数变焦标尺；
 * - 右侧 DONE 收起键；所有改动通过 [Listener] 转成 UiAction。
 */
class ParameterWheelView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : FrameLayout(context, attrs) {

    interface Listener {
        fun onWheelValue(slot: TopParamSlot, value: Double, label: String, isAuto: Boolean)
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

    private enum class Mode { NONE, STANDARD, DISCRETE_FPS, DUAL_SHUTTER, LENS }

    private val density = resources.displayMetrics.density
    private var mode = Mode.NONE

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
    private var currentShutterAngle = 180f
    private var shutterSpeedOptions: List<Int> = emptyList()
    private var shutterAngleOptions: List<Float> = emptyList()

    private val titleLabel = makeLabel(context, 9.5f, CmTheme.TEXT_SECONDARY, CmTheme.sansBold).apply {
        id = R.id.wheel_title
        gravity = Gravity.CENTER
        letterSpacing = 0.09f
        ellipsize = TextUtils.TruncateAt.END
    }
    private val liveValueLabel = makeLabel(context, 18f, CmTheme.PARAM_AMBER, CmTheme.sansMedium).apply {
        id = R.id.wheel_live_value
        CmTheme.tabular(this)
        gravity = Gravity.CENTER
        isSingleLine = true
    }
    private val autoButton = makeLabel(context, 10f, CmTheme.TEXT_SECONDARY, CmTheme.sansBold).apply {
        id = R.id.wheel_auto_btn
        gravity = Gravity.CENTER
        letterSpacing = 0.05f
    }
    private val presetsContainer = RowLayout(context).apply {
        id = R.id.wheel_presets
        gapPx = CmTheme.dp(context, 6f).toInt()
    }
    private val presetButtons = ArrayList<TextView>()
    private val tickRuler = TickRulerView(context).apply { id = R.id.wheel_tick_ruler }
    private val zoomReadout = makeLabel(context, 22f, CmTheme.PARAM_AMBER, CmTheme.sansBold).apply {
        id = R.id.wheel_zoom_readout
        CmTheme.tabular(this)
        gravity = Gravity.CENTER_VERTICAL or Gravity.END
        ellipsize = TextUtils.TruncateAt.END
    }
    private val zoomLensBadge = makeLabel(context, 11f, CmTheme.TEXT_PRIMARY, CmTheme.sansMedium).apply {
        id = R.id.wheel_zoom_lens_badge
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
        ellipsize = TextUtils.TruncateAt.END
    }
    private val zoomRuler = ZoomRulerView(context, ZoomRulerView.Orientation.HORIZONTAL).apply {
        id = R.id.wheel_zoom_ruler
        visibility = GONE
    }
    private val shutterAngleBtn = makeLabel(context, 10f, CmTheme.TEXT_SECONDARY, CmTheme.sansBold).apply {
        id = R.id.wheel_shutter_angle_btn
        gravity = Gravity.CENTER
        visibility = GONE
    }
    private val shutterSpeedBtn = makeLabel(context, 10f, CmTheme.TEXT_SECONDARY, CmTheme.sansBold).apply {
        id = R.id.wheel_shutter_speed_btn
        gravity = Gravity.CENTER
        visibility = GONE
    }
    private val discreteHint = makeLabel(context, 11f, CmTheme.WARN_ORANGE, CmTheme.sansMedium).apply {
        id = R.id.wheel_discrete_hint
        gravity = Gravity.CENTER
        visibility = GONE
    }
    private val doneButton = makeLabel(context, 10f, CmTheme.TEXT_PRIMARY, CmTheme.sansBold).apply {
        id = R.id.wheel_done_btn
        gravity = Gravity.CENTER
        letterSpacing = 0.05f
    }
    private val bottomDivider = View(context).apply { setBackgroundColor(CmTheme.PARAM_AMBER) }

    init {
        setBackgroundColor(CmTheme.SURFACE)
        isClickable = true
        setOnClickListener { }
        addView(titleLabel)
        addView(liveValueLabel)
        addView(autoButton)
        addView(presetsContainer)
        addView(tickRuler)
        addView(zoomReadout)
        addView(zoomLensBadge)
        addView(zoomRuler)
        addView(shutterAngleBtn)
        addView(shutterSpeedBtn)
        addView(discreteHint)
        addView(doneButton)
        addView(bottomDivider)

        attachTap(autoButton) { handleAutoTap() }
        attachTap(doneButton) { listener?.onWheelDismiss() }
        attachTap(shutterAngleBtn) { setShutterMode(ShutterDisplayMode.ANGLE) }
        attachTap(shutterSpeedBtn) { setShutterMode(ShutterDisplayMode.SPEED) }

        tickRuler.onValueChanging = { v -> onRulerValueChanging(v) }
        tickRuler.onValueSettled = { v -> onRulerValueSettled(v) }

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

    // ---------------------------------------------------------------- 语言刷新

    fun refreshLanguage() {
        doneButton.text = L10n.string(context, "wheel.done")
        styleTile(doneButton, CmTheme.SURFACE_HIGHLIGHT, CmTheme.HAIRLINE, CmTheme.TEXT_PRIMARY)
        shutterAngleBtn.text = L10n.string(context, "shutter.mode_angle")
        shutterSpeedBtn.text = L10n.string(context, "shutter.mode_speed")
        discreteHint.text = L10n.string(context, "wheel.fps_locked_recording")
        updateAutoButtonStyle()
        updateShutterModeStyles()
        when (mode) {
            Mode.LENS -> {
                if (hasAutoChip && presetButtons.isNotEmpty()) presetButtons[0].text = L10n.string(context, "lens.auto_switch_chip")
                for (i in dynamicLenses.indices) {
                    val idx = i + if (hasAutoChip) 1 else 0
                    if (idx < presetButtons.size) presetButtons[idx].text = LensNaming.displayName(context, dynamicLenses[i])
                }
                updateZoomReadout()
            }
            Mode.DISCRETE_FPS -> {
                titleLabel.text = micro(L10n.string(context, "wheel.title_record_fps"))
            }
            Mode.DUAL_SHUTTER -> rebuildShutterPresetList()
            Mode.STANDARD -> {
                val slot = activeSlot
                if (slot != null) titleLabel.text = micro(titleForStandardSlot(slot))
            }
            Mode.NONE -> Unit
        }
        requestLayout()
    }

    private fun micro(text: String): CharSequence {
        titleLabel.text = text
        return text
    }

    private fun titleForStandardSlot(slot: TopParamSlot): String = when (slot) {
        TopParamSlot.FPS -> L10n.string(context, "wheel.title_fps")
        TopParamSlot.SHUTTER -> L10n.string(context, "wheel.title_shutter")
        TopParamSlot.LENS -> L10n.string(context, "wheel.title_lens")
        TopParamSlot.ISO -> L10n.string(context, "wheel.title_iso")
        TopParamSlot.WB -> L10n.string(context, "wheel.title_wb")
    }

    // ---------------------------------------------------------------- 配置入口

    fun configureForSlot(slot: TopParamSlot, currentValue: Double, auto: Boolean) {
        when (slot) {
            TopParamSlot.LENS -> {
                configureForLensPicker(emptyList(), null, false, currentValue.toFloat(), 0.5f, 15f, listOf(0.5f, 1f))
                return
            }
            TopParamSlot.FPS -> {
                configureForDiscreteFPS(
                    listOf(
                        ShootingFrameRateOption(24000, 1001), ShootingFrameRateOption(24, 1), ShootingFrameRateOption(25, 1),
                        ShootingFrameRateOption(30000, 1001), ShootingFrameRateOption(30, 1), ShootingFrameRateOption(50, 1),
                        ShootingFrameRateOption(60000, 1001), ShootingFrameRateOption(60, 1),
                    ),
                    currentNum = 24, currentDen = 1, isRecording = false,
                )
                return
            }
            TopParamSlot.SHUTTER -> {
                configureForShutter(
                    ShutterDisplayMode.ANGLE, 48, currentValue.toFloat(), auto,
                    listOf(24, 30, 48, 50, 60, 100, 120, 250, 500),
                    listOf(45f, 90f, 144f, 172.8f, 180f, 270f, 360f),
                )
                return
            }
            else -> Unit
        }
        activeSlot = slot
        mode = Mode.STANDARD
        this.isAuto = auto
        when (slot) {
            TopParamSlot.ISO -> {
                minValue = 50.0; maxValue = 3200.0; stepValue = 50.0; supportsAuto = true
                presetValues = listOf(50.0, 100.0, 200.0, 400.0, 800.0, 1600.0, 3200.0)
                presetTitles = listOf("50", "100", "200", "400", "800", "1600", "3200")
            }
            TopParamSlot.WB -> {
                minValue = 2500.0; maxValue = 10000.0; stepValue = 50.0; supportsAuto = true
                presetValues = listOf(3200.0, 4300.0, 5000.0, 5600.0, 6500.0, 7500.0)
                presetTitles = listOf("3200K", "4300K", "5000K", "5600K", "6500K", "7500K")
            }
            else -> return
        }
        this.currentValue = currentValue.coerceIn(minValue, maxValue)
        titleLabel.text = titleForStandardSlot(slot)
        applyModeVisibility()
        updateAutoButtonStyle()
        rebuildPresetButtons()
        updateLiveValueText()
        tickRuler.configure(minValue, maxValue, stepValue, this.currentValue)
        requestLayout()
    }

    /** 离散拍摄帧率档位（与监看预览帧率解耦）；录像中禁用并提示。 */
    fun configureForDiscreteFPS(
        options: List<ShootingFrameRateOption>,
        currentNum: Int,
        currentDen: Int,
        isRecording: Boolean,
    ) {
        activeSlot = TopParamSlot.FPS
        mode = Mode.DISCRETE_FPS
        supportsAuto = false
        isAuto = false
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
        rebuildPresetButtons()
        for (b in presetButtons) {
            b.isEnabled = !isRecording
            b.alpha = if (isRecording) 0.45f else 1f
        }
        updateLiveValueText()
        requestLayout()
    }

    fun configureForShutter(
        mode: ShutterDisplayMode,
        speedDen: Int,
        angle: Float,
        auto: Boolean,
        availableSpeedDens: List<Int>,
        availableAngles: List<Float>,
    ) {
        activeSlot = TopParamSlot.SHUTTER
        this.mode = Mode.DUAL_SHUTTER
        supportsAuto = true
        isAuto = auto
        shutterMode = mode
        currentShutterSpeedDen = if (speedDen > 0) speedDen else 48
        currentShutterAngle = if (angle > 0.1f) angle else 180f
        shutterSpeedOptions = availableSpeedDens.ifEmpty { listOf(24, 30, 48, 50, 60, 100, 120, 250, 500) }
        shutterAngleOptions = availableAngles.ifEmpty { listOf(45f, 90f, 144f, 172.8f, 180f, 270f, 360f) }
        updateShutterModeStyles()
        rebuildShutterPresetList()
        applyModeVisibility()
        updateAutoButtonStyle()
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
        activeSlot = TopParamSlot.LENS
        mode = Mode.LENS
        isAuto = false
        supportsAuto = false
        isLensLocked = lensLocked
        dynamicLenses = lenses
        activeLensCameraId = activeCameraId
        this.opticalStops = opticalStops

        val titles = ArrayList<String>()
        val vals = ArrayList<Double>()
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
        rebuildPresetButtons()
        updateZoomReadout()
        updateAutoButtonStyle()
        requestLayout()
    }

    /** 相机回读同步进已打开的镜头/变焦面板（拖动中自动忽略）。 */
    fun syncLensStateFromCamera(state: CameraState, lensLocked: Boolean) {
        if (mode != Mode.LENS) return
        isLensLocked = lensLocked
        activeLensCameraId = state.activeCameraId
        zoomRuler.configureMinZoom(
            state.currentZoomMin,
            state.currentZoomMax,
            if (state.isFrontCameraActive) listOf(1f) else state.rearOpticalZoomStops.ifEmpty { listOf(1f) },
        )
        if (!zoomRuler.isInteracting && state.zoomFactor > 0.1f) {
            currentValue = state.zoomFactor.toDouble()
            zoomRuler.setZoomFromCamera(state.zoomFactor, true)
        }
        updateZoomReadout()
        updatePresetHighlights()
    }

    private fun applyModeVisibility() {
        val lens = mode == Mode.LENS
        val discreteOnly = mode == Mode.DISCRETE_FPS || mode == Mode.DUAL_SHUTTER
        titleLabel.visibility = if (lens) GONE else VISIBLE
        liveValueLabel.visibility = if (lens) GONE else VISIBLE
        autoButton.visibility = if (lens || !supportsAuto) GONE else VISIBLE
        tickRuler.visibility = if (lens || discreteOnly) GONE else VISIBLE
        zoomReadout.visibility = if (lens) VISIBLE else GONE
        zoomLensBadge.visibility = if (lens) VISIBLE else GONE
        zoomRuler.visibility = if (lens) VISIBLE else GONE
        shutterAngleBtn.visibility = if (mode == Mode.DUAL_SHUTTER) VISIBLE else GONE
        shutterSpeedBtn.visibility = if (mode == Mode.DUAL_SHUTTER) VISIBLE else GONE
        discreteHint.visibility = if (mode == Mode.DISCRETE_FPS && fpsRecordingLocked) VISIBLE else GONE
    }

    // ---------------------------------------------------------------- 值格式化与渲染

    private fun formattedValue(v: Double): String = when (activeSlot) {
        TopParamSlot.FPS -> if (abs(v - Math.round(v)) < 0.02) String.format(Locale.US, "%.0f", v) else String.format(Locale.US, "%.2f", v)
        TopParamSlot.SHUTTER -> if (mode == Mode.DUAL_SHUTTER && shutterMode == ShutterDisplayMode.SPEED) {
            String.format(Locale.US, "1/%.0f", v)
        } else if (abs(v - Math.round(v)) < 0.05) {
            String.format(Locale.US, "%.0f°", v)
        } else {
            String.format(Locale.US, "%.1f°", v)
        }
        TopParamSlot.LENS -> String.format(Locale.US, "%.2fx", v)
        TopParamSlot.ISO -> String.format(Locale.US, "%.0f", v)
        TopParamSlot.WB -> String.format(Locale.US, "%.0fK", v)
        null -> "--"
    }

    private fun updateLiveValueText() {
        liveValueLabel.setTextIfChanged(formattedValue(currentValue))
    }

    private fun updateAutoButtonStyle() {
        autoButton.text = if (isAuto) L10n.string(context, "wheel.auto") else L10n.string(context, "wheel.manual")
        styleTile(
            autoButton,
            if (isAuto) CmTheme.PARAM_AMBER else CmTheme.CHROME_BG,
            if (isAuto) CmTheme.PARAM_AMBER else CmTheme.HAIRLINE,
            if (isAuto) CmTheme.CANVAS_BLACK else CmTheme.TEXT_SECONDARY,
        )
    }

    private fun updateShutterModeStyles() {
        val angleSel = shutterMode == ShutterDisplayMode.ANGLE
        styleTile(shutterAngleBtn, if (angleSel) CmTheme.PARAM_AMBER else CmTheme.CHROME_BG, if (angleSel) CmTheme.PARAM_AMBER else CmTheme.HAIRLINE, if (angleSel) CmTheme.CANVAS_BLACK else CmTheme.TEXT_SECONDARY, 2.5f)
        styleTile(shutterSpeedBtn, if (!angleSel) CmTheme.PARAM_AMBER else CmTheme.CHROME_BG, if (!angleSel) CmTheme.PARAM_AMBER else CmTheme.HAIRLINE, if (!angleSel) CmTheme.CANVAS_BLACK else CmTheme.TEXT_SECONDARY, 2.5f)
    }

    private fun setShutterMode(newMode: ShutterDisplayMode) {
        if (shutterMode == newMode) return
        shutterMode = newMode
        updateShutterModeStyles()
        rebuildShutterPresetList()
        requestLayout()
        listener?.onWheelShutterModeChanged(newMode)
    }

    private fun rebuildShutterPresetList() {
        val titles = ArrayList<String>()
        val vals = ArrayList<Double>()
        if (shutterMode == ShutterDisplayMode.SPEED) {
            titleLabel.text = L10n.string(context, "shutter.mode_speed")
            val count = minOf(9, shutterSpeedOptions.size)
            for (i in 0 until count) {
                val d = shutterSpeedOptions[i]
                titles.add("1/$d")
                vals.add(d.toDouble())
            }
            currentValue = currentShutterSpeedDen.toDouble()
        } else {
            titleLabel.text = L10n.string(context, "shutter.mode_angle")
            val count = minOf(8, shutterAngleOptions.size)
            for (i in 0 until count) {
                val a = shutterAngleOptions[i].toDouble()
                val lbl = if (abs(a - Math.round(a)) < 0.05) String.format(Locale.US, "%.0f°", a) else String.format(Locale.US, "%.1f°", a)
                titles.add(lbl)
                vals.add(a)
            }
            currentValue = currentShutterAngle.toDouble()
        }
        presetTitles = titles
        presetValues = vals
        rebuildPresetButtons()
        updateLiveValueText()
    }

    private fun rebuildPresetButtons() {
        presetsContainer.removeAllViews()
        presetButtons.clear()
        val ids = intArrayOf(
            R.id.wheel_preset_0, R.id.wheel_preset_1, R.id.wheel_preset_2, R.id.wheel_preset_3, R.id.wheel_preset_4,
            R.id.wheel_preset_5, R.id.wheel_preset_6, R.id.wheel_preset_7, R.id.wheel_preset_8,
        )
        for (i in presetTitles.indices) {
            val idx = i
            val b = TextView(context).apply {
                if (i < ids.size) id = ids[i]
                gravity = Gravity.CENTER
                includeFontPadding = false
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                typeface = CmTheme.sansMedium
                fontFeatureSettings = "tnum"
                text = presetTitles[i]
                setAutoSizeTextTypeUniformWithConfiguration(8, 11, 1, TypedValue.COMPLEX_UNIT_SP)
                setOnClickListener { handlePresetTap(idx) }
                setOnTouchListener { v, ev ->
                    when (ev.actionMasked) {
                        MotionEvent.ACTION_DOWN -> animateFeedback(v, true)
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> animateFeedback(v, false)
                    }
                    false
                }
            }
            presetsContainer.addView(b)
            presetButtons.add(b)
        }
        updatePresetHighlights()
    }

    private fun updatePresetHighlights() {
        if (mode == Mode.LENS) {
            val offset = if (hasAutoChip) 1 else 0
            if (hasAutoChip && presetButtons.isNotEmpty()) {
                val autoOn = !isLensLocked
                styleTile(
                    presetButtons[0],
                    CmTheme.CHROME_BG,
                    if (autoOn) CmTheme.ASSIST_CYAN else CmTheme.HAIRLINE,
                    if (autoOn) CmTheme.ASSIST_CYAN else CmTheme.TEXT_SECONDARY,
                )
            }
            for (i in dynamicLenses.indices) {
                val bi = i + offset
                if (bi >= presetButtons.size) break
                val lens = dynamicLenses[i]
                val match = !activeLensCameraId.isNullOrEmpty() && lens.cameraId == activeLensCameraId
                styleTile(presetButtons[bi], CmTheme.CHROME_BG, if (match) CmTheme.PARAM_AMBER else CmTheme.HAIRLINE, if (match) CmTheme.PARAM_AMBER else CmTheme.TEXT_PRIMARY)
            }
            return
        }
        if (mode == Mode.DISCRETE_FPS) {
            for (i in presetButtons.indices) {
                if (i >= fpsOptions.size) break
                val opt = fpsOptions[i]
                val match = abs(opt.value - currentValue) < 0.015
                styleTile(presetButtons[i], CmTheme.CHROME_BG, if (match) CmTheme.PARAM_AMBER else CmTheme.HAIRLINE, if (match) CmTheme.PARAM_AMBER else CmTheme.TEXT_PRIMARY)
            }
            return
        }
        if (mode == Mode.DUAL_SHUTTER) {
            val tol = if (shutterMode == ShutterDisplayMode.SPEED) 1.5 else 1.0
            for (i in presetButtons.indices) {
                if (i >= presetValues.size) break
                val pv = presetValues[i]
                val match = !isAuto && abs(pv - currentValue) <= tol
                styleTile(presetButtons[i], CmTheme.CHROME_BG, if (match) CmTheme.PARAM_AMBER else CmTheme.HAIRLINE, if (match) CmTheme.PARAM_AMBER else CmTheme.TEXT_PRIMARY, 3f)
            }
            return
        }
        for (i in presetButtons.indices) {
            if (i >= presetValues.size) break
            val pv = presetValues[i]
            val match = abs(pv - currentValue) <= stepValue * 0.45
            styleTile(presetButtons[i], CmTheme.CHROME_BG, if (match) CmTheme.PARAM_AMBER else CmTheme.HAIRLINE, if (match) CmTheme.PARAM_AMBER else CmTheme.TEXT_PRIMARY)
        }
    }

    private fun updateZoomReadout() {
        zoomReadout.text = String.format(Locale.US, "%.2fx", currentValue)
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
                if (activeLens.focalLengthMm > 0) String.format(Locale.US, "%s · %dmm", kindName, activeLens.focalLengthMm)
                else LensNaming.shortLabel(context, activeLens)
            }
        }
        val modeTag = if (activeLens != null && activeLens.isFront) "" else " · " + L10n.string(context, if (isLensLocked) "lens.mode_locked" else "lens.mode_auto")
        zoomLensBadge.setTextIfChanged("$lensDesc$modeTag")
    }

    // ---------------------------------------------------------------- 交互

    private fun handlePresetTap(tag: Int) {
        if (tag < 0) return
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
                    listener?.onWheelSelectShutterSpeedDen(currentShutterSpeedDen, false)
                } else {
                    currentShutterAngle = value.toFloat()
                    listener?.onWheelSelectShutterAngle(currentShutterAngle, false)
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
                emitCurrentValue()
            }
            Mode.NONE -> Unit
        }
    }

    private fun handleAutoTap() {
        isAuto = !isAuto
        updateAutoButtonStyle()
        val slot = activeSlot ?: return
        listener?.onWheelAuto(slot, isAuto)
    }

    private fun onRulerValueChanging(v: Double) {
        if (mode != Mode.STANDARD) return
        val clamped = v.coerceIn(minValue, maxValue)
        if (abs(clamped - currentValue) < 1e-6) return
        currentValue = clamped
        if (isAuto && supportsAuto) {
            isAuto = false
            updateAutoButtonStyle()
        }
        updateLiveValueText()
        updatePresetHighlights()
        val now = SystemClock.uptimeMillis()
        if (now - lastEmitTime >= 66L) {
            lastEmitTime = now
            emitCurrentValue()
        }
    }

    private fun onRulerValueSettled(v: Double) {
        if (mode != Mode.STANDARD) return
        currentValue = v.coerceIn(minValue, maxValue)
        updateLiveValueText()
        updatePresetHighlights()
        emitCurrentValue()
    }

    private fun emitCurrentValue() {
        val slot = activeSlot ?: return
        listener?.onWheelValue(slot, currentValue, formattedValue(currentValue), isAuto)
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

    private fun placeContainer(child: View, x: Int, y: Int, w: Int, h: Int) {
        place(child, x, y, w, h)
    }

    private fun dpInt(v: Float): Int = (v * density).roundToInt()

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        val W = width
        val H = height
        val rightW = dpInt(86f)
        val dividerH = max(2, dpInt(1.5f))

        if (mode == Mode.LENS) {
            val padX = dpInt(16f)
            val contentW = W - padX - rightW - dpInt(18f)
            placeContainer(presetsContainer, padX, dpInt(6f), contentW, dpInt(28f))
            val rulerCenterX = padX + contentW * 0.5f
            place(zoomReadout, (rulerCenterX - dp(110f)).roundToInt(), dpInt(35f), dpInt(96f), dpInt(26f))
            place(zoomLensBadge, (rulerCenterX - dp(6f)).roundToInt(), dpInt(38f), dpInt(260f).coerceAtMost(W - (rulerCenterX - dp(6f)).toInt() - dpInt(8f)).coerceAtLeast(dpInt(80f)), dpInt(22f))
            val rulerY = dpInt(63f)
            val rulerH = max(dpInt(32f), H - rulerY - dpInt(6f))
            place(zoomRuler, padX, rulerY, contentW, rulerH)
            place(doneButton, W - rightW - dpInt(10f), (H - dpInt(44f)) / 2, rightW, dpInt(44f))
            place(bottomDivider, 0, H - dividerH, W, dividerH)
            return
        }

        val leftW = dpInt(136f)
        val centerX = leftW + dpInt(8f)
        val centerW = W - leftW - rightW - dpInt(24f)
        place(titleLabel, dpInt(8f), dpInt(10f), leftW - dpInt(16f), dpInt(12f))
        place(liveValueLabel, dpInt(8f), dpInt(24f), leftW - dpInt(16f), dpInt(24f))
        place(autoButton, dpInt(24f), dpInt(54f), leftW - dpInt(48f), dpInt(24f))

        if (mode == Mode.DISCRETE_FPS) {
            val btnH = dpInt(40f)
            val btnY = if (fpsRecordingLocked) dpInt(14f) else (H - btnH) / 2
            placeContainer(presetsContainer, centerX, btnY, centerW, btnH)
            place(discreteHint, centerX, btnY + btnH + dpInt(8f), centerW, dpInt(20f))
            place(doneButton, W - rightW - dpInt(8f), (H - dpInt(42f)) / 2, rightW, dpInt(42f))
            place(bottomDivider, 0, H - dividerH, W, dividerH)
            return
        }

        if (mode == Mode.DUAL_SHUTTER) {
            val segW = dpInt(220f)
            val segX = centerX + (centerW - segW) / 2
            val halfW = segW / 2
            place(shutterAngleBtn, segX, dpInt(10f), halfW, dpInt(28f))
            place(shutterSpeedBtn, segX + halfW, dpInt(10f), segW - halfW, dpInt(28f))
            val btnY = dpInt(48f)
            val btnH = max(dpInt(36f), H - btnY - dpInt(12f))
            placeContainer(presetsContainer, centerX, btnY, centerW, btnH)
            place(doneButton, W - rightW - dpInt(8f), (H - dpInt(42f)) / 2, rightW, dpInt(42f))
            place(bottomDivider, 0, H - dividerH, W, dividerH)
            return
        }

        // 标准参数面板
        placeContainer(presetsContainer, centerX, dpInt(8f), centerW, dpInt(30f))
        val rulerY = dpInt(44f)
        val rulerH = max(dpInt(32f), H - rulerY - dpInt(8f))
        place(tickRuler, centerX, rulerY, centerW, rulerH)
        place(doneButton, W - rightW - dpInt(8f), (H - dpInt(42f)) / 2, rightW, dpInt(42f))
        place(bottomDivider, 0, H - dividerH, W, dividerH)
    }
}
