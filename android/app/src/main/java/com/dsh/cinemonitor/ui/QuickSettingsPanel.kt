package com.dsh.cinemonitor.ui

import com.dsh.cinemonitor.R

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import com.dsh.cinemonitor.protocol.PreviewProfile
import com.dsh.cinemonitor.settings.AppLanguage
import java.util.Locale
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 快捷设置抽屉（对齐 iPad `quickSettingsPanel`，368×418dp 停靠右上、状态栏下方）：
 * 监看帧率档位 24P/30P/60P、监听音量滑块、屏幕亮度滑块、录制防误触锁开关、启动自动连接开关、
 * 简体中文/English 切换、打开诊断中心、重置监看辅助。
 * 所有控件均在 XML 中声明 id（见 ids.xml），供 uiautomator 定位。
 */
class QuickSettingsPanel @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : FrameLayout(context, attrs) {

    interface Listener {
        fun onProfileSelected(profile: PreviewProfile)
        fun onVolumeChanged(volume: Float)
        fun onBrightnessChanged(value: Float)
        fun onSafetyLockChanged(enabled: Boolean)
        fun onAutoConnectChanged(enabled: Boolean)
        fun onLanguageSelected(language: AppLanguage)
        fun onOpenDiagnostics()
        fun onResetAssist()
    }

    var listener: Listener? = null

    private val titleLabel = makeLabel(context, 13f, CmTheme.TEXT_PRIMARY, CmTheme.sansBold).apply {
        id = R.id.qs_title
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
    }
    private val profileLabel = makeLabel(context, 11f, CmTheme.TEXT_SECONDARY, CmTheme.sans).apply {
        id = R.id.qs_profile_label
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
        isSingleLine = true
        ellipsize = android.text.TextUtils.TruncateAt.END
    }
    private val profile24 = makeLabel(context, 10f, CmTheme.TEXT_SECONDARY, CmTheme.sansBold).apply { id = R.id.qs_profile_24; gravity = Gravity.CENTER }
    private val profile30 = makeLabel(context, 10f, CmTheme.TEXT_SECONDARY, CmTheme.sansBold).apply { id = R.id.qs_profile_30; gravity = Gravity.CENTER }
    private val profile60 = makeLabel(context, 10f, CmTheme.TEXT_SECONDARY, CmTheme.sansBold).apply { id = R.id.qs_profile_60; gravity = Gravity.CENTER }
    private val volumeLabel = makeLabel(context, 11f, CmTheme.TEXT_SECONDARY, CmTheme.sans).apply {
        id = R.id.qs_volume_label
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
    }
    private val volumeSeek = SeekBar(context).apply {
        id = R.id.qs_volume_seek
        max = 1000
        splitTrack = false
        progressTintList = ColorStateList.valueOf(CmTheme.ASSIST_CYAN)
        thumbTintList = ColorStateList.valueOf(CmTheme.ASSIST_CYAN)
        progressBackgroundTintList = ColorStateList.valueOf(CmTheme.SURFACE_HIGHLIGHT)
    }
    private val brightnessLabel = makeLabel(context, 11f, CmTheme.TEXT_SECONDARY, CmTheme.sans).apply {
        id = R.id.qs_brightness_label
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
    }
    private val brightnessSeek = SeekBar(context).apply {
        id = R.id.qs_brightness_seek
        max = 95 // 5..100 (%)
        splitTrack = false
        progressTintList = ColorStateList.valueOf(CmTheme.PARAM_AMBER)
        thumbTintList = ColorStateList.valueOf(CmTheme.PARAM_AMBER)
        progressBackgroundTintList = ColorStateList.valueOf(CmTheme.SURFACE_HIGHLIGHT)
    }
    private val safetyLabel = makeLabel(context, 11f, CmTheme.TEXT_PRIMARY, CmTheme.sans).apply {
        id = R.id.qs_safety_label
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
        isSingleLine = true
        ellipsize = android.text.TextUtils.TruncateAt.END
    }
    private val safetySwitch = Switch(context).apply {
        id = R.id.qs_safety_switch
        showText = false
        thumbTintList = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(CmTheme.CANVAS_BLACK, CmTheme.TEXT_SECONDARY),
        )
        trackTintList = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(CmTheme.PARAM_AMBER, CmTheme.SURFACE_HIGHLIGHT),
        )
    }
    private val autoconnectLabel = makeLabel(context, 11f, CmTheme.TEXT_PRIMARY, CmTheme.sans).apply {
        id = R.id.qs_autoconnect_label
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
        isSingleLine = true
        ellipsize = android.text.TextUtils.TruncateAt.END
    }
    private val autoconnectSwitch = Switch(context).apply {
        id = R.id.qs_autoconnect_switch
        showText = false
        thumbTintList = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(CmTheme.CANVAS_BLACK, CmTheme.TEXT_SECONDARY),
        )
        trackTintList = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(CmTheme.ASSIST_CYAN, CmTheme.SURFACE_HIGHLIGHT),
        )
    }
    private val langLabel = makeLabel(context, 11f, CmTheme.TEXT_PRIMARY, CmTheme.sans).apply {
        id = R.id.qs_lang_label
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
    }
    private val langZh = makeLabel(context, 10f, CmTheme.TEXT_SECONDARY, CmTheme.sansBold).apply { id = R.id.qs_lang_zh; gravity = Gravity.CENTER }
    private val langEn = makeLabel(context, 10f, CmTheme.TEXT_SECONDARY, CmTheme.sansBold).apply { id = R.id.qs_lang_en; gravity = Gravity.CENTER }
    private val diagnosticsButton = makeLabel(context, 11f, CmTheme.ASSIST_CYAN, CmTheme.sansMedium).apply {
        id = R.id.qs_open_diag_btn
        gravity = Gravity.CENTER
    }
    private val resetAssistButton = makeLabel(context, 11f, CmTheme.TEXT_SECONDARY, CmTheme.sansMedium).apply {
        id = R.id.qs_reset_assist_btn
        gravity = Gravity.CENTER
    }

    private var syncing = false
    private var lastState: MonitorUiState? = null
    private var selectedProfile: PreviewProfile = PreviewProfile.AUTO_CAP30
    private var switchingProfile = false
    private var lastBrightnessShown = 0.5f
    private var lastProfileStyleIdx = -1
    private var lastLangStyle: AppLanguage? = null

    init {
        background = roundedBox(CmTheme.CHROME_BG, CmTheme.HAIRLINE, CmTheme.dp(context, 4f), CmTheme.dp(context, 1f))
        elevation = CmTheme.dp(context, 8f)
        clipToPadding = false
        isClickable = true
        setOnClickListener { }

        addView(titleLabel)
        addView(profileLabel)
        addView(profile24); addView(profile30); addView(profile60)
        addView(volumeLabel); addView(volumeSeek)
        addView(brightnessLabel); addView(brightnessSeek)
        addView(safetyLabel); addView(safetySwitch)
        addView(autoconnectLabel); addView(autoconnectSwitch)
        addView(langLabel); addView(langZh); addView(langEn)
        addView(diagnosticsButton); addView(resetAssistButton)

        attachTap(profile24) { selectProfile(PreviewProfile.FPS24) }
        attachTap(profile30) { selectProfile(PreviewProfile.FPS30) }
        attachTap(profile60) { selectProfile(PreviewProfile.FPS60) }
        attachTap(langZh) { selectLanguage(AppLanguage.ZH_HANS) }
        attachTap(langEn) { selectLanguage(AppLanguage.EN) }
        attachTap(diagnosticsButton) { listener?.onOpenDiagnostics() }
        attachTap(resetAssistButton) { listener?.onResetAssist() }

        volumeSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser || syncing) return
                val vol = progress / 1000f
                volumeLabel.text = String.format(Locale.US, "%s: %d%%", L10n.string(context, "settings.monitor_volume"), (vol * 100f).roundToInt())
                listener?.onVolumeChanged(vol)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        brightnessSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser || syncing) return
                val value = (5 + progress) / 100f
                lastBrightnessShown = value
                brightnessLabel.text = String.format(Locale.US, "%s: %d%%", L10n.string(context, "settings.screen_brightness"), (value * 100f).roundToInt())
                listener?.onBrightnessChanged(value)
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
        styleTile(diagnosticsButton, CmTheme.SURFACE, CmTheme.ASSIST_CYAN, CmTheme.ASSIST_CYAN, 3f, 1f)
        styleTile(resetAssistButton, CmTheme.SURFACE, CmTheme.HAIRLINE, CmTheme.TEXT_SECONDARY, 3f, 0.75f)
    }

    fun refreshLanguage() {
        titleLabel.text = L10n.string(context, "settings.title")
        profileLabel.text = L10n.string(context, "settings.preview_profile")
        profile24.text = L10n.string(context, "settings.profile_24")
        profile30.text = L10n.string(context, "settings.profile_30")
        profile60.text = L10n.string(context, "settings.profile_60")
        safetyLabel.text = L10n.string(context, "settings.rec_safety_lock")
        autoconnectLabel.text = L10n.string(context, "settings.auto_connect")
        langLabel.text = L10n.string(context, "settings.language")
        langZh.text = L10n.string(context, "settings.lang_zh")
        langEn.text = L10n.string(context, "settings.lang_en")
        diagnosticsButton.text = L10n.string(context, "settings.open_diagnostics")
        resetAssistButton.text = L10n.string(context, "settings.reset_assist")
        lastBoundState = null
        lastState?.let { bind(it) }
    }

    private var lastBoundState: MonitorUiState? = null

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

            val brightness = if (state.settings.screenBrightness >= 0f) state.settings.screenBrightness.coerceIn(0.05f, 1f) else lastBrightnessShown
            lastBrightnessShown = brightness
            val brProgress = ((brightness * 100f).roundToInt() - 5).coerceIn(0, 95)
            if (brightnessSeek.progress != brProgress) brightnessSeek.progress = brProgress
            brightnessLabel.setTextIfChanged(String.format(Locale.US, "%s: %d%%", L10n.string(context, "settings.screen_brightness"), (brightness * 100f).roundToInt()))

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
            val sel = i == idx
            styleTile(
                buttons[i],
                if (sel) CmTheme.PARAM_AMBER else CmTheme.CHROME_BG,
                if (sel) CmTheme.PARAM_AMBER else CmTheme.HAIRLINE,
                if (sel) CmTheme.CANVAS_BLACK else CmTheme.TEXT_SECONDARY,
                2.5f,
            )
        }
    }

    private fun applyLanguageStyles(language: AppLanguage = lastState?.settings?.language ?: AppLanguage.ZH_HANS) {
        if (language == lastLangStyle) return
        lastLangStyle = language
        val zhSel = language == AppLanguage.ZH_HANS
        styleTile(langZh, if (zhSel) CmTheme.ASSIST_CYAN else CmTheme.CHROME_BG, if (zhSel) CmTheme.ASSIST_CYAN else CmTheme.HAIRLINE, if (zhSel) CmTheme.CANVAS_BLACK else CmTheme.TEXT_SECONDARY, 2.5f)
        styleTile(langEn, if (!zhSel) CmTheme.ASSIST_CYAN else CmTheme.CHROME_BG, if (!zhSel) CmTheme.ASSIST_CYAN else CmTheme.HAIRLINE, if (!zhSel) CmTheme.CANVAS_BLACK else CmTheme.TEXT_SECONDARY, 2.5f)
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
        sw.layout(x, y + (h - mh) / 2, x + mw, y + (h - mh) / 2 + mh)
    }

    private fun dp(v: Float) = (v * resources.displayMetrics.density).toInt()

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        val w = width
        val pad = dp(16f)
        val innerW = w - pad * 2
        place(titleLabel, pad, dp(14f), innerW, dp(20f))
        place(profileLabel, pad, dp(44f), innerW, dp(16f))
        val segW = (innerW - dp(12f)) / 3
        place(profile24, pad, dp(64f), segW, dp(30f))
        place(profile30, pad + segW + dp(6f), dp(64f), segW, dp(30f))
        place(profile60, pad + (segW + dp(6f)) * 2, dp(64f), innerW - (segW + dp(6f)) * 2, dp(30f))

        place(volumeLabel, pad, dp(104f), innerW, dp(16f))
        place(volumeSeek, pad, dp(120f), innerW, dp(32f))
        place(brightnessLabel, pad, dp(156f), innerW, dp(16f))
        place(brightnessSeek, pad, dp(172f), innerW, dp(32f))

        place(safetyLabel, pad, dp(214f), w - dp(84f), dp(24f))
        placeSwitch(safetySwitch, w - dp(66f), dp(210f), dp(52f), dp(32f))
        place(autoconnectLabel, pad, dp(256f), w - dp(84f), dp(24f))
        placeSwitch(autoconnectSwitch, w - dp(66f), dp(252f), dp(52f), dp(32f))

        place(langLabel, pad, dp(300f), dp(110f), dp(24f))
        val halfLang = (dp(180f) - dp(6f)) / 2
        val langX = w - dp(16f) - dp(180f)
        place(langZh, langX, dp(298f), halfLang, dp(30f))
        place(langEn, langX + halfLang + dp(6f), dp(298f), dp(180f) - halfLang - dp(6f), dp(30f))

        val diagW = ((w - dp(42f)) * 0.56f).toInt()
        place(diagnosticsButton, pad, dp(352f), diagW, dp(42f))
        place(resetAssistButton, pad + diagW + dp(10f), dp(352f), w - pad - (pad + diagW + dp(10f)), dp(42f))
    }
}
