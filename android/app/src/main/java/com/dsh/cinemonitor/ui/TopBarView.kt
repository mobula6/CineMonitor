package com.dsh.cinemonitor.ui

import com.dsh.cinemonitor.R

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.text.TextUtils
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import com.dsh.cinemonitor.protocol.SessionState
import java.util.Locale
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 顶栏 104dp（对齐 iPad `CMTopBarView`）：
 * - 28dp 状态遥测行：连接状态点、相机名、电量、存储余量/可录时长、RTT/码率/实收 FPS、连接按钮、设置按钮；
 * - 76dp 摄影参数条：FPS / 快门 / 镜头变焦 / 中央时间码（或重连胶囊/等待/连接中）/ ISO / WB+Tint / 编解码徽章，
 *   按 W/1112 比例缩放；5 个参数槽可点击，转发 [Listener.onTopParamSlotClick] 由参数滚轮原位接管。
 */
class TopBarView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : FrameLayout(context, attrs) {

    interface Listener {
        fun onTopParamSlotClick(slot: TopParamSlot)
        fun onTopConnectClick()
        fun onTopSettingsClick()
    }

    var listener: Listener? = null
    var activeSlot: TopParamSlot? = null
        set(value) {
            field = value
            for ((slot, view) in slotViews) view.setSlotSelected(slot == value)
        }

    private val density = resources.displayMetrics.density

    private val statusDot = View(context).apply { id = R.id.top_status_dot }
    private val deviceButton = makeLabel(context, 11f, CmTheme.TEXT_PRIMARY, CmTheme.sansMedium).apply {
        id = R.id.top_device_name
        CmTheme.tabular(this)
        ellipsize = TextUtils.TruncateAt.END
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
    }
    private val batteryIcon = ImageView(context).apply {
        id = R.id.top_battery_icon
        scaleType = ImageView.ScaleType.FIT_CENTER
        setImageDrawable(tintedIcon(context, R.drawable.ic_cm_battery, CmTheme.TEXT_SECONDARY))
    }
    private val batteryLabel = makeLabel(context, 11f, CmTheme.TEXT_SECONDARY, CmTheme.sansMedium).apply {
        id = R.id.top_battery_label
        CmTheme.tabular(this)
    }
    private val storageIcon = ImageView(context).apply {
        id = R.id.top_storage_icon
        scaleType = ImageView.ScaleType.FIT_CENTER
        setImageDrawable(tintedIcon(context, R.drawable.ic_cm_storage, CmTheme.TEXT_SECONDARY))
    }
    private val storageLabel = makeLabel(context, 11f, CmTheme.TEXT_SECONDARY, CmTheme.sansMedium).apply {
        id = R.id.top_storage_label
        CmTheme.tabular(this)
        ellipsize = TextUtils.TruncateAt.END
    }
    private val networkLabel = makeLabel(context, 11f, CmTheme.TEXT_SECONDARY, CmTheme.sansMedium).apply {
        id = R.id.top_network_label
        CmTheme.tabular(this)
        gravity = Gravity.CENTER_VERTICAL or Gravity.END
    }
    private val settingsButton = IconTextButton(context).apply { id = R.id.top_btn_settings }
    private val connectButton = IconTextButton(context).apply { id = R.id.top_btn_connect }
    private val statusDivider = View(context)

    private val slotViews = LinkedHashMap<TopParamSlot, ParamSlotView>()
    private val separators = ArrayList<View>()

    private val timecodeLabel = makeLabel(context, 24f, CmTheme.TEXT_PRIMARY, CmTheme.sansBold).apply {
        id = R.id.top_timecode
        CmTheme.tabular(this)
        gravity = Gravity.CENTER
        letterSpacing = 0.02f
        ellipsize = TextUtils.TruncateAt.END
    }
    private val formatSubLabel = makeLabel(context, 10f, CmTheme.TEXT_SECONDARY, CmTheme.sansBold).apply {
        id = R.id.top_format_sub
        gravity = Gravity.CENTER
        ellipsize = TextUtils.TruncateAt.END
        letterSpacing = 0.04f
        isSingleLine = true
        setAutoSizeTextTypeUniformWithConfiguration(7, 10, 1, TypedValue.COMPLEX_UNIT_SP)
    }
    private val recDot = View(context).apply {
        id = R.id.top_rec_dot
        visibility = INVISIBLE
    }
    private val reconnectCapsule = makeLabel(context, 10f, CmTheme.CANVAS_BLACK, CmTheme.sansBold).apply {
        id = R.id.top_reconnect_capsule
        gravity = Gravity.CENTER
        visibility = GONE
    }
    private val codecTop = makeLabel(context, 10f, CmTheme.TEXT_PRIMARY, CmTheme.sansBold).apply {
        id = R.id.top_codec
        gravity = Gravity.CENTER
        letterSpacing = 0.05f
    }
    private val codecBottom = makeLabel(context, 10f, CmTheme.TEXT_SECONDARY, CmTheme.sans).apply {
        id = R.id.top_color_space
        gravity = Gravity.CENTER
        ellipsize = TextUtils.TruncateAt.END
    }
    private val bottomDivider = View(context)

    init {
        setBackgroundColor(CmTheme.CHROME_BG)
        isClickable = true
        setOnClickListener { }
        statusDot.background = ovalBox(CmTheme.TEXT_DISABLED)
        recDot.background = ovalBox(CmTheme.RECORD_RED)
        reconnectCapsule.background = roundedBox(CmTheme.WARN_ORANGE, radiusPx = dp(3f).toFloat())
        codecTop.background = roundedBox(CmTheme.SURFACE, radiusPx = dp(2f).toFloat())
        statusDivider.setBackgroundColor(CmTheme.HAIRLINE)
        bottomDivider.setBackgroundColor(CmTheme.HAIRLINE)

        addView(statusDot)
        addView(deviceButton)
        addView(batteryIcon)
        addView(batteryLabel)
        addView(storageIcon)
        addView(storageLabel)
        addView(networkLabel)
        addView(settingsButton)
        addView(connectButton)
        addView(statusDivider)

        val slotDefs = listOf(
            Triple(TopParamSlot.FPS, R.id.top_slot_fps, "hud.param.fps"),
            Triple(TopParamSlot.SHUTTER, R.id.top_slot_shutter, "hud.param.shutter"),
            Triple(TopParamSlot.LENS, R.id.top_slot_lens, "hud.param.lens"),
            Triple(TopParamSlot.ISO, R.id.top_slot_iso, "hud.param.iso"),
            Triple(TopParamSlot.WB, R.id.top_slot_wb, "hud.param.wb"),
        )
        for ((slot, idRes, key) in slotDefs) {
            val v = ParamSlotView(context, slot, idRes, key)
            v.setOnClickListener { listener?.onTopParamSlotClick(slot) }
            slotViews[slot] = v
            addView(v)
        }
        addView(timecodeLabel)
        addView(formatSubLabel)
        addView(recDot)
        addView(reconnectCapsule)
        addView(codecTop)
        addView(codecBottom)
        for (i in 0 until 6) {
            val s = View(context)
            s.setBackgroundColor(CmTheme.HAIRLINE)
            separators.add(s)
            addView(s)
        }
        addView(bottomDivider)

        attachTap(deviceButton) { listener?.onTopConnectClick() }
        attachTap(connectButton) { listener?.onTopConnectClick() }
        attachTap(settingsButton) { listener?.onTopSettingsClick() }

        refreshLanguage()
    }

    /** 语言切换时刷新静态标签（动态数值由 [bind] 刷新）。 */
    fun refreshLanguage() {
        for ((slot, view) in slotViews) {
            view.setMicro(
                when (slot) {
                    TopParamSlot.FPS -> L10n.string(context, "hud.param.fps")
                    TopParamSlot.SHUTTER -> L10n.string(context, "hud.param.shutter")
                    TopParamSlot.LENS -> L10n.string(context, "hud.param.lens")
                    TopParamSlot.ISO -> L10n.string(context, "hud.param.iso")
                    TopParamSlot.WB -> L10n.string(context, "hud.param.wb")
                },
            )
        }
        settingsButton.applyStyle(
            text = L10n.string(context, "hud.settings_button"),
            textSizeSp = 10f,
            textColor = CmTheme.TEXT_PRIMARY,
            bg = Color.TRANSPARENT,
            stroke = Color.TRANSPARENT,
            strokeDp = 0f,
            iconRes = R.drawable.ic_cm_settings,
            iconSizeDp = 14f,
            iconColor = CmTheme.TEXT_PRIMARY,
            gapDp = 3f,
        )
        connectButton.applyStyle(
            text = L10n.string(context, "hud.cam_button"),
            textSizeSp = 10f,
            textColor = CmTheme.ASSIST_CYAN,
            bg = Color.TRANSPARENT,
            stroke = Color.TRANSPARENT,
            strokeDp = 0f,
            iconRes = R.drawable.ic_cm_link,
            iconSizeDp = 14f,
            iconColor = CmTheme.ASSIST_CYAN,
            gapDp = 3f,
        )
    }

    private fun dp(v: Float): Int = (v * density).toInt()

    private fun place(child: View, x: Int, y: Int, w: Int, h: Int) {
        val ww = max(w, 0)
        val hh = max(h, 0)
        child.measure(
            MeasureSpec.makeMeasureSpec(ww, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(hh, MeasureSpec.EXACTLY),
        )
        child.layout(x, y, x + ww, y + hh)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        val W = width
        val d = density
        val statusH = dp(28f).toInt()
        val paramY = statusH
        val paramH = height - statusH
        val hairline = max(1, (0.5f * d).toInt())

        // 1. 状态遥测行（28dp）
        place(statusDot, dp(16f), (statusH - dp(8f)).toInt() / 2, dp(8f), dp(8f))
        place(deviceButton, dp(30f), 0, dp(210f), statusH)
        place(batteryIcon, dp(252f), ((statusH - dp(12f)) * 0.5f).toInt(), dp(16f), dp(12f))
        place(batteryLabel, dp(272f), 0, dp(56f), statusH)
        place(storageIcon, dp(336f), ((statusH - dp(12f)) * 0.5f).toInt(), dp(14f), dp(12f))
        place(storageLabel, dp(354f), 0, dp(170f), statusH)

        val btnH = statusH
        place(settingsButton, W - dp(72f), 0, dp(64f), btnH)
        place(connectButton, W - dp(142f), 0, dp(64f), btnH)
        place(networkLabel, W - dp(416f), 0, dp(268f), statusH)
        place(statusDivider, 0, statusH - max(1, (0.5f * d).toInt()), W, max(1, (0.5f * d).toInt()))

        // 2. 参数条（76dp）：以 1112dp 为基准等比缩放
        val wDp = W / d
        val scale = wDp / 1112f
        fun scaled(dp: Float): Int = floor(dp * scale * d).toInt()
        val wFps = scaled(110f)
        val wShutter = scaled(124f)
        val wLens = scaled(146f)
        val wCenter = scaled(272f)
        val wIso = scaled(110f)
        val wWb = scaled(136f)
        val wCodec = W - (wFps + wShutter + wLens + wCenter + wIso + wWb)

        var x = 0
        place(slotViews[TopParamSlot.FPS]!!, x, paramY, wFps, paramH); x += wFps
        place(separators[0], x, paramY + dp(12f), hairline, paramH - dp(24f))
        place(slotViews[TopParamSlot.SHUTTER]!!, x, paramY, wShutter, paramH); x += wShutter
        place(separators[1], x, paramY + dp(12f), hairline, paramH - dp(24f))
        place(slotViews[TopParamSlot.LENS]!!, x, paramY, wLens, paramH); x += wLens
        place(separators[2], x, paramY + dp(12f), hairline, paramH - dp(24f))

        // 中央时间码槽内部
        val centerX = x
        place(timecodeLabel, centerX + dp(18f), paramY + dp(12f), wCenter - dp(36f), dp(30f))
        place(recDot, centerX + dp(14f), paramY + dp(22f), dp(9f), dp(9f))
        place(formatSubLabel, centerX + dp(8f), paramY + dp(46f), wCenter - dp(16f), dp(16f))
        place(reconnectCapsule, centerX + dp(18f), paramY + dp(22f), wCenter - dp(36f), dp(26f))
        x += wCenter
        place(separators[3], x, paramY + dp(12f), hairline, paramH - dp(24f))

        place(slotViews[TopParamSlot.ISO]!!, x, paramY, wIso, paramH); x += wIso
        place(separators[4], x, paramY + dp(12f), hairline, paramH - dp(24f))
        place(slotViews[TopParamSlot.WB]!!, x, paramY, wWb, paramH); x += wWb
        place(separators[5], x, paramY + dp(12f), hairline, paramH - dp(24f))

        // 编解码 / 色彩空间徽章
        place(codecTop, x + dp(12f), paramY + dp(18f), wCodec - dp(24f), dp(20f))
        place(codecBottom, x + dp(8f), paramY + dp(43f), wCodec - dp(16f), dp(16f))

        place(bottomDivider, 0, height - max(1, (0.5f * d).toInt()), W, max(1, (0.5f * d).toInt()))
    }

    private enum class ConnStatus { DISCONNECTED, CONNECTING, CONNECTED, RECONNECTING }

    /** 按 `MonitorUiState` 刷新全部遥测与参数文本（内部做变更比对，支持 50Hz 调用）。 */
    fun bind(state: MonitorUiState) {
        val cam = state.cameraState
        val status = when (state.sessionState) {
            SessionState.CONNECTED, SessionState.PREVIEWING -> ConnStatus.CONNECTED
            SessionState.CONNECTING, SessionState.AUTHENTICATING, SessionState.NEGOTIATING -> ConnStatus.CONNECTING
            SessionState.RECONNECTING -> ConnStatus.RECONNECTING
            else -> ConnStatus.DISCONNECTED
        }

        // 状态圆点
        val dotColor = when (status) {
            ConnStatus.CONNECTED -> CmTheme.SAFE_GREEN
            ConnStatus.CONNECTING, ConnStatus.RECONNECTING -> CmTheme.WARN_ORANGE
            ConnStatus.DISCONNECTED -> CmTheme.TEXT_DISABLED
        }
        if (statusDot.tag != dotColor) {
            statusDot.tag = dotColor
            statusDot.background = ovalBox(dotColor)
        }

        // 设备名
        val rawName = cam.deviceName?.takeIf { it.isNotEmpty() } ?: cam.modelName?.takeIf { it.isNotEmpty() }
        val name = when {
            rawName == null -> L10n.string(context, "hud.no_camera")
            !cam.slateName.isNullOrEmpty() -> "${cam.slateName} · $rawName"
            else -> rawName
        }
        deviceButton.setTextIfChanged(name)

        // 电量
        val battery = cam.batteryPercentInt
        if (battery >= 0) {
            batteryLabel.setTextIfChanged("$battery%")
            batteryLabel.setTextColor(
                when {
                    battery <= 10 -> CmTheme.RECORD_RED
                    battery <= 20 -> CmTheme.WARN_ORANGE
                    else -> CmTheme.TEXT_SECONDARY
                },
            )
        } else {
            batteryLabel.setTextIfChanged("--%")
            batteryLabel.setTextColor(CmTheme.TEXT_DISABLED)
        }

        // 存储
        val freeGB = cam.storageFreeBytes / (1024.0 * 1024.0 * 1024.0)
        val rem = cam.formattedRemainingStorage()
        val storageText = when {
            cam.storageFreeBytes > 0L && rem.isNotEmpty() && rem != "--" -> String.format(Locale.US, "%.0fGB · %s", freeGB, rem)
            cam.storageFreeBytes > 0L -> String.format(Locale.US, "%.0fGB", freeGB)
            rem.isNotEmpty() -> rem
            else -> "-- GB"
        }
        storageLabel.setTextIfChanged(storageText)

        // 网络遥测
        if (status == ConnStatus.CONNECTED) {
            val rtt = state.mediaStats.rttMs.roundToInt()
            val mbps = state.mediaStats.videoBitrateKbps / 1000.0
            val fps = state.mediaStats.videoFps
            networkLabel.setTextIfChanged(String.format(Locale.US, "%dms · %.1fMbps · %.1ffps", rtt, mbps, fps))
            networkLabel.setTextColor(if (rtt > 250) CmTheme.WARN_ORANGE else CmTheme.TEXT_SECONDARY)
        } else {
            networkLabel.setTextIfChanged("--ms · --Mbps · --fps")
            networkLabel.setTextColor(CmTheme.TEXT_DISABLED)
        }

        // 参数（未收到任何相机属性时显示 "--"，对齐 iPad defaultStandbyTelemetry）
        val hasCameraData = status == ConnStatus.CONNECTED || status == ConnStatus.RECONNECTING ||
            cam.deviceName != null || cam.fpsNum > 0 || cam.videoWidth > 0 || cam.iso > 0 ||
            cam.shutterAuto || cam.shutterSpeedDen > 0 || cam.shutterAngle > 0.1f ||
            cam.whiteBalanceAuto || cam.whiteBalanceKelvin > 0 || cam.availableLenses.isNotEmpty()
        val fpsText = if (hasCameraData && cam.frameRate > 0.1) {
            cam.formattedShootingFrameRate.ifEmpty { String.format(Locale.US, "%.2f", cam.frameRate) }
        } else {
            "--"
        }
        val shutterText = if (!hasCameraData || (!cam.shutterAuto && cam.shutterSpeedDen <= 0 && cam.shutterAngle <= 0.1f)) {
            if (cam.shutterAuto) "AUTO" else "--"
        } else {
            cam.formattedShutter()
        }
        val activeLens = cam.activeLens
        val realZoom = if (cam.zoomFactor > 0.1f) cam.zoomFactor else 1f
        val lensText = when {
            !hasCameraData -> "--"
            activeLens != null && activeLens.isFront ->
                String.format(Locale.US, "%s %.1fx", L10n.string(context, "lens.front"), realZoom)
            activeLens != null && activeLens.focalLengthMm > 0 ->
                String.format(Locale.US, "%dmm %.1fx", activeLens.focalLengthMm, realZoom)
            activeLens != null ->
                String.format(Locale.US, "%s %.1fx", LensNaming.shortLabel(context, activeLens), realZoom)
            cam.aperture > 0.1f -> String.format(Locale.US, "%.1fx f/%.1f", realZoom, cam.aperture)
            else -> String.format(Locale.US, "%.1fx", realZoom)
        }
        val isoText = when {
            cam.isoAuto -> if (cam.iso > 0) "A ${cam.iso}" else "AUTO"
            cam.iso > 0 -> cam.iso.toString()
            else -> "--"
        }
        val wbText = when {
            cam.whiteBalanceAuto -> if (cam.whiteBalanceKelvin > 0) "A ${cam.whiteBalanceKelvin}K" else "AUTO"
            cam.whiteBalanceKelvin > 0 -> "${cam.whiteBalanceKelvin}K"
            else -> "--"
        }
        val tintText = if (cam.tint > 0) "+${cam.tint}" else cam.tint.toString()
        val tintSub = if (hasCameraData && cam.tint != 0) String.format(Locale.US, L10n.string(context, "hud.param_tint"), tintText) else ""

        slotViews[TopParamSlot.FPS]!!.setValue(fpsText, "")
        slotViews[TopParamSlot.SHUTTER]!!.setValue(shutterText, "")
        slotViews[TopParamSlot.LENS]!!.setValue(lensText, "")
        slotViews[TopParamSlot.ISO]!!.setValue(isoText, "")
        slotViews[TopParamSlot.WB]!!.setValue(wbText, tintSub)

        // 时间码 / 重连 / 等待 / 连接中
        when (status) {
            ConnStatus.RECONNECTING -> {
                reconnectCapsule.visibility = View.VISIBLE
                reconnectCapsule.setTextIfChanged(String.format(Locale.US, L10n.string(context, "hud.status_reconnecting_banner"), max(1, state.reconnectAttempt)))
                timecodeLabel.visibility = View.INVISIBLE
                formatSubLabel.visibility = View.INVISIBLE
                recDot.visibility = View.INVISIBLE
            }
            ConnStatus.DISCONNECTED -> {
                reconnectCapsule.visibility = View.GONE
                timecodeLabel.visibility = View.VISIBLE
                formatSubLabel.visibility = View.VISIBLE
                recDot.visibility = View.INVISIBLE
                timecodeLabel.textSize = 16f
                timecodeLabel.setTextColor(CmTheme.TEXT_SECONDARY)
                timecodeLabel.setTextIfChanged(L10n.string(context, "hud.status_waiting_camera"))
                formatSubLabel.setTextColor(CmTheme.TEXT_DISABLED)
                val detail = state.sessionDetail?.takeIf { state.sessionState == SessionState.ERROR && it.isNotBlank() }
                formatSubLabel.setTextIfChanged(detail ?: L10n.string(context, "hud.status_waiting_hint"))
            }
            ConnStatus.CONNECTING -> {
                reconnectCapsule.visibility = View.GONE
                timecodeLabel.visibility = View.VISIBLE
                formatSubLabel.visibility = View.VISIBLE
                recDot.visibility = View.INVISIBLE
                timecodeLabel.textSize = 16f
                timecodeLabel.setTextColor(CmTheme.WARN_ORANGE)
                timecodeLabel.setTextIfChanged(L10n.string(context, "hud.status_connecting"))
                formatSubLabel.setTextColor(CmTheme.TEXT_SECONDARY)
                formatSubLabel.setTextIfChanged(name)
            }
            ConnStatus.CONNECTED -> {
                reconnectCapsule.visibility = View.GONE
                timecodeLabel.visibility = View.VISIBLE
                formatSubLabel.visibility = View.VISIBLE
                timecodeLabel.textSize = 24f
                timecodeLabel.setTextColor(if (cam.isRecording) CmTheme.RECORD_RED else CmTheme.TEXT_PRIMARY)
                timecodeLabel.setTextIfChanged(cam.formattedTimecode())
                recDot.visibility = if (cam.isRecording) View.VISIBLE else View.INVISIBLE
                val resTag = when {
                    cam.videoWidth >= 3800 || cam.videoHeight >= 3800 -> "4K"
                    cam.videoWidth >= 1900 || cam.videoHeight >= 1900 -> "1080p"
                    else -> "HD"
                }
                val stateLabel = L10n.string(context, if (cam.isRecording) "hud.status_rec" else "hud.status_stby")
                formatSubLabel.setTextColor(if (cam.isRecording) CmTheme.RECORD_RED else CmTheme.TEXT_SECONDARY)
                formatSubLabel.setTextIfChanged("$stateLabel · $resTag $fpsText")
            }
        }

        // 编解码 / 色彩空间徽章
        codecTop.setTextIfChanged("HEVC")
        val colorText = cam.cameraLutName?.takeIf { it.isNotEmpty() }
            ?: cam.selectedLut?.takeIf { it.isNotEmpty() }
            ?: "Rec.709"
        codecBottom.setTextIfChanged(colorText)
    }

    /** 单个参数槽：上标微标签 + 大号数值 + 副值（Tint）。 */
    private class ParamSlotView(
        context: Context,
        val slot: TopParamSlot,
        idRes: Int,
        microKey: String,
    ) : ViewGroup(context) {

        private val microLabel: TextView = makeLabel(context, 9.5f, CmTheme.TEXT_SECONDARY, CmTheme.sansBold).apply {
            gravity = Gravity.CENTER
            letterSpacing = 0.09f
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            text = L10n.string(context, microKey)
        }
        private val valueLabel: TextView = makeLabel(context, 18f, CmTheme.TEXT_PRIMARY, CmTheme.sansMedium).apply {
            gravity = Gravity.CENTER
            CmTheme.tabular(this)
            isSingleLine = true
            setAutoSizeTextTypeUniformWithConfiguration(11, 18, 1, TypedValue.COMPLEX_UNIT_SP)
        }
        private val subLabel: TextView = makeLabel(context, 10f, CmTheme.TEXT_SECONDARY, CmTheme.sans).apply {
            gravity = Gravity.CENTER
            CmTheme.tabular(this)
            isSingleLine = true
        }
        private val activeBar: View = View(context).apply {
            setBackgroundColor(CmTheme.PARAM_AMBER)
            visibility = INVISIBLE
        }

        init {
            id = idRes
            isClickable = true
            isFocusable = true
            addView(microLabel)
            addView(valueLabel)
            addView(subLabel)
            addView(activeBar)
        }

        fun setMicro(text: String) {
            microLabel.setTextIfChanged(text)
        }

        fun setValue(value: String, sub: String) {
            valueLabel.setTextIfChanged(value)
            subLabel.setTextIfChanged(sub)
        }

        fun setSlotSelected(selected: Boolean) {
            activeBar.visibility = if (selected) VISIBLE else INVISIBLE
            valueLabel.setTextColor(if (selected) CmTheme.PARAM_AMBER else CmTheme.TEXT_PRIMARY)
            setBackgroundColor(if (selected) CmTheme.SURFACE else Color.TRANSPARENT)
        }

        private fun place(child: View, x: Int, y: Int, w: Int, h: Int) {
            val ww = max(w, 0)
            val hh = max(h, 0)
            child.measure(
                MeasureSpec.makeMeasureSpec(ww, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(hh, MeasureSpec.EXACTLY),
            )
            child.layout(x, y, x + ww, y + hh)
        }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            val w = r - l
            val h = b - t
            val d = resources.displayMetrics.density
            val ml = (4f * d).toInt()
            val mw = w - ml * 2
            place(microLabel, ml, (13f * d).toInt(), mw, (13f * d).toInt())
            place(valueLabel, ml, (28f * d).toInt(), mw, (25f * d).toInt())
            place(subLabel, ml, (53f * d).toInt(), mw, (13f * d).toInt())
            val barH = max(2, (2.5f * d).toInt())
            place(activeBar, (12f * d).toInt(), h - barH, w - (24f * d).toInt(), barH)
        }
    }
}
