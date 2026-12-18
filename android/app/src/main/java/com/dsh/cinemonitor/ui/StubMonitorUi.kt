package com.dsh.cinemonitor.ui

import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.view.MotionEvent
import android.view.View
import android.widget.Toast
import com.dsh.cinemonitor.protocol.PreviewProfile
import com.dsh.cinemonitor.settings.AppLanguage

/**
 * 界面层占位实现（脚手架阶段的真实可启动首页）。
 * - 纯 Canvas 自绘的深色监看风格占位页：显示版本、会话状态、native 引擎版本；
 * - 点按屏幕任意处 → 发送 [UiAction.SetLanguage] 在 简体中文 / English 之间实时切换（验证本地化与状态回流链路）；
 * - 不创建 SurfaceView、不显示视频；界面工程师用真实 [MonitorUi] 实现替换 [UiModule.create] 返回值。
 */
class StubMonitorUi(
    private val activity: Activity,
    private val listener: MonitorUi.Listener,
) : MonitorUi {

    private val homeView = ScaffoldHomeView(activity) {
        val current = state.settings.language
        listener.onUiAction(
            UiAction.SetLanguage(if (current == AppLanguage.ZH_HANS) AppLanguage.EN else AppLanguage.ZH_HANS)
        )
    }

    @Volatile
    private var state: MonitorUiState = MonitorUiState()

    override fun attach() {
        activity.setContentView(homeView)
        homeView.render(state)
    }

    override fun render(state: MonitorUiState) {
        this.state = state
        homeView.render(state)
    }

    override fun showToast(message: String, isError: Boolean) {
        Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
    }

    override fun showPinPrompt(host: String, port: Int, deviceName: String?, errorMessage: String?) {
        showToast("PIN required: $host:$port ${errorMessage ?: ""}".trim(), isError = errorMessage != null)
    }

    override fun notifyPinAuthFailed(message: String?) {
        showToast(message ?: "PIN 认证失败", isError = true)
    }

    override fun notifyConnectionFailed(reason: String, host: String, port: Int, deviceName: String?) {
        showToast("$reason ($host:$port)", isError = true)
    }

    override fun notifyParameterWriteFailed(reason: String) {
        showToast(reason, isError = true)
    }

    override fun notifyPreviewSwitchCompleted(profile: PreviewProfile, success: Boolean, reason: String?) {
        if (!success && reason != null) showToast(reason, isError = true)
    }

    override fun updateHistogram(bins: IntArray) = Unit

    override fun updateWaveform(grid: IntArray) = Unit

    override fun release() = Unit
}

/** 脚手架占位首页：Canvas 自绘，无 XML 依赖。 */
private class ScaffoldHomeView(
    context: Context,
    private val onTap: () -> Unit,
) : View(context) {

    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.NORMAL)
    }
    private var state = MonitorUiState()

    private val cBg = Color.parseColor("#0D0E10")
    private val cCanvas = Color.parseColor("#000000")
    private val cSurface = Color.parseColor("#16181C")
    private val cHairline = Color.parseColor("#262930")
    private val cText = Color.parseColor("#F2F4F7")
    private val cSecondary = Color.parseColor("#8A909E")
    private val cDisabled = Color.parseColor("#4A4F59")
    private val cRed = Color.parseColor("#E52521")
    private val cAmber = Color.parseColor("#F5B800")
    private val cCyan = Color.parseColor("#29C7FF")

    fun render(s: MonitorUiState) {
        state = s
        invalidate()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        return when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> true
            MotionEvent.ACTION_UP -> {
                onTap()
                true
            }
            else -> super.onTouchEvent(event)
        }
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val zh = state.settings.language == AppLanguage.ZH_HANS
        val s = state

        canvas.drawColor(cCanvas)
        // 顶部 28dp 状态条
        paint.style = Paint.Style.FILL
        paint.color = cBg
        canvas.drawRect(0f, 0f, w, 28f * density, paint)
        paint.color = cHairline
        canvas.drawRect(0f, 28f * density - 1f, w, 28f * density, paint)

        // 顶栏左：品牌 + 骨架标记
        paint.color = cText
        paint.textSize = 11f * density
        paint.typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        paint.textAlign = Paint.Align.LEFT
        canvas.drawText("CINEMONITOR", 14f * density, 19f * density, paint)
        paint.color = cAmber
        paint.textAlign = Paint.Align.RIGHT
        paint.typeface = Typeface.create(Typeface.MONOSPACE, Typeface.NORMAL)
        canvas.drawText("ANDROID v${s.appVersionName.ifBlank { "0.1.0" }} · SCAFFOLD", w - 14f * density, 19f * density, paint)

        // 中央卡片
        val cardW = (w * 0.74f).coerceAtMost(760f * density)
        val cardH = (h * 0.62f).coerceAtLeast(220f * density)
        val left = (w - cardW) / 2f
        val top = 28f * density + (h - 28f * density - cardH) / 2f
        paint.color = cSurface
        canvas.drawRoundRect(left, top, left + cardW, top + cardH, 10f * density, 10f * density, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1f * density
        paint.color = cHairline
        canvas.drawRoundRect(left, top, left + cardW, top + cardH, 10f * density, 10f * density, paint)
        paint.style = Paint.Style.FILL

        // REC 红点 + 标题
        val cx = w / 2f
        var y = top + 54f * density
        paint.color = cRed
        canvas.drawCircle(cx - 132f * density, y - 18f * density, 6f * density, paint)
        paint.color = cText
        paint.textAlign = Paint.Align.CENTER
        paint.typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        paint.textSize = 40f * density
        canvas.drawText("CineMonitor", cx, y, paint)

        // 琥珀分隔线
        y += 16f * density
        paint.color = cAmber
        canvas.drawRect(cx - 28f * density, y, cx + 28f * density, y + 3f * density, paint)

        // 主文案
        paint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        paint.textSize = 20f * density
        paint.color = cText
        y += 44f * density
        canvas.drawText(if (zh) "工程骨架已就绪" else "Scaffold Ready", cx, y, paint)

        paint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
        paint.textSize = 13f * density
        paint.color = cSecondary
        y += 28f * density
        canvas.drawText(
            if (zh) "待接入模块：协议 · 媒体 · 渲染 · 界面"
            else "Modules pending: Protocol · Media · Render · UI",
            cx, y, paint,
        )

        // 模块状态胶囊行
        val chips = listOf("PROTOCOL", "MEDIA", "RENDER", "UI")
        val chipW = 96f * density
        val gap = 8f * density
        val totalW = chips.size * chipW + (chips.size - 1) * gap
        var x = cx - totalW / 2f
        y += 26f * density
        val chipH = 24f * density
        paint.textSize = 10f * density
        paint.typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        for (chip in chips) {
            paint.style = Paint.Style.FILL
            paint.color = cBg
            canvas.drawRoundRect(x, y, x + chipW, y + chipH, 4f * density, 4f * density, paint)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 1f * density
            paint.color = cCyan
            canvas.drawRoundRect(x, y, x + chipW, y + chipH, 4f * density, 4f * density, paint)
            paint.style = Paint.Style.FILL
            paint.color = cCyan
            paint.textAlign = Paint.Align.CENTER
            canvas.drawText(chip, x + chipW / 2f, y + 16f * density, paint)
            x += chipW + gap
        }

        // 状态行
        y += chipH + 34f * density
        paint.typeface = Typeface.create(Typeface.MONOSPACE, Typeface.NORMAL)
        paint.textSize = 12f * density
        paint.color = cSecondary
        canvas.drawText(
            "SESSION ${s.sessionState.name}   ·   NATIVE ${s.nativeEngineVersion}   ·   LANG ${if (zh) "ZH-HANS" else "EN"}",
            cx, y, paint,
        )

        // 提示行
        y += 32f * density
        paint.textSize = 13f * density
        paint.color = cAmber
        canvas.drawText(
            if (zh) "点按屏幕切换语言  ·  Tap to switch language"
            else "Tap anywhere to switch language  ·  点按屏幕切换语言",
            cx, y, paint,
        )

        // 底栏
        paint.color = cHairline
        canvas.drawRect(0f, h - 44f * density, w, h - 44f * density + 1f * density, paint)
        paint.style = Paint.Style.FILL
        paint.color = cBg
        canvas.drawRect(0f, h - 44f * density + 1f * density, w, h, paint)
        paint.color = cDisabled
        paint.textSize = 10f * density
        paint.textAlign = Paint.Align.CENTER
        paint.typeface = Typeface.create(Typeface.MONOSPACE, Typeface.NORMAL)
        canvas.drawText(
            if (zh) "CineMonitor Android 0.1.0 · 原生监看与远程控制（iPad 版 v0.4.4 对齐工程）"
            else "CineMonitor Android 0.1.0 · Native monitor & remote control (parity with iPad v0.4.4)",
            cx, h - 18f * density, paint,
        )
    }
}
