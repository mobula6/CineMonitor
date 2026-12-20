package com.dsh.cinemonitor.ui

import com.dsh.cinemonitor.R

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.LayerDrawable
import android.text.TextUtils
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import com.dsh.cinemonitor.media.MediaTelemetryMath
import com.dsh.cinemonitor.protocol.CameraState
import com.dsh.cinemonitor.protocol.PreviewProfile
import com.dsh.cinemonitor.settings.AppLanguage
import java.util.Locale
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 统一浮层入场/退场动画（契约 §2.5 / P2-2：QS、迷你配置、引导面板、相机扩展面板、连接页内面板、PIN 框）。
 * 入场 220ms：scale 0.97→1、translateY +8dp→0、alpha 0→1，PathInterpolator(0.2, 0.8, 0.2, 1)。
 * 退场 160ms：scale→0.98、translateY +4dp、alpha→0，结束后由调用方置 GONE。
 */
internal fun playOverlayEnter(view: View, reversing: Boolean = false) {
    val d = view.resources.displayMetrics.density
    view.animate().cancel()
    if (!reversing) {
        view.alpha = 0f
        view.scaleX = CmMotion.OVERLAY_IN_SCALE_FROM
        view.scaleY = CmMotion.OVERLAY_IN_SCALE_FROM
        view.translationY = CmMotion.OVERLAY_IN_TRANSLATE_Y_DP * d
    }
    view.animate()
        .alpha(1f)
        .scaleX(1f)
        .scaleY(1f)
        .translationY(0f)
        .setDuration(CmMotion.MOTION_OVERLAY_IN_MS)
        .setInterpolator(CmMotion.overlayInInterpolator())
        .start()
}

internal fun playOverlayExit(view: View, onEnd: (() -> Unit)? = null) {
    val d = view.resources.displayMetrics.density
    view.animate().cancel()
    view.animate()
        .alpha(0f)
        .scaleX(CmMotion.OVERLAY_OUT_SCALE_TO)
        .scaleY(CmMotion.OVERLAY_OUT_SCALE_TO)
        .translationY(CmMotion.OVERLAY_OUT_TRANSLATE_Y_DP * d)
        .setDuration(CmMotion.MOTION_OVERLAY_OUT_MS)
        .setInterpolator(CmMotion.overlayOutInterpolator())
        .withEndAction {
            view.alpha = 1f
            view.scaleX = 1f
            view.scaleY = 1f
            view.translationY = 0f
            onEnd?.invoke()
        }
        .start()
}

/**
 * iOS `UISegmentedControl` 外观的轻量容器：hairline 外框 + 4dp 圆角 + 等宽分段 + 发丝分隔线。
 * 仅用于 QuickSettingsPanel；选中态填充由外部设置到子 TextView 背景，父容器负责圆角裁剪与分隔线绘制。
 */
private class SegmentRow(context: Context) : FrameLayout(context) {
    private val hairlinePx: Int = max(1, CmTheme.dp(context, 0.5f).roundToInt())
    private val radiusPx: Float = CmTheme.dp(context, 4f)
    private val dividerPaint = Paint().apply {
        color = CmTheme.HAIRLINE
        strokeWidth = hairlinePx.toFloat()
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = CmTheme.HAIRLINE
        strokeWidth = hairlinePx.toFloat()
    }

    init {
        background = roundedBox(CmTheme.SURFACE, radiusPx = radiusPx)
        clipToOutline = true
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), MeasureSpec.getSize(heightMeasureSpec))
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        val count = childCount
        val width = right - left
        val height = bottom - top
        if (count == 0 || width <= 0 || height <= 0) return
        val inset = hairlinePx
        val innerWidth = max(0, width - inset * 2)
        val innerHeight = max(0, height - inset * 2)
        val usable = max(0, innerWidth - hairlinePx * (count - 1))
        val segmentWidth = usable / count
        var x = inset
        for (index in 0 until count) {
            val child = getChildAt(index)
            val childWidth = if (index == count - 1) (width - inset) - x else segmentWidth
            val w = max(0, childWidth)
            child.measure(
                MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(innerHeight, MeasureSpec.EXACTLY),
            )
            child.layout(x, inset, x + w, inset + innerHeight)
            x += w + hairlinePx
        }
    }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        val count = childCount
        val top = hairlinePx.toFloat()
        val bottom = (height - hairlinePx).toFloat()
        if (count >= 2) {
            for (index in 0 until count - 1) {
                val child = getChildAt(index)
                val cx = child.right + hairlinePx * 0.5f
                canvas.drawLine(cx, top, cx, bottom, dividerPaint)
            }
        }
        val half = hairlinePx * 0.5f
        val corner = max(0f, radiusPx - half)
        canvas.drawRoundRect(half, half, width - half, height - half, corner, corner, borderPaint)
    }
}

/** iOS `telemetryFont`：12pt Medium（等宽数字）。 */
private fun makeTelemetryLabel(context: Context, color: Int): TextView =
    makeLabel(context, 12f, color, CmTheme.sansMedium).apply {
        CmTheme.tabular(this)
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
        ellipsize = TextUtils.TruncateAt.END
    }

/** iOS `UISegmentedControl` 默认 13pt 系统字形。 */
private fun makeSegmentLabel(context: Context): TextView =
    makeLabel(context, 13f, CmTheme.TEXT_SECONDARY, CmTheme.sans).apply {
        gravity = Gravity.CENTER
        isSingleLine = true
        ellipsize = TextUtils.TruncateAt.END
    }

// Use standard Switch/SeekBar gestures and accessibility with fixed-size neutral drawables.
private fun makeIosSwitch(context: Context): Switch =
    Switch(context).apply {
        fun px(v: Int) = (v*resources.displayMetrics.density).roundToInt()
        showText = false
        splitTrack = false
        switchMinWidth = px(51)
        minHeight = 0
        minWidth = 0
        setPadding(0,0,0,0)
        trackDrawable = GradientDrawable().apply {
            setSize(px(51),px(31))
            cornerRadius = px(16).toFloat()
            setColor(CmTheme.SURFACE_HIGHLIGHT)
        }
        thumbDrawable = InsetDrawable(GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setSize(px(25),px(25))
            setColor(CmTheme.SELECTED_INK)
        },0,px(3),0,px(3))
        thumbTintList = ColorStateList.valueOf(CmTheme.SELECTED_INK)
        trackTintList = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(0xFF787878.toInt(), CmTheme.SURFACE_HIGHLIGHT),
        )
    }

private fun SeekBar.useMonitorSlider() {
    // OEM tracks can apply their own opacity after tinting. Supply both
    // layers at 2dp and let the stock SeekBar continue to manage progress.
    val line = (2*resources.displayMetrics.density).roundToInt().coerceAtLeast(1)
    fun track(color: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = line/2f
    }
    val fill = ClipDrawable(track(CmTheme.SELECTED_INK),Gravity.START,ClipDrawable.HORIZONTAL)
    progressDrawable = LayerDrawable(arrayOf(track(CmTheme.TEXT_SECONDARY),fill)).apply {
        setId(0,android.R.id.background)
        setId(1,android.R.id.progress)
        for (index in 0..1) {
            setLayerHeight(index,line)
            setLayerGravity(index,Gravity.CENTER_VERTICAL or Gravity.FILL_HORIZONTAL)
        }
    }
    val d = (28*resources.displayMetrics.density).roundToInt()
    thumb = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setSize(d,d)
        setColor(CmTheme.SELECTED_INK)
    }
    thumbOffset = d/2
    setPadding(d/2,0,d/2,0)
}

/** 系统负责亮度。设置面板保留音量、防误触、自动连接等选项，短屏可滚动。 */
class QuickSettingsPanel @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : FrameLayout(context, attrs) {

    interface Listener {
        fun onProfileSelected(profile: PreviewProfile)
        fun onVolumeChanged(volume: Float)
        fun onSafetyLockChanged(enabled: Boolean)
        fun onAutoConnectChanged(enabled: Boolean)
        fun onLanguageSelected(language: AppLanguage)
        fun onOpenDiagnostics()
        fun onResetAssist()

        /** 静音开关（P1-3）：true = 静音；音量滑块拖到 >0 且当前静音时自动回调 false。 */
        fun onMuteChanged(muted: Boolean) {}

        /** QS「相机扩展参数」入口（P2-4）：A4 open(CameraExtras)。 */
        fun onOpenCameraExtras() {}

    }

    var listener: Listener? = null

    private val titleLabel = makeLabel(context, 13f, CmTheme.TEXT_PRIMARY, CmTheme.sansBold).apply {
        id = R.id.qs_title
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
    }
    private val profileLabel = makeTelemetryLabel(context, CmTheme.TEXT_SECONDARY).apply {
        id = R.id.qs_profile_label
    }
    private val profile24 = makeSegmentLabel(context).apply { id = R.id.qs_profile_24 }
    private val profile30 = makeSegmentLabel(context).apply { id = R.id.qs_profile_30 }
    private val profile60 = makeSegmentLabel(context).apply { id = R.id.qs_profile_60 }
    private val profileSegment = SegmentRow(context).apply {
        addView(profile24)
        addView(profile30)
        addView(profile60)
    }
    private val volumeLabel = makeTelemetryLabel(context, CmTheme.TEXT_SECONDARY).apply {
        id = R.id.qs_volume_label
    }
    private val muteButton = makeTelemetryLabel(context, CmTheme.TEXT_SECONDARY).apply {
        id = R.id.qs_mute_btn
        gravity = Gravity.CENTER
    }
    private val volumeSeek = SeekBar(context).apply {
        id = R.id.qs_volume_seek
        max = 1000
        splitTrack = false
        progressTintList = ColorStateList.valueOf(CmTheme.SELECTED_INK)
        thumbTintList = ColorStateList.valueOf(CmTheme.SELECTED_INK)
        useMonitorSlider()
        progressBackgroundTintList = ColorStateList.valueOf(CmTheme.TEXT_SECONDARY)
    }
    private val safetyLabel = makeTelemetryLabel(context, CmTheme.TEXT_PRIMARY).apply {
        id = R.id.qs_safety_label
    }
    private val safetySwitch = makeIosSwitch(context).apply {
        id = R.id.qs_safety_switch
    }
    private val autoconnectLabel = makeTelemetryLabel(context, CmTheme.TEXT_PRIMARY).apply {
        id = R.id.qs_autoconnect_label
    }
    private val autoconnectSwitch = makeIosSwitch(context).apply {
        id = R.id.qs_autoconnect_switch
    }
    private val infoLabel = makeTelemetryLabel(context, CmTheme.TEXT_PRIMARY)
    val infoSwitch = makeIosSwitch(context).apply {
        val prefs = context.getSharedPreferences("monitor.ui", Context.MODE_PRIVATE)
        isChecked = prefs.getBoolean("cleanInfo", false)
        setOnCheckedChangeListener { _, enabled -> prefs.edit().putBoolean("cleanInfo", enabled).apply() }
    }
    private val langLabel = makeTelemetryLabel(context, CmTheme.TEXT_PRIMARY).apply {
        id = R.id.qs_lang_label
    }
    private val langZh = makeSegmentLabel(context).apply { id = R.id.qs_lang_zh }
    private val langEn = makeSegmentLabel(context).apply { id = R.id.qs_lang_en }
    private val langSegment = SegmentRow(context).apply {
        addView(langZh)
        addView(langEn)
    }
    private val cameraExtrasButton = makeTelemetryLabel(context, CmTheme.SELECTED_INK).apply {
        id = R.id.qs_camera_ext_btn
        gravity = Gravity.CENTER
    }
    private val diagnosticsButton = makeTelemetryLabel(context, CmTheme.SELECTED_INK).apply {
        id = R.id.qs_open_diag_btn
        gravity = Gravity.CENTER
    }
    private val resetAssistButton = makeTelemetryLabel(context, CmTheme.TEXT_SECONDARY).apply {
        id = R.id.qs_reset_assist_btn
        gravity = Gravity.CENTER
    }

    private var syncing = false
    private var lastState: MonitorUiState? = null
    private var lastBoundState: MonitorUiState? = null
    private var selectedProfile: PreviewProfile = PreviewProfile.AUTO_CAP30
    private var switchingProfile = false
    private var lastProfileStyleIdx = -1
    private var lastLangStyle: AppLanguage? = null

    // P1-3 静音 / P2-4 相机扩展
    private var muted: Boolean = true
    private var pendingMute: Boolean? = null
    private var pendingMuteAtMs = 0L
    private var lastMuteStyle: Boolean? = null

    init {
        clipToPadding = false
        isClickable = true
        setOnClickListener { }

        addView(titleLabel)
        addView(profileLabel)
        addView(profileSegment)
        addView(volumeLabel); addView(muteButton); addView(volumeSeek)
        addView(safetyLabel); addView(safetySwitch)
        addView(autoconnectLabel); addView(autoconnectSwitch)
        addView(langLabel); addView(langSegment)
        addView(diagnosticsButton); addView(cameraExtrasButton); addView(resetAssistButton)
        addView(infoLabel); addView(infoSwitch)

        attachTap(profile24) { selectProfile(PreviewProfile.FPS24) }
        attachTap(profile30) { selectProfile(PreviewProfile.FPS30) }
        attachTap(profile60) { selectProfile(PreviewProfile.FPS60) }
        attachTap(langZh) { selectLanguage(AppLanguage.ZH_HANS) }
        attachTap(langEn) { selectLanguage(AppLanguage.EN) }
        attachTap(diagnosticsButton) { listener?.onOpenDiagnostics() }
        attachTap(resetAssistButton) { listener?.onResetAssist() }
        attachTap(cameraExtrasButton) { listener?.onOpenCameraExtras() }
        attachTap(muteButton) { toggleMute(!muted) }
        attachPressFeedback(safetySwitch)
        attachPressFeedback(autoconnectSwitch)

        volumeSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser || syncing) return
                val vol = progress / 1000f
                volumeLabel.text = String.format(Locale.US, "%s: %d%%", L10n.string(context, "settings.monitor_volume"), (vol * 100f).roundToInt())
                // P1-3 / 契约 §1.2：任意来源把音量改为 > 0 → 若当前静音立即解除静音并同步。
                if (vol > 0f && muted) {
                    muted = false
                    pendingMute = false
                    pendingMuteAtMs = android.os.SystemClock.uptimeMillis()
                    applyMuteUi()
                    listener?.onMuteChanged(false)
                }
                listener?.onVolumeChanged(vol)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        safetySwitch.setOnCheckedChangeListener { _, checked ->
            if (syncing) return@setOnCheckedChangeListener
            listener?.onSafetyLockChanged(checked)
        }
        autoconnectSwitch.setOnCheckedChangeListener { _, checked ->
            if (syncing) return@setOnCheckedChangeListener
            listener?.onAutoConnectChanged(checked)
        }

        lastProfileStyleIdx = -1
        lastLangStyle = null
        refreshLanguage()
        applyProfileStyles()
        applyLanguageStyles()
        styleTile(diagnosticsButton, CmTheme.SURFACE, CmTheme.SELECTED_INK, CmTheme.SELECTED_INK, 3f, 1f)
        styleTile(cameraExtrasButton, CmTheme.SURFACE, CmTheme.SELECTED_INK, CmTheme.SELECTED_INK, 3f, 1f)
        styleTile(resetAssistButton, CmTheme.SURFACE, CmTheme.HAIRLINE, CmTheme.TEXT_SECONDARY, 3f, 0.5f)
        applyMuteUi()
    }

    // ---------------------------------------------------------------- 对外 API

    // ---------------------------------------------------------------- 状态与样式

    private fun toggleMute(target: Boolean) {
        muted = target
        pendingMute = target
        pendingMuteAtMs = android.os.SystemClock.uptimeMillis()
        applyMuteUi()
        listener?.onMuteChanged(target)
    }

    private fun applyMuteUi() {
        muteButton.text = L10n.string(context, if (muted) "settings.unmute" else "settings.mute")
        muteButton.contentDescription = muteButton.text
        if (lastMuteStyle != muted) {
            lastMuteStyle = muted
            styleTile(
                muteButton,
                if (muted) CmTheme.SURFACE_HIGHLIGHT else CmTheme.SURFACE,
                CmTheme.HAIRLINE,
                if (muted) CmTheme.TEXT_PRIMARY else CmTheme.TEXT_SECONDARY,
                3f,
                1f,
            )
        }
    }

    fun refreshLanguage() {
        titleLabel.text = L10n.string(context, "settings.title")
        profileLabel.text = L10n.string(context, "settings.preview_profile")
        profile24.text = L10n.string(context, "settings.profile_24")
        profile30.text = L10n.string(context, "settings.profile_30")
        profile60.text = L10n.string(context, "settings.profile_60")
        volumeLabel.setTextIfChanged(String.format(Locale.US, "%s: %d%%", L10n.string(context, "settings.monitor_volume"), (lastState?.settings?.monitorVolume ?: 0f).coerceIn(0f, 1f).times(100f).roundToInt()))
        safetyLabel.text = L10n.string(context, "settings.rec_safety_lock")
        infoLabel.text = L10n.string(context,"settings.clean_info")
        infoSwitch.contentDescription=infoLabel.text
        autoconnectLabel.text = L10n.string(context, "settings.auto_connect")
        langLabel.text = L10n.string(context, "settings.language")
        langZh.text = L10n.string(context, "settings.lang_zh")
        langEn.text = L10n.string(context, "settings.lang_en")
        cameraExtrasButton.text = L10n.string(context, "settings.camera_ext")
        cameraExtrasButton.contentDescription = cameraExtrasButton.text
        diagnosticsButton.text = L10n.string(context, "settings.open_diagnostics")
        resetAssistButton.text = L10n.string(context, "settings.reset_assist")
        lastMuteStyle = null
        applyMuteUi()
        lastBoundState = null
        lastState?.let { bind(it) }
    }

    fun bind(state: MonitorUiState) {
        if (state == lastBoundState) return
        lastBoundState = state
        lastState = state
        syncing = true
        try {
            selectedProfile = state.activePreviewProfile
            switchingProfile = state.isSwitchingPreviewProfile
            applyProfileStyles()
            profile24.isEnabled = !switchingProfile
            profile30.isEnabled = !switchingProfile
            profile60.isEnabled = !switchingProfile
            val profAlpha = if (switchingProfile) 0.45f else 1f
            profile24.alpha = profAlpha
            profile30.alpha = profAlpha
            profile60.alpha = profAlpha

            val volume = state.settings.monitorVolume.coerceIn(0f, 1f)
            val volProgress = (volume * 1000f).roundToInt()
            if (volumeSeek.progress != volProgress) volumeSeek.progress = volProgress
            volumeLabel.setTextIfChanged(String.format(Locale.US, "%s: %d%%", L10n.string(context, "settings.monitor_volume"), (volume * 100f).roundToInt()))

            val prefMuted = state.settings.audioMuted
            val nowMute = android.os.SystemClock.uptimeMillis()
            val pending = pendingMute
            if (pending != null && prefMuted == pending) {
                pendingMute = null
                muted = prefMuted
            } else if (pending != null && nowMute - pendingMuteAtMs < 1200L) {
                // 等待 A4 回写期间保持本地点击/拖动结果，避免闪烁
            } else {
                pendingMute = null
                muted = prefMuted
            }
            applyMuteUi()

            if (safetySwitch.isChecked != state.settings.recordSafetyLock) safetySwitch.isChecked = state.settings.recordSafetyLock
            if (autoconnectSwitch.isChecked != state.settings.autoConnect) autoconnectSwitch.isChecked = state.settings.autoConnect
            applyLanguageStyles(state.settings.language)
        } finally {
            syncing = false
        }
    }

    private fun selectProfile(profile: PreviewProfile) {
        if (switchingProfile) return
        selectedProfile = profile
        applyProfileStyles()
        listener?.onProfileSelected(profile)
    }

    private fun selectLanguage(language: AppLanguage) {
        applyLanguageStyles(language)
        listener?.onLanguageSelected(language)
    }

    private fun applyProfileStyles() {
        val idx = when (selectedProfile) {
            PreviewProfile.FPS24 -> 0
            PreviewProfile.FPS60 -> 2
            else -> 1
        }
        if (idx == lastProfileStyleIdx) return
        lastProfileStyleIdx = idx
        val buttons = listOf(profile24, profile30, profile60)
        for (i in buttons.indices) {
            styleSegment(buttons[i], i == idx)
        }
    }

    private fun applyLanguageStyles(language: AppLanguage = lastState?.settings?.language ?: AppLanguage.ZH_HANS) {
        if (language == lastLangStyle) return
        lastLangStyle = language
        val zhSel = language == AppLanguage.ZH_HANS
        styleSegment(langZh, zhSel)
        styleSegment(langEn, !zhSel)
    }

    /** 选中段：SURFACE_HIGHLIGHT 填充 + SELECTED_INK 文本；未选中段透出容器 SURFACE + TEXT_SECONDARY。 */
    private fun styleSegment(tv: TextView, selected: Boolean) {
        tv.background = if (selected) ColorDrawable(CmTheme.SURFACE_HIGHLIGHT) else null
        tv.setTextColor(if (selected) CmTheme.SELECTED_INK else CmTheme.TEXT_SECONDARY)
    }

    // The outer scroll view owns the transition. Content height is 434dp;
    // if the host is shorter, ScrollView scrolls every row.
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        val contentHeight = dp(434f)
        val measuredHeight = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.EXACTLY) {
            max(contentHeight, MeasureSpec.getSize(heightMeasureSpec))
        } else {
            contentHeight
        }
        setMeasuredDimension(measuredWidth, measuredHeight)
    }

    private fun place(child: View, x: Int, y: Int, w: Int, h: Int) {
        val ww = max(w, 0)
        val hh = max(h, 0)
        child.measure(MeasureSpec.makeMeasureSpec(ww, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(hh, MeasureSpec.EXACTLY))
        child.layout(x, y, x + ww, y + hh)
    }

    private fun placeSwitch(sw: Switch, x: Int, y: Int, w: Int, h: Int) {
        sw.measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.AT_MOST), MeasureSpec.makeMeasureSpec(h, MeasureSpec.AT_MOST))
        val mw = sw.measuredWidth.coerceAtMost(w)
        val mh = sw.measuredHeight.coerceAtMost(h)
        val left = x + (w - mw) / 2
        val top = y + (h - mh) / 2
        sw.layout(left, top, left + mw, top + mh)
    }

    private fun dp(v: Float): Int = (v * resources.displayMetrics.density).roundToInt()

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        val w = width
        val pad = dp(16f)
        val innerW = w - pad * 2

        place(titleLabel, pad, dp(12f), innerW, dp(20f))
        place(profileLabel, pad, dp(40f), innerW, dp(16f))
        place(profileSegment, pad, dp(58f), innerW, dp(30f))

        place(volumeLabel, pad, dp(102f), w - dp(130f), dp(16f))
        place(muteButton, w - dp(118f), dp(95f), dp(102f), dp(30f))
        place(volumeSeek, pad, dp(122f), innerW, dp(28f))

        place(safetyLabel, pad, dp(162f), w - dp(84f), dp(24f))
        placeSwitch(safetySwitch, w - dp(66f), dp(158f), dp(51f), dp(31f))
        place(autoconnectLabel, pad, dp(204f), w - dp(84f), dp(24f))
        placeSwitch(autoconnectSwitch, w - dp(66f), dp(200f), dp(51f), dp(31f))

        // 极窄 Android 窗口下按剩余宽度收缩分段组，保持右内边距 16dp 且不与标签重叠。
        val langW = minOf(dp(180f), max(dp(96f), w - pad - pad - dp(110f) - dp(8f)))
        val langX = w - pad - langW
        val langLabelW = minOf(dp(110f), max(0, langX - pad - dp(6f)))
        place(langLabel, pad, dp(246f), langLabelW, dp(24f))
        place(langSegment, langX, dp(242f), langW, dp(30f))

        val halfBtnW = max(0, (w - dp(42f)) / 2)
        place(diagnosticsButton, pad, dp(288f), halfBtnW, dp(40f))
        place(cameraExtrasButton, pad + halfBtnW + dp(10f), dp(288f), max(0, w - dp(32f) - halfBtnW - dp(10f)), dp(40f))
        place(resetAssistButton, pad, dp(338f), innerW, dp(40f))

        place(infoLabel, pad, dp(391f), w - dp(84f), dp(24f))
        placeSwitch(infoSwitch, w - dp(66f), dp(387f), dp(51f), dp(31f))
    }
}

// ====================================================================================================
// P2-4：相机扩展参数面板（CameraExtrasPanel）——契约 §4.3 D / §6 属性矩阵
// ====================================================================================================

/**
 * 相机扩展参数面板（契约 §4.3 D / §6）：
 * - 防抖（属性 32→16）、光圈（31→33）、补光灯（40 开关 + 0/25/50/75/100 档）、AE 偏好（38→39）；
 * - 场景预设、录制格式/音频源/变焦过渡/防闪烁快门/连续录制 为只读展示区（可折叠），只读/未提供项置灰并标
 *   `cam.ext.readonly` / `cam.ext.unsupported`；未连接时全部控件置灰；
 * - 所有写动作只回调 [Listener]，由 A4/A3 走合并器/命名写通道；状态以相机回读为准（不做长期乐观状态）。
 */
class CameraExtrasPanel @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : FrameLayout(context, attrs) {

    interface Listener {
        fun onDismiss()
        fun onSetStabilization(level: Int)
        fun onSetAperture(aperture: Float)
        fun onSetLight(enabled: Boolean, value: Int)
        fun onSetAutoExposurePreference(pref: Int)
    }

    var listener: Listener? = null

    private val density = resources.displayMetrics.density
    private var cam: CameraState = CameraState()
    private var connected = false
    private var readOnlyProps: Set<Int> = emptySet()
    private var syncing = false
    private var readOnlyExpanded = false

    private val card = FrameLayout(context).apply {
        background = CmTheme.finish(CmTheme.Finish.PANEL, CmTheme.dp(context, 12f), CmTheme.dp(context, 1))
        elevation = CmTheme.dp(context, 12f)
        isClickable = true
        setOnClickListener { }
        clipChildren = false
    }
    private val scrollView = ScrollView(context).apply { isVerticalScrollBarEnabled = false }
    private val content = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

    private val titleLabel = makeLabel(context, 13f, CmTheme.TEXT_PRIMARY, CmTheme.sansBold).apply {
        id = R.id.extras_title
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
    }
    private val doneButton = makeLabel(context, 10f, CmTheme.TEXT_PRIMARY, CmTheme.sansBold).apply {
        id = R.id.extras_done_btn
        gravity = Gravity.CENTER
    }
    private val disconnectedLabel = makeLabel(context, 10.5f, CmTheme.WARN_ORANGE, CmTheme.sansMedium).apply {
        id = R.id.extras_disconnected_label
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
    }

    private val stabTitle = makeLabel(context, 10.5f, CmTheme.TEXT_SECONDARY, CmTheme.sansBold).apply { gravity = Gravity.CENTER_VERTICAL or Gravity.START; letterSpacing = 0.06f }
    private val stabStatus = makeLabel(context, 9.5f, CmTheme.TEXT_SECONDARY, CmTheme.sans).apply { gravity = Gravity.CENTER_VERTICAL or Gravity.START }
    private val stabFlow = ChipFlowLayout(context, gapX = dp(6f), gapY = dp(6f), chipHeight = dp(28f))

    private val apertureTitle = makeLabel(context, 10.5f, CmTheme.TEXT_SECONDARY, CmTheme.sansBold).apply { gravity = Gravity.CENTER_VERTICAL or Gravity.START; letterSpacing = 0.06f }
    private val apertureStatus = makeLabel(context, 9.5f, CmTheme.TEXT_SECONDARY, CmTheme.sans).apply { gravity = Gravity.CENTER_VERTICAL or Gravity.START }
    private val apertureFlow = ChipFlowLayout(context, gapX = dp(6f), gapY = dp(6f), chipHeight = dp(28f))

    private val lightTitle = makeLabel(context, 10.5f, CmTheme.TEXT_SECONDARY, CmTheme.sansBold).apply { gravity = Gravity.CENTER_VERTICAL or Gravity.START; letterSpacing = 0.06f }
    private val lightSwitch = Switch(context).apply {
        id = R.id.extras_light_switch
        showText = false
        thumbTintList = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(CmTheme.SELECTED_INK, CmTheme.TEXT_SECONDARY),
        )
        trackTintList = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(CmTheme.TEXT_PRIMARY, CmTheme.SURFACE_HIGHLIGHT),
        )
    }
    private val lightFlow = ChipFlowLayout(context, gapX = dp(6f), gapY = dp(6f), chipHeight = dp(28f))

    private val aeTitle = makeLabel(context, 10.5f, CmTheme.TEXT_SECONDARY, CmTheme.sansBold).apply { gravity = Gravity.CENTER_VERTICAL or Gravity.START; letterSpacing = 0.06f }
    private val aeStatus = makeLabel(context, 9.5f, CmTheme.TEXT_SECONDARY, CmTheme.sans).apply { gravity = Gravity.CENTER_VERTICAL or Gravity.START }
    private val aeFlow = ChipFlowLayout(context, gapX = dp(6f), gapY = dp(6f), chipHeight = dp(28f))

    private val presetsTitle = makeLabel(context, 10.5f, CmTheme.TEXT_SECONDARY, CmTheme.sansBold).apply { gravity = Gravity.CENTER_VERTICAL or Gravity.START; letterSpacing = 0.06f }
    private val presetsValue = makeLabel(context, 10f, CmTheme.TEXT_PRIMARY, CmTheme.sansMedium).apply {
        id = R.id.extras_presets_value
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
        isSingleLine = false
        maxLines = 2
    }

    private val readOnlyToggle = makeLabel(context, 10.5f, CmTheme.SELECTED_INK, CmTheme.sansBold).apply {
        id = R.id.extras_readonly_toggle
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
    }
    private val readOnlyText = makeLabel(context, 10f, CmTheme.TEXT_SECONDARY, CmTheme.sans).apply {
        id = R.id.extras_readonly_content
        gravity = Gravity.TOP or Gravity.START
        isSingleLine = false
        maxLines = 8
        setLineSpacing(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 3f, resources.displayMetrics), 1f)
    }

    init {
        // 根容器透明：卡片居中（最大 620×560dp）；点击卡片外空白 = 关闭。
        isClickable = true
        setOnClickListener { listener?.onDismiss() }
        clipChildren = false

        styleTile(doneButton, CmTheme.SURFACE_HIGHLIGHT, CmTheme.HAIRLINE, CmTheme.TEXT_PRIMARY, 2.5f, 0.75f)
        attachTap(doneButton) { listener?.onDismiss() }
        attachPressFeedback(lightSwitch)

        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        headerRow.addView(titleLabel, LinearLayout.LayoutParams(0, dp(26f), 1f).apply { marginEnd = dp(8f) })
        headerRow.addView(doneButton, LinearLayout.LayoutParams(dp(56f), dp(24f)))
        content.addView(headerRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(28f)))

        content.addView(disconnectedLabel, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(20f)).apply { bottomMargin = dp(2f) })

        content.addView(sectionHeader(context, stabTitle, stabStatus), LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(20f)).apply { topMargin = dp(6f); bottomMargin = dp(4f) })
        content.addView(stabFlow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        content.addView(sectionHeader(context, apertureTitle, apertureStatus), LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(20f)).apply { topMargin = dp(10f); bottomMargin = dp(4f) })
        content.addView(apertureFlow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        content.addView(sectionHeader(context, lightTitle, lightSwitch), LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(28f)).apply { topMargin = dp(10f); bottomMargin = dp(4f) })
        content.addView(lightFlow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        content.addView(sectionHeader(context, aeTitle, aeStatus), LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(20f)).apply { topMargin = dp(10f); bottomMargin = dp(4f) })
        content.addView(aeFlow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        content.addView(presetsTitle, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(18f)).apply { topMargin = dp(10f); bottomMargin = dp(2f) })
        content.addView(presetsValue, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        content.addView(readOnlyToggle, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(26f)).apply { topMargin = dp(10f) })
        content.addView(readOnlyText, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(2f) })

        attachTap(readOnlyToggle) {
            readOnlyExpanded = !readOnlyExpanded
            updateReadOnlyUi()
        }

        lightSwitch.setOnCheckedChangeListener { _, checked ->
            if (syncing) return@setOnCheckedChangeListener
            if (!connected || readOnlyProps.contains(40)) {
                // 回弹为相机状态
                syncing = true
                lightSwitch.isChecked = cam.lightEnabled
                syncing = false
                return@setOnCheckedChangeListener
            }
            val target = checked
            listener?.onSetLight(target, cam.lightValue)
            // 状态以相机回读为准：若 600ms 内相机未确认该值则回弹到相机状态（避免长期乐观状态）。
            lightSwitch.postDelayed({
                if (connected && cam.lightEnabled != target) {
                    syncing = true
                    lightSwitch.isChecked = cam.lightEnabled
                    syncing = false
                }
            }, 600L)
        }

        val pad = dp(14f)
        content.setPadding(pad, dp(12f), pad, dp(12f))
        scrollView.addView(content, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        card.addView(scrollView, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        addView(card, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))

        refreshLanguage()
        rebuild()
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        val w = right - left
        val h = bottom - top
        if (w <= 0 || h <= 0) return
        val maxW = dp(620f)
        val maxH = dp(560f)
        val cw = if (w > maxW) maxW else w
        val ch = if (h > maxH) maxH else h
        val cx = (w - cw) / 2
        val cy = (h - ch) / 2
        card.measure(MeasureSpec.makeMeasureSpec(cw, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(ch, MeasureSpec.EXACTLY))
        card.layout(cx, cy, cx + cw, cy + ch)
    }

    private fun dp(v: Float): Int = (v * density).roundToInt()

    private fun sectionHeader(context: Context, title: TextView, trailing: View): LinearLayout {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        row.addView(title, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f))
        (trailing.layoutParams as? LinearLayout.LayoutParams)?.let {
            row.addView(trailing, it)
        } ?: run {
            if (trailing !== lightSwitch) {
                row.addView(trailing, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.MATCH_PARENT))
            } else {
                row.addView(trailing, LinearLayout.LayoutParams(dp(56f), dp(30f)))
            }
        }
        return row
    }

    // ---------------------------------------------------------------- 对外 API

    fun bind(cam: CameraState, connected: Boolean, readOnlyProps: Set<Int>) {
        if (this.cam == cam && this.connected == connected && this.readOnlyProps == readOnlyProps) return
        this.cam = cam
        this.connected = connected
        this.readOnlyProps = readOnlyProps
        rebuild()
    }

    fun refreshLanguage() {
        titleLabel.text = L10n.string(context, "settings.camera_ext")
        titleLabel.contentDescription = titleLabel.text
        doneButton.text = L10n.string(context, "tool.guide.done")
        doneButton.contentDescription = doneButton.text
        disconnectedLabel.text = L10n.string(context, "x.cam.disconnected")
        stabTitle.text = L10n.string(context, "cam.ext.stabilization")
        apertureTitle.text = L10n.string(context, "cam.ext.aperture")
        lightTitle.text = L10n.string(context, "cam.ext.light")
        aeTitle.text = L10n.string(context, "cam.ext.ae_pref")
        presetsTitle.text = L10n.string(context, "cam.ext.presets")
        rebuild()
    }

    // ---------------------------------------------------------------- 内容重建

    private fun makeChip(text: String, idRes: Int? = null): TextView =
        makeLabel(context, 10f, CmTheme.TEXT_PRIMARY, CmTheme.sansMedium).apply {
            if (idRes != null) id = idRes
            gravity = Gravity.CENTER
            setPadding(dp(10f), 0, dp(10f), 0)
            this.text = text
            contentDescription = text
        }

    private fun styleChip(tv: TextView, selected: Boolean, enabled: Boolean) {
        styleTile(
            tv,
            if (selected) CmTheme.SURFACE_HIGHLIGHT else CmTheme.SURFACE,
            if (selected) CmTheme.TEXT_PRIMARY else CmTheme.HAIRLINE,
            if (!enabled) CmTheme.TEXT_DISABLED else if (selected) CmTheme.SELECTED_INK else CmTheme.TEXT_PRIMARY,
            2.5f,
            0.75f,
        )
        tv.alpha = if (enabled) 1f else 0.45f
        tv.isEnabled = enabled
    }

    private fun stabLabel(level: Int): String = when (level) {
        1 -> L10n.string(context, "cam.stab.level1")
        2 -> L10n.string(context, "cam.stab.level2")
        else -> String.format(Locale.US, L10n.string(context, "cam.stab.level_unknown"), level)
    }

    private fun aeLabel(pref: Int): String = when (pref) {
        1 -> L10n.string(context, "cam.ae.speed")
        2 -> L10n.string(context, "cam.ae.balanced")
        3 -> L10n.string(context, "cam.ae.quality")
        else -> String.format(Locale.US, L10n.string(context, "cam.ae.unknown"), pref)
    }

    private fun rebuild() {
        syncing = true
        try {
            disconnectedLabel.visibility = if (connected) View.GONE else View.VISIBLE
            rebuildStabilization()
            rebuildAperture()
            rebuildLight()
            rebuildAePreference()
            rebuildPresetsAndReadOnly()
            updateReadOnlyUi()
        } finally {
            syncing = false
        }
    }

    private fun rebuildStabilization() {
        stabFlow.removeAllViews()
        val levels = cam.availableStabilizationLevels
        val readOnly = readOnlyProps.contains(16)
        val enabled = connected && !readOnly && levels.isNotEmpty()
        if (levels.isEmpty()) {
            val tv = makeChip("--", R.id.extras_stab_chip_0)
            styleChip(tv, false, false)
            stabFlow.addView(tv)
            stabStatus.text = L10n.string(context, "cam.ext.unsupported")
            stabStatus.visibility = View.VISIBLE
            return
        }
        val ids = intArrayOf(
            R.id.extras_stab_chip_0, R.id.extras_stab_chip_1,
            R.id.extras_stab_chip_2, R.id.extras_stab_chip_3,
        )
        for ((i, level) in levels.take(ids.size).withIndex()) {
            val tv = makeChip(stabLabel(level), ids[i])
            styleChip(tv, cam.stabilizationLevel == level, enabled)
            attachTap(tv) {
                if (!connected || readOnlyProps.contains(16)) return@attachTap
                listener?.onSetStabilization(level)
            }
            stabFlow.addView(tv)
        }
        stabStatus.text = if (readOnly) L10n.string(context, "cam.ext.readonly") else ""
        stabStatus.visibility = if (readOnly) View.VISIBLE else View.GONE
    }

    private fun apertureText(a: Float): String = String.format(Locale.US, "f/%.2f", a)

    private fun rebuildAperture() {
        apertureFlow.removeAllViews()
        val list = cam.availableApertures
        val readOnly = readOnlyProps.contains(33)
        if (list.isEmpty()) {
            val tv = makeChip("--", R.id.extras_aperture_chip_0)
            styleChip(tv, false, false)
            apertureFlow.addView(tv)
            apertureStatus.text = L10n.string(context, "cam.ext.unsupported")
            apertureStatus.visibility = View.VISIBLE
            return
        }
        val enabled = connected && !readOnly
        val ids = intArrayOf(
            R.id.extras_aperture_chip_0, R.id.extras_aperture_chip_1,
            R.id.extras_aperture_chip_2, R.id.extras_aperture_chip_3,
        )
        for ((i, ap) in list.take(ids.size).withIndex()) {
            val tv = makeChip(apertureText(ap), ids[i])
            val selected = cam.aperture > 0f && kotlin.math.abs(cam.aperture - ap) <= 0.01f
            styleChip(tv, selected, enabled)
            attachTap(tv) {
                if (!connected || readOnlyProps.contains(33)) return@attachTap
                listener?.onSetAperture(ap)
            }
            apertureFlow.addView(tv)
        }
        val lensName = cam.apertureLensName
        apertureStatus.text = when {
            readOnly -> L10n.string(context, "cam.ext.readonly")
            lensName.isNotEmpty() -> lensName
            else -> ""
        }
        apertureStatus.visibility = if (apertureStatus.text.isNotEmpty()) View.VISIBLE else View.GONE
    }

    private fun rebuildLight() {
        lightFlow.removeAllViews()
        val readOnly = readOnlyProps.contains(40)
        val enabled = connected && !readOnly
        lightSwitch.isEnabled = enabled
        lightSwitch.alpha = if (enabled) 1f else 0.45f
        lightSwitch.isChecked = cam.lightEnabled
        lightTitle.text = "${L10n.string(context, "cam.ext.light")} · ${L10n.string(context, "cam.ext.light_level")}"
        val values = intArrayOf(0, 25, 50, 75, 100)
        val ids = intArrayOf(
            R.id.extras_light_chip_0, R.id.extras_light_chip_1, R.id.extras_light_chip_2,
            R.id.extras_light_chip_3, R.id.extras_light_chip_4,
        )
        for (i in values.indices) {
            val v = values[i]
            val tv = makeChip("$v%", ids[i])
            val selected = kotlin.math.abs(cam.lightValue - v) <= 1
            styleChip(tv, selected, enabled)
            attachTap(tv) {
                if (!connected || readOnlyProps.contains(40)) return@attachTap
                listener?.onSetLight(cam.lightEnabled, v)
            }
            lightFlow.addView(tv)
        }
        lightFlow.alpha = if (enabled) 1f else 0.6f
    }

    private fun rebuildAePreference() {
        aeFlow.removeAllViews()
        val prefs = cam.availableAutoExposurePreferences
        val readOnly = readOnlyProps.contains(39)
        if (prefs.isEmpty()) {
            val tv = makeChip("--", R.id.extras_ae_chip_0)
            styleChip(tv, false, false)
            aeFlow.addView(tv)
            aeStatus.text = L10n.string(context, "cam.ext.unsupported")
            aeStatus.visibility = View.VISIBLE
            return
        }
        val enabled = connected && !readOnly
        val ids = intArrayOf(
            R.id.extras_ae_chip_0, R.id.extras_ae_chip_1,
            R.id.extras_ae_chip_2, R.id.extras_ae_chip_3,
        )
        for ((i, pref) in prefs.take(ids.size).withIndex()) {
            val tv = makeChip(aeLabel(pref), ids[i])
            styleChip(tv, cam.autoExposurePreference == pref, enabled)
            attachTap(tv) {
                if (!connected || readOnlyProps.contains(39)) return@attachTap
                listener?.onSetAutoExposurePreference(pref)
            }
            aeFlow.addView(tv)
        }
        aeStatus.text = if (readOnly) L10n.string(context, "cam.ext.readonly") else ""
        aeStatus.visibility = if (readOnly) View.VISIBLE else View.GONE
    }

    private fun rebuildPresetsAndReadOnly() {
        // 场景预设：只读展示；空值/未支持显示 cam.ext.unsupported 置灰
        val presets = cam.availableSettingsPresets
        val currentPreset = cam.settingsPreset
        presetsValue.text = when {
            presets.isNotEmpty() -> presets.joinToString(" · ")
            !currentPreset.isNullOrBlank() -> currentPreset
            else -> L10n.string(context, "cam.ext.unsupported")
        }
        presetsValue.alpha = if (presets.isEmpty() && currentPreset.isNullOrBlank()) 0.55f else 1f
        presetsValue.setTextColor(if (presets.isEmpty() && currentPreset.isNullOrBlank()) CmTheme.TEXT_DISABLED else CmTheme.TEXT_PRIMARY)

        // 只读项展示区文本
        val resText = if (cam.videoWidth > 0 && cam.videoHeight > 0) {
            "${cam.videoWidth}×${cam.videoHeight}"
        } else {
            "--"
        }
        val csText = MediaTelemetryMath.colorSpaceDisplayText(cam.colorSpace)
        val ogText = L10n.string(context, if (cam.isOpenGate) "x.cam.open_gate_on" else "x.cam.open_gate_off")
        val ro = L10n.string(context, "cam.ext.readonly")
        val un = L10n.string(context, "cam.ext.unsupported")
        val audioSource = cam.audioSourceName?.takeIf { it.isNotBlank() } ?: "--"
        val audioCh = String.format(Locale.US, "%dch", cam.audioChannels)
        val lines = listOf(
            "${L10n.string(context, "cam.ext.format")}: $resText · $csText · $ogText [$ro]",
            "${L10n.string(context, "cam.ext.audio_source")}: $audioSource · $audioCh [$ro]",
            "${L10n.string(context, "cam.ext.zoom_transition")}: ${String.format(Locale.US, "%.2f", cam.zoomTransition)}",
            "${L10n.string(context, "x.cam.flicker_free")}: ${if (cam.flickerFreeShutterUnsupported) un else "--"}",
            "${L10n.string(context, "x.cam.continuous_recording")}: ${if (cam.continuousRecordingUnsupported) un else "--"}",
        )
        readOnlyText.text = lines.joinToString("\n")
    }

    private fun updateReadOnlyUi() {
        readOnlyToggle.text = (if (readOnlyExpanded) "▾ " else "▸ ") + L10n.string(context, "x.cam.readonly_section")
        readOnlyToggle.contentDescription = readOnlyToggle.text
        readOnlyText.visibility = if (readOnlyExpanded) View.VISIBLE else View.GONE
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (changedView === this && visibility == VISIBLE) {
            playOverlayEnter(card)
        }
    }
}
