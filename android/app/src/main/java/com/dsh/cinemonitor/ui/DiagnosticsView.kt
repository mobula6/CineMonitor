package com.dsh.cinemonitor.ui
import kotlin.math.min

import com.dsh.cinemonitor.R

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Typeface
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ScrollView
import android.widget.TextView
import com.dsh.cinemonitor.diag.DiagnosticSnapshot
import com.dsh.cinemonitor.ui.MonitorUiState
import java.io.File
import java.util.Locale
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Android 进程资源采样（诊断中心兜底）：`/proc/self/statm` 读取 RSS、`/proc/self/stat` 差分读取进程 CPU%。
 * App 层 DiagnosticLoggerImpl 未提供 CPU%/RSS 时由界面层兜底显示（不伪造数据，读取失败返回 0）。
 */
object ProcStats {
    private var lastTicks = -1L
    private var lastWallMs = 0L
    private val pageSize: Long by lazy {
        try {
            android.system.Os.sysconf(android.system.OsConstants._SC_PAGESIZE).toLong()
        } catch (_: Throwable) {
            4096L
        }
    }

    fun rssMb(): Double = try {
        val parts = File("/proc/self/statm").readText().trim().split(Regex("\\s+"))
        val residentPages = parts.getOrNull(1)?.toLongOrNull() ?: 0L
        residentPages * pageSize / (1024.0 * 1024.0)
    } catch (_: Throwable) {
        0.0
    }

    fun uptimeSeconds(): Long = SystemClock.elapsedRealtime() / 1000L

    /** 返回自上次调用以来的平均进程 CPU%（多核合计，100% = 单核满载）。 */
    fun cpuPercent(): Double {
        try {
            val stat = File("/proc/self/stat").readText()
            val rparen = stat.lastIndexOf(')')
            if (rparen < 0) return 0.0
            val fields = stat.substring(rparen + 2).trim().split(Regex("\\s+"))
            // fields[0] = state; utime = fields[11], stime = fields[12]
            val utime = fields.getOrNull(11)?.toLongOrNull() ?: return 0.0
            val stime = fields.getOrNull(12)?.toLongOrNull() ?: return 0.0
            val ticks = utime + stime
            val now = SystemClock.elapsedRealtime()
            var result = 0.0
            if (lastTicks >= 0 && now > lastWallMs) {
                val deltaTicks = ticks - lastTicks
                val deltaSec = (now - lastWallMs) / 1000.0
                val clkTck = try {
                    android.system.Os.sysconf(android.system.OsConstants._SC_CLK_TCK).toDouble()
                } catch (_: Throwable) {
                    100.0
                }
                result = (deltaTicks / clkTck) / deltaSec * 100.0
            }
            lastTicks = ticks
            lastWallMs = now
            return result.coerceIn(0.0, 100.0 * Runtime.getRuntime().availableProcessors())
        } catch (_: Throwable) {
            return 0.0
        }
    }

}

/**
 * 诊断中心页面（对齐 iPad `CMDiagnosticsViewController`，全屏覆盖层）：
 * - 头部 56dp：标题 + 复制报告(琥珀)/导出分享(青)/清空日志(次级)/关闭(主白)；
 * - 实时运行摘要（`state.diagnosticSnapshot` 全链路分桶统计 + 设备/系统资源 CPU/RSS/运行时长）；
 * - 有界运行日志（最多 500 条，已由诊断层脱敏，来自 `state.diagnosticLogLines`）；
 * - 打开期间每秒回调 [onTick] 触发 `RefreshDiagnostics`，并在复制成功后就地显示绿色提示条。
 */
class DiagnosticsView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : FrameLayout(context, attrs) {

    var onCopy: (() -> Unit)? = null
    var onExport: (() -> Unit)? = null
    var onClear: (() -> Unit)? = null
    var onClose: (() -> Unit)? = null
    var onTick: (() -> Unit)? = null

    private val density = resources.displayMetrics.density
    private val handler = Handler(Looper.getMainLooper())
    private var tickerRunning = false
    private val ticker: Runnable = Runnable {
        if (!tickerRunning) return@Runnable
        onTick?.invoke()
        handler.postDelayed(this@DiagnosticsView.ticker, 1000L)
    }

    private val headerBar = View(context).apply { setBackgroundColor(CmTheme.SURFACE) }
    private val titleLabel = makeLabel(context, 13f, CmTheme.TEXT_PRIMARY, CmTheme.sansBold).apply {
        id = R.id.diag_title
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
    }
    private val copyButton = makeLabel(context, 11f, CmTheme.TEXT_PRIMARY, CmTheme.sansMedium).apply {
        id = R.id.diag_copy_btn
        gravity = Gravity.CENTER
        CmTheme.tabular(this)
    }
    private val exportButton = makeLabel(context, 11f, CmTheme.SELECTED_INK, CmTheme.sansMedium).apply {
        id = R.id.diag_export_btn
        gravity = Gravity.CENTER
        CmTheme.tabular(this)
    }
    private val clearButton = makeLabel(context, 11f, CmTheme.TEXT_SECONDARY, CmTheme.sansMedium).apply {
        id = R.id.diag_clear_btn
        gravity = Gravity.CENTER
        CmTheme.tabular(this)
    }
    private val closeButton = makeLabel(context, 11f, CmTheme.TEXT_PRIMARY, CmTheme.sansMedium).apply {
        id = R.id.diag_close_btn
        gravity = Gravity.CENTER
        CmTheme.tabular(this)
    }
    private val headerDivider = View(context).apply { setBackgroundColor(CmTheme.HAIRLINE) }
    private val summaryLabel = makeLabel(context, 10f, CmTheme.TEXT_SECONDARY, CmTheme.sansBold).apply {
        id = R.id.diag_summary_label
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
        letterSpacing = 0.05f
    }
    private val summaryScroll = ScrollView(context).apply {
        background = roundedBox(CmTheme.CANVAS_BLACK, CmTheme.HAIRLINE, CmTheme.dp(context, 3f), CmTheme.dp(context, 0.5f))
        isVerticalScrollBarEnabled = true
    }
    private val summaryText = QuietTextView(context).apply {
        id = R.id.diag_summary_text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        setTextColor(CmTheme.TEXT_PRIMARY)
        typeface = Typeface.MONOSPACE
        includeFontPadding = false
        setLineSpacing(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 3f, resources.displayMetrics), 1f)
        setTextIsSelectable(true)
    }
    private val logsLabel = makeLabel(context, 10f, CmTheme.TEXT_SECONDARY, CmTheme.sansBold).apply {
        id = R.id.diag_logs_label
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
        letterSpacing = 0.05f
    }
    private val logsScroll = ScrollView(context).apply {
        background = roundedBox(CmTheme.CANVAS_BLACK, CmTheme.HAIRLINE, CmTheme.dp(context, 3f), CmTheme.dp(context, 0.5f))
        isVerticalScrollBarEnabled = true
    }
    private val logsText = QuietTextView(context).apply {
        id = R.id.diag_logs_text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        setTextColor(CmTheme.TEXT_SECONDARY)
        typeface = Typeface.MONOSPACE
        includeFontPadding = false
        setLineSpacing(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 2f, resources.displayMetrics), 1f)
        setTextIsSelectable(true)
    }
    private val toastLabel = makeLabel(context, 11f, CmTheme.TEXT_PRIMARY, CmTheme.sansBold).apply {
        id = R.id.diag_toast
        gravity = Gravity.CENTER
        background = roundedBox(CmTheme.SURFACE_HIGHLIGHT, radiusPx = CmTheme.dp(context, 3f))
        visibility = GONE
        elevation = CmTheme.dp(context, 6f)
    }
    private var toastHide: Runnable? = null
    private var toastFade: ValueAnimator? = null
    private var lastSummary: String? = null
    private var lastLogs: String? = null

    init {
        setBackgroundColor(CmTheme.CHROME_BG)
        isClickable = true
        setOnClickListener { }
        addView(headerBar); addView(titleLabel); addView(copyButton); addView(exportButton); addView(clearButton); addView(closeButton)
        addView(headerDivider)
        addView(summaryLabel)
        summaryScroll.addView(summaryText, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(summaryScroll)
        addView(logsLabel)
        logsScroll.addView(logsText, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(logsScroll)
        addView(toastLabel)

        styleHeaderButton(copyButton)
        styleHeaderButton(exportButton)
        styleHeaderButton(clearButton)
        styleHeaderButton(closeButton)
        attachTap(copyButton) { onCopy?.invoke() }
        attachTap(exportButton) { onExport?.invoke() }
        attachTap(clearButton) { onClear?.invoke() }
        attachTap(closeButton) { onClose?.invoke() }

        refreshLanguage()
    }

    private fun styleHeaderButton(tv: TextView) {
        tv.background = roundedBox(CmTheme.CHROME_BG, CmTheme.HAIRLINE, CmTheme.dp(context, 3f), CmTheme.dp(context, 0.5f))
    }

    fun refreshLanguage() {
        titleLabel.text = L10n.string(context, "diag.title")
        copyButton.text = L10n.string(context, "diag.copy")
        exportButton.text = L10n.string(context, "diag.export")
        clearButton.text = L10n.string(context, "diag.clear")
        closeButton.text = L10n.string(context, "diag.close")
        summaryLabel.text = L10n.string(context, "diag.section_summary")
        logsLabel.text = L10n.string(context, "diag.section_logs")
        if (toastLabel.visibility == View.VISIBLE) toastLabel.text = L10n.string(context, "toast.report_copied")
    }

    fun onShown() {
        lastSummaryAt = 0L
        tickerRunning = true
        handler.removeCallbacks(ticker)
        handler.postDelayed(ticker, 1000L)
    }

    fun onHidden() {
        tickerRunning = false
        handler.removeCallbacks(ticker)
        toastHide?.let { handler.removeCallbacks(it) }
        toastHide = null
        toastFade?.cancel()
        toastLabel.visibility = GONE
    }

    override fun onDetachedFromWindow() {
        onHidden()
        super.onDetachedFromWindow()
    }

    fun showToast(message: String, isError: Boolean) {
        toastLabel.text = message
        toastLabel.background = roundedBox(if (isError) CmTheme.RECORD_RED else CmTheme.SURFACE_HIGHLIGHT, radiusPx = CmTheme.dp(context, 3f))
        toastLabel.setTextColor(if (isError) CmTheme.TEXT_PRIMARY else CmTheme.TEXT_PRIMARY)
        toastLabel.alpha = 1f
        toastLabel.visibility = View.VISIBLE
        toastHide?.let { handler.removeCallbacks(it) }
        toastFade?.cancel()
        val hide = Runnable {
            toastFade = ValueAnimator.ofFloat(1f, 0f).apply {
                duration = 250
                addUpdateListener { toastLabel.alpha = it.animatedValue as Float }
                addListener(object : android.animation.AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: android.animation.Animator) {
                        toastLabel.visibility = View.GONE
                    }
                })
                start()
            }
        }
        toastHide = hide
        handler.postDelayed(hide, 1800L)
    }

    private var lastSummaryAt = 0L
    private var lastSummaryLang: com.dsh.cinemonitor.settings.AppLanguage? = null

    fun bind(state: MonitorUiState) {
        val now = SystemClock.uptimeMillis()
        val lang = L10n.currentLanguage()
        val lines = state.diagnosticLogLines
        val logText = if (lines.isEmpty()) "--" else lines.joinToString("\n")
        val logsChanged = logText != lastLogs
        if (logsChanged) {
            lastLogs = logText
            val sy = logsScroll.scrollY
            logsText.text = logText
            logsScroll.post { logsScroll.scrollTo(0, sy) }
        }
        val langChanged = lastSummaryLang != lang
        // 摘要（含每秒变化的运行时长/CPU/RSS）至多每 2.5s 刷新一次，避免 1Hz 文本抖动导致 uiautomator 无法进入 idle
        if (lastSummaryAt == 0L || logsChanged || langChanged || now - lastSummaryAt >= 2500L) {
            lastSummaryAt = now
            lastSummaryLang = lang
            val snapshotText = buildSummary(state)
            if (snapshotText != lastSummary) {
                lastSummary = snapshotText
                val sy = summaryScroll.scrollY
                summaryText.text = snapshotText
                summaryScroll.post { summaryScroll.scrollTo(0, sy) }
            }
        }
    }

    private fun buildSummary(state: MonitorUiState): String {
        val s: DiagnosticSnapshot = state.diagnosticSnapshot
        val zh = L10n.currentLanguage() == com.dsh.cinemonitor.settings.AppLanguage.ZH_HANS
        val rss = if (s.rssMb > 0.001) s.rssMb else ProcStats.rssMb()
        val cpu = if (s.cpuPercent > 0.001) s.cpuPercent else ProcStats.cpuPercent()
        val uptime = if (s.uptimeSeconds > 0) s.uptimeSeconds else ProcStats.uptimeSeconds()
        val ver = state.appVersionName.ifBlank { "--" }
        val model = "${Build.MANUFACTURER} ${Build.MODEL}".trim()
        val codecPath = s.codecPath.ifBlank { "--" }
        val camera = s.cameraName.ifBlank { "--" }
        val host = s.cameraHost.ifBlank { "--" }
        val sb = StringBuilder()
        if (zh) {
            sb.appendLine("=== CineMonitor 诊断报告 ===")
            sb.appendLine("${L10n.string(context, "x.diag_app_version")}：v$ver (Android ${Build.VERSION.RELEASE} · API ${Build.VERSION.SDK_INT})")
            sb.appendLine("${L10n.string(context, "x.diag_device")}：${model.ifBlank { "Android" }}")
            sb.appendLine("${L10n.string(context, "x.diag_system")}：RSS ${"%.1f".format(Locale.US, rss)} MB · 进程 CPU ${"%.1f".format(Locale.US, cpu)}% · ${L10n.string(context, "x.diag_uptime", uptime)}")
            sb.appendLine("${L10n.string(context, "x.diag_session")}：${s.sessionStateText} · 相机：$camera ($host)")
            sb.appendLine("${L10n.string(context, "x.diag_pipeline")}：${s.protocolPath} | $codecPath")
            sb.appendLine("${L10n.string(context, "x.diag_video")}：${s.videoWidth}x${s.videoHeight} · 有效帧率 ${"%.1f".format(Locale.US, s.effectiveFps)} fps · 码率 ${"%.2f".format(Locale.US, s.bitrateMbps)} Mbps · RTT ${s.rttMs} ms")
            sb.appendLine()
            sb.appendLine("--- 全链路分桶统计 ---")
            sb.appendLine("${L10n.string(context, "x.diag_network")}：UDP收包=${s.udpPacketsRx} | SRTP成功=${s.srtpOk} 失败=${s.srtpFail} | 视频RTP=${s.rtpVideoRx}")
            sb.appendLine("${L10n.string(context, "x.diag_rtp")}：真丢包(SeqGap)=${s.rtpSeqGaps} | 乱序重排=${s.rtpReordered} | 重复包=${s.rtpDuplicates} | PLI请求=${s.pliSentCount}")
            sb.appendLine("${L10n.string(context, "x.diag_depack")}：成功AU=${s.auAssembledOk} | 残帧丢弃=${s.auDroppedIncomplete} | 等关键帧丢弃=${s.auDroppedWaitingIrap} | 背压丢弃=${s.auDroppedBackpressure}")
            sb.appendLine("${L10n.string(context, "x.diag_decode")}：送解=${s.framesSent} 出帧=${s.framesOut} 坏帧=${s.framesCorrupt} | 解码耗时 Avg ${"%.2f".format(Locale.US, s.decodeAvgMs)} / P95 ${"%.2f".format(Locale.US, s.decodeP95Ms)} / Max ${"%.2f".format(Locale.US, s.decodeMaxMs)} ms | 渲染 ${"%.2f".format(Locale.US, s.renderAvgMs)} ms")
            sb.appendLine("${L10n.string(context, "x.diag_audio")}：Opus收帧=${s.audioFramesRx} | 欠载(Underrun)=${s.audioUnderruns} | 溢出(Overrun)=${s.audioOverruns}")
        } else {
            sb.appendLine("=== CineMonitor Diagnostic Report ===")
            sb.appendLine("${L10n.string(context, "x.diag_app_version")}: v$ver (Android ${Build.VERSION.RELEASE} · API ${Build.VERSION.SDK_INT})")
            sb.appendLine("${L10n.string(context, "x.diag_device")}: ${model.ifBlank { "Android" }}")
            sb.appendLine("${L10n.string(context, "x.diag_system")}: RSS ${"%.1f".format(Locale.US, rss)} MB · CPU ${"%.1f".format(Locale.US, cpu)}% · ${L10n.string(context, "x.diag_uptime", uptime)}")
            sb.appendLine("${L10n.string(context, "x.diag_session")}: ${s.sessionStateText} · Camera: $camera ($host)")
            sb.appendLine("${L10n.string(context, "x.diag_pipeline")}: ${s.protocolPath} | $codecPath")
            sb.appendLine("${L10n.string(context, "x.diag_video")}: ${s.videoWidth}x${s.videoHeight} · ${"%.1f".format(Locale.US, s.effectiveFps)} fps · ${"%.2f".format(Locale.US, s.bitrateMbps)} Mbps · RTT ${s.rttMs} ms")
            sb.appendLine()
            sb.appendLine("--- Pipeline Bucket Counters ---")
            sb.appendLine("${L10n.string(context, "x.diag_network")}: udp=${s.udpPacketsRx} | srtpOk=${s.srtpOk} srtpFail=${s.srtpFail} | rtpVideo=${s.rtpVideoRx}")
            sb.appendLine("${L10n.string(context, "x.diag_rtp")}: seqGaps=${s.rtpSeqGaps} | reordered=${s.rtpReordered} | duplicates=${s.rtpDuplicates} | pli=${s.pliSentCount}")
            sb.appendLine("${L10n.string(context, "x.diag_depack")}: auOk=${s.auAssembledOk} | incomplete=${s.auDroppedIncomplete} | waitIrap=${s.auDroppedWaitingIrap} | backpressure=${s.auDroppedBackpressure}")
            sb.appendLine("${L10n.string(context, "x.diag_decode")}: sent=${s.framesSent} out=${s.framesOut} corrupt=${s.framesCorrupt} | decode Avg ${"%.2f".format(Locale.US, s.decodeAvgMs)} / P95 ${"%.2f".format(Locale.US, s.decodeP95Ms)} / Max ${"%.2f".format(Locale.US, s.decodeMaxMs)} ms | render ${"%.2f".format(Locale.US, s.renderAvgMs)} ms")
            sb.appendLine("${L10n.string(context, "x.diag_audio")}: rx=${s.audioFramesRx} | underruns=${s.audioUnderruns} | overruns=${s.audioOverruns}")
        }
        return sb.toString().trimEnd()
    }

    private fun place(child: View, x: Int, y: Int, w: Int, h: Int) {
        val ww = max(w, 0)
        val hh = max(h, 0)
        child.measure(MeasureSpec.makeMeasureSpec(ww, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(hh, MeasureSpec.EXACTLY))
        child.layout(x, y, x + ww, y + hh)
    }

    private fun dp(v: Float) = (v * density).roundToInt()

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        val W = right - left
        val H = bottom - top
        val hairline = max(1, (0.5f * density).toInt())
        // 窄屏（320dp 级）改为两行头部：标题/关闭一行，复制/导出/清空一行；按钮不再向左溢出。
        val narrow = W < dp(700f)
        val headerH = dp(if (narrow) 72f else 56f)
        place(headerBar, 0, 0, W, headerH)
        if (narrow) {
            val pad = dp(12f)
            val closeW = dp(58f)
            val closeH = dp(30f)
            val closeX = W - pad - closeW
            place(titleLabel, pad, dp(4f), max(0, closeX - pad - dp(8f)), dp(26f))
            place(closeButton, closeX, dp(4f), closeW, closeH)
            val gap = dp(6f)
            val btnW = max(0, (W - pad * 2 - gap * 2) / 3)
            val actionY = dp(38f)
            val actionH = dp(30f)
            place(copyButton, pad, actionY, btnW, actionH)
            place(exportButton, pad + btnW + gap, actionY, btnW, actionH)
            place(clearButton, pad + (btnW + gap) * 2, actionY, max(0, W - pad - (pad + (btnW + gap) * 2)), actionH)
        } else {
            place(titleLabel, dp(20f), dp(16f), dp(260f), dp(24f))
            var rx = W - dp(16f)
            place(closeButton, rx - dp(76f), dp(12f), dp(76f), dp(32f)); rx -= dp(84f)
            place(clearButton, rx - dp(86f), dp(12f), dp(86f), dp(32f)); rx -= dp(94f)
            place(exportButton, rx - dp(96f), dp(12f), dp(96f), dp(32f)); rx -= dp(104f)
            place(copyButton, rx - dp(96f), dp(12f), dp(96f), dp(32f))
        }
        place(headerDivider, 0, headerH - hairline, W, hairline)

        val pad = dp(if (narrow) 12f else 20f)
        val bottomPad = dp(8f)
        var y = headerH + dp(if (narrow) 8f else 12f)
        place(summaryLabel, pad, y, W - pad * 2, dp(14f))
        y += dp(if (narrow) 18f else 20f)

        // 矮屏按剩余高度给摘要分配空间，日志区始终保留可见高度，不再用 120dp 下限把内容顶出屏幕。
        val summaryTarget = if (H < dp(480f)) dp(88f) else dp(196f)
        val logsLabelH = dp(14f)
        val between = dp(6f)
        val logsLabelAdvance = dp(18f)
        val minLogsH = dp(if (narrow || H < dp(480f)) 48f else 72f)
        val maxSummaryH = H - y - bottomPad - logsLabelH - between - logsLabelAdvance - minLogsH
        val sumH = max(dp(40f), min(summaryTarget, maxSummaryH))
        place(summaryScroll, pad, y, W - pad * 2, sumH)
        y += sumH + between
        place(logsLabel, pad, y, W - pad * 2, logsLabelH)
        y += logsLabelAdvance
        val logsH = max(dp(28f), H - y - bottomPad)
        place(logsScroll, pad, y, W - pad * 2, logsH)

        val toastW = min(dp(260f), max(0, W - dp(24f)))
        place(toastLabel, (W - toastW) / 2, headerH + dp(4f), toastW, dp(30f))
    }
}
