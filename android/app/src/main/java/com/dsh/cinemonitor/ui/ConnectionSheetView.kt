package com.dsh.cinemonitor.ui

import com.dsh.cinemonitor.R

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.view.animation.LinearInterpolator
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.dsh.cinemonitor.protocol.ConnectionStep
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

        /** P1-1：连接加载卡片「取消」按钮 / PIN 遮罩空白取消 → A4 发 CancelConnect。 */
        fun onConnCancel() {}

        /** 已连接/预览中相机：连接面板「断开」按钮 → A4 发 RequestDisconnect（录制中先确认）。 */
        fun onConnDisconnect() {}
    }

    var listener: Listener? = null

    private val panel = ConnPanelView(context)
    private val pinBackdrop = FrameLayout(context)
    private val pinDialog = PinDialogView(context)

    private var connecting = false
    private var pinShown = false
    private var pinHideGen = 0
    private var imeBottom = 0

    val isPinPromptVisible: Boolean get() = pinShown
    val isErrorBannerVisible: Boolean get() = panel.isErrorVisible()
    val isConnecting: Boolean get() = connecting

    init {
        setBackgroundColor(android.graphics.Color.argb(199, 0, 0, 0))
        isClickable = true
        // P0-1：非连接中且非 PIN 状态点击连接页背景空白 = 关闭连接页（连接中必须点「取消」，PIN 由 pinBackdrop 处理）
        setOnClickListener {
            if (!connecting && !pinShown) listener?.onConnClose()
        }
        addView(panel)
        pinBackdrop.setBackgroundColor(android.graphics.Color.argb(191, 0, 0, 0))
        pinBackdrop.isClickable = true
        pinBackdrop.visibility = GONE
        addView(pinBackdrop)
        // PIN 弹窗作为 ConnectionSheetView 直接子 View（不放入 FrameLayout 容器），由 onLayout 精确居中并随抖动动画一起位移。
        addView(pinDialog)
        pinDialog.visibility = GONE
        setOnApplyWindowInsetsListener { _, insets ->
            val ime = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                insets.getInsets(WindowInsets.Type.ime()).bottom
            } else {
                @Suppress("DEPRECATION")
                val systemBottom = insets.systemWindowInsetBottom
                // API 29 无 Type.ime()：减去稳定导航栏，仅把真正弹出的输入法计入底部占用。
                if (systemBottom > insets.stableInsetBottom) systemBottom else 0
            }
            if (ime != imeBottom) {
                imeBottom = ime
                requestLayout()
            }
            insets
        }

        panel.listener = object : ConnPanelView.Callback {
            override fun onRefresh() = listener?.onConnRefresh() ?: Unit
            override fun onClose() = listener?.onConnClose() ?: Unit
            override fun onConnectCamera(camera: DiscoveredCamera) = listener?.onConnConnectCamera(camera) ?: Unit
            override fun onConnectManual(host: String, port: Int, deviceName: String?, pin: String?) =
                listener?.onConnConnectManual(host, port, deviceName, pin) ?: Unit
            override fun onForgetPin(host: String, port: Int, deviceName: String?) =
                listener?.onConnForgetPin(host, port, deviceName) ?: Unit
            override fun isHostPaired(host: String): Boolean = listener?.onConnIsHostPaired(host) ?: false
            override fun onCancel() = listener?.onConnCancel() ?: Unit
            override fun onDisconnect() = listener?.onConnDisconnect() ?: Unit
        }
        pinDialog.onSubmit = { host, port, deviceName, pin ->
            listener?.onConnConnectManual(host, port, deviceName, pin)
        }
        pinDialog.onCancel = { cancelPinByUser() }
        pinBackdrop.setOnClickListener { cancelPinByUser() }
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

    fun setConnected(connected: Boolean) {
        panel.setConnected(connected)
    }

    /** P1-1：进入连接加载状态（主文案「正在连接 {deviceName}」+ 步骤副文案 + 自绘旋转进度 + 取消按钮）。 */
    fun presentConnecting(host: String, port: Int, deviceName: String?, step: ConnectionStep) {
        pinHideGen++
        pinShown = false
        pinDialog.clearFocusAndHideKeyboard()
        pinDialog.visibility = GONE
        pinBackdrop.animate().cancel()
        pinBackdrop.visibility = GONE
        connecting = true
        panel.presentConnecting(host, port, deviceName, step)
    }

    /** P1-1：更新步骤副文案与已用时间（>5s 显示慢提示 `conn.slow_hint`）。 */
    fun updateConnectingStep(step: ConnectionStep, elapsedMs: Long) {
        panel.updateConnectingStep(step, elapsedMs)
    }

    /** P1-1：回到空闲（取消/失败/成功）；卡片 160ms 收起，恢复设备行与手动连接按钮。 */
    fun showIdle() {
        connecting = false
        panel.showIdle(animated = true)
    }

    /**
     * 成功连接后收起整个连接页（160ms 浮层退场后置 GONE 并回调，供 A4 在 CONNECTED/PREVIEWING 时调用；
     * 若 A4 直接置 GONE 则无动画）。
     */
    private var collapsing = false

    fun cancelCollapseIfNeeded() {
        if (!collapsing) return
        collapsing = false
        playOverlayEnter(panel, reversing = true)
    }

    fun dismissWithCollapse(onFinished: (() -> Unit)? = null) {
        collapsing = true
        connecting = false
        pinShown = false
        pinHideGen++
        pinDialog.clearFocusAndHideKeyboard()
        pinDialog.visibility = GONE
        pinBackdrop.animate().cancel()
        pinBackdrop.visibility = GONE
        panel.showIdle(animated = false)
        playOverlayExit(panel) {
            if (!collapsing) return@playOverlayExit
            collapsing = false
            visibility = GONE
            onFinished?.invoke()
        }
    }

    /** 失败走现有错误横幅：先退出加载卡片（立即）再显示原因 + 重试连接 / 重新配对。 */
    fun showError(reason: String, host: String, port: Int, deviceName: String?) {
        connecting = false
        panel.showIdle(animated = false)
        panel.showError(reason, host, port, deviceName)
    }

    fun clearError() {
        panel.clearError()
    }

    fun presentPinPrompt(host: String, port: Int, deviceName: String?, errorMessage: String?) {
        pinHideGen++
        pinShown = true
        pinBackdrop.animate().cancel()
        pinDialog.animate().cancel()
        pinBackdrop.visibility = VISIBLE
        pinBackdrop.alpha = 0f
        pinBackdrop.animate().alpha(1f).setDuration(CmMotion.MOTION_OVERLAY_IN_MS).start()
        pinDialog.visibility = VISIBLE
        pinDialog.present(host, port, deviceName, errorMessage)
        playOverlayEnter(pinDialog)
        requestApplyInsets()
        pinDialog.postDelayed({
            if (pinShown && pinDialog.visibility == VISIBLE) {
                pinDialog.focusField()
            }
        }, 160L)
    }

    fun notifyPinAuthFailed(message: String?) {
        if (!pinShown) {
            pinHideGen++
            pinShown = true
            pinBackdrop.animate().cancel()
            pinBackdrop.visibility = VISIBLE
            pinBackdrop.alpha = 1f
            pinDialog.visibility = VISIBLE
            pinDialog.alpha = 1f
            pinDialog.scaleX = 1f
            pinDialog.scaleY = 1f
            pinDialog.translationY = 0f
            requestApplyInsets()
        }
        pinDialog.notifyFailed(message)
    }

    fun dismissPinPrompt() {
        if (!pinShown && pinBackdrop.visibility != View.VISIBLE) {
            pinDialog.visibility = GONE
            pinBackdrop.visibility = GONE
            return
        }
        pinShown = false
        val gen = ++pinHideGen
        pinDialog.clearFocusAndHideKeyboard()
        pinBackdrop.animate().cancel()
        pinBackdrop.animate().alpha(0f).setDuration(CmMotion.MOTION_OVERLAY_OUT_MS).withEndAction {
            if (gen == pinHideGen && !pinShown) pinBackdrop.visibility = GONE
        }.start()
        playOverlayExit(pinDialog) {
            if (gen == pinHideGen && !pinShown) pinDialog.visibility = GONE
        }
    }

    fun refreshLanguage() {
        panel.refreshLanguage()
        pinDialog.refreshLanguage()
    }

    /** PIN 取消（取消按钮 / 遮罩空白 / 返回键）：连接中发 onConnCancel（A4 → CancelConnect），预输入仅清理弹窗。 */
    private fun cancelPinByUser() {
        val wasConnecting = connecting
        dismissPinPrompt()
        if (wasConnecting) listener?.onConnCancel()
    }

    fun onBack(): Boolean {
        if (isPinPromptVisible) {
            cancelPinByUser()
            return true
        }
        return false
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        val W = width
        val H = height
        val d = resources.displayMetrics.density
        val visibleH = max((72f * d).roundToInt(), H - imeBottom)
        val sideMargin = (if (W < (480f * d).toInt()) 8f else 32f) * d
        val panelW = min((980f * d).roundToInt(), max(0, W - (sideMargin * 2f).roundToInt()))
        val tightKeyboard = imeBottom > 0 && visibleH < (180f * d).toInt()
        val verticalMargin = ((if (tightKeyboard) 2f else if (imeBottom > 0 || visibleH < (320f * d).toInt()) 8f else if (visibleH < (500f * d).toInt()) 22f else 40f) * d).roundToInt()
        val panelH = min((560f * d).roundToInt(), max(0, visibleH - verticalMargin * 2))
        val px = (W - panelW) / 2
        val py = max(0, (visibleH - panelH) / 2)
        place(panel, px, py, panelW, panelH)
        place(pinBackdrop, 0, 0, W, H)
        val dw = min((360f * d).roundToInt(), max(0, W - (16f * d).roundToInt()))
        val dialogVerticalMargin = (if (tightKeyboard) 4f else 16f) * d
        val dh = min((216f * d).roundToInt(), max(0, visibleH - dialogVerticalMargin.roundToInt()))
        val dx = ((W - dw) * 0.5f).roundToInt()
        // IME 弹出时把弹窗限制在剩余可见区顶部；PinDialogView 内部可滚动，极矮可见区也能访问输入框和按钮。
        val preferredDy = if (imeBottom > 0) (8f * d).roundToInt() else if (H < dh * 3) (18f * d).roundToInt() else ((visibleH - dh) * 0.42f).roundToInt()
        val dy = preferredDy.coerceIn(0, max(0, visibleH - dh))
        if (pinDialog.visibility == View.VISIBLE || pinShown) place(pinDialog, dx, dy, dw, dh)
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (changedView === this && visibility == VISIBLE) {
            playOverlayEnter(panel)
        }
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
    private val connectBadge = makeLabel(context, 10f, CmTheme.TEXT_PRIMARY, CmTheme.sansBold).apply {
        gravity = Gravity.CENTER
        letterSpacing = 0.05f
        background = roundedBox(CmTheme.SURFACE_HIGHLIGHT, radiusPx = CmTheme.dp(context, 3f))
    }
    private val divider = View(context).apply { setBackgroundColor(CmTheme.HAIRLINE) }

    init {
        setBackgroundColor(CmTheme.SURFACE)
        addView(dot); addView(nameLabel); addView(addrLabel); addView(connectBadge); addView(divider)
    }

    fun bind(camera: DiscoveredCamera, paired: Boolean, isLast: Boolean) {
        dot.background = ovalBox(CmTheme.TEXT_SECONDARY)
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
private class ConnBodyLayout(context: Context) : FrameLayout(context) {
    var desiredHeightPx: Int = 0

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = desiredHeightPx.coerceAtLeast(0)
        super.onMeasure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY))
    }
}

private class ConnPanelView(context: Context) : FrameLayout(context) {

    interface Callback {
        fun onRefresh()
        fun onClose()
        fun onConnectCamera(camera: DiscoveredCamera)
        fun onConnectManual(host: String, port: Int, deviceName: String?, pin: String?)
        fun onForgetPin(host: String, port: Int, deviceName: String?)
        fun isHostPaired(host: String): Boolean
        fun onCancel()
        fun onDisconnect()
    }

    var listener: Callback? = null

    private val density = resources.displayMetrics.density
    private var connecting = false
    private var connected = false
    private var suppressManualDirty = false
    private var manualInputEdited = false

    private val headerTitle = makeLabel(context, 13f, CmTheme.TEXT_PRIMARY, CmTheme.sansBold).apply {
        id = R.id.conn_title
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
        isSingleLine = true
        ellipsize = TextUtils.TruncateAt.END
    }
    private val refreshButton = makeLabel(context, 13f, CmTheme.SELECTED_INK, CmTheme.sansBold).apply {
        id = R.id.conn_scan_btn
        gravity = Gravity.CENTER
    }
    private val closeButton = makeLabel(context, 13f, CmTheme.TEXT_PRIMARY, CmTheme.sansBold).apply {
        id = R.id.conn_close_btn
        gravity = Gravity.CENTER
    }
    private val disconnectButton = makeLabel(context, 13f, CmTheme.RECORD_RED, CmTheme.sansBold).apply {
        gravity = Gravity.CENTER
        visibility = GONE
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
    private val bodyScroll = ScrollView(context).apply {
        isVerticalScrollBarEnabled = true
    }
    private val bodyContent = ConnBodyLayout(context)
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
        imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI
    }
    private val portField = makeField().apply {
        id = R.id.conn_port_field
        inputType = InputType.TYPE_CLASS_NUMBER
        imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI
        setText("2222")
    }
    private val connectButton = makeLabel(context, 13f, CmTheme.TEXT_PRIMARY, CmTheme.sansBold).apply {
        id = R.id.conn_connect_btn
        gravity = Gravity.CENTER
        background = roundedBox(CmTheme.SURFACE_HIGHLIGHT, radiusPx = CmTheme.dp(context, 3f))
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
    private val retryButton = makeLabel(context, 10f, CmTheme.TEXT_PRIMARY, CmTheme.sansBold).apply {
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

    private val connectingCard = ConnectingCardView(context).apply {
        id = R.id.conn_connecting_card
        visibility = GONE
        onCancel = { listener?.onCancel() }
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

        addView(headerTitle); addView(refreshButton); addView(disconnectButton); addView(closeButton); addView(headerDivider)
        bodyScroll.addView(bodyContent, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        addView(bodyScroll)
        bodyContent.addView(bonjourLabel)
        scrollView.addView(listContainer, FrameLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        bodyContent.addView(scrollView)
        bodyContent.addView(emptyLabel)
        bodyContent.addView(columnDivider); bodyContent.addView(manualLabel); bodyContent.addView(hostField); bodyContent.addView(portField); bodyContent.addView(connectButton)
        bodyContent.addView(errorBanner)
        errorBanner.addView(errorLabel); errorBanner.addView(retryButton); errorBanner.addView(repairButton)
        bodyContent.addView(diagLabel)
        addView(connectingCard)

        styleTile(refreshButton, CmTheme.SURFACE, CmTheme.HAIRLINE, CmTheme.SELECTED_INK)
        styleTile(
            disconnectButton,
            CmTheme.withAlpha(CmTheme.RECORD_RED, 0.14f),
            CmTheme.withAlpha(CmTheme.RECORD_RED, 0.75f),
            CmTheme.RECORD_RED,
        )
        styleTile(closeButton, CmTheme.SURFACE, CmTheme.HAIRLINE, CmTheme.TEXT_PRIMARY)
        styleTile(retryButton, CmTheme.SURFACE, CmTheme.TEXT_PRIMARY, CmTheme.TEXT_PRIMARY)
        styleTile(repairButton, CmTheme.SURFACE, CmTheme.HAIRLINE, CmTheme.TEXT_PRIMARY)

        attachTap(refreshButton) { listener?.onRefresh() }
        attachTap(closeButton) { hideKeyboard(); listener?.onClose() }
        attachTap(disconnectButton) { if (!connecting) listener?.onDisconnect() }
        attachTap(connectButton) { handleManualConnect() }
        hostField.addTextChangedListener(manualEditWatcher { manualInputEdited = true })
        portField.addTextChangedListener(manualEditWatcher { manualInputEdited = true })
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
            if (connecting) return@attachTap
            clearError()
            listener?.onConnectManual(failedHost ?: return@attachTap, failedPort, failedDeviceName, null)
        }
        attachTap(repairButton) {
            if (connecting) return@attachTap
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
        headerTitle.contentDescription = headerTitle.text
        refreshButton.text = L10n.string(context, "conn.scan")
        disconnectButton.text = L10n.string(context, "conn.disconnect_btn")
        disconnectButton.contentDescription = disconnectButton.text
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
        connectingCard.refreshLanguage()
        if (errorBanner.visibility == View.VISIBLE && errorLabel.text.isNotEmpty()) {
            // 保留原文（由 App 回传的原因）；仅刷新按钮文案
        }
    }

    fun presentConnecting(host: String, port: Int, deviceName: String?, step: ConnectionStep) {
        connecting = true
        clearError()
        hideKeyboard()
        connectingCard.present(host, port, deviceName, step)
        connectingCard.visibility = View.VISIBLE
        playOverlayEnter(connectingCard)
        applyConnectingState(true)
        requestLayout()
    }

    fun updateConnectingStep(step: ConnectionStep, elapsedMs: Long) {
        connectingCard.update(step, elapsedMs)
    }

    fun showIdle(animated: Boolean) {
        val was = connecting
        connecting = false
        connectingCard.stopSpinner()
        applyConnectingState(false)
        if (was && animated && connectingCard.visibility == View.VISIBLE) {
            playOverlayExit(connectingCard) {
                if (!connecting) connectingCard.visibility = View.GONE
            }
        } else {
            connectingCard.animate().cancel()
            connectingCard.alpha = 1f
            connectingCard.scaleX = 1f
            connectingCard.scaleY = 1f
            connectingCard.translationY = 0f
            connectingCard.visibility = View.GONE
        }
        requestLayout()
    }

    private fun applyConnectingState(on: Boolean) {
        val a = if (on) 0.45f else 1f
        refreshButton.isEnabled = !on
        refreshButton.alpha = a
        disconnectButton.isEnabled = !on
        disconnectButton.alpha = a
        scrollView.alpha = a
        emptyLabel.alpha = a
        hostField.isEnabled = !on
        hostField.alpha = a
        portField.isEnabled = !on
        portField.alpha = a
        connectButton.isEnabled = !on
        connectButton.alpha = a
        for (i in 0 until listContainer.childCount) {
            val c = listContainer.getChildAt(i)
            c.isEnabled = !on
            c.alpha = a
        }
        if (on) hideKeyboard()
    }

    fun setConnected(value: Boolean) {
        if (connected == value) return
        connected = value
        refreshButton.visibility = if (value) GONE else VISIBLE
        disconnectButton.visibility = if (value) VISIBLE else GONE
        disconnectButton.isEnabled = !connecting
        disconnectButton.alpha = if (connecting) 0.45f else 1f
        requestLayout()
    }

    fun updateDiag(ip: String?) {
        if (ip == currentIp && diagLabel.text.isNotEmpty()) return
        currentIp = ip
        val ipText = if (ip.isNullOrBlank()) L10n.string(context, "conn.ip_unavailable") else ip
        diagLabel.text = String.format(Locale.US, L10n.string(context, "conn.diag_format"), ipText)
    }

    fun prefillManual(host: String?, port: Int) {
        if (manualInputEdited) return
        if (!host.isNullOrBlank() && hostField.text.isNullOrBlank()) {
            setAutoFieldText(hostField, host)
            if (port in 1..65535) setAutoFieldText(portField, port.toString())
        } else if (port > 0 && portField.text.isNullOrBlank()) {
            setAutoFieldText(portField, port.toString())
        }
    }

    private fun syncManualTargetIfAuto(host: String?, port: Int) {
        if (manualInputEdited) return
        val autoHost = host?.trim().orEmpty()
        if (autoHost.isEmpty()) return
        setAutoFieldText(hostField, autoHost)
        if (port in 1..65535) setAutoFieldText(portField, port.toString())
    }

    private fun setAutoFieldText(field: EditText, value: String) {
        if (field.text?.toString() == value) return
        val previous = suppressManualDirty
        suppressManualDirty = true
        try {
            field.setText(value)
            field.setSelection(value.length)
        } finally {
            suppressManualDirty = previous
        }
    }

    private fun manualEditWatcher(onEdited: () -> Unit): TextWatcher = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
        override fun afterTextChanged(s: Editable?) {
            if (!suppressManualDirty) onEdited()
        }
    }

    private var rowsBuilt = false

    fun updateCameras(cameras: List<DiscoveredCamera>, lastHost: String?, lastPort: Int) {
        val safeCameras = cameras.map { it.safeDisplay() }
        if (rowsBuilt && safeCameras == lastCameras && lastHost == lastCameraHost && lastPort == lastCameraPort) return
        if (!manualInputEdited && !hostField.hasFocus() && !portField.hasFocus() && lastHost != null &&
            hostField.text.toString() == lastHost && portField.text.toString() == lastPort.toString()) {
            safeCameras.singleOrNull { !it.isManual && it.host == lastHost && it.port in 1..65535 }
                ?.let { setAutoFieldText(portField, it.port.toString()) }
        }
        lastCameras = safeCameras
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
            if (connecting) {
                row.alpha = 0.45f
                row.isEnabled = false
            }
            attachTap(row) {
                if (!connecting) {
                    syncManualTargetIfAuto(cam.host, cam.port)
                    listener?.onConnectCamera(cam)
                }
            }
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
        syncManualTargetIfAuto(host, failedPort)
        errorLabel.text = String.format(Locale.US, L10n.string(context, "toast.conn_failed"), reason.ifEmpty { "--" })
        errorBanner.visibility = View.VISIBLE
        bodyContent.requestLayout()
        bodyScroll.requestLayout()
        // 错误横幅需可点：加载卡片若仍显示则立即退出并恢复设备行/手动连接按钮。
        if (connecting) showIdle(false)
    }

    fun clearError() {
        errorBanner.visibility = View.GONE
        errorLabel.text = ""
        bodyContent.requestLayout()
        bodyScroll.requestLayout()
    }

    fun isErrorVisible(): Boolean = errorBanner.visibility == View.VISIBLE

    private fun handleManualConnect() {
        if (connecting) return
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
        val compact = panelH < dp(430f)
        val ultra = panelH < dp(340f)
        val headerH = dp(when {
            panelH < dp(130f) -> 34f
            ultra -> 46f
            else -> 52f
        })
        val fullTitle = L10n.string(context, "conn.title")
        headerTitle.setTextIfChanged(if (headerTitle.paint.measureText(fullTitle) > panelW - dp(222f))
            fullTitle.substringBefore(" · ") else fullTitle)
        place(headerTitle, dp(16f), 0, panelW - dp(222f), headerH)
        place(refreshButton, panelW - dp(202f), dp(2f), dp(104f), headerH - dp(4f))
        place(disconnectButton, panelW - dp(202f), dp(2f), dp(104f), headerH - dp(4f))
        place(closeButton, panelW - dp(90f), dp(2f), dp(78f), headerH - dp(4f))
        place(headerDivider, 0, headerH - hairline, panelW, hairline)

        val bodyY = headerH
        val bodyH = panelH - bodyY
        // 窄屏或极矮面板（含 270dp 高、横屏宽而矮）统一走单列滚动，避免双栏错误按钮被压没。
        val narrow = panelW < dp(560f) || panelH < dp(340f)
        var contentH = bodyH
        if (narrow) {
            // 单列滚动布局：320×270dp 窗口下先看发现列表，再向下滚到手动连接、错误与 Wi-Fi 诊断。
            val pad = dp(12f)
            val innerW = max(0, panelW - pad * 2)
            val listY = dp(20f)
            val listH = dp(if (panelH < dp(300f)) 84f else 104f)
            val manualY = listY + listH + dp(8f)
            val hostY = manualY + dp(16f)
            val fieldH = dp(34f)
            val gap = dp(4f)
            val portY = hostY + fieldH + gap
            val connectY = portY + fieldH + gap
            val connectH = dp(38f)
            val errY = connectY + connectH + dp(6f)
            val errVisible = errorBanner.visibility == View.VISIBLE
            val errH = if (errVisible) dp(82f) else 0
            val diagY = errY + errH + if (errVisible) dp(6f) else 0
            val diagH = dp(36f)
            contentH = diagY + diagH + dp(8f)
            bodyContent.desiredHeightPx = contentH
            bodyContent.forceLayout()
            bodyScroll.forceLayout()
            place(bodyScroll, 0, bodyY, panelW, bodyH)

            place(bonjourLabel, pad, dp(4f), innerW, dp(12f))
            place(scrollView, pad, listY, innerW, listH)
            place(emptyLabel, pad, listY, innerW, listH)
            place(columnDivider, 0, 0, 0, 0)
            place(manualLabel, pad, manualY, innerW, dp(12f))
            place(hostField, pad, hostY, innerW, fieldH)
            place(portField, pad, portY, innerW, fieldH)
            place(connectButton, pad, connectY, innerW, connectH)
            place(errorBanner, pad, errY, innerW, errH)
            if (errVisible) {
                val btnH = dp(26f)
                val btnY = max(0, errH - btnH - dp(4f))
                val labelH = max(dp(16f), btnY - dp(6f))
                place(errorLabel, dp(10f), dp(4f), max(0, innerW - dp(20f)), labelH)
                val halfBtnW = max(0, ((innerW - dp(28f)) * 0.5f).toInt())
                place(retryButton, dp(10f), btnY, halfBtnW, btnH)
                place(repairButton, dp(10f) + halfBtnW + dp(8f), btnY, max(0, innerW - dp(28f) - halfBtnW), btnH)
            }
            place(diagLabel, pad, diagY, innerW, diagH)
            // adjustNothing 下键盘出现后窗口自身不变；视口缩小时把正在编辑的输入框滚回可见区。
            if (contentH > bodyH) {
                val focused = when {
                    hostField.hasFocus() -> hostField
                    portField.hasFocus() -> portField
                    else -> null
                }
                if (focused != null) {
                    bodyScroll.post {
                        if (focused.hasFocus()) {
                            focused.requestRectangleOnScreen(Rect(0, 0, focused.width, focused.height), false)
                        }
                    }
                }
            }
        } else {
            bodyContent.desiredHeightPx = bodyH
            bodyContent.forceLayout()
            bodyScroll.forceLayout()
            place(bodyScroll, 0, bodyY, panelW, bodyH)
            val leftW = (panelW * 0.58f).toInt()
            if (compact) {
                place(bonjourLabel, dp(16f), dp(4f), leftW - dp(32f), dp(12f))
                val listX = dp(12f)
                val listY = dp(18f)
                val listW = leftW - dp(24f)
                val listH = max(0, bodyH - dp(20f))
                place(scrollView, listX, listY, listW, listH)
                place(emptyLabel, listX, listY, listW, listH)
                place(columnDivider, leftW, 0, hairline, bodyH)

                val rx = leftW + dp(16f)
                val rw = panelW - leftW - dp(32f)
                val fieldH = dp(if (ultra) 30f else 34f)
                val connectH = dp(if (ultra) 34f else 38f)
                val manualY = dp(4f)
                val hostY = dp(18f)
                val portY = hostY + fieldH + dp(4f)
                val connectY = portY + fieldH + dp(4f)
                place(manualLabel, rx, manualY, rw, dp(12f))
                place(hostField, rx, hostY, rw, fieldH)
                place(portField, rx, portY, rw, fieldH)
                place(connectButton, rx, connectY, rw, connectH)

                val diagH = dp(30f)
                val diagY = bodyH - diagH - dp(4f)
                val errY = connectY + connectH + dp(4f)
                val errH = max(0, diagY - dp(4f) - errY)
                place(errorBanner, rx, errY, rw, errH)
                if (errorBanner.visibility == View.VISIBLE) {
                    val btnH = dp(if (ultra) 24f else 26f)
                    val btnY = max(0, errH - btnH - dp(4f))
                    val labelH = max(dp(16f), btnY - dp(6f))
                    place(errorLabel, dp(10f), dp(4f), rw - dp(20f), labelH)
                    val halfBtnW = ((rw - dp(28f)) * 0.5f).toInt()
                    place(retryButton, dp(10f), btnY, halfBtnW, btnH)
                    place(repairButton, dp(10f) + halfBtnW + dp(8f), btnY, halfBtnW, btnH)
                }
                place(diagLabel, rx, diagY, rw, diagH)
            } else {
                place(bonjourLabel, dp(20f), dp(14f), leftW - dp(40f), dp(14f))
                val listX = dp(16f)
                val listY = dp(36f)
                val listW = leftW - dp(32f)
                val listH = bodyH - dp(52f)
                place(scrollView, listX, listY, listW, listH)
                place(emptyLabel, listX, listY, listW, listH)
                place(columnDivider, leftW, 0, hairline, bodyH)

                val rx = leftW + dp(24f)
                val rw = panelW - leftW - dp(48f)
                place(manualLabel, rx, dp(14f), rw, dp(14f))
                place(hostField, rx, dp(38f), rw, dp(44f))
                place(portField, rx, dp(94f), rw, dp(44f))
                place(connectButton, rx, dp(154f), rw, dp(46f))

                place(errorBanner, rx, dp(216f), rw, dp(112f))
                if (errorBanner.visibility == View.VISIBLE) {
                    place(errorLabel, dp(12f), dp(10f), rw - dp(24f), dp(52f))
                    val halfBtnW = ((rw - dp(34f)) * 0.5f).toInt()
                    place(retryButton, dp(12f), dp(70f), halfBtnW, dp(32f))
                    place(repairButton, dp(12f) + halfBtnW + dp(10f), dp(70f), halfBtnW, dp(32f))
                }
                place(diagLabel, rx, bodyH - dp(72f), rw, dp(56f))
            }
        }

        if (connectingCard.visibility == View.VISIBLE) {
            val cw = min(dp(420f), max(0, panelW - dp(32f)))
            val ch = min(dp(236f), max(0, bodyH - dp(12f)))
            val cx = (panelW - cw) / 2
            val cy = bodyY + max(0, (bodyH - ch) / 2)
            place(connectingCard, cx, cy, cw, ch)
        }
    }
}

/** 连接加载卡片（P1-1）：自绘旋转进度 + 主文案「正在连接 {deviceName}」+ 步骤副文案 + 目标 host:port + 慢提示 + 取消。 */
private class ConnectingCardView(context: Context) : FrameLayout(context) {

    var onCancel: (() -> Unit)? = null

    private val density = resources.displayMetrics.density
    private val spinner = ConnectingSpinnerView(context).apply { id = R.id.conn_spinner }
    private val titleLabel = makeLabel(context, 13f, CmTheme.TEXT_PRIMARY, CmTheme.sansBold).apply {
        id = R.id.conn_connecting_title
        gravity = Gravity.CENTER
        ellipsize = TextUtils.TruncateAt.END
    }
    private val stepLabel = makeLabel(context, 11f, CmTheme.SELECTED_INK, CmTheme.sansMedium).apply {
        id = R.id.conn_connecting_step
        gravity = Gravity.CENTER
        ellipsize = TextUtils.TruncateAt.END
    }
    private val targetLabel = makeLabel(context, 11f, CmTheme.TEXT_SECONDARY, CmTheme.sansMedium).apply {
        id = R.id.conn_connecting_target
        CmTheme.tabular(this)
        gravity = Gravity.CENTER
    }
    private val slowHint = makeLabel(context, 10f, CmTheme.WARN_ORANGE, CmTheme.sansMedium).apply {
        id = R.id.conn_slow_hint
        gravity = Gravity.CENTER
        ellipsize = TextUtils.TruncateAt.END
        visibility = INVISIBLE
    }
    private val cancelButton = makeLabel(context, 11f, CmTheme.TEXT_PRIMARY, CmTheme.sansBold).apply {
        id = R.id.conn_cancel_btn
        gravity = Gravity.CENTER
    }

    private var host: String = ""
    private var port: Int = 2222
    private var deviceName: String? = null
    private var step: ConnectionStep = ConnectionStep.NONE
    private var elapsedMs: Long = 0L

    init {
        background = roundedBox(CmTheme.SURFACE, CmTheme.HAIRLINE, CmTheme.dp(context, 4f), CmTheme.dp(context, 1f))
        elevation = CmTheme.dp(context, 10f)
        isClickable = true
        setOnClickListener { }
        addView(spinner)
        addView(titleLabel)
        addView(stepLabel)
        addView(targetLabel)
        addView(slowHint)
        addView(cancelButton)
        styleTile(cancelButton, CmTheme.SURFACE_HIGHLIGHT, CmTheme.HAIRLINE, CmTheme.TEXT_PRIMARY, 3f, 0.75f)
        attachTap(cancelButton) { onCancel?.invoke() }
        refreshLanguage()
    }

    fun present(host: String, port: Int, deviceName: String?, step: ConnectionStep) {
        this.host = host
        this.port = port
        this.deviceName = deviceName
        this.step = step
        this.elapsedMs = 0L
        slowHint.visibility = INVISIBLE
        refreshLanguage()
        spinner.start()
    }

    fun update(step: ConnectionStep, elapsedMs: Long) {
        this.step = step
        this.elapsedMs = elapsedMs
        applyStepTexts()
        slowHint.visibility = if (elapsedMs > CmMotion.CONNECT_SLOW_HINT_MS) VISIBLE else INVISIBLE
    }

    fun stopSpinner() {
        spinner.stop()
    }

    fun refreshLanguage() {
        val name = deviceName?.takeIf { it.isNotBlank() } ?: host
        titleLabel.text = String.format(Locale.US, L10n.string(context, "x.conn.connecting"), name)
        titleLabel.contentDescription = titleLabel.text
        targetLabel.text = "$host:$port"
        slowHint.text = L10n.string(context, "conn.slow_hint")
        cancelButton.text = L10n.string(context, "conn.cancel")
        cancelButton.contentDescription = cancelButton.text
        applyStepTexts()
    }

    private fun applyStepTexts() {
        val key = when (step) {
            ConnectionStep.WS -> "conn.step.ws"
            ConnectionStep.HELLO -> "conn.step.hello"
            ConnectionStep.PIN -> "conn.step.pin"
            ConnectionStep.SDP -> "conn.step.sdp"
            ConnectionStep.ICE -> "conn.step.ice"
            ConnectionStep.DTLS -> "conn.step.dtls"
            ConnectionStep.DATA_CHANNEL -> "conn.step.data_channel"
            ConnectionStep.PROTO_HELLO -> "conn.step.proto_hello"
            ConnectionStep.PREVIEW -> "conn.step.preview"
            ConnectionStep.NONE -> "x.conn.preparing"
        }
        stepLabel.text = L10n.string(context, key)
    }

    private fun dp(v: Float) = (v * density).roundToInt()

    private fun place(child: View, x: Int, y: Int, w: Int, h: Int) {
        val ww = max(w, 0)
        val hh = max(h, 0)
        child.measure(MeasureSpec.makeMeasureSpec(ww, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(hh, MeasureSpec.EXACTLY))
        child.layout(x, y, x + ww, y + hh)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        val w = right - left
        val h = bottom - top
        val tiny = h < dp(220f)
        val sp = dp(if (tiny) 30f else 38f)
        val top = dp(if (tiny) 8f else 16f)
        val innerW = max(0, w - dp(32f))
        place(spinner, (w - sp) / 2, top, sp, sp)
        if (tiny) {
            place(titleLabel, dp(16f), dp(40f), innerW, dp(18f))
            place(stepLabel, dp(16f), dp(58f), innerW, dp(16f))
            place(targetLabel, dp(16f), dp(75f), innerW, dp(14f))
            place(slowHint, dp(16f), dp(91f), innerW, dp(14f))
        } else {
            place(titleLabel, dp(16f), dp(62f), innerW, dp(22f))
            place(stepLabel, dp(16f), dp(88f), innerW, dp(18f))
            place(targetLabel, dp(16f), dp(108f), innerW, dp(16f))
            place(slowHint, dp(16f), dp(130f), innerW, dp(16f))
        }
        val bw = min(dp(180f), max(0, w - dp(48f)))
        val bh = dp(if (tiny) 34f else 38f)
        place(cancelButton, (w - bw) / 2, max(dp(4f), h - dp(if (tiny) 8f else 14f) - bh), bw, bh)
    }
}

/** 自绘旋转进度（P1-1）：底圈 track + 270° 青色弧，ValueAnimator 900ms/圈。 */
private class ConnectingSpinnerView(context: Context) : View(context) {

    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val oval = RectF()
    private var rotation = 0f
    private var animator: ValueAnimator? = null

    fun start() {
        if (animator != null) return
        animator = ValueAnimator.ofFloat(0f, 360f).apply {
            duration = 900L
            interpolator = LinearInterpolator()
            repeatCount = ValueAnimator.INFINITE
            addUpdateListener {
                rotation = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    fun stop() {
        animator?.cancel()
        animator = null
        rotation = 0f
        invalidate()
    }

    override fun onDetachedFromWindow() {
        stop()
        super.onDetachedFromWindow()
    }

    override fun sendAccessibilityEventUnchecked(event: android.view.accessibility.AccessibilityEvent) {
        val t = event.eventType
        if (t == android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED || t == android.view.accessibility.AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED) return
        super.sendAccessibilityEventUnchecked(event)
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val r = min(w, h) * 0.5f - density * 3f
        if (r <= 1f) return
        val cx = w * 0.5f
        val cy = h * 0.5f
        paint.strokeWidth = density * 2.5f
        paint.color = CmTheme.TEXT_DISABLED
        canvas.drawCircle(cx, cy, r, paint)
        paint.color = CmTheme.SELECTED_INK
        oval.set(cx - r, cy - r, cx + r, cy + r)
        canvas.drawArc(oval, rotation, 270f, false, paint)
    }
}

/** PIN 配对弹窗（360×216dp）。 */
private class PinBodyLayout(context: Context) : FrameLayout(context) {
    var desiredHeightPx: Int = 0

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), desiredHeightPx.coerceAtLeast(0))
    }
}

private class PinDialogView(context: Context) : FrameLayout(context) {

    var onSubmit: ((host: String, port: Int, deviceName: String?, pin: String) -> Unit)? = null
    var onCancel: (() -> Unit)? = null

    private val density = resources.displayMetrics.density
    private val titleLabel = makeLabel(context, 13f, CmTheme.TEXT_PRIMARY, CmTheme.sansBold).apply {
        id = R.id.conn_pin_title
        gravity = Gravity.CENTER
        isSingleLine = true
        ellipsize = TextUtils.TruncateAt.END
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
        imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI
        setPadding(CmTheme.dp(context, 12f).toInt(), 0, CmTheme.dp(context, 12f).toInt(), 0)
    }
    private val cancelButton = makeLabel(context, 10f, CmTheme.TEXT_SECONDARY, CmTheme.sansBold).apply {
        id = R.id.conn_pin_cancel_btn
        gravity = Gravity.CENTER
    }
    private val submitButton = makeLabel(context, 10f, CmTheme.TEXT_PRIMARY, CmTheme.sansBold).apply {
        id = R.id.conn_pin_submit_btn
        gravity = Gravity.CENTER
    }

    private var pendingHost: String = ""
    private var pendingPort: Int = 2222
    private var pendingDeviceName: String? = null
    private var shakeAnim: ObjectAnimator? = null
    private val contentScroll = ScrollView(context).apply { isVerticalScrollBarEnabled = true }
    private val contentBody = PinBodyLayout(context)

    init {
        background = roundedBox(CmTheme.CHROME_BG, CmTheme.TEXT_PRIMARY, CmTheme.dp(context, 4f), CmTheme.dp(context, 1f))
        elevation = CmTheme.dp(context, 16f)
        contentScroll.addView(contentBody, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        addView(contentScroll)
        contentBody.addView(titleLabel); contentBody.addView(errorLabel); contentBody.addView(pinField); contentBody.addView(cancelButton); contentBody.addView(submitButton)
        styleTile(cancelButton, CmTheme.SURFACE, CmTheme.HAIRLINE, CmTheme.TEXT_SECONDARY, 3f, 0f)
        styleTile(submitButton, CmTheme.SURFACE_HIGHLIGHT, CmTheme.TEXT_PRIMARY, CmTheme.TEXT_PRIMARY, 3f, 0f)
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
        val outerW = right - left
        val outerH = bottom - top
        val dw = right - left
        val bodyH = dp(216f)
        contentBody.desiredHeightPx = bodyH
        contentBody.forceLayout()
        contentScroll.forceLayout()
        place(contentScroll, 0, 0, outerW, outerH)
        place(titleLabel, dp(16f), dp(18f), dw - dp(32f), dp(22f))
        place(errorLabel, dp(16f), dp(44f), dw - dp(32f), dp(18f))
        place(pinField, dp(28f), dp(70f), dw - dp(56f), dp(48f))
        val cancelW = ((dw - dp(68f)) * 0.45f).toInt()
        place(cancelButton, dp(28f), dp(142f), cancelW, dp(42f))
        place(submitButton, dp(28f) + cancelW + dp(12f), dp(142f), dw - dp(56f) - cancelW - dp(12f), dp(42f))
        if (outerH < bodyH && pinField.hasFocus()) {
            contentScroll.post {
                if (pinField.hasFocus()) {
                    pinField.requestRectangleOnScreen(Rect(0, 0, pinField.width, pinField.height), false)
                }
            }
        }
    }
}
