package com.dsh.cinemonitor.ui

import com.dsh.cinemonitor.R

import android.content.Context
import android.text.TextUtils
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.dsh.cinemonitor.render.FrameGuideAspect
import com.dsh.cinemonitor.render.RenderConfig
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** 迷你配置项数据。 */
data class MiniOption(val text: String, val selected: Boolean)

/**
 * 底栏监看工具长按迷你配置条（对齐 iPad `CMToolMiniConfigBar`，紧贴底栏上沿、锚定于被长按按钮上方）：
 * - 标题行（10sp 粗体青色）+ 选项行（主选项：峰值 4 色/单色底、斑马档位、直方图亮度/RGB、辅助线比例、变换、LUT）；
 * - 可选第二行切换芯片（敏感度、遮罩浓度、三分线/中心十字/安全框）。
 * 选中项青底黑字；切换项选中态青色描边/文字；全部芯片统一 `attachTap` 按压反馈；显示时 220ms 弹簧式浮层入场（P2-2）。
 */
class ToolMiniConfigBar @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : FrameLayout(context, attrs) {

    private val titleLabel = makeLabel(context, 10f, CmTheme.SELECTED_INK, CmTheme.sansBold).apply {
        id = R.id.mini_config_title
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
        letterSpacing = 0.05f
        ellipsize = TextUtils.TruncateAt.END
    }
    private val optionsRow = RowLayout(context).apply {
        id = R.id.mini_config_options
        gapPx = CmTheme.dp(context, 6f).toInt()
    }
    private val extrasRow = RowLayout(context).apply {
        id = R.id.mini_config_extras
        gapPx = CmTheme.dp(context, 6f).toInt()
    }

    private val optionIds = intArrayOf(
        R.id.mini_option_0, R.id.mini_option_1, R.id.mini_option_2, R.id.mini_option_3, R.id.mini_option_4,
        R.id.mini_option_5, R.id.mini_option_6, R.id.mini_option_7, R.id.mini_option_8, R.id.mini_option_9,
    )
    private val extraIds = intArrayOf(
        R.id.mini_extra_0, R.id.mini_extra_1, R.id.mini_extra_2, R.id.mini_extra_3,
        R.id.mini_extra_4, R.id.mini_extra_5, R.id.mini_extra_6, R.id.mini_extra_7,
    )

    private var hasExtras = false

    init {
        addView(titleLabel)
        addView(optionsRow)
        addView(extrasRow)
        background = roundedBox(CmTheme.SURFACE, CmTheme.SELECTED_INK, CmTheme.dp(context, 3f), CmTheme.dp(context, 1f))
        extrasRow.visibility = GONE
        elevation = CmTheme.dp(context, 4f)
        isClickable = true
        setOnClickListener { }
    }

    fun preferredHeightPx(extrasCount: Int): Int = CmTheme.dp(context, if (extrasCount > 0) 86f else 56f).toInt()

    fun configure(
        title: String,
        options: List<MiniOption>,
        extras: List<MiniOption>,
        onOption: (Int) -> Unit,
        onExtra: (Int) -> Unit,
    ) {
        titleLabel.text = title
        titleLabel.contentDescription = title
        optionsRow.removeAllViews()
        extrasRow.removeAllViews()
        for (i in options.indices) {
            val idx = i
            val opt = options[i]
            val tv = makeOptionText(opt.text, 11f, CmTheme.sansMedium)
            if (i < optionIds.size) tv.id = optionIds[i]
            applyOptionStyle(tv, opt.selected, primary = true)
            attachTap(tv) { onOption(idx) }
            optionsRow.addView(tv)
        }
        hasExtras = extras.isNotEmpty()
        extrasRow.visibility = if (hasExtras) VISIBLE else GONE
        for (i in extras.indices) {
            val idx = i
            val extra = extras[i]
            val tv = makeOptionText(extra.text, 10f, CmTheme.sansBold)
            if (i < extraIds.size) tv.id = extraIds[i]
            applyOptionStyle(tv, extra.selected, primary = false)
            attachTap(tv) { onExtra(idx) }
            extrasRow.addView(tv)
        }
        requestLayout()
    }

    private fun makeOptionText(text: String, sizeSp: Float, typeface: android.graphics.Typeface): TextView =
        TextView(context).apply {
            this.text = text
            contentDescription = text
            gravity = Gravity.CENTER
            includeFontPadding = false
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
            this.typeface = typeface
            fontFeatureSettings = "tnum"
            setAutoSizeTextTypeUniformWithConfiguration(8, sizeSp.toInt(), 1, TypedValue.COMPLEX_UNIT_SP)
        }

    private fun applyOptionStyle(tv: TextView, selected: Boolean, primary: Boolean) {
        if (primary) {
            styleTile(
                tv,
                if (selected) CmTheme.SURFACE_HIGHLIGHT else CmTheme.SURFACE,
                if (selected) CmTheme.SELECTED_INK else CmTheme.HAIRLINE,
                if (selected) CmTheme.SELECTED_INK else CmTheme.TEXT_PRIMARY,
                2.5f,
            )
        } else {
            styleTile(
                tv,
                CmTheme.SURFACE_HIGHLIGHT,
                if (selected) CmTheme.SELECTED_INK else CmTheme.HAIRLINE,
                if (selected) CmTheme.SELECTED_INK else CmTheme.TEXT_SECONDARY,
                2.5f,
            )
        }
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (changedView === this && visibility == VISIBLE) {
            playOverlayEnter(this)
        }
    }

    private fun place(child: View, x: Int, y: Int, w: Int, h: Int) {
        val ww = max(w, 0)
        val hh = max(h, 0)
        child.measure(MeasureSpec.makeMeasureSpec(ww, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(hh, MeasureSpec.EXACTLY))
        child.layout(x, y, x + ww, y + hh)
    }

    private fun dp(v: Float) = (v * resources.displayMetrics.density).toInt()

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        val hostW = (parent as? View)?.width?.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
        val edge = dp(8f)
        val W = min(width, max(0, hostW - edge * 2))
        val H = height
        // MonitorUiImpl 以 220..440dp 的固定宽度放置该条；窄屏上压缩内部排版并整体贴回屏幕边缘。
        translationX = if (width > W) (edge - left).toFloat() else 0f
        place(titleLabel, dp(10f), dp(4f), W - dp(20f), dp(14f))
        if (hasExtras) {
            place(optionsRow, dp(8f), dp(22f), W - dp(16f), dp(28f))
            place(extrasRow, dp(8f), dp(54f), W - dp(16f), dp(24f))
        } else {
            place(optionsRow, dp(8f), dp(22f), W - dp(16f), H - dp(28f))
            place(extrasRow, 0, 0, 0, 0)
        }
    }
}

// ====================================================================================================
// P1-10 / P1-11：辅助线与安全框面板（GuideConfigPanel）——契约 §1.4 / §4.3 D
// ====================================================================================================

/** 辅助线与安全框面板纯逻辑（可 JVM 单测）。 */
object GuideConfigMath {
    const val SAFE_WIDTH_STEP = 5f
    const val SAFE_RATIO_MIN = 1
    const val SAFE_RATIO_MAX = 300
    /** 预设：跟随画面 / 16:9 / 4:3 / 1:1 / 2.39:1 / 9:16；索引 6 = 自定义。 */
    val SAFE_PRESET_NUM = intArrayOf(0, 16, 4, 1, 239, 9)
    val SAFE_PRESET_DEN = intArrayOf(1, 9, 3, 1, 100, 16)
    const val PRESET_COUNT = 6
    const val CUSTOM_INDEX = 6

    val GUIDE_ASPECTS = listOf(
        FrameGuideAspect.NONE,
        FrameGuideAspect.RATIO_239,
        FrameGuideAspect.RATIO_200,
        FrameGuideAspect.RATIO_185,
        FrameGuideAspect.RATIO_916,
    )

    fun sanitize(config: RenderConfig): RenderConfig = config.sanitized()

    /** 当前安全框比例对应的预设索引（0..5），不匹配任何预设时为 6（自定义）；跟随画面(num=0) 恒为 0。 */
    fun safePresetIndex(config: RenderConfig): Int {
        val num = config.safeAreaAspectNum
        val den = if (config.safeAreaAspectDen <= 0) 1 else config.safeAreaAspectDen
        if (num <= 0) return 0
        for (i in 1 until PRESET_COUNT) {
            if (num == SAFE_PRESET_NUM[i] && den == SAFE_PRESET_DEN[i]) return i
        }
        return CUSTOM_INDEX
    }

    /** 面板显示用：在自定义编辑态（customMode）下即使数值恰好等于某预设也保持自定义选中（239/100 可继续编辑）。 */
    fun displayPresetIndex(config: RenderConfig, customMode: Boolean): Int {
        if (customMode && config.safeAreaAspectNum > 0) return CUSTOM_INDEX
        return safePresetIndex(config)
    }

    /** 返回安全的自定义比例初值（从 跟随画面/0/1 切换自定义时用 16:9）。 */
    fun customRatioSeed(config: RenderConfig): Pair<Int, Int> {
        val num = config.safeAreaAspectNum
        val den = if (config.safeAreaAspectDen <= 0) 1 else config.safeAreaAspectDen
        if (num <= 0) return Pair(16, 9)
        return Pair(clampRatio(num), clampRatio(den))
    }

    fun clampRatio(v: Int): Int = v.coerceIn(SAFE_RATIO_MIN, SAFE_RATIO_MAX)

    fun withAspect(config: RenderConfig, aspect: FrameGuideAspect): RenderConfig =
        config.copy(frameGuideAspect = aspect)

    fun withOverlay(config: RenderConfig, thirds: Boolean? = null, centerCross: Boolean? = null, safeArea: Boolean? = null): RenderConfig =
        config.copy(
            ruleOfThirdsEnabled = thirds ?: config.ruleOfThirdsEnabled,
            centerCrossEnabled = centerCross ?: config.centerCrossEnabled,
            safeAreaEnabled = safeArea ?: config.safeAreaEnabled,
        )

    fun withMatte(config: RenderConfig, opacity: Float): RenderConfig =
        config.copy(frameMatteOpacity = RenderConfig.normalizeMatteOpacity(opacity))

    /** 选择安全框比例预设：跟随画面 → (0,1)；其他 → (num,den)；自定义 → 保持当前 num/den（跟随画面时用 16/9）。 */
    fun withSafePreset(config: RenderConfig, presetIndex: Int): RenderConfig {
        return when {
            presetIndex <= 0 -> config.copy(safeAreaAspectNum = 0, safeAreaAspectDen = 1)
            presetIndex < PRESET_COUNT -> config.copy(
                safeAreaAspectNum = SAFE_PRESET_NUM[presetIndex],
                safeAreaAspectDen = SAFE_PRESET_DEN[presetIndex],
            )
            else -> {
                val (n, d) = customRatioSeed(config)
                config.copy(safeAreaAspectNum = n, safeAreaAspectDen = d)
            }
        }
    }

    fun roundWidthPercent(percent: Float): Float {
        if (percent.isNaN()) return RenderConfig.SAFE_AREA_DEFAULT_WIDTH_PERCENT
        val stepped = (percent / SAFE_WIDTH_STEP).roundToInt() * SAFE_WIDTH_STEP
        return stepped.coerceIn(RenderConfig.SAFE_AREA_MIN_WIDTH_PERCENT, RenderConfig.SAFE_AREA_MAX_WIDTH_PERCENT)
    }

    fun withSafeWidth(config: RenderConfig, percent: Float): RenderConfig =
        config.copy(safeAreaWidthPercent = roundWidthPercent(percent))

    fun stepSafeWidth(config: RenderConfig, deltaSteps: Int): RenderConfig =
        withSafeWidth(config, config.safeAreaWidthPercent + deltaSteps * SAFE_WIDTH_STEP)

    fun withCustomNum(config: RenderConfig, num: Int): RenderConfig =
        config.copy(safeAreaAspectNum = clampRatio(num), safeAreaAspectDen = clampRatio(if (config.safeAreaAspectDen <= 0) 1 else config.safeAreaAspectDen))

    fun withCustomDen(config: RenderConfig, den: Int): RenderConfig =
        config.copy(
            safeAreaAspectNum = if (config.safeAreaAspectNum <= 0) 16 else clampRatio(config.safeAreaAspectNum),
            safeAreaAspectDen = clampRatio(den),
        )
}

/** 自动换行芯片容器（放不下自动两行；行内居中、等高）。 */
internal class ChipFlowLayout(
    context: Context,
    private val gapX: Int,
    private val gapY: Int,
    private val chipHeight: Int,
) : ViewGroup(context) {

    override fun generateDefaultLayoutParams(): LayoutParams =
        LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val modeW = MeasureSpec.getMode(widthMeasureSpec)
        val avail = if (modeW == MeasureSpec.UNSPECIFIED) 10000 else MeasureSpec.getSize(widthMeasureSpec)
        var x = 0
        var y = 0
        var maxW = 0
        var visibleCount = 0
        for (i in 0 until childCount) {
            val c = getChildAt(i)
            if (c.visibility == GONE) continue
            visibleCount++
            c.measure(
                MeasureSpec.makeMeasureSpec(avail, MeasureSpec.AT_MOST),
                MeasureSpec.makeMeasureSpec(chipHeight, MeasureSpec.EXACTLY),
            )
            val cw = min(c.measuredWidth, avail)
            if (x > 0 && x + cw > avail) {
                x = 0
                y += chipHeight + gapY
            }
            x += cw + gapX
            maxW = max(maxW, x - gapX)
        }
        val totalH = if (visibleCount == 0) 0 else y + chipHeight
        setMeasuredDimension(if (modeW == MeasureSpec.UNSPECIFIED) maxW else avail, totalH)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val avail = r - l
        var x = 0
        var y = 0
        for (i in 0 until childCount) {
            val c = getChildAt(i)
            if (c.visibility == GONE) continue
            val cw = min(c.measuredWidth, avail)
            if (x > 0 && x + cw > avail) {
                x = 0
                y += chipHeight + gapY
            }
            c.layout(x, y, x + cw, y + chipHeight)
            x += cw + gapX
        }
    }
}

/**
 * 辅助线与安全框面板（P1-10 / P1-11；契约 §1.4 冻结结构与文案）：
 * 1 画幅参考（关闭 / 2.39:1 / 2.00:1 / 1.85:1 / 9:16）
 * 2 叠加（三分线 / 中心十字 / 安全框，多选独立开关）
 * 3 遮罩浓度（浅 0.50 / 中 0.75 / 深 1.00 + 小字提示；画幅关闭时整组置灰 alpha 0.40 不响应点击，值保留）
 * 4 安全框设置（比例：跟随画面 / 16:9 / 4:3 / 1:1 / 2.39:1 / 9:16 / 自定义；宽度 50–100% 步进 5%；自定义 W/H 1–300 步进器）
 * 每次点击即时生效并回调 [Listener.onConfigChanged]；「完成」或点击外部关闭。芯片使用 [ChipFlowLayout] 自动换行（放不下两行）。
 */
class GuideConfigPanel @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : FrameLayout(context, attrs) {

    interface Listener {
        fun onConfigChanged(config: RenderConfig)
        fun onDismiss()
    }

    var listener: Listener? = null

    private val density = resources.displayMetrics.density
    private var config: RenderConfig = RenderConfig.DEFAULT
    private var customMode: Boolean = false
    private var lastEmitted: RenderConfig? = null

    private val card = FrameLayout(context).apply {
        background = roundedBox(CmTheme.CHROME_BG, CmTheme.HAIRLINE, CmTheme.dp(context, 4f), CmTheme.dp(context, 1f))
        elevation = CmTheme.dp(context, 12f)
        isClickable = true
        setOnClickListener { }
        clipChildren = false
    }
    private val scrollView = ScrollView(context).apply {
        isVerticalScrollBarEnabled = false
    }
    private val content = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
    }

    private val titleLabel = makeLabel(context, 13f, CmTheme.TEXT_PRIMARY, CmTheme.sansBold).apply {
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
    }
    private val doneButton = makeLabel(context, 10f, CmTheme.TEXT_PRIMARY, CmTheme.sansBold).apply {
        id = R.id.guide_done_btn
        gravity = Gravity.CENTER
    }

    private class Section(
        val titleLabel: TextView,
        val flow: ChipFlowLayout,
        val chips: List<TextView>,
        val extra: LinearLayout? = null,
    )

    private val aspectSection = buildSection(
        ids = intArrayOf(
            R.id.guide_aspect_chip_0, R.id.guide_aspect_chip_1, R.id.guide_aspect_chip_2,
            R.id.guide_aspect_chip_3, R.id.guide_aspect_chip_4,
        ),
        keys = arrayOf("tool.cfg.off", null, null, null, null),
        literals = arrayOf(null, "2.39:1", "2.00:1", "1.85:1", "9:16"),
    ) { idx ->
        if (idx in GuideConfigMath.GUIDE_ASPECTS.indices) {
            updateConfig(GuideConfigMath.withAspect(config, GuideConfigMath.GUIDE_ASPECTS[idx]))
        }
    }

    private val overlaySection = buildSection(
        ids = intArrayOf(R.id.guide_thirds_chip, R.id.guide_center_cross_chip, R.id.guide_safe_area_chip),
        keys = arrayOf("guide.thirds", "guide.center_cross", "guide.safe_area"),
        literals = arrayOf(null, null, null),
    ) { idx ->
        val next = when (idx) {
            0 -> GuideConfigMath.withOverlay(config, thirds = !config.ruleOfThirdsEnabled)
            1 -> GuideConfigMath.withOverlay(config, centerCross = !config.centerCrossEnabled)
            2 -> GuideConfigMath.withOverlay(config, safeArea = !config.safeAreaEnabled)
            else -> config
        }
        updateConfig(next)
    }

    private val matteHint = makeLabel(context, 9.5f, CmTheme.TEXT_SECONDARY, CmTheme.sans).apply {
        id = R.id.guide_matte_hint
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
        isSingleLine = false
        maxLines = 2
    }

    private val matteSection = buildSection(
        ids = intArrayOf(R.id.guide_matte_light_chip, R.id.guide_matte_medium_chip, R.id.guide_matte_deep_chip),
        keys = arrayOf("guide.matte.light", "guide.matte.medium", "guide.matte.deep"),
        literals = arrayOf(null, null, null),
        extra = null,
    ) { idx ->
        if (config.frameGuideAspect != FrameGuideAspect.NONE) {
            val opacity = when (idx) {
                0 -> RenderConfig.GUIDE_MATTE_LIGHT
                1 -> RenderConfig.GUIDE_MATTE_MEDIUM
                else -> RenderConfig.GUIDE_MATTE_DEEP
            }
            updateConfig(GuideConfigMath.withMatte(config, opacity))
        }
    }

    private val safeSection = buildSection(
        ids = intArrayOf(
            R.id.guide_safe_follow_chip, R.id.guide_safe_16_9_chip, R.id.guide_safe_4_3_chip,
            R.id.guide_safe_1_1_chip, R.id.guide_safe_239_chip, R.id.guide_safe_9_16_chip,
            R.id.guide_safe_custom_chip,
        ),
        keys = arrayOf("guide.safe.follow", null, null, null, null, null, "guide.safe.custom"),
        literals = arrayOf(null, "16:9", "4:3", "1:1", "2.39:1", "9:16", null),
    ) { idx ->
        // 选择自定义时若当前已是非预设比例则保持，否则保留当前 num/den 可编辑；自定义态不因数值等于预设而回退。
        if (idx == GuideConfigMath.CUSTOM_INDEX) {
            customMode = true
            val next = GuideConfigMath.withSafePreset(config, idx)
            if (next == config) {
                updateUi()
            } else {
                updateConfig(next)
            }
        } else {
            customMode = false
            updateConfig(GuideConfigMath.withSafePreset(config, idx))
        }
    }

    private val safeWidthLabel = makeLabel(context, 10f, CmTheme.TEXT_SECONDARY, CmTheme.sansBold).apply {
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
    }
    private val widthDecBtn: TextView = makeStepButton("−", R.id.guide_safe_width_dec)
    private val widthValueLabel = makeLabel(context, 11f, CmTheme.TEXT_PRIMARY, CmTheme.sansBold).apply {
        id = R.id.guide_safe_width_value
        CmTheme.tabular(this)
        gravity = Gravity.CENTER
        background = roundedBox(CmTheme.SURFACE, CmTheme.HAIRLINE, CmTheme.dp(context, 2.5f), CmTheme.dp(context, 0.75f))
    }
    private val widthIncBtn: TextView = makeStepButton("+", R.id.guide_safe_width_inc)
    private val ratioLabel = makeLabel(context, 10f, CmTheme.TEXT_SECONDARY, CmTheme.sansBold).apply {
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
    }
    private val wLabel = makeLabel(context, 10f, CmTheme.TEXT_SECONDARY, CmTheme.sansBold).apply { gravity = Gravity.CENTER; text = "W" }
    private val wDecBtn: TextView = makeStepButton("−", R.id.guide_safe_w_dec)
    private val wValueLabel = makeLabel(context, 11f, CmTheme.TEXT_PRIMARY, CmTheme.sansBold).apply {
        id = R.id.guide_safe_w_value
        CmTheme.tabular(this)
        gravity = Gravity.CENTER
        background = roundedBox(CmTheme.SURFACE, CmTheme.HAIRLINE, CmTheme.dp(context, 2.5f), CmTheme.dp(context, 0.75f))
    }
    private val wIncBtn: TextView = makeStepButton("+", R.id.guide_safe_w_inc)
    private val hLabel = makeLabel(context, 10f, CmTheme.TEXT_SECONDARY, CmTheme.sansBold).apply { gravity = Gravity.CENTER; text = "H" }
    private val hDecBtn: TextView = makeStepButton("−", R.id.guide_safe_h_dec)
    private val hValueLabel = makeLabel(context, 11f, CmTheme.TEXT_PRIMARY, CmTheme.sansBold).apply {
        id = R.id.guide_safe_h_value
        CmTheme.tabular(this)
        gravity = Gravity.CENTER
        background = roundedBox(CmTheme.SURFACE, CmTheme.HAIRLINE, CmTheme.dp(context, 2.5f), CmTheme.dp(context, 0.75f))
    }
    private val hIncBtn: TextView = makeStepButton("+", R.id.guide_safe_h_inc)

    private val safeWidthRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
    private val safeRatioRowW = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
    private val safeRatioRowH = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
    private val safeExtras = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

    private val aspectTitle: TextView get() = aspectSection.titleLabel
    private val overlayTitle: TextView get() = overlaySection.titleLabel
    private val matteTitle: TextView get() = matteSection.titleLabel
    private val safeTitle: TextView get() = safeSection.titleLabel

    init {
        // 根容器透明：卡片居中（最大 640×540dp）；点击卡片外空白 = 完成/关闭（点击外部也关闭）。
        isClickable = true
        setOnClickListener { listener?.onDismiss() }
        clipChildren = false

        styleTile(doneButton, CmTheme.SURFACE_HIGHLIGHT, CmTheme.HAIRLINE, CmTheme.TEXT_PRIMARY, 2.5f, 0.75f)
        attachTap(doneButton) { listener?.onDismiss() }

        // Header row
        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        headerRow.addView(titleLabel, LinearLayout.LayoutParams(0, dp(26f), 1f).apply { marginEnd = dp(8f) })
        headerRow.addView(doneButton, LinearLayout.LayoutParams(dp(56f), dp(24f)))
        content.addView(headerRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(28f)))

        content.addView(aspectTitle, sectionTitleLp())
        content.addView(aspectSection.flow, wrapLp())
        content.addView(overlayTitle, sectionTitleLp())
        content.addView(overlaySection.flow, wrapLp())
        content.addView(matteTitle, sectionTitleLp())
        content.addView(matteSection.flow, wrapLp())
        content.addView(matteHint, wrapLp(top = dp(4f)).apply { bottomMargin = dp(2f) })
        content.addView(safeTitle, sectionTitleLp())
        content.addView(safeSection.flow, wrapLp())

        // 安全框宽度行
        safeWidthRow.addView(safeWidthLabel, LinearLayout.LayoutParams(dp(56f), dp(28f)))
        safeWidthRow.addView(widthDecBtn, LinearLayout.LayoutParams(dp(30f), dp(26f)))
        safeWidthRow.addView(widthValueLabel, LinearLayout.LayoutParams(dp(54f), dp(26f)).apply { marginStart = dp(4f); marginEnd = dp(4f) })
        safeWidthRow.addView(widthIncBtn, LinearLayout.LayoutParams(dp(30f), dp(26f)))
        safeExtras.addView(safeWidthRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(30f)))

        ratioLabel.visibility = View.GONE
        safeExtras.addView(ratioLabel, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(18f)))
        safeRatioRowW.addView(wLabel, LinearLayout.LayoutParams(dp(20f), dp(28f)))
        safeRatioRowW.addView(wDecBtn, LinearLayout.LayoutParams(dp(30f), dp(26f)))
        safeRatioRowW.addView(wValueLabel, LinearLayout.LayoutParams(dp(54f), dp(26f)).apply { marginStart = dp(4f); marginEnd = dp(4f) })
        safeRatioRowW.addView(wIncBtn, LinearLayout.LayoutParams(dp(30f), dp(26f)))
        safeExtras.addView(safeRatioRowW, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(30f)))
        safeRatioRowH.addView(hLabel, LinearLayout.LayoutParams(dp(20f), dp(28f)))
        safeRatioRowH.addView(hDecBtn, LinearLayout.LayoutParams(dp(30f), dp(26f)))
        safeRatioRowH.addView(hValueLabel, LinearLayout.LayoutParams(dp(54f), dp(26f)).apply { marginStart = dp(4f); marginEnd = dp(4f) })
        safeRatioRowH.addView(hIncBtn, LinearLayout.LayoutParams(dp(30f), dp(26f)))
        safeExtras.addView(safeRatioRowH, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(30f)))

        content.addView(safeExtras, wrapLp(top = dp(2f)))

        attachTap(widthDecBtn) { updateConfig(GuideConfigMath.stepSafeWidth(config, -1)) }
        attachTap(widthIncBtn) { updateConfig(GuideConfigMath.stepSafeWidth(config, +1)) }
        attachTap(wDecBtn) { updateConfig(GuideConfigMath.withCustomNum(config, (if (config.safeAreaAspectNum <= 0) 16 else config.safeAreaAspectNum) - 1)) }
        attachTap(wIncBtn) { updateConfig(GuideConfigMath.withCustomNum(config, (if (config.safeAreaAspectNum <= 0) 16 else config.safeAreaAspectNum) + 1)) }
        attachTap(hDecBtn) { updateConfig(GuideConfigMath.withCustomDen(config, (if (config.safeAreaAspectDen <= 0) 1 else config.safeAreaAspectDen) - 1)) }
        attachTap(hIncBtn) { updateConfig(GuideConfigMath.withCustomDen(config, (if (config.safeAreaAspectDen <= 0) 1 else config.safeAreaAspectDen) + 1)) }

        val pad = dp(14f)
        content.setPadding(pad, dp(12f), pad, dp(12f))
        scrollView.addView(content, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        card.addView(scrollView, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        addView(card, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))

        refreshLanguage()
        bind(config)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        val w = right - left
        val h = bottom - top
        if (w <= 0 || h <= 0) return
        val maxW = dp(640f)
        val maxH = dp(540f)
        val cw = if (w > maxW) maxW else w
        val ch = if (h > maxH) maxH else h
        val cx = (w - cw) / 2
        val cy = (h - ch) / 2
        card.measure(MeasureSpec.makeMeasureSpec(cw, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(ch, MeasureSpec.EXACTLY))
        card.layout(cx, cy, cx + cw, cy + ch)
    }

    private fun dp(v: Float): Int = (v * density).roundToInt()

    private fun sectionTitleLp(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(18f)).apply { topMargin = dp(8f); bottomMargin = dp(4f) }

    private fun wrapLp(top: Int = 0): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = top
        }

    private fun makeStepButton(text: String, idRes: Int): TextView =
        makeLabel(context, 13f, CmTheme.TEXT_PRIMARY, CmTheme.sansBold).apply {
            id = idRes
            this.text = text
            contentDescription = text
            gravity = Gravity.CENTER
            background = roundedBox(CmTheme.SURFACE, CmTheme.HAIRLINE, CmTheme.dp(context, 2.5f), CmTheme.dp(context, 0.75f))
            isClickable = true
        }

    private fun buildSection(
        ids: IntArray,
        keys: Array<String?>,
        literals: Array<String?>,
        extra: LinearLayout? = null,
        onClick: (Int) -> Unit,
    ): Section {
        val title = makeLabel(context, 10.5f, CmTheme.TEXT_SECONDARY, CmTheme.sansBold).apply {
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            letterSpacing = 0.06f
        }
        val flow = ChipFlowLayout(context, gapX = dp(6f), gapY = dp(6f), chipHeight = dp(28f))
        val chips = ArrayList<TextView>()
        for (i in keys.indices) {
            val idx = i
            val tv = makeLabel(context, 10f, CmTheme.TEXT_PRIMARY, CmTheme.sansMedium).apply {
                if (i < ids.size) id = ids[i]
                gravity = Gravity.CENTER
                setPadding(dp(10f), 0, dp(10f), 0)
                val lit = literals.getOrNull(i)
                val key = keys.getOrNull(i)
                text = lit ?: (if (key != null) L10n.string(context, key) else "")
                contentDescription = text
            }
            attachTap(tv) {
                if (!tv.isEnabled) return@attachTap
                onClick(idx)
            }
            chips.add(tv)
            flow.addView(tv)
        }
        return Section(title, flow, chips, extra)
    }

    // ---------------------------------------------------------------- 对外 API

    /** 同步面板选中状态与禁用/折叠（不触发回调）。 */
    fun bind(config: RenderConfig) {
        val sanitized = GuideConfigMath.sanitize(config)
        // A4 回传刚发出的配置 / 与当前编辑态一致时保留自定义编辑态；外部新配置则按预设/自定义自动判定。
        val preserveCustom = customMode && sanitized.safeAreaAspectNum > 0 &&
            (sanitized == lastEmitted || sanitized == this.config)
        if (!preserveCustom) {
            customMode = GuideConfigMath.safePresetIndex(sanitized) == GuideConfigMath.CUSTOM_INDEX
        }
        lastEmitted = null
        this.config = sanitized
        updateUi()
    }

    fun refreshLanguage() {
        titleLabel.text = L10n.string(context, "tool.guide.title")
        titleLabel.contentDescription = titleLabel.text
        doneButton.text = L10n.string(context, "tool.guide.done")
        doneButton.contentDescription = doneButton.text
        aspectTitle.text = L10n.string(context, "tool.guide.section.aspect")
        overlayTitle.text = L10n.string(context, "tool.guide.section.overlay")
        matteTitle.text = L10n.string(context, "tool.guide.section.matte")
        safeTitle.text = L10n.string(context, "tool.guide.section.safe_area")
        matteHint.text = L10n.string(context, "guide.matte.hint")
        safeWidthLabel.text = L10n.string(context, "guide.safe.width")
        ratioLabel.text = L10n.string(context, "guide.safe.ratio_wh")
        setChipText(aspectSection, 0, L10n.string(context, "tool.cfg.off"))
        setChipText(overlaySection, 0, L10n.string(context, "guide.thirds"))
        setChipText(overlaySection, 1, L10n.string(context, "guide.center_cross"))
        setChipText(overlaySection, 2, L10n.string(context, "guide.safe_area"))
        setChipText(matteSection, 0, L10n.string(context, "guide.matte.light"))
        setChipText(matteSection, 1, L10n.string(context, "guide.matte.medium"))
        setChipText(matteSection, 2, L10n.string(context, "guide.matte.deep"))
        setChipText(safeSection, 0, L10n.string(context, "guide.safe.follow"))
        setChipText(safeSection, 6, L10n.string(context, "guide.safe.custom"))
        updateUi()
    }

    private fun setChipText(section: Section, index: Int, text: String) {
        val tv = section.chips.getOrNull(index) ?: return
        tv.text = text
        tv.contentDescription = text
    }

    private fun updateConfig(next: RenderConfig) {
        val sanitized = GuideConfigMath.sanitize(next)
        if (sanitized == config) return
        config = sanitized
        lastEmitted = sanitized
        updateUi()
        listener?.onConfigChanged(config)
    }

    private fun chipStyle(tv: TextView, selected: Boolean) {
        styleTile(
            tv,
            if (selected) CmTheme.SURFACE_HIGHLIGHT else CmTheme.SURFACE,
            if (selected) CmTheme.TEXT_PRIMARY else CmTheme.HAIRLINE,
            if (selected) CmTheme.SELECTED_INK else CmTheme.TEXT_PRIMARY,
            2.5f,
            0.75f,
        )
    }

    private fun updateUi() {
        // 1 画幅参考
        for (i in aspectSection.chips.indices) {
            chipStyle(aspectSection.chips[i], config.frameGuideAspect == GuideConfigMath.GUIDE_ASPECTS[i])
        }

        // 2 叠加
        chipStyle(overlaySection.chips[0], config.ruleOfThirdsEnabled)
        chipStyle(overlaySection.chips[1], config.centerCrossEnabled)
        chipStyle(overlaySection.chips[2], config.safeAreaEnabled)

        // 3 遮罩浓度：画幅 NONE 时整组禁用置灰 alpha 0.40，不响应点击，值保留
        val aspectOff = config.frameGuideAspect == FrameGuideAspect.NONE
        val matteSel = when {
            kotlin.math.abs(config.frameMatteOpacity - RenderConfig.GUIDE_MATTE_LIGHT) < 0.01f -> 0
            kotlin.math.abs(config.frameMatteOpacity - RenderConfig.GUIDE_MATTE_MEDIUM) < 0.01f -> 1
            else -> 2
        }
        for (i in matteSection.chips.indices) {
            chipStyle(matteSection.chips[i], i == matteSel)
            matteSection.chips[i].alpha = if (aspectOff) 0.40f else 1f
            matteSection.chips[i].isEnabled = !aspectOff
        }
        matteSection.flow.alpha = if (aspectOff) 0.40f else 1f
        matteHint.alpha = if (aspectOff) 0.40f else 1f
        matteHint.isEnabled = !aspectOff

        // 4 安全框设置：safeAreaEnabled=false 时置灰但可见可配置（用户可先配置再开启叠加里的安全框开关）
        val presetIdx = GuideConfigMath.displayPresetIndex(config, customMode)
        for (i in safeSection.chips.indices) {
            chipStyle(safeSection.chips[i], i == presetIdx)
        }
        val safeAlpha = if (config.safeAreaEnabled) 1f else 0.65f
        safeSection.flow.alpha = safeAlpha
        safeExtras.alpha = safeAlpha
        val widthPct = GuideConfigMath.roundWidthPercent(config.safeAreaWidthPercent).roundToInt()
        widthValueLabel.text = "$widthPct%"
        widthValueLabel.contentDescription = "$widthPct%"
        val custom = presetIdx == GuideConfigMath.CUSTOM_INDEX
        ratioLabel.visibility = if (custom) View.VISIBLE else View.GONE
        safeRatioRowW.visibility = if (custom) View.VISIBLE else View.GONE
        safeRatioRowH.visibility = if (custom) View.VISIBLE else View.GONE
        if (custom) {
            val num = if (config.safeAreaAspectNum <= 0) 16 else config.safeAreaAspectNum
            val den = if (config.safeAreaAspectDen <= 0) 1 else config.safeAreaAspectDen
            wValueLabel.text = num.toString()
            wValueLabel.contentDescription = num.toString()
            hValueLabel.text = den.toString()
            hValueLabel.contentDescription = den.toString()
        }
        // 宽度步进到边界时禁用按钮
        widthDecBtn.isEnabled = widthPct > RenderConfig.SAFE_AREA_MIN_WIDTH_PERCENT.toInt()
        widthIncBtn.isEnabled = widthPct < RenderConfig.SAFE_AREA_MAX_WIDTH_PERCENT.toInt()
        widthDecBtn.alpha = if (widthDecBtn.isEnabled) 1f else 0.4f
        widthIncBtn.alpha = if (widthIncBtn.isEnabled) 1f else 0.4f
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (changedView === this && visibility == VISIBLE) {
            playOverlayEnter(card)
        }
    }
}
