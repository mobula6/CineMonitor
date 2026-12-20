package com.dsh.cinemonitor.ui

import com.dsh.cinemonitor.R

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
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
 * 双声道峰值保持音频电平表（对齐 iPad `CMAudioLevelMeterView`；P2-3 / 契约 §2.5 / §7 P2-3）：
 * - 纯逻辑平滑器 [AudioMeterSmoother]：RMS attack 70ms / release 150ms、峰值保持 900ms 后 18dB/s 衰减、
 *   clipped 保持 1000ms、静默 >300ms 平滑回 -60；
 * - 视图自持 **15Hz**（66ms）时钟：attach 且可见时启动，`onDetachedFromWindow`/不可见停止；
 *   每 tick 拉取 [levelsProvider]（A4 注入 `mediaEngine.latestAudioLevels`）；时间戳未更新时走 `tick` 推进衰减；
 * - 水平 L/R 双轨（-60..0 dBFS 线性映射）、绿(≤-12dB)/琥珀(-12..-3)/红(-3..0) 分段、
 *   峰值保持游标与填充同宽（`dbToNorm(peak) * w`）、clipped LED 红点、-48/-24/-12/-6/0 刻度；
 * - 静音样式（不归零）：图标红 + 显示 `settings.mute` 标签；电平条按真实平滑电平以
 *   `TEXT_DISABLED` alpha 0.35 绘制；峰值游标隐藏；取消静音立即恢复分段色/游标；
 * - 点击切换静音（按压反馈由 `attachTap` 提供）；断连/停流/切源调用 [reset] 回 -60 并清峰值。
 */
class AudioMeterView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    /**
     * 电平来源（由 A4 注入 `mediaEngine.latestAudioLevels`；须在主线程调用）。
     * 为 null 时仅靠 15Hz tick 推进峰值/静默衰减，并兼容旧 [setLevels] 推入路径。
     */
    var levelsProvider: (() -> AudioLevels)? = null

    var muted: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                updateA11y()
                invalidate()
            }
        }

    private val smoother = AudioMeterSmoother()
    private var out: AudioMeterSmoother.Output = smoother.snapshot()
    private var lastProviderSampleTs = Long.MIN_VALUE
    private var lastA11yL = Int.MIN_VALUE
    private var lastA11yR = Int.MIN_VALUE

    private val density = resources.displayMetrics.density
    private val scaledDensity = resources.displayMetrics.scaledDensity
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        textSize = 10f * scaledDensity
        setShadowLayer(density,0f,density,0xCC000000.toInt())
        textAlign = Paint.Align.LEFT
    }
    private val iconOn = tintedIcon(context, R.drawable.ic_cm_audio_on, CmTheme.TEXT_SECONDARY)
    private val iconMuted = tintedIcon(context, R.drawable.ic_cm_audio_muted, CmTheme.TEXT_SECONDARY)

    private fun dp(v: Float) = v * density
    private val ticks = floatArrayOf(-48f,-24f,-12f,-6f,0f)
    private val labels = arrayOf("-48","-24","-12","-6","0")
    private val barsHeight = dp(6f)
    private val iconSize = dp(22f)

    // 15Hz 刷新时钟（契约 §2.5：METER_REFRESH_HZ=15 / METER_REFRESH_PERIOD_MS≈66.7ms）
    private val clockHandler = Handler(Looper.getMainLooper())
    private var clockScheduled = false
    private val clockRunnable = object : Runnable {
        override fun run() {
            clockScheduled = false
            if (!isAttachedToWindow || visibility != VISIBLE || windowVisibility != VISIBLE) return
            tickOnce()
            scheduleClock()
        }
    }

    init {
        updateA11y()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        scheduleClock()
    }

    override fun onDetachedFromWindow() {
        stopClock()
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility == VISIBLE) scheduleClock() else stopClock()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility == VISIBLE) scheduleClock() else stopClock()
    }

    private fun scheduleClock() {
        if (clockScheduled) return
        if (!isAttachedToWindow || visibility != VISIBLE || windowVisibility != VISIBLE) return
        clockScheduled = true
        if (!clockHandler.postDelayed(clockRunnable, CmMotion.METER_REFRESH_PERIOD_MS.toLong())) {
            clockScheduled = false
        }
    }

    private fun stopClock() {
        clockHandler.removeCallbacks(clockRunnable)
        clockScheduled = false
    }

    private fun tickOnce() {
        val now = SystemClock.elapsedRealtime()
        val provider = levelsProvider
        val next: AudioMeterSmoother.Output? = if (provider != null) {
            val levels: AudioLevels? = try {
                provider.invoke()
            } catch (_: Throwable) {
                null
            }
            if (levels == null) {
                smoother.tick(now)
            } else {
                val ts = levels.timestampMs
                if (ts > 0L && ts == lastProviderSampleTs) {
                    // 无新包（时间戳未变化）：推进峰值保持/衰减与静默超时，不做平滑推进
                    smoother.tick(now)
                } else {
                    lastProviderSampleTs = ts
                    smoother.feed(levels, now)
                }
            }
        } else {
            smoother.tick(now)
        }
        if (next != null) publish(next)
    }

    private fun publish(next: AudioMeterSmoother.Output) {
        out = next
        val lInt = next.leftDb.roundToInt()
        val rInt = next.rightDb.roundToInt()
        if (lInt != lastA11yL || rInt != lastA11yR) {
            lastA11yL = lInt
            lastA11yR = rInt
            updateA11y()
        }
        invalidate()
    }

    /** 断连/停流/切源复位：电平/峰值回 -60、清除 clipped 与保持状态。 */
    fun reset() {
        smoother.reset()
        lastProviderSampleTs = Long.MIN_VALUE
        out = smoother.snapshot()
        lastA11yL = Int.MIN_VALUE
        lastA11yR = Int.MIN_VALUE
        updateA11y()
        invalidate()
    }

    /**
     * 兼容旧推入路径（`MonitorUiImpl` 集成前/初始同步）：直接喂入一帧电平并交由平滑器处理。
     * 新路径由 [levelsProvider] + 15Hz 时钟驱动。
     */
    fun setLevels(levels: AudioLevels) {
        val now = SystemClock.elapsedRealtime()
        val ts = levels.timestampMs
        val next = if (ts > 0L && ts == lastProviderSampleTs) {
            smoother.tick(now)
        } else {
            lastProviderSampleTs = ts
            smoother.feed(levels, now)
        }
        if (next != null) publish(next)
    }

    /** 语言切换后刷新 MUTE 标签/无障碍文本。 */
    fun refreshLanguage() {
        updateA11y()
        invalidate()
    }

    private fun updateA11y() {
        contentDescription = "${L10n.string(context, "x.audio_meter_a11y")} L ${out.leftDb.roundToInt()}dB R ${out.rightDb.roundToInt()}dB" +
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
        val icon = if (muted) iconMuted else iconOn
        val ix=((min(w,dp(42f))-iconSize)/2).roundToInt()
        val iy=((h-iconSize)/2).roundToInt()
        icon.setBounds(ix,iy,ix+iconSize.toInt(),iy+iconSize.toInt())
        icon.draw(canvas)

        val meterX = dp(36f)
        val meterW = w - meterX - dp(12f)
        if (meterW >= dp(36f)) {
            val yL = h/2-dp(15f)
            val yR = yL+dp(9f)
            drawChannel(canvas,meterX,yL,meterW,barsHeight,out.leftDb,out.peakLeftDb)
            drawChannel(canvas,meterX,yR,meterW,barsHeight,out.rightDb,out.peakRightDb)
            drawClipLed(canvas,w)
            if (meterW >= dp(54f)) {
                val baseline = yR+dp(10f)-textPaint.ascent()
                textPaint.textAlign = Paint.Align.CENTER
                textPaint.color = CmTheme.TEXT_PRIMARY
                var edge = 0f
                for (i in ticks.indices) {
                    val tx = meterX+dbToNorm(ticks[i])*meterW
                    val half = textPaint.measureText(labels[i])/2
                    if (tx-half<edge) continue
                    canvas.drawText(labels[i],tx,baseline,textPaint)
                    edge = tx+half+dp(3f)
                }
            }
        }
    }

    private fun drawClipLed(canvas: Canvas, w: Float) {
        val cx = w - dp(7f)
        val cy = height/2f - dp(13f)
        val r = dp(2.5f)
        val clipped = out.clippedLeft || out.clippedRight
        if (!clipped) return
        fillPaint.color = CmTheme.RECORD_RED
        canvas.drawCircle(cx, cy, r, fillPaint)
        strokePaint.color = CmTheme.HAIRLINE
        strokePaint.strokeWidth = dp(0.75f).coerceAtLeast(1f)
        canvas.drawCircle(cx, cy, r, strokePaint)
    }

    private fun drawChannel(canvas: Canvas, x: Float, y: Float, w: Float, h: Float, db: Float, peakDb: Float) {
        fillPaint.color = 0x66000000
        canvas.drawRect(x, y, x + w, y + h, fillPaint)
        // 静音时也按真实平滑电平绘制（只是换成 TEXT_DISABLED alpha 0.35），不归零
        val fillW = dbToNorm(db) * w
        if (fillW > 0.5f) {
            if (muted) {
                fillPaint.color = CmTheme.withAlpha(CmTheme.TEXT_DISABLED, 0.35f)
                canvas.drawRect(x, y, x + fillW, y + h, fillPaint)
            } else {
                val xGreenEnd = w * 0.80f
                val xAmberEnd = w * 0.95f
                val gW = min(fillW, xGreenEnd)
                if (gW > 0f) {
                    fillPaint.color = CmTheme.TEXT_PRIMARY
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
        }
        if (!muted && peakDb > -58f) {
            // 修复“峰值游标 width-2dp 偏差”：与填充同宽（dbToNorm(peak) * w）
            val tip = x + dbToNorm(peakDb) * w
            val half = dp(1f)
            val cx = tip.coerceIn(x + half, x + w - half)
            fillPaint.color = if (peakDb >= -1f) CmTheme.RECORD_RED else CmTheme.TEXT_PRIMARY
            canvas.drawRect(cx - half, y, cx + half, y + h, fillPaint)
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
        setBackgroundColor(CmTheme.SELECTED_INK)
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
        val tint = if (isActive) CmTheme.SELECTED_INK else CmTheme.TEXT_SECONDARY
        iconView.setImageDrawable(tintedIcon(context, iconRes(), tint))
        labelView.setTextColor(if (isActive) CmTheme.TEXT_PRIMARY else CmTheme.TEXT_SECONDARY)
        activeBar.visibility = if (isActive) VISIBLE else INVISIBLE
        background = roundedBox(
            if (isActive) CmTheme.SURFACE_HIGHLIGHT else Color.TRANSPARENT,
            android.graphics.Color.TRANSPARENT,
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
        val icon = dpi(if (h < dpi(52f)) 20f else 24f)
        val start = (h - icon - dpi(18f)) / 2
        place(iconView, (w - icon) / 2, start, icon, icon)
        place(labelView, dpi(1f), start + icon + dpi(3f), w - dpi(2f), dpi(15f))
        val barH = max(2, (2.5f * density).toInt())
        place(activeBar, (w-dpi(20f))/2, h-dpi(3f), dpi(20f), barH)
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
    private val protectionTrackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = Color.argb(66, 255, 255, 255)
    }
    private val protectionProgressPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = Color.WHITE
    }
    private val rectF = RectF()
    private val ringRectF = RectF()
    private var recording = false
    private var recordFrac = 0f // 0 = 圆点（待机）, 1 = 圆角方块（录制中）
    private var anim: ValueAnimator? = null
    private val protection = RecordProtectionAnimator { invalidate() }
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private var protectionTracking = false
    private var protectionDownX = 0f
    private var protectionDownY = 0f

    /** 仅当“录制中且安全锁开启”时由宿主打开；维护原 0.35s 长按命令路径不变。 */
    fun setProtectionEligible(eligible: Boolean) {
        protection.setEligible(eligible)
    }

    // Non-interactive copy in clean view uses exactly the same ring and rebound.
    internal fun beginGestureFeedback(stopping: Boolean) {
        anim?.cancel()
        recording = stopping
        recordFrac = if (stopping) 1f else 0f
        protection.setEligible(true)
        protection.begin()
    }

    internal fun cancelGestureFeedback() = protection.cancel()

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

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                protectionTracking = true
                protectionDownX = event.x
                protectionDownY = event.y
                protection.begin()
            }
            MotionEvent.ACTION_MOVE -> {
                if (protectionTracking &&
                    (abs(event.x - protectionDownX) > touchSlop ||
                        abs(event.y - protectionDownY) > touchSlop)
                ) {
                    protectionTracking = false
                    protection.cancel()
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                protectionTracking = false
                protection.cancel()
            }
        }
        return super.dispatchTouchEvent(event)
    }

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
        val scale = protection.coreScale
        canvas.save()
        canvas.scale(scale, scale, cx, cy)
        rectF.set(cx - core * 0.5f, cy - core * 0.5f, cx + core * 0.5f, cy + core * 0.5f)
        canvas.drawRoundRect(rectF, corner.coerceAtLeast(0f), corner.coerceAtLeast(0f), fillPaint)
        canvas.restore()

        val ringAlpha = protection.ringAlpha
        if (ringAlpha > 0.01f) {
            val ringRadius = r - dp(5f)
            if (ringRadius > dp(2f)) {
                val alpha = (255f * ringAlpha.coerceIn(0f, 1f)).toInt()
                protectionTrackPaint.alpha = (66f * ringAlpha.coerceIn(0f, 1f)).toInt()
                protectionProgressPaint.alpha = alpha
                val ringWidth = max(dp(3f), min(dp(4.2f), s * 0.06f))
                protectionTrackPaint.strokeWidth = ringWidth
                protectionProgressPaint.strokeWidth = ringWidth
                canvas.drawCircle(cx, cy, ringRadius, protectionTrackPaint)
                ringRectF.set(cx - ringRadius, cy - ringRadius, cx + ringRadius, cy + ringRadius)
                canvas.drawArc(
                    ringRectF,
                    -90f,
                    360f * protection.progress.coerceIn(0f, 1f),
                    false,
                    protectionProgressPaint,
                )
            }
        }
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility != VISIBLE) {
            protectionTracking = false
            protection.abort()
        }
    }

    override fun onDetachedFromWindow() {
        protectionTracking = false
        protection.abort()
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
    var compactRail = false
        set(value) {
            if (field != value) { field = value; requestLayout() }
        }
    var rightRailExpanded = false
        set(value) {
            if (field != value) {
                field = value
                refreshRailStyle()
                if (!compactRail) requestLayout()
            }
        }
    var isRecording = false
        set(value) {
            if (field != value) {
                field = value
                recordButton.setRecording(value)
                syncRecordProtection()
            }
        }
    var recordSafetyLockEnabled = true
        set(value) {
            if (field != value) {
                field = value
                syncRecordProtection()
            }
        }
    var audioMuted = false
        set(value) {
            if (field != value) {
                field = value
                audioMeter.muted = value
            }
        }

    /** 音频电平来源（A4 注入 `mediaEngine.latestAudioLevels`，由音频表 15Hz 时钟拉取）。 */
    var levelsProvider: (() -> AudioLevels)?
        get() = audioMeter.levelsProvider
        set(value) {
            audioMeter.levelsProvider = value
        }

    private val density = resources.displayMetrics.density
    var stackKeys = true
        set(value) { if (field!=value) { field=value; requestLayout() } }
    var reservedWidth = 0
        set(value) { if (field!=value) { field=value; requestLayout() } }

    private val done = makeLabel(context,15f,CmTheme.TEXT_PRIMARY,CmTheme.sansBold).apply {
        id = R.id.tools_done
        gravity = Gravity.CENTER
        styleTile(this,CmTheme.SURFACE_HIGHLIGHT,CmTheme.HAIRLINE,CmTheme.SELECTED_INK)
        attachTap(this) { closePalette() }
    }
    val toolPanel: FrameLayout = object : FrameLayout(context) {
        override fun onLayout(changed:Boolean,l:Int,t:Int,r:Int,b:Int) {
            layoutTools(r-l,b-t)
        }
        override fun onDetachedFromWindow() {
            finishPalette()
            super.onDetachedFromWindow()
        }
    }.apply {
        id = R.id.tools_panel
        setBackgroundColor(CmTheme.CHROME_BG)
        isClickable = true
        visibility = INVISIBLE
        addView(done)
    }
    var paletteOpen=false
        private set
    private var anim: ValueAnimator? = null
    private var originW=0
    private var originH=0
    private var progress=0f

    private fun finishPalette() {
        val old=anim
        anim=null
        old?.cancel()
        paletteOpen=false
        progress=0f
        toolPanel.visibility=INVISIBLE
        toolPanel.clipBounds=null
    }

    fun openPalette(w:Int,h:Int) {
        if (paletteOpen) return
        originW=w
        originH=h
        setPalette(true)
    }
    fun closePalette(immediate:Boolean=false):Boolean {
        val wasOpen=paletteOpen
        if (immediate) finishPalette() else if (wasOpen) setPalette(false)
        return wasOpen
    }
    // Same timing and clip animation as the parameter editor. The eight
    // controls are measured only when the window actually changes size.
    private fun setPalette(open:Boolean) {
        val old=anim
        anim=null
        old?.cancel()
        paletteOpen=open
        val start=progress
        val end=if(open) 1f else 0f
        toolPanel.visibility=VISIBLE
        val bounds=Rect()
        fun render(t:Float) {
            progress=t
            bounds.set(0,0,(originW+(toolPanel.width-originW)*t).roundToInt(),
                (originH+(toolPanel.height-originH)*t).roundToInt())
            toolPanel.clipBounds=bounds
            toolPanel.alpha=if(open) t else kotlin.math.sqrt(t.coerceAtLeast(0f))
        }
        render(start)
        val next=ValueAnimator.ofFloat(start,end)
        next.duration=if (open) CmMotion.MOTION_EDITOR_OPEN_MS else CmMotion.MOTION_EDITOR_CLOSE_MS
        next.interpolator=CmMotion.editorInterpolator(open)
        next.addUpdateListener { render(it.animatedValue as Float) }
        next.addListener(object:AnimatorListenerAdapter(){
            override fun onAnimationEnd(animation:Animator) {
                if(anim!==next) return
                anim=null
                toolPanel.clipBounds=null
                if (!open) toolPanel.visibility=INVISIBLE
            }
        })
        anim=next
        next.start()
    }
    private fun layoutTools(w:Int,h:Int) {
        fun px(n:Int)=dp(n.toFloat()).roundToInt()
        val cols=if(w>=px(590)) 8 else 4
        val rows=8/cols
        val pad=px(8)
        val action=if(cols==8) min(px(116),w/7) else px(62)
        val span=w-action-pad*3
        val trackH=(h-pad*2)/rows
        place(done,w-pad-action,(h-px(48))/2,action,px(48))
        toolButtons.values.forEachIndexed { i,button ->
            val x=(i%cols)*span/cols
            val next=((i%cols)+1)*span/cols
            place(button,pad+x+px(1),pad+i/cols*trackH,next-x-px(2),trackH)
        }
    }
    private val toolButtons = LinkedHashMap<MonitorTool, ToolButtonView>()
    val audioMeter = AudioMeterView(context).apply { id = R.id.audio_meter }
    private val cleanButton = IconTextButton(context, vertical = true).apply { id = R.id.btn_clean }
    private val railButton = IconTextButton(context, vertical = true).apply { id = R.id.btn_rail }
    private val recordButton = RecordButtonView(context).apply { id = R.id.btn_record }

    private fun syncRecordProtection() {
        recordButton.setProtectionEligible(isRecording && recordSafetyLockEnabled)
    }

    init {
        background=null
        isClickable=false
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
                onHold = { listener?.onToolLongPress(tool, anchorCenterX(tool)) },
            )
            toolButtons[tool] = b
            toolPanel.addView(b)
        }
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
        syncRecordProtection()
    }

    fun refreshLanguage() {
        done.text = L10n.string(context,"wheel.done")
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
        refreshRailStyle()
        recordButton.setLabelStrings(L10n.string(context, "x.rec_start"), L10n.string(context, "x.rec_stop"))
        audioMeter.refreshLanguage()
    }

    private fun applyVerticalTile(btn: IconTextButton, label: String, iconRes: Int) {
        btn.labelView.text = label
        btn.labelView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        btn.labelView.setTextColor(CmTheme.TEXT_SECONDARY)
        btn.labelView.typeface = CmTheme.sansBold
        btn.labelView.letterSpacing = 0.05f
        btn.labelView.gravity = Gravity.CENTER
        btn.setIcon(iconRes, 24f, CmTheme.TEXT_PRIMARY)
        val lp = btn.labelView.layoutParams as LinearLayout.LayoutParams
        lp.topMargin = CmTheme.dp(context, 4f).toInt()
        btn.labelView.layoutParams = lp
        btn.background = roundedBox(CmTheme.SURFACE, android.graphics.Color.TRANSPARENT, CmTheme.dp(context, 3f), CmTheme.dp(context, 0.75f))
        btn.contentDescription = label
    }

    private fun refreshRailStyle() {
        railButton.isSelected = rightRailExpanded
        railButton.labelView.setTextColor(if (rightRailExpanded) CmTheme.TEXT_PRIMARY else CmTheme.TEXT_SECONDARY)
        railButton.background = if (rightRailExpanded)
            CmTheme.finish(CmTheme.Finish.ACTIVE, dp(6f), max(1,dp(.5f).roundToInt()), CmTheme.SELECTED_INK)
        else roundedBox(CmTheme.SURFACE, CmTheme.HAIRLINE, dp(6f), dp(.5f))
    }

    /** 工具按钮中心 X（供迷你配置条对齐锚点）。 */
    fun anchorCenterX(tool: MonitorTool): Int {
        val b = toolButtons[tool] ?: return width / 2
        return toolPanel.left + b.left + b.width / 2
    }

    /** 兼容旧推入路径（集成前/初始同步）：直接喂入一帧电平，内部仍经平滑器处理。 */
    fun updateAudioLevels(levels: AudioLevels) = audioMeter.setLevels(levels)

    /** 断连/停流/切源复位音频表（电平与峰值回 -60，清 clipped）。 */
    fun resetAudioMeter() = audioMeter.reset()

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

    private fun dp(v: Float) = v*density

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        val w=width
        val h=height
        val cell=reservedWidth/2
        fun px(n:Int)=dp(n.toFloat()).roundToInt()
        val key=min(px(if (stackKeys) 52 else 54),h-px(4))
        val rec=if (stackKeys) px(60) else min(px(56),h-px(6))
        val y=if(stackKeys) px(4) else (h-key)/2
        place(cleanButton,px(2),y,cell-px(4),key)
        place(railButton,cell+px(2),y,cell-px(4),key)
        val cx=if (stackKeys) w/2 else w-px(40)
        val cy=if (stackKeys) h-px(39) else h/2
        place(recordButton,cx-rec/2,cy-rec/2,rec,rec)
    }
}
