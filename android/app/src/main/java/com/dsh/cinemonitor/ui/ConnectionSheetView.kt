package com.dsh.cinemonitor.ui

import com.dsh.cinemonitor.R

import android.animation.ObjectAnimator
import android.content.Context
import android.text.InputType
import android.text.TextUtils
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.dsh.cinemonitor.protocol.DiscoveredCamera
import com.dsh.cinemonitor.protocol.PreviewProfile
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 连接页（对齐 iPad `CMConnectionSheetView`）：
 * 全屏半透明黑底 + 居中双栏深色面板（980×560dp 上限，1000×600dp 下为 936×504dp）：
 * - 左栏（58%）：`_bmd-cam-control._tcp` 发现相机列表（72dp 行：状态灯/名称/地址/已配对/上次连接/连接徽标），
 *   空列表时显示扫描提示；顶部「扫描局域网」按钮；
 * - 右栏（42%）：手动 IP/端口输入 + 「连接相机」按钮 + 错误横幅（原因 + 重试连接 / 重新配对）+ 本机 Wi-Fi IP 诊断；
 * - PIN 弹窗：360×216dp 居中模态，密码输入框、错误提示（认证失败红色 + 抖动 + 清空重输）、取消 / 配对并连接。
 * 配对 PIN 的保存与读取全部经 [UiAction] 由 App 完成；「已配对」标记通过 [Listener.isHostPaired] 查询。
 */
class ConnectionSheetView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : FrameLayout(context, attrs) {

    interface Listener {
        fun onConnRefresh()
        fun onConnClose()
        fun onConnConnectCamera(camera: DiscoveredCamera)
        fun onConnConnectManual(host: String, port: Int, deviceName: String?, pin: String?)
        fun onConnForgetPin(host: String, port: Int, deviceName: String?)
        fun onConnIsHostPaired(host: String): Boolean
    }

    var listener: Listener? = null

    private val panel = ConnPanelView(context)
    private val pinBackdrop = FrameLayout(context)
    private val pinDialog = PinDialogView(context)

    val isPinPromptVisible: Boolean get() = pinBackdrop.visibility == View.VISIBLE
    val isErrorBannerVisible: Boolean get() = panel.isErrorVisible()

    init {
        setBackgroundColor(android.graphics.Color.argb(199, 0, 0, 0))
        isClickable = true
        setOnClickListener { }
        addView(panel)
        pinBackdrop.setBackgroundColor(android.graphics.Color.argb(191, 0, 0, 0))
        pinBackdrop.isClickable = true
        pinBackdrop.visibility = GONE
        addView(pinBackdrop)
        // PIN 弹窗作为 ConnectionSheetView 直接子 View（不放入 FrameLayout 容器），由 onLayout 精确居中并随抖动动画一起位移。
        addView(pinDialog)
        pinDialog.visibility = GONE

        panel.listener = object : ConnPanelView.Callback {
            override fun onRefresh() = listener?.onConnRefresh() ?: Unit
            override fun onClose() = listener?.onConnClose() ?: Unit
            override fun onConnectCamera(camera: DiscoveredCamera) = listener?.onConnConnectCamera(camera) ?: Unit
            override fun onConnectManual(host: String, port: Int, deviceName: String?, pin: String?) =
                listener?.onConnConnectManual(host, port, deviceName, pin) ?: Unit
            override fun onForgetPin(host: String, port: Int, deviceName: String?) =
                listener?.onConnForgetPin(host, port, deviceName) ?: Unit
            override fun isHostPaired(host: String): Boolean = listener?.onConnIsHostPaired(host) ?: false
        }
        pinDialog.onSubmit = { host, port, deviceName, pin ->
            listener?.onConnConnectManual(host, port, deviceName, pin)
        }
        pinDialog.onCancel = { dismissPinPrompt() }
    }

    // ---------------------------------------------------------------- 对外 API

    fun updateCameras(cameras: List<DiscoveredCamera>, lastCameraHost: String?, lastCameraPort: Int) {
        panel.updateCameras(cameras, lastCameraHost, lastCameraPort)
    }

    fun updateDiag(ip: String?) {
        panel.updateDiag(ip)
    }

    fun prefillManual(host: String?, port: Int) {
        panel.prefillManual(host, port)
    }

    fun showError(reason: String, host: String, port: Int, deviceName: String?) {
        panel.showError(reason, host, port, deviceName)
    }

    fun clearError() {
        panel.clearError()
    }

    fun presentPinPrompt(host: String, port: Int, deviceName: String?, errorMessage: String?) {
        pinBackdrop.visibility = VISIBLE
        pinDialog.visibility = VISIBLE
        pinDialog.present(host, port, deviceName, errorMessage)
        pinDialog.postDelayed({
            if (pinDialog.visibility == VISIBLE) {
                pinDialog.focusField()
            }
        }, 160L)
    }

    fun notifyPinAuthFailed(message: String?) {
        if (pinBackdrop.visibility != View.VISIBLE) pinBackdrop.visibility = VISIBLE
        pinDialog.visibility = VISIBLE
        pinDialog.notifyFailed(message)
    }

    fun dismissPinPrompt() {
        pinDialog.clearFocusAndHideKeyboard()
        pinDialog.visibility = GONE
        pinBackdrop.visibility = GONE
    }

    fun refreshLanguage() {
        panel.refreshLanguage()
        pinDialog.refreshLanguage()
    }

    fun onBack(): Boolean {
        if (isPinPromptVisible) {
            dismissPinPrompt()
            return true
        }
        return false
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        val W = width
        val H = height
        val d = resources.displayMetrics.density
        val panelW = min((980f * d).roundToInt(), W - (64f * d).roundToInt())
        val panelH = min((560f * d).roundToInt(), H - (96f * d).roundToInt())
        val px = (W - panelW) / 2
        val py = (H - panelH) / 2
        place(panel, px, py, panelW, panelH)
        place(pinBackdrop, 0, 0, W, H)
        val dw = (360f * d).roundToInt()
        val dh = (216f * d).roundToInt()
        val dx = ((W - dw) * 0.5f).roundToInt()
        // 横屏 600dp 高度 + 软键盘占底部约 300dp：PIN 弹窗靠上放置（18dp），保证输入框与「配对并连接 / 取消」不被键盘遮挡。
        val dy = if (H < dh * 3) (18f * d).roundToInt() else ((H - dh) * 0.42f).roundToInt()
        if (pinDialog.visibility == View.VISIBLE) place(pinDialog, dx, dy, dw, dh)
    }

    private fun place(child: View, x: Int, y: Int, w: Int, h: Int) {
        val ww = max(w, 0)
        val hh = max(h, 0)
        child.measure(MeasureSpec.makeMeasureSpec(ww, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(hh, MeasureSpec.EXACTLY))
        child.layout(x, y, x + ww, y + hh)
    }
}

/** 左栏单行设备条目（72dp）。 */
private class CameraRowView(context: Context) : FrameLayout(context) {
    private val dot = View(context)
    private val nameLabel = makeLabel(context, 15f, CmTheme.TEXT_PRIMARY, CmTheme.sansBold).apply {
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
        ellipsize = TextUtils.TruncateAt.END
    }
    private val addrLabel = makeLabel(context, 11f, CmTheme.TEXT_SECONDARY, CmTheme.sansMedium).apply {
        CmTheme.tabular(this)
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
        ellipsize = TextUtils.TruncateAt.END
    }
    private val connectBadge = makeLabel(context, 10f, CmTheme.CANVAS_BLACK, CmTheme.sansBold).apply {
        gravity = Gravity.CENTER
        letterSpacing = 0.05f
        background = roundedBox(CmTheme.PARAM_AMBER, radiusPx = CmTheme.dp(context, 3f))
    }
    private val divider = View(context).apply { setBackgroundColor(CmTheme.HAIRLINE) }

    init {
        setBackgroundColor(CmTheme.SURFACE)
        addView(dot); addView(nameLabel); addView(addrLabel); addView(connectBadge); addView(divider)
    }

    fun bind(camera: DiscoveredCamera, paired: Boolean, isLast: Boolean) {
        dot.background = ovalBox(CmTheme.SAFE_GREEN)
        nameLabel.text = camera.displayName.ifEmpty { camera.host }
        connectBadge.text = L10n.string(context, "conn.connect_badge")
        val pairedTag = if (paired) L10n.string(context, "conn.paired_tag") else ""
        val lastTag = if (isLast) L10n.string(context, "conn.last_connected_tag") else ""
        addrLabel.text = "${camera.host}:${camera.port}$pairedTag$lastTag"
        contentDescription = "${camera.displayName} ${camera.host}:${camera.port} $pairedTag $lastTag"
    }

    private fun dp(v: Float) = (v * resources.displayMetrics.density).roundToInt()

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        val w = right - left
        val h = bottom - top
        val lp = ViewGroup_measure(dot, dp(16f), (h - dp(8f)) / 2, dp(8f), dp(8f))
        place(nameLabel, dp(34f), dp(14f), w - dp(140f), dp(20f))
        place(addrLabel, dp(34f), dp(38f), w - dp(140f), dp(16f))
        place(connectBadge, w - dp(94f), (h - dp(30f)) / 2, dp(80f), dp(30f))
        place(divider, 0, h - max(1, (0.5f * resources.displayMetrics.density).toInt()), w, max(1, (0.5f * resources.displayMetrics.density).toInt()))
        lp
    }

    private fun ViewGroup_measure(v: View, x: Int, y: Int, w: Int, h: Int) {
        place(v, x, y, w, h)
    }

    private fun place(child: View, x: Int, y: Int, w: Int, h: Int) {
        val ww = max(w, 0)
        val hh = max(h, 0)
        child.measure(MeasureSpec.makeMeasureSpec(ww, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(hh, MeasureSpec.EXACTLY))
        child.layout(x, y, x + ww, y + hh)
    }
}

/** 连接页面板（双栏）。 */
private class ConnPanelView(context: Context) : FrameLayout(context) {

    interface Callback {
        fun onRefresh()
        fun onClose()
        fun onConnectCamera(camera: DiscoveredCamera)
        fun onConnectManual(host: String, port: Int, deviceName: String?, pin: String?)
        fun onForgetPin(host: String, port: Int, deviceName: String?)
        fun isHostPaired(host: String): Boolean
    }

    var listener: Callback? = null

    private val density = resources.displayMetrics.density

    private val headerTitle = makeLabel(context, 13f, CmTheme.TEXT_PRIMARY, CmTheme.sansBold).apply {
        id = R.id.conn_title
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
    }
    private val refreshButton = makeLabel(context, 10f, CmTheme.ASSIST_CYAN, CmTheme.sansBold).apply {
        id = R.id.conn_scan_btn
        gravity = Gravity.CENTER
    }
    private val closeButton = makeLabel(context, 10f, CmTheme.TEXT_PRIMARY, CmTheme.sansBold).apply {
        id = R.id.conn_close_btn
        gravity = Gravity.CENTER
    }
    private val headerDivider = View(context).apply { setBackgroundColor(CmTheme.HAIRLINE) }
    private val bonjourLabel = makeLabel(context, 9.5f, CmTheme.TEXT_SECONDARY, CmTheme.sansBold).apply {
        id = R.id.conn_discovered_header
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
        letterSpacing = 0.09f
        ellipsize = TextUtils.TruncateAt.END
    }
    private val scrollView = ScrollView(context).apply {
        id = R.id.conn_camera_list
        setBackgroundColor(CmTheme.CANVAS_BLACK)
        isFillViewport = true
    }
    private val listContainer = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
    }
    private val emptyLabel = TextView(context).apply {
        id = R.id.conn_empty_label
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        setTextColor(CmTheme.TEXT_SECONDARY)
        typeface = CmTheme.sans
        gravity = Gravity.CENTER
        includeFontPadding = false
        setLineSpacing(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 4f, resources.displayMetrics), 1f)
    }
    private val columnDivider = View(context).apply { setBackgroundColor(CmTheme.HAIRLINE) }
    private val manualLabel = makeLabel(context, 9.5f, CmTheme.TEXT_SECONDARY, CmTheme.sansBold).apply {
        id = R.id.conn_manual_header
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
        letterSpacing = 0.09f
    }
    private val hostField = makeField().apply {
        id = R.id.conn_host_field
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        imeOptions = EditorInfo.IME_ACTION_DONE
    }
    private val portField = makeField().apply {
        id = R.id.conn_port_field
        inputType = InputType.TYPE_CLASS_NUMBER
        imeOptions = EditorInfo.IME_ACTION_DONE
        setText("2222")
    }
    private val connectButton = makeLabel(context, 13f, CmTheme.CANVAS_BLACK, CmTheme.sansBold).apply {
        id = R.id.conn_connect_btn
        gravity = Gravity.CENTER
        background = roundedBox(CmTheme.PARAM_AMBER, radiusPx = CmTheme.dp(context, 3f))
    }
    private val errorBanner = FrameLayout(context).apply {
        id = R.id.conn_error_banner
        background = roundedBox(
            CmTheme.withAlpha(CmTheme.RECORD_RED, 0.16f),
            CmTheme.withAlpha(CmTheme.RECORD_RED, 0.75f),
            CmTheme.dp(context, 3f),
            CmTheme.dp(context, 1f),
        )
        visibility = GONE
    }
    private val errorLabel = TextView(context).apply {
        id = R.id.conn_error_label
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        setTextColor(CmTheme.TEXT_PRIMARY)
        typeface = CmTheme.sans
        includeFontPadding = false
        maxLines = 3
        ellipsize = TextUtils.TruncateAt.END
    }
    private val retryButton = makeLabel(context, 10f, CmTheme.PARAM_AMBER, CmTheme.sansBold).apply {
        id = R.id.conn_retry_btn
        gravity = Gravity.CENTER
    }
    private val repairButton = makeLabel(context, 10f, CmTheme.TEXT_PRIMARY, CmTheme.sansBold).apply {
        id = R.id.conn_repair_btn
        gravity = Gravity.CENTER
    }
    private val diagLabel = TextView(context).apply {
        id = R.id.conn_diag_label
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        setTextColor(CmTheme.TEXT_SECONDARY)
        typeface = CmTheme.sans
        includeFontPadding = false
        maxLines = 3
    }

    private var failedHost: String? = null
    private var failedPort = 2222
    private var failedDeviceName: String? = null
    private var lastCameras: List<DiscoveredCamera> = emptyList()
    private var lastCameraHost: String? = null
    private var lastCameraPort: Int = -1
    private var currentIp: String? = null

    init {
        id = R.id.conn_panel
        background = roundedBox(CmTheme.CHROME_BG, CmTheme.HAIRLINE, CmTheme.dp(context, 4f), CmTheme.dp(context, 1f))
        elevation = CmTheme.dp(context, 12f)
        clipChildren = false

        addView(headerTitle); addView(refreshButton); addView(closeButton); addView(headerDivider)
        addView(bonjourLabel)
        scrollView.addView(listContainer, FrameLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        addView(scrollView)
        addView(emptyLabel)
        addView(columnDivider); addView(manualLabel); addView(hostField); addView(portField); addView(connectButton)
        addView(errorBanner)
        errorBanner.addView(errorLabel); errorBanner.addView(retryButton); errorBanner.addView(repairButton)
        addView(diagLabel)

        styleTile(refreshButton, CmTheme.SURFACE, CmTheme.HAIRLINE, CmTheme.ASSIST_CYAN)
        styleTile(closeButton, CmTheme.SURFACE, CmTheme.HAIRLINE, CmTheme.TEXT_PRIMARY)
        styleTile(retryButton, CmTheme.SURFACE, CmTheme.PARAM_AMBER, CmTheme.PARAM_AMBER)
        styleTile(repairButton, CmTheme.SURFACE, CmTheme.HAIRLINE, CmTheme.TEXT_PRIMARY)

        attachTap(refreshButton) { listener?.onRefresh() }
        attachTap(closeButton) { hideKeyboard(); listener?.onClose() }
        attachTap(connectButton) { handleManualConnect() }
        hostField.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE || actionId == EditorInfo.IME_ACTION_NEXT) {
                handleManualConnect()
                true
            } else false
        }
        portField.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                handleManualConnect()
                true
            } else false
        }
        attachTap(retryButton) {
            clearError()
            listener?.onConnectManual(failedHost ?: return@attachTap, failedPort, failedDeviceName, null)
        }
        attachTap(repairButton) {
            val host = failedHost ?: return@attachTap
            clearError()
            listener?.onForgetPin(host, failedPort, failedDeviceName)
        }
        refreshLanguage()
    }

    private fun makeField(): EditText = EditText(context).apply {
        background = roundedBox(CmTheme.SURFACE, CmTheme.HAIRLINE, CmTheme.dp(context, 3f), CmTheme.dp(context, 0.75f))
        setTextColor(CmTheme.TEXT_PRIMARY)
        setHintTextColor(CmTheme.TEXT_DISABLED)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        typeface = CmTheme.sansMedium
        fontFeatureSettings = "tnum"
        includeFontPadding = false
        isSingleLine = true
        setPadding(CmTheme.dp(context, 12f).toInt(), 0, CmTheme.dp(context, 12f).toInt(), 0)
        setSelectAllOnFocus(false)
    }

    private fun dp(v: Float) = (v * density).roundToInt()

    fun refreshLanguage() {
        headerTitle.text = L10n.string(context, "conn.title")
        refreshButton.text = L10n.string(context, "conn.scan")
        closeButton.text = L10n.string(context, "conn.close")
        bonjourLabel.text = L10n.string(context, "conn.discovered_header")
        emptyLabel.text = L10n.string(context, "conn.scanning_empty")
        manualLabel.text = L10n.string(context, "conn.manual_header")
        hostField.hint = L10n.string(context, "conn.host_placeholder")
        portField.hint = L10n.string(context, "conn.port_placeholder")
        connectButton.text = L10n.string(context, "conn.connect_btn")
        retryButton.text = L10n.string(context, "conn.retry_btn")
        repairButton.text = L10n.string(context, "conn.repair_btn")
        updateDiag(currentIp)
        rowsBuilt = false
        rebuildRows()
        if (errorBanner.visibility == View.VISIBLE && errorLabel.text.isNotEmpty()) {
            // 保留原文（由 App 回传的原因）；仅刷新按钮文案
        }
    }

    fun updateDiag(ip: String?) {
        if (ip == currentIp && diagLabel.text.isNotEmpty()) return
        currentIp = ip
        val ipText = if (ip.isNullOrBlank()) L10n.string(context, "conn.ip_unavailable") else ip
        diagLabel.text = String.format(Locale.US, L10n.string(context, "conn.diag_format"), ipText)
    }

    fun prefillManual(host: String?, port: Int) {
        if (!host.isNullOrBlank() && hostField.text.isNullOrBlank()) {
            hostField.setText(host)
            if (port > 0) portField.setText(port.toString())
        } else if (port > 0 && portField.text.isNullOrBlank()) {
            portField.setText(port.toString())
        }
    }

    private var rowsBuilt = false

    fun updateCameras(cameras: List<DiscoveredCamera>, lastHost: String?, lastPort: Int) {
        if (rowsBuilt && cameras == lastCameras && lastHost == lastCameraHost && lastPort == lastCameraPort) return
        lastCameras = cameras
        lastCameraHost = lastHost
        lastCameraPort = lastPort
        rebuildRows()
        rowsBuilt = true
    }

    private fun rebuildRows() {
        listContainer.removeAllViews()
        val rowIds = intArrayOf(
            R.id.conn_camera_row_0, R.id.conn_camera_row_1, R.id.conn_camera_row_2, R.id.conn_camera_row_3, R.id.conn_camera_row_4,
            R.id.conn_camera_row_5, R.id.conn_camera_row_6, R.id.conn_camera_row_7, R.id.conn_camera_row_8, R.id.conn_camera_row_9,
        )
        val rowH = (72f * density).roundToInt()
        for ((i, cam) in lastCameras.withIndex()) {
            val row = CameraRowView(context)
            if (i < rowIds.size) row.id = rowIds[i]
            val paired = try {
                listener?.isHostPaired(cam.host) ?: false
            } catch (_: Throwable) {
                false
            }
            val isLast = !lastCameraHost.isNullOrEmpty() &&
                lastCameraHost.equals(cam.host, ignoreCase = true) &&
                (lastCameraPort <= 0 || lastCameraPort == cam.port)
            row.bind(cam, paired, isLast)
            attachTap(row) { listener?.onConnectCamera(cam) }
            listContainer.addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, rowH))
        }
        val empty = lastCameras.isEmpty()
        emptyLabel.visibility = if (empty) View.VISIBLE else View.GONE
        scrollView.visibility = if (empty) View.GONE else View.VISIBLE
    }

    fun showError(reason: String, host: String, port: Int, deviceName: String?) {
        failedHost = host
        failedPort = if (port > 0) port else 2222
        failedDeviceName = deviceName
        errorLabel.text = String.format(Locale.US, L10n.string(context, "toast.conn_failed"), reason.ifEmpty { "--" })
        errorBanner.visibility = View.VISIBLE
    }

    fun clearError() {
        errorBanner.visibility = View.GONE
        errorLabel.text = ""
    }

    fun isErrorVisible(): Boolean = errorBanner.visibility == View.VISIBLE

    private fun handleManualConnect() {
        hideKeyboard()
        val host = hostField.text?.toString()?.trim().orEmpty()
        if (host.isEmpty()) return
        val portInt = portField.text?.toString()?.trim()?.toIntOrNull() ?: 0
        val port = if (portInt in 1..65535) portInt else 2222
        listener?.onConnectManual(host, port, host, null)
    }

    private fun hideKeyboard() {
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(windowToken, 0)
    }

    private fun place(child: View, x: Int, y: Int, w: Int, h: Int) {
        val ww = max(w, 0)
        val hh = max(h, 0)
        child.measure(MeasureSpec.makeMeasureSpec(ww, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(hh, MeasureSpec.EXACTLY))
        child.layout(x, y, x + ww, y + hh)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        val panelW = right - left
        val panelH = bottom - top
        val hairline = max(1, (0.5f * density).toInt())

        place(headerTitle, dp(20f), dp(14f), panelW - dp(220f), dp(24f))
        place(refreshButton, panelW - dp(186f), dp(12f), dp(84f), dp(28f))
        place(closeButton, panelW - dp(92f), dp(12f), dp(72f), dp(28f))
        place(headerDivider, 0, dp(52f), panelW, hairline)

        val leftW = (panelW * 0.58f).toInt()
        val bodyY = dp(53f)
        val bodyH = panelH - bodyY

        place(bonjourLabel, dp(20f), bodyY + dp(14f), leftW - dp(40f), dp(14f))
        val listX = dp(16f)
        val listY = bodyY + dp(36f)
        val listW = leftW - dp(32f)
        val listH = bodyH - dp(52f)
        place(scrollView, listX, listY, listW, listH)
        place(emptyLabel, listX, listY, listW, listH)

        place(columnDivider, leftW, bodyY, hairline, bodyH)

        val rx = leftW + dp(24f)
        val rw = panelW - leftW - dp(48f)
        place(manualLabel, rx, bodyY + dp(14f), rw, dp(14f))
        place(hostField, rx, bodyY + dp(38f), rw, dp(44f))
        place(portField, rx, bodyY + dp(94f), rw, dp(44f))
        place(connectButton, rx, bodyY + dp(154f), rw, dp(46f))

        place(errorBanner, rx, bodyY + dp(216f), rw, dp(112f))
        if (errorBanner.visibility == View.VISIBLE) {
            place(errorLabel, dp(12f), dp(10f), rw - dp(24f), dp(52f))
            val halfBtnW = ((rw - dp(34f)) * 0.5f).toInt()
            place(retryButton, dp(12f), dp(70f), halfBtnW, dp(32f))
            place(repairButton, dp(12f) + halfBtnW + dp(10f), dp(70f), halfBtnW, dp(32f))
        }
        place(diagLabel, rx, panelH - dp(72f), rw, dp(56f))
    }
}

/** PIN 配对弹窗（360×216dp）。 */
private class PinDialogView(context: Context) : FrameLayout(context) {

    var onSubmit: ((host: String, port: Int, deviceName: String?, pin: String) -> Unit)? = null
    var onCancel: (() -> Unit)? = null

    private val density = resources.displayMetrics.density
    private val titleLabel = makeLabel(context, 13f, CmTheme.TEXT_PRIMARY, CmTheme.sansBold).apply {
        id = R.id.conn_pin_title
        gravity = Gravity.CENTER
    }
    private val errorLabel = makeLabel(context, 11f, CmTheme.RECORD_RED, CmTheme.sans).apply {
        id = R.id.conn_pin_error
        gravity = Gravity.CENTER
        ellipsize = TextUtils.TruncateAt.END
    }
    private val pinField = EditText(context).apply {
        id = R.id.conn_pin_field
        background = roundedBox(CmTheme.SURFACE, CmTheme.HAIRLINE, CmTheme.dp(context, 3f), CmTheme.dp(context, 0.75f))
        setTextColor(CmTheme.TEXT_PRIMARY)
        setHintTextColor(CmTheme.TEXT_DISABLED)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
        typeface = CmTheme.sansBold
        fontFeatureSettings = "tnum"
        includeFontPadding = false
        gravity = Gravity.CENTER
        isSingleLine = true
        inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
        imeOptions = EditorInfo.IME_ACTION_DONE
        setPadding(CmTheme.dp(context, 12f).toInt(), 0, CmTheme.dp(context, 12f).toInt(), 0)
    }
    private val cancelButton = makeLabel(context, 10f, CmTheme.TEXT_SECONDARY, CmTheme.sansBold).apply {
        id = R.id.conn_pin_cancel_btn
        gravity = Gravity.CENTER
    }
    private val submitButton = makeLabel(context, 10f, CmTheme.CANVAS_BLACK, CmTheme.sansBold).apply {
        id = R.id.conn_pin_submit_btn
        gravity = Gravity.CENTER
    }

    private var pendingHost: String = ""
    private var pendingPort: Int = 2222
    private var pendingDeviceName: String? = null
    private var shakeAnim: ObjectAnimator? = null

    init {
        background = roundedBox(CmTheme.CHROME_BG, CmTheme.PARAM_AMBER, CmTheme.dp(context, 4f), CmTheme.dp(context, 1f))
        elevation = CmTheme.dp(context, 16f)
        addView(titleLabel); addView(errorLabel); addView(pinField); addView(cancelButton); addView(submitButton)
        styleTile(cancelButton, CmTheme.SURFACE, CmTheme.HAIRLINE, CmTheme.TEXT_SECONDARY, 3f, 0f)
        styleTile(submitButton, CmTheme.PARAM_AMBER, CmTheme.PARAM_AMBER, CmTheme.CANVAS_BLACK, 3f, 0f)
        attachTap(cancelButton) { onCancel?.invoke() }
        attachTap(submitButton) { submit() }
        pinField.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                submit()
                true
            } else false
        }
        refreshLanguage()
    }

    fun refreshLanguage() {
        pinField.hint = L10n.string(context, "conn.pin_placeholder")
        cancelButton.text = L10n.string(context, "conn.pin_cancel")
        submitButton.text = L10n.string(context, "conn.pin_submit")
        if (pendingHost.isNotEmpty()) {
            titleLabel.text = String.format(Locale.US, L10n.string(context, "conn.pin_title"), pendingDeviceName?.takeIf { it.isNotBlank() } ?: pendingHost)
        }
    }

    fun present(host: String, port: Int, deviceName: String?, errorMessage: String?) {
        pendingHost = host
        pendingPort = port
        pendingDeviceName = deviceName
        titleLabel.text = String.format(Locale.US, L10n.string(context, "conn.pin_title"), deviceName?.takeIf { it.isNotBlank() } ?: host)
        errorLabel.text = errorMessage ?: ""
        pinField.setText("")
        translationX = 0f
    }

    fun notifyFailed(message: String?) {
        errorLabel.text = message?.takeIf { it.isNotBlank() } ?: L10n.string(context, "conn.pin_invalid")
        pinField.setText("")
        pinField.requestFocus()
        shake()
    }

    private fun shake() {
        shakeAnim?.cancel()
        translationX = 0f
        val amp = 8f * density
        shakeAnim = ObjectAnimator.ofFloat(
            this, "translationX",
            0f, -amp, amp, -amp * 0.75f, amp * 0.75f, -amp * 0.375f, amp * 0.375f, 0f,
        ).apply {
            duration = 280
            start()
        }
    }

    fun focusField() {
        pinField.requestFocus()
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.showSoftInput(pinField, InputMethodManager.SHOW_IMPLICIT)
    }

    fun clearFocusAndHideKeyboard() {
        shakeAnim?.cancel()
        translationX = 0f
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(pinField.windowToken, 0)
        pinField.clearFocus()
    }

    private fun submit() {
        val pin = pinField.text?.toString()?.trim().orEmpty()
        if (pin.isEmpty() || pendingHost.isEmpty()) return
        val h = pendingHost
        val p = pendingPort
        val device = pendingDeviceName
        clearFocusAndHideKeyboard()
        onSubmit?.invoke(h, p, device, pin)
    }

    private fun dp(v: Float) = (v * density).roundToInt()

    private fun place(child: View, x: Int, y: Int, w: Int, h: Int) {
        val ww = max(w, 0)
        val hh = max(h, 0)
        child.measure(MeasureSpec.makeMeasureSpec(ww, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(hh, MeasureSpec.EXACTLY))
        child.layout(x, y, x + ww, y + hh)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        val dw = right - left
        place(titleLabel, dp(16f), dp(18f), dw - dp(32f), dp(22f))
        place(errorLabel, dp(16f), dp(44f), dw - dp(32f), dp(18f))
        place(pinField, dp(28f), dp(70f), dw - dp(56f), dp(48f))
        val cancelW = ((dw - dp(68f)) * 0.45f).toInt()
        place(cancelButton, dp(28f), dp(142f), cancelW, dp(42f))
        place(submitButton, dp(28f) + cancelW + dp(12f), dp(142f), dw - dp(56f) - cancelW - dp(12f), dp(42f))
    }
}
