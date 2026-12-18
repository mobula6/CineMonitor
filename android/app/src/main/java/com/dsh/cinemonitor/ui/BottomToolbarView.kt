package com.dsh.cinemonitor.ui

import com.dsh.cinemonitor.R

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.os.SystemClock
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.dsh.cinemonitor.media.AudioLevels
import com.dsh.cinemonitor.render.FrameGuideAspect
import com.dsh.cinemonitor.render.RenderConfig
import com.dsh.cinemonitor.render.ScopeMode
import com.dsh.cinemonitor.render.VideoRotation
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 双声道峰值保持音频电平表（对齐 iPad `CMAudioLevelMeterView`）：
 * 水平 L/R 双轨（-60..0 dBFS 线性映射）、绿(-12dB 以下)/琥珀(-12..-3)/红(-3..0) 分段、
 * 峰值保持游标（>= -1dB 变红，约 24dB/s 回落）、静音喇叭图标（点击切换静音）、-48/-24/-12/-6/0 刻度。
 */
class AudioMeterView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    var muted: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                iconOn = tintedIcon(context, R.drawable.ic_cm_audio_on, if (value) CmTheme.TEXT_SECONDARY else CmTheme.TEXT_SECONDARY)
                iconMuted = tintedIcon(context, R.drawable.ic_cm_audio_muted, CmTheme.RECORD_RED)
                updateA11y()
                invalidate()
            }
        }

    private var leftDb = -60f
    private var rightDb = -60f
    private var peakLeftDb = -60f
    private var peakRightDb = -60f
    private var lastUpdateMs = 0L

    private val density = resources.displayMetrics.density
    private val scaledDensity = resources.displayMetrics.scaledDensity
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        textSize = 10f * scaledDensity
        textAlign = Paint.Align.LEFT
    }
    private var iconOn = tintedIcon(context, R.drawable.ic_cm_audio_on, CmTheme.TEXT_SECONDARY)
    private var iconMuted = tintedIcon(context, R.drawable.ic_cm_audio_muted, CmTheme.RECORD_RED)
    private val clipPath = Path()
    private val rectF = RectF()

    private fun dp(v: Float) = v * density
    private val barsHeight = dp(9f)
    private val iconSize = dp(16f)

    init {
        updateA11y()
    }

    fun setLevels(levels: AudioLevels) {
        val now = SystemClock.uptimeMillis()
        val dt = if (lastUpdateMs == 0L) 20f else (now - lastUpdateMs).coerceIn(1L, 200L).toFloat()
        lastUpdateMs = now
        val decay = dt * 0.024f // 24 dB/s 峰值回落
        val lPeak = if (levels.leftClipped) 0f else levels.leftPeakDb
        val rPeak = if (levels.rightClipped) 0f else levels.rightPeakDb
        peakLeftDb = max(lPeak, peakLeftDb - decay)
        peakRightDb = max(rPeak, peakRightDb - decay)
        val newL = if (levels.leftClipped) 0f else levels.leftRmsDb
        val newR = if (levels.rightClipped) 0f else levels.rightRmsDb
        var changed = false
        if (abs(newL - leftDb) > 0.05f) { leftDb = newL; changed = true }
        if (abs(newR - rightDb) > 0.05f) { rightDb = newR; changed = true }
        if (abs(peakLeftDb - lastDrawnPeakL) > 0.2f || abs(peakRightDb - lastDrawnPeakR) > 0.2f) changed = true
        lastDrawnPeakL = peakLeftDb
        lastDrawnPeakR = peakRightDb
        if (changed) {
            val lInt = leftDb.roundToInt()
            val rInt = rightDb.roundToInt()
            if (lInt != lastA11yL || rInt != lastA11yR) {
                lastA11yL = lInt
                lastA11yR = rInt
                updateA11y()
            }
            invalidate()
        }
    }

    private var lastA11yL = Int.MIN_VALUE
    private var lastA11yR = Int.MIN_VALUE
    private var lastDrawnPeakL = -60f
    private var lastDrawnPeakR = -60f

    private fun updateA11y() {
        contentDescription = "${L10n.string(context, "x.audio_meter_a11y")} L ${leftDb.roundToInt()}dB R ${rightDb.roundToInt()}dB" +
            if (muted) " (${L10n.string(context, "settings.mute")})" else ""
    }

    private fun dbToNorm(db: Float): Float = ((db.coerceIn(-60f, 0f) + 60f) / 60f)

    override fun sendAccessibilityEventUnchecked(event: android.view.accessibility.AccessibilityEvent) {
        val t = event.eventType
        if (t == android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED || t == android.view.accessibility.AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED) return
        super.sendAccessibilityEventUnchecked(event)
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 4f || h <= 4f) return
        val r = dp(3f)
        clipPath.reset()
        clipPath.addRoundRect(0f, 0f, w, h, r, r, Path.Direction.CW)
        canvas.save()
        canvas.clipPath(clipPath)
        canvas.drawColor(CmTheme.SURFACE)

        // 喇叭图标
        val icon = if (muted) iconMuted else iconOn
        icon.setBounds(dp(8f).toInt(), dp(14f).toInt(), dp(8f).toInt() + iconSize.toInt(), dp(14f).toInt() + iconSize.toInt())
        icon.draw(canvas)

        val meterX = dp(32f)
        val meterW = w - meterX - dp(10f)
        if (meterW >= dp(40f)) {
            val yL = dp(12f)
            val yR = dp(25f)
            drawChannel(canvas, meterX, yL, meterW, barsHeight, leftDb, peakLeftDb)
            drawChannel(canvas, meterX, yR, meterW, barsHeight, rightDb, peakRightDb)

            // 刻度标签 -48 / -24 / -12 / -6 / 0
            textPaint.color = CmTheme.TEXT_SECONDARY
            val ticks = floatArrayOf(-48f, -24f, -12f, -6f, 0f)
            val labels = arrayOf("-48", "-24", "-12", "-6", "0")
            for (i in ticks.indices) {
                val nx = dbToNorm(ticks[i])
                var tx = meterX + nx * meterW
                tx -= if (i == 4) dp(8f) else dp(9f)
                canvas.drawText(labels[i], tx, dp(40f) + textPaint.textSize * 0.8f, textPaint)
            }
            canvas.restore()

            strokePaint.color = CmTheme.HAIRLINE
            strokePaint.strokeWidth = dp(1f)
            rectF.set(dp(0.5f), dp(0.5f), w - dp(0.5f), h - dp(0.5f))
            canvas.drawRoundRect(rectF, r, r, strokePaint)
            return
        }
        canvas.restore()
        strokePaint.color = CmTheme.HAIRLINE
        strokePaint.strokeWidth = dp(1f)
        rectF.set(dp(0.5f), dp(0.5f), w - dp(0.5f), h - dp(0.5f))
        canvas.drawRoundRect(rectF, r, r, strokePaint)
    }

    private fun drawChannel(canvas: Canvas, x: Float, y: Float, w: Float, h: Float, db: Float, peakDb: Float) {
        fillPaint.color = CmTheme.CANVAS_BLACK
        canvas.drawRect(x, y, x + w, y + h, fillPaint)
        val norm = if (muted) 0f else dbToNorm(db)
        val fillW = norm * w
        if (fillW > 0.5f) {
            val xGreenEnd = w * 0.80f
            val xAmberEnd = w * 0.95f
            val gW = min(fillW, xGreenEnd)
            if (gW > 0f) {
                fillPaint.color = CmTheme.SAFE_GREEN
                canvas.drawRect(x, y, x + gW, y + h, fillPaint)
            }
            if (fillW > xGreenEnd) {
                fillPaint.color = CmTheme.WARN_ORANGE
                canvas.drawRect(x + xGreenEnd, y, x + min(fillW, xAmberEnd), y + h, fillPaint)
            }
            if (fillW > xAmberEnd) {
                fillPaint.color = CmTheme.RECORD_RED
                canvas.drawRect(x + xAmberEnd, y, x + fillW, y + h, fillPaint)
            }
        }
        if (!muted && peakDb > -58f) {
            val px = x + dbToNorm(peakDb) * (w - dp(2f))
            fillPaint.color = if (peakDb >= -1f) CmTheme.RECORD_RED else CmTheme.TEXT_PRIMARY
            canvas.drawRect(px, y, px + dp(2f), y + h, fillPaint)
        }
    }
}

/** 底栏单个监看辅助按钮：22dp 图标 + 10sp 标签 + 2.5dp 激活底条；短按开关、长按 0.35s 打开迷你配置。 */
class ToolButtonView(
    context: Context,
    val tool: MonitorTool,
    idRes: Int,
) : FrameLayout(context) {

    private val iconView = ImageView(context).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
    private val labelView = makeLabel(context, 10f, CmTheme.TEXT_SECONDARY, CmTheme.sansBold).apply {
        gravity = Gravity.CENTER
        letterSpacing = 0.05f
        ellipsize = android.text.TextUtils.TruncateAt.END
    }
    private val activeBar = View(context).apply {
        setBackgroundColor(CmTheme.ASSIST_CYAN)
        visibility = INVISIBLE
    }
    private val density = resources.displayMetrics.density
    private var active = false

    init {
        id = idRes
        isClickable = true
        isFocusable = true
        addView(iconView)
        addView(labelView)
        addView(activeBar)
    }

    fun setLabel(text: String) {
        labelView.text = text
        contentDescription = text
    }

    fun setActive(isActive: Boolean) {
        if (active == isActive && background != null) return
        active = isActive
        val tint = if (isActive) CmTheme.ASSIST_CYAN else CmTheme.TEXT_SECONDARY
        iconView.setImageDrawable(tintedIcon(context, iconRes(), tint))
        labelView.setTextColor(if (isActive) CmTheme.TEXT_PRIMARY else CmTheme.TEXT_SECONDARY)
        activeBar.visibility = if (isActive) VISIBLE else INVISIBLE
        background = roundedBox(
            CmTheme.SURFACE,
            if (isActive) CmTheme.withAlpha(CmTheme.ASSIST_CYAN, 0.55f) else CmTheme.HAIRLINE,
            CmTheme.dp(context, 3f),
            CmTheme.dp(context, 0.75f),
        )
    }

    private fun iconRes(): Int = when (tool) {
        MonitorTool.PEAKING -> R.drawable.ic_cm_peaking
        MonitorTool.ZEBRA -> R.drawable.ic_cm_zebra
        MonitorTool.FALSE_COLOR -> R.drawable.ic_cm_false_color
        MonitorTool.HISTOGRAM -> R.drawable.ic_cm_histogram
        MonitorTool.WAVEFORM -> R.drawable.ic_cm_waveform
        MonitorTool.FRAME_GUIDE -> R.drawable.ic_cm_frame_guide
        MonitorTool.LUT -> R.drawable.ic_cm_lut
        MonitorTool.TRANSFORM -> R.drawable.ic_cm_transform
    }

    private fun place(child: View, x: Int, y: Int, w: Int, h: Int) {
        val ww = max(w, 0)
        val hh = max(h, 0)
        child.measure(MeasureSpec.makeMeasureSpec(ww, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(hh, MeasureSpec.EXACTLY))
        child.layout(x, y, x + ww, y + hh)
    }

    private fun dpi(v: Float): Int = (v * density).toInt()

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        val w = right - left
        val h = bottom - top
        val icon = dpi(22f)
        place(iconView, (w - icon) / 2, dpi(10f), icon, icon)
        place(labelView, dpi(2f), dpi(42f), w - dpi(4f), dpi(14f))
        val barH = max(2, (2.5f * density).toInt())
        place(activeBar, dpi(8f), h - dpi(3f), w - dpi(16f), barH)
    }
}

/** 大号实体感 REC 键（底栏 66dp / 右侧轨 58dp）：黑底圆环 + 红色内芯（静录圆点 ↔ 录制圆角方块动画）。 */
class RecordButtonView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private val density = resources.displayMetrics.density
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val rectF = RectF()
    private var recording = false
    private var recordFrac = 0f // 0 = 圆点（待机）, 1 = 圆角方块（录制中）
    private var anim: ValueAnimator? = null

    fun setRecording(isRecording: Boolean) {
        if (recording == isRecording) return
        recording = isRecording
        anim?.cancel()
        val from = recordFrac
        val to = if (isRecording) 1f else 0f
        anim = ValueAnimator.ofFloat(from, to).apply {
            duration = 180
            addUpdateListener {
                recordFrac = it.animatedValue as Float
                invalidate()
            }
            start()
        }
        updateA11y()
        invalidate()
    }

    fun setLabelStrings(startText: String, stopText: String) {
        startLabel = startText
        stopLabel = stopText
        updateA11y()
    }

    private var startLabel = ""
    private var stopLabel = ""

    private fun updateA11y() {
        contentDescription = if (recording) stopLabel else startLabel
    }

    private fun dp(v: Float) = v * density

    override fun onDraw(canvas: Canvas) {
        val s = min(width, height).toFloat()
        if (s <= 4f) return
        val cx = width * 0.5f
        val cy = height * 0.5f
        val r = s * 0.5f - dp(1.5f)

        fillPaint.color = CmTheme.CANVAS_BLACK
        canvas.drawCircle(cx, cy, r, fillPaint)
        strokePaint.color = if (recording) CmTheme.RECORD_RED else CmTheme.TEXT_PRIMARY
        strokePaint.strokeWidth = dp(2.5f)
        canvas.drawCircle(cx, cy, r, strokePaint)

        // 内芯：待机 48/66 ≈ 0.727 圆；录制中 24/66 ≈ 0.364 圆角方块（圆角 5dp）
        val restCore = s * 0.727f
        val recCore = s * 0.364f
        val core = restCore + (recCore - restCore) * recordFrac
        val corner = (core * 0.5f) + (dp(5f) - core * 0.5f) * recordFrac
        fillPaint.color = CmTheme.RECORD_RED
        rectF.set(cx - core * 0.5f, cy - core * 0.5f, cx + core * 0.5f, cy + core * 0.5f)
        canvas.drawRoundRect(rectF, corner.coerceAtLeast(0f), corner.coerceAtLeast(0f), fillPaint)
    }

    override fun onDetachedFromWindow() {
        anim?.cancel()
        super.onDetachedFromWindow()
    }
}

/**
 * 底栏 104dp（对齐 iPad `CMBottomToolbarView`）：
 * - 左侧 8 个监看辅助按钮（峰值/斑马/伪色/直方图/波形/辅助线/LUT/变换），短按开关、长按 0.35s 打开迷你配置；
 * - 中右双声道音频电平表（点击切换静音）；
 * - 右侧纯净模式、控制轨开关、大号 REC 键（防误触锁开启时停录需长按 0.35s）；
 * - 底部保留 8dp 防误触安全带（对应 iPad 18pt）。
 */
class BottomToolbarView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : FrameLayout(context, attrs) {

    interface Listener {
        fun onToolTap(tool: MonitorTool)
        fun onToolLongPress(tool: MonitorTool, anchorCenterX: Int)
        fun onAudioMeterTap()
        fun onCleanTap()
        fun onRailTap()
        fun onRecordTap()
        fun onRecordHold()
    }

    var listener: Listener? = null
    var rightRailExpanded = false
        set(value) {
            if (field != value) {
                field = value
                refreshRailStyle()
                requestLayout()
            }
        }
    var isRecording = false
        set(value) {
            if (field != value) {
                field = value
                recordButton.setRecording(value)
            }
        }
    var recordSafetyLockEnabled = true
    var audioMuted = false
        set(value) {
            if (field != value) {
                field = value
                audioMeter.muted = value
            }
        }

    private val density = resources.displayMetrics.density
    private val topDivider = View(context).apply { setBackgroundColor(CmTheme.HAIRLINE) }
    private val toolButtons = LinkedHashMap<MonitorTool, ToolButtonView>()
    private val audioMeter = AudioMeterView(context).apply { id = R.id.audio_meter }
    private val cleanButton = IconTextButton(context, vertical = true).apply { id = R.id.btn_clean }
    private val railButton = IconTextButton(context, vertical = true).apply { id = R.id.btn_rail }
    private val recordButton = RecordButtonView(context).apply { id = R.id.btn_record }

    init {
        setBackgroundColor(CmTheme.CHROME_BG)
        isClickable = true
        setOnClickListener { }
        addView(topDivider)
        val defs = listOf(
            Triple(MonitorTool.PEAKING, R.id.tool_btn_peaking, "tool.peak"),
            Triple(MonitorTool.ZEBRA, R.id.tool_btn_zebra, "tool.zebra"),
            Triple(MonitorTool.FALSE_COLOR, R.id.tool_btn_false_color, "tool.false_color"),
            Triple(MonitorTool.HISTOGRAM, R.id.tool_btn_histogram, "tool.histogram"),
            Triple(MonitorTool.WAVEFORM, R.id.tool_btn_waveform, "tool.waveform"),
            Triple(MonitorTool.FRAME_GUIDE, R.id.tool_btn_frame, "tool.frame"),
            Triple(MonitorTool.LUT, R.id.tool_btn_lut, "tool.lut"),
            Triple(MonitorTool.TRANSFORM, R.id.tool_btn_transform, "tool.transform"),
        )
        for ((tool, idRes, key) in defs) {
            val b = ToolButtonView(context, tool, idRes)
            attachTapAndHold(
                b,
                holdMs = 350L,
                onTap = { listener?.onToolTap(tool) },
                onHold = { listener?.onToolLongPress(tool, b.left + b.width / 2) },
            )
            toolButtons[tool] = b
            addView(b)
        }
        addView(audioMeter)
        addView(cleanButton)
        addView(railButton)
        addView(recordButton)

        attachTap(audioMeter) { listener?.onAudioMeterTap() }
        attachTap(cleanButton) { listener?.onCleanTap() }
        attachTap(railButton) { listener?.onRailTap() }
        attachTapAndHold(
            recordButton,
            holdMs = 350L,
            onTap = { listener?.onRecordTap() },
            onHold = { listener?.onRecordHold() },
        )

        refreshLanguage()
        refreshRailStyle()
    }

    fun refreshLanguage() {
        toolButtons[MonitorTool.PEAKING]?.setLabel(L10n.string(context, "tool.peak"))
        toolButtons[MonitorTool.ZEBRA]?.setLabel(L10n.string(context, "tool.zebra"))
        toolButtons[MonitorTool.FALSE_COLOR]?.setLabel(L10n.string(context, "tool.false_color"))
        toolButtons[MonitorTool.HISTOGRAM]?.setLabel(L10n.string(context, "tool.histogram"))
        toolButtons[MonitorTool.WAVEFORM]?.setLabel(L10n.string(context, "tool.waveform"))
        toolButtons[MonitorTool.FRAME_GUIDE]?.setLabel(L10n.string(context, "tool.frame"))
        toolButtons[MonitorTool.LUT]?.setLabel(L10n.string(context, "tool.lut"))
        toolButtons[MonitorTool.TRANSFORM]?.setLabel(L10n.string(context, "tool.transform"))
        applyVerticalTile(cleanButton, L10n.string(context, "tool.clean"), R.drawable.ic_cm_clean_feed)
        applyVerticalTile(railButton, L10n.string(context, "tool.rail"), R.drawable.ic_cm_control_rail)
        recordButton.setLabelStrings(L10n.string(context, "x.rec_start"), L10n.string(context, "x.rec_stop"))
    }

    private fun applyVerticalTile(btn: IconTextButton, label: String, iconRes: Int) {
        btn.labelView.text = label
        btn.labelView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
        btn.labelView.setTextColor(CmTheme.TEXT_SECONDARY)
        btn.labelView.typeface = CmTheme.sansBold
        btn.labelView.letterSpacing = 0.05f
        btn.labelView.gravity = Gravity.CENTER
        btn.setIcon(iconRes, 20f, CmTheme.TEXT_PRIMARY)
        val lp = btn.labelView.layoutParams as LinearLayout.LayoutParams
        lp.topMargin = CmTheme.dp(context, 4f).toInt()
        btn.labelView.layoutParams = lp
        btn.background = roundedBox(CmTheme.SURFACE, CmTheme.HAIRLINE, CmTheme.dp(context, 3f), CmTheme.dp(context, 0.75f))
        btn.contentDescription = label
    }

    private fun refreshRailStyle() {
        railButton.background = roundedBox(
            CmTheme.SURFACE,
            if (rightRailExpanded) CmTheme.PARAM_AMBER else CmTheme.HAIRLINE,
            CmTheme.dp(context, 3f),
            CmTheme.dp(context, 0.75f),
        )
    }

    /** 工具按钮中心 X（供迷你配置条对齐锚点）。 */
    fun anchorCenterX(tool: MonitorTool): Int {
        val b = toolButtons[tool] ?: return width / 2
        return b.left + b.width / 2
    }

    fun updateAudioLevels(levels: AudioLevels) = audioMeter.setLevels(levels)

    private var lastRenderConfig: RenderConfig? = null

    fun syncWithRenderConfig(config: RenderConfig) {
        if (config == lastRenderConfig) return
        lastRenderConfig = config
        toolButtons[MonitorTool.PEAKING]?.setActive(config.peakingEnabled)
        toolButtons[MonitorTool.ZEBRA]?.setActive(config.zebraEnabled)
        toolButtons[MonitorTool.FALSE_COLOR]?.setActive(config.falseColorEnabled)
        toolButtons[MonitorTool.HISTOGRAM]?.setActive(
            config.scopeMode == ScopeMode.HISTOGRAM_LUMA || config.scopeMode == ScopeMode.HISTOGRAM_RGB,
        )
        toolButtons[MonitorTool.WAVEFORM]?.setActive(config.scopeMode == ScopeMode.WAVEFORM_LUMA)
        toolButtons[MonitorTool.FRAME_GUIDE]?.setActive(
            config.frameGuideAspect != FrameGuideAspect.NONE || config.ruleOfThirdsEnabled ||
                config.centerCrossEnabled || config.safeAreaEnabled,
        )
        toolButtons[MonitorTool.LUT]?.setActive(config.lutEnabled)
        toolButtons[MonitorTool.TRANSFORM]?.setActive(
            config.mirrorHorizontal || config.flipVertical ||
                config.rotation != VideoRotation.ROTATION_0 || config.zoomScale > 1.01f,
        )
    }

    private fun place(child: View, x: Int, y: Int, w: Int, h: Int) {
        val ww = max(w, 0)
        val hh = max(h, 0)
        child.measure(MeasureSpec.makeMeasureSpec(ww, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(hh, MeasureSpec.EXACTLY))
        child.layout(x, y, x + ww, y + hh)
    }

    private fun dp(v: Float) = v * density

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        val W = width
        val H = height
        // 8dp 底部防误触安全带（对应 iOS 18pt Control Center 带）
        val usableH = H - dp(8f)
        val btnH = min(dp(68f), usableH - dp(12f)).toInt()
        val btnY = floor((usableH - btnH) * 0.5f).toInt() + dp(2f).toInt()
        val hairline = max(1, (0.5f * density).toInt())
        place(topDivider, 0, 0, W, hairline)

        val leftPad = dp(12f)
        val gap = dp(6f)
        val rightControlW = dp(if (rightRailExpanded) 128f else 206f)
        val audioW = max(dp(170f), min(dp(240f), W - rightControlW - dp(560f)))
        val toolsAvailW = W - leftPad - rightControlW - audioW - dp(28f)
        var toolW = floor((toolsAvailW - gap * 7f) / 8f)
        toolW = max(dp(52f), min(dp(68f), toolW))

        var x = leftPad
        for (b in toolButtons.values) {
            place(b, x.roundToInt(), btnY, toolW.roundToInt(), btnH)
            x += toolW + gap
        }
        place(audioMeter, (x + dp(8f)).roundToInt(), btnY + dp(4f).toInt(), audioW.roundToInt(), btnH - dp(8f).toInt())

        var rx = W - dp(14f)
        if (!rightRailExpanded) {
            recordButton.visibility = VISIBLE
            val recSize = dp(66f).toInt()
            val recY = floor((usableH - recSize) * 0.5f).toInt() + dp(2f).toInt()
            place(recordButton, rx.roundToInt() - recSize, recY, recSize, recSize)
            rx -= recSize + dp(10f)
        } else {
            recordButton.visibility = GONE
        }
        val ctrlW = dp(54f).toInt()
        place(railButton, rx.roundToInt() - ctrlW, btnY, ctrlW, btnH)
        rx -= ctrlW + dp(6f)
        place(cleanButton, rx.roundToInt() - ctrlW, btnY, ctrlW, btnH)
    }
}
