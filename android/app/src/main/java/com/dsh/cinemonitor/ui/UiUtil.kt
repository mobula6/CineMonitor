package com.dsh.cinemonitor.ui

import com.dsh.cinemonitor.protocol.sensitiveSlate
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.accessibility.AccessibilityEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.DrawableCompat
import com.dsh.cinemonitor.R
import com.dsh.cinemonitor.protocol.CameraLens
import com.dsh.cinemonitor.protocol.CameraLensKind
import com.dsh.cinemonitor.settings.AppLanguage
import java.util.Locale
import java.util.WeakHashMap
import kotlin.math.abs
import kotlin.math.roundToInt

/** 顶栏 5 个可调参数槽（对齐 iPad `CMTopParamSlot`）。 */
enum class TopParamSlot { FPS, SHUTTER, LENS, ISO, WB }

/** 底栏 8 项监看辅助（对齐 iPad `CMMonitorToolType`）。 */
enum class MonitorTool { PEAKING, ZEBRA, FALSE_COLOR, HISTOGRAM, WAVEFORM, FRAME_GUIDE, LUT, TRANSFORM }

/**
 * 专业摄影监看主题（对齐 iPad `CMTheme.h/.m`）：sRGB 硬编码色板 + 字体工厂 + 发丝线常量。
 * 所有颜色与 iPad 版逐通道一致，不随系统深浅色模式变化。
 */
object CmTheme {
    enum class Finish { HEADER, DOCK, RAIL, ACTIVE, PANEL }

    fun finish(kind: Finish, radius: Float = 0f, stroke: Int = 0, line: Int = HAIRLINE) =
        roundedBox(if (kind == Finish.ACTIVE) SURFACE_HIGHLIGHT else CHROME_BG,
            line, radius, stroke.toFloat())
    const val CANVAS_BLACK = 0xFF000000.toInt()
    const val CHROME_BG = 0xFF181818.toInt()
    const val SURFACE = 0xFF242424.toInt()
    const val SURFACE_HIGHLIGHT = 0xFF343434.toInt()
    const val HAIRLINE = 0xFF454545.toInt()
    const val TEXT_PRIMARY = 0xFFEEEEEE.toInt()
    const val TEXT_SECONDARY = 0xFFB8B8B8.toInt()
    const val TEXT_DISABLED = 0xFF818181.toInt()
    const val RECORD_RED = 0xFFFF495A.toInt()
    const val PARAM_AMBER = 0xFFFFB84D.toInt()
    const val SELECTED_INK = 0xFFFFFFFF.toInt()
    const val SAFE_GREEN = 0xFF53C479.toInt()
    const val WARN_ORANGE = 0xFFFF9A77.toInt()

    /** Scopes use neutral gray as the control strip at 86% opacity. */
    val OVERLAY_BG: Int = (CHROME_BG and 0x00FFFFFF) or (219 shl 24)

    fun dp(context: Context, v: Float): Float = v * context.resources.displayMetrics.density
    fun dp(context: Context, v: Int): Int = (v * context.resources.displayMetrics.density).roundToInt()
    fun sp(context: Context, v: Float): Float = v * context.resources.displayMetrics.scaledDensity

    val sans: Typeface = Typeface.create("sans-serif", Typeface.NORMAL)
    val sansMedium: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    val sansBold: Typeface = Typeface.create("sans-serif", Typeface.BOLD)
    val mono: Typeface = Typeface.MONOSPACE

    /** 等宽数字特性（等价 iOS monospacedDigitSystemFont，避免动态数字横向抖动）。 */
    fun tabular(tv: TextView): TextView {
        tv.fontFeatureSettings = "tnum"
        return tv
    }

    fun withAlpha(color: Int, alpha: Float): Int {
        val a = (Color.alpha(color) * alpha.coerceIn(0f, 1f)).roundToInt()
        return Color.argb(a, Color.red(color), Color.green(color), Color.blue(color))
    }
}

/** 圆角矩形背景（等价 iPad `cornerRadius + borderWidth`）。 */
fun roundedBox(fill: Int, stroke: Int = 0, radiusPx: Float = 0f, strokePx: Float = 0f): GradientDrawable {
    val g = GradientDrawable()
    g.shape = GradientDrawable.RECTANGLE
    g.cornerRadius = radiusPx
    g.setColor(fill)
    if (strokePx > 0f) g.setStroke(strokePx.roundToInt().coerceAtLeast(1), stroke)
    return g
}

/** 圆形/椭圆背景。 */
fun ovalBox(fill: Int, stroke: Int = 0, strokePx: Float = 0f): GradientDrawable {
    val g = GradientDrawable()
    g.shape = GradientDrawable.OVAL
    g.setColor(fill)
    if (strokePx > 0f) g.setStroke(strokePx.roundToInt().coerceAtLeast(1), stroke)
    return g
}

/** 加载并染色 CMVectorIcons 对齐矢量图标。 */
fun tintedIcon(context: Context, resId: Int, color: Int): Drawable {
    val d = ContextCompat.getDrawable(context, resId)?.mutate() ?: return ColorDrawable(Color.TRANSPARENT)
    DrawableCompat.setTint(d, color)
    return d
}

/**
 * 静默文本视图：抑制高频文本变化产生的 TYPE_WINDOW_CONTENT_CHANGED / TYPE_VIEW_TEXT_CHANGED 无障碍事件，
 * 避免实时监看时（码率/FPS/白平衡随相机回读每秒变化）uiautomator 因无法进入 idle 而 dump 失败。
 * 点击事件与节点文本内容（AccessibilityNodeInfo）不受影响。
 */
class QuietTextView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = android.R.attr.textViewStyle,
) : TextView(context, attrs, defStyleAttr) {
    override fun sendAccessibilityEventUnchecked(event: AccessibilityEvent) {
        val t = event.eventType
        if (t == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED || t == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED) return
        super.sendAccessibilityEventUnchecked(event)
    }
}

/** 创建统一风格的单行文本标签。 */
fun makeLabel(context: Context, sizeSp: Float, color: Int, typeface: Typeface = CmTheme.sans, bold: Boolean = false): QuietTextView =
    QuietTextView(context).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        setTextColor(color)
        this.typeface = typeface
        includeFontPadding = false
        if (bold) {
            this.typeface = CmTheme.sansBold
        }
        gravity = Gravity.CENTER_VERTICAL
        isSingleLine = true
    }

/** 创建圆角描边按钮文本样式（不改文本，仅背景/色）。 */
fun styleTile(tv: TextView, bg: Int, stroke: Int, textColor: Int, radiusDp: Float = 3f, strokeDp: Float = 0.75f) {
    val ctx = tv.context
    tv.background = roundedBox(bg, stroke, CmTheme.dp(ctx, radiusDp), CmTheme.dp(ctx, strokeDp))
    tv.setTextColor(textColor)
}

/**
 * 统一按压反馈（契约 §2.5 / P1-8；对齐 iPad `animatePressFeedbackOnView:pressed:` / `animateReleaseFeedbackOnView:`）：
 * - 按下：90ms ease-out，scale 0.94 / alpha 0.88，按住保持；
 * - 松开/取消：180ms，scale/alpha 回 1.0，OvershootInterpolator(1.1f) 回弹。
 * 自绘拖动 View 可直接调用 `animatePressFeedback(view, true/false)`。
 */
fun animatePressFeedback(view: View, pressed: Boolean) {
    val anim = view.animate()
    anim.cancel()
    if (pressed) {
        anim.scaleX(CmMotion.PRESS_IN_SCALE)
            .scaleY(CmMotion.PRESS_IN_SCALE)
            .alpha(CmMotion.PRESS_IN_ALPHA)
            .setDuration(CmMotion.MOTION_PRESS_IN_MS)
            .setInterpolator(CmMotion.pressInInterpolator())
            .start()
    } else {
        anim.scaleX(1f)
            .scaleY(1f)
            .alpha(1f)
            .setDuration(CmMotion.MOTION_PRESS_OUT_MS)
            .setInterpolator(CmMotion.pressOutInterpolator())
            .start()
    }
}

/** 旧接口兼容（原 60ms 实现升级为统一 90/180ms token）；等价 [animatePressFeedback]。 */
fun animateFeedback(view: View, pressed: Boolean) = animatePressFeedback(view, pressed)

/** 最近安装的触摸监听器表（仅主线程访问；用于 API < 31 时链式保留自身旧 listener）。 */
private val installedTouchListeners = WeakHashMap<View, View.OnTouchListener>()

private fun previousTouchListener(view: View): View.OnTouchListener? {
    val tagged = view.getTag(R.id.tag_prev_touch_listener) as? View.OnTouchListener
    if (tagged != null) return tagged
    return installedTouchListeners[view]
}

/**
 * 为已有点击/触摸逻辑的控件挂载按压态，不设置 OnClickListener、不覆盖自定义 onTouchEvent。
 * 链式保留旧 OnTouchListener（存于 `view.tag(R.id.tag_prev_touch_listener)`）：
 * 先调用旧 listener，若返回 true 则不覆盖（直接返回 true）；否则更新按压态并返回 false，让点击继续。
 */
fun attachPressFeedback(view: View) {
    val prev = previousTouchListener(view)
    val listener = View.OnTouchListener { v, ev ->
        if (prev?.onTouch(v, ev) == true) return@OnTouchListener true
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> animatePressFeedback(v, true)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> animatePressFeedback(v, false)
        }
        false
    }
    view.setTag(R.id.tag_prev_touch_listener, prev)
    installedTouchListeners[view] = listener
    view.setOnTouchListener(listener)
}

/** 普通点击 + 统一按压反馈（链式保留旧 OnTouchListener）。 */
fun attachTap(view: View, onTap: () -> Unit) {
    view.isClickable = true
    view.setOnClickListener { onTap() }
    attachPressFeedback(view)
}

/**
 * 短按开关 + 长按（默认 0.35s，等价 iPad `UILongPressGestureRecognizer minimumPressDuration`）：
 * 长按触发后松手不再触发短按；滑动超过 touchSlop 取消；统一 90/180ms 按压反馈并链式保留旧 OnTouchListener。
 */
fun attachTapAndHold(
    view: View,
    holdMs: Long = 350L,
    onTap: () -> Unit,
    onHold: (() -> Unit)? = null,
) {
    val handler = Handler(Looper.getMainLooper())
    val slop = ViewConfiguration.get(view.context).scaledTouchSlop.toFloat()
    var downX = 0f
    var downY = 0f
    var active = false
    var longFired = false
    val holdRunnable = Runnable {
        if (active && !longFired && onHold != null) {
            longFired = true
            onHold.invoke()
        }
    }
    view.isClickable = true
    val prev = previousTouchListener(view)
    val listener = View.OnTouchListener { v, ev ->
        if (prev?.onTouch(v, ev) == true) return@OnTouchListener true
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                active = true
                longFired = false
                downX = ev.x
                downY = ev.y
                animatePressFeedback(v, true)
                handler.removeCallbacks(holdRunnable)
                handler.postDelayed(holdRunnable, holdMs)
                true
            }
            MotionEvent.ACTION_MOVE -> {
                if (active && !longFired && (abs(ev.x - downX) > slop || abs(ev.y - downY) > slop)) {
                    active = false
                    handler.removeCallbacks(holdRunnable)
                    animatePressFeedback(v, false)
                }
                true
            }
            MotionEvent.ACTION_UP -> {
                handler.removeCallbacks(holdRunnable)
                val tap = active && !longFired
                active = false
                animatePressFeedback(v, false)
                if (tap) onTap.invoke()
                true
            }
            MotionEvent.ACTION_CANCEL -> {
                handler.removeCallbacks(holdRunnable)
                active = false
                animatePressFeedback(v, false)
                true
            }
            else -> true
        }
    }
    view.setTag(R.id.tag_prev_touch_listener, prev)
    installedTouchListeners[view] = listener
    view.setOnTouchListener(listener)
}

/** 仅在文本变化时 setText，降低 50Hz render 下的无效重排。 */
fun TextView.setTextIfChanged(text: CharSequence) {
    val cur = this.text
    if (cur != null && cur.toString() == text.toString()) return
    setText(text)
}

/**
 * 图标 + 文本可点击按钮（顶栏连接/设置、底栏纯净/控制轨、诊断头部按钮等共用）。
 * 子 ImageView/TextView 不拦截触摸；父容器承担 id / clickable / contentDescription，便于 uiautomator 定位。
 */
class IconTextButton @JvmOverloads constructor(
    context: Context,
    private val vertical: Boolean = false,
) : LinearLayout(context) {

    val iconView: ImageView = ImageView(context)
    val labelView: TextView = TextView(context)

    init {
        orientation = if (vertical) VERTICAL else HORIZONTAL
        gravity = Gravity.CENTER
        isClickable = true
        isFocusable = true
        addView(iconView, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        addView(labelView, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        labelView.includeFontPadding = false
        labelView.isSingleLine = true
    }

    fun setIcon(resId: Int, sizeDp: Float, color: Int) {
        val px = CmTheme.dp(context, sizeDp).roundToInt()
        iconView.setImageDrawable(tintedIcon(context, resId, color))
        val lp = iconView.layoutParams
        lp.width = px
        lp.height = px
        iconView.layoutParams = lp
        iconView.visibility = VISIBLE
    }

    fun hideIcon() {
        iconView.visibility = GONE
    }

    fun applyStyle(
        text: String,
        textSizeSp: Float,
        textColor: Int,
        bg: Int,
        stroke: Int,
        radiusDp: Float = 3f,
        strokeDp: Float = 0.75f,
        iconRes: Int? = null,
        iconSizeDp: Float = 14f,
        iconColor: Int = textColor,
        gapDp: Float = 3f,
    ) {
        labelView.text = text
        labelView.setTextSize(TypedValue.COMPLEX_UNIT_SP, textSizeSp)
        labelView.setTextColor(textColor)
        labelView.typeface = CmTheme.sansBold
        labelView.gravity = Gravity.CENTER
        labelView.setPadding(0, 0, 0, 0)
        (labelView.layoutParams as LayoutParams).apply {
            marginStart = CmTheme.dp(context, 0f).roundToInt()
        }
        if (iconRes != null) {
            iconView.visibility = VISIBLE
            setIcon(iconRes, iconSizeDp, iconColor)
            (labelView.layoutParams as LayoutParams).marginStart = CmTheme.dp(context, gapDp).roundToInt()
        } else {
            iconView.visibility = GONE
            (labelView.layoutParams as LayoutParams).marginStart = 0
        }
        background = roundedBox(bg, stroke, CmTheme.dp(context, radiusDp), CmTheme.dp(context, strokeDp))
        contentDescription = text
    }
}

/** 镜头命名（对齐 iPad `CMCameraLens.displayName / displayLabel / formattedZoomBadge`，Android CameraLens 无对应派生属性）。 */
object LensNaming {
    fun zoomBadge(z: Float): String {
        val v = if (z > 0f) z else 1f
        return if (abs(v - v.roundToInt()) < 0.05f) "${v.roundToInt()}x" else String.format(Locale.US, "%.1fx", v)
    }

    /** 顶栏/徽标短标签：前置 / 13mm / 26mm / 1x / AUTO。 */
    fun shortLabel(context: Context, lens: CameraLens): String = when {
        lens.isFront -> L10n.string(context, "lens.front")
        lens.isAutoLens -> "AUTO"
        lens.focalLengthMm > 0 -> "${lens.focalLengthMm}mm"
        lens.opticalZoomFactor > 0f -> zoomBadge(lens.opticalZoomFactor)
        else -> lens.cameraId.ifEmpty { "--" }
    }

    /** 镜头选择芯片长名称：超广角 0.5x (13mm) / 广角主摄 1x (26mm) / 长焦 2x / 前置摄像头。 */
    fun displayName(context: Context, lens: CameraLens): String {
        val badge = zoomBadge(if (lens.opticalZoomFactor > 0f) lens.opticalZoomFactor else lens.minZoomFactor)
        val mm = if (lens.focalLengthMm > 0) " (${lens.focalLengthMm}mm)" else ""
        return when (lens.lensKind) {
            CameraLensKind.ULTRA_WIDE -> "${L10n.string(context, "lens.ultra_wide")} $badge$mm"
            CameraLensKind.WIDE_MAIN -> "${L10n.string(context, "lens.wide")} $badge$mm"
            CameraLensKind.TELEPHOTO -> "${L10n.string(context, "lens.tele")} $badge$mm"
            CameraLensKind.FRONT -> "${L10n.string(context, "lens.front_camera")}$mm"
            CameraLensKind.AUTO -> L10n.string(context, "x.lens_auto_name")
            else -> lens.cameraId.ifEmpty { L10n.string(context, "x.lens_generic") }
        }
    }
}

/** 语言辅助（UI 内部）：AppLanguage → 显示名。 */
fun AppLanguage.displayName(context: Context): String =
    if (this == AppLanguage.EN) L10n.string(context, "settings.lang_en") else L10n.string(context, "settings.lang_zh")

/** 等宽横向按钮行（预设档位 / 迷你配置项 / 变焦快切共用），按自身被测量尺寸均分。 */
class RowLayout @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : ViewGroup(context, attrs) {
    var gapPx: Int = 0

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = MeasureSpec.getSize(heightMeasureSpec)
        setMeasuredDimension(w, h)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val w = r - l
        val h = b - t
        val visible = ArrayList<View>(childCount)
        for (i in 0 until childCount) {
            val c = getChildAt(i)
            if (c.visibility != GONE) visible.add(c)
        }
        val n = visible.size
        if (n == 0) return
        val totalGap = gapPx * (n - 1)
        val bw = maxOf(0, (w - totalGap) / n)
        var x = 0
        for (i in 0 until n) {
            val c = visible[i]
            val cw = if (i == n - 1) maxOf(0, w - x) else bw
            c.measure(
                MeasureSpec.makeMeasureSpec(cw, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY),
            )
            c.layout(x, 0, x + cw, h)
            x += cw + gapPx
        }
    }
}

/** 在父容器中按左上角 + 宽高（px）摆放子 View（FrameLayout 语义，不触发子 View 自身 LayoutParams 重建）。 */
fun ViewGroup.placePx(child: View, x: Int, y: Int, w: Int, h: Int, topBarBelow: Boolean = false) {
    val lp = child.layoutParams ?: ViewGroup.LayoutParams(w, h)
    if (lp.width != w || lp.height != h) {
        lp.width = w
        lp.height = h
    }
    val mlp = lp as? android.widget.FrameLayout.LayoutParams
    if (mlp != null) {
        mlp.gravity = Gravity.TOP or Gravity.LEFT
        mlp.leftMargin = x
        mlp.topMargin = y
        mlp.rightMargin = 0
        mlp.bottomMargin = 0
        child.layoutParams = mlp
    } else {
        child.layoutParams = lp
    }
}


// User-defined slates are advertised over Bonjour. Avoid repeating credentials in the HUD.

internal fun com.dsh.cinemonitor.protocol.DiscoveredCamera.safeDisplay() =
    if (sensitiveSlate.containsMatchIn(displayName)) copy(displayName = modelName ?: host, slateName = null) else this
