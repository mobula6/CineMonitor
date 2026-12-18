package com.dsh.cinemonitor.ui

import com.dsh.cinemonitor.R

import android.content.Context
import android.text.TextUtils
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import kotlin.math.max

/** 迷你配置项数据。 */
data class MiniOption(val text: String, val selected: Boolean)

/**
 * 底栏监看工具长按迷你配置条（对齐 iPad `CMToolMiniConfigBar`，紧贴底栏上沿、锚定于被长按按钮上方）：
 * - 标题行（10sp 粗体青色）+ 选项行（主选项：峰值 4 色/单色底、斑马 4 档 IRE、直方图亮度/RGB、辅助线比例、变换、LUT）；
 * - 可选第二行切换芯片（敏感度、遮罩透明度、三分线/中心十字/安全框）。
 * 选中项青底黑字；切换项选中态青色描边/文字。
 */
class ToolMiniConfigBar @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : FrameLayout(context, attrs) {

    private val titleLabel = makeLabel(context, 10f, CmTheme.ASSIST_CYAN, CmTheme.sansBold).apply {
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
        background = roundedBox(CmTheme.SURFACE, CmTheme.ASSIST_CYAN, CmTheme.dp(context, 3f), CmTheme.dp(context, 1f))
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
            tv.setOnClickListener { onOption(idx) }
            tv.setOnTouchListener(pressFeedbackListener())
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
            tv.setOnClickListener { onExtra(idx) }
            tv.setOnTouchListener(pressFeedbackListener())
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

    private fun pressFeedbackListener() = OnTouchListener { v, ev ->
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> animateFeedback(v, true)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> animateFeedback(v, false)
        }
        false
    }

    private fun applyOptionStyle(tv: TextView, selected: Boolean, primary: Boolean) {
        if (primary) {
            styleTile(
                tv,
                if (selected) CmTheme.ASSIST_CYAN else CmTheme.CHROME_BG,
                if (selected) CmTheme.ASSIST_CYAN else CmTheme.HAIRLINE,
                if (selected) CmTheme.CANVAS_BLACK else CmTheme.TEXT_PRIMARY,
                2.5f,
            )
        } else {
            styleTile(
                tv,
                CmTheme.SURFACE_HIGHLIGHT,
                if (selected) CmTheme.ASSIST_CYAN else CmTheme.HAIRLINE,
                if (selected) CmTheme.ASSIST_CYAN else CmTheme.TEXT_SECONDARY,
                2.5f,
            )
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
        val W = width
        val H = height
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
