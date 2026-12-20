package com.dsh.cinemonitor.ui
import kotlin.math.min

import com.dsh.cinemonitor.R

import com.dsh.cinemonitor.protocol.sensitiveSlate
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.text.SpannableString
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import com.dsh.cinemonitor.media.DecodeBackend
import com.dsh.cinemonitor.media.MediaTelemetryMath
import com.dsh.cinemonitor.media.MediaVideoCodec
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

    /** 供 A4 参数编辑器展开动画访问：单个参数槽视图 / 全部槽位（按 FPS/SHUTTER/LENS/ISO/WB 顺序）。 */
    fun slotView(slot: TopParamSlot): View? = slotViews[slot]
    val orderedSlotViews: List<View> get() = slotViews.values.toList()
    val separatorViews: List<View> get() = separators

    private val density = resources.displayMetrics.density

    private val statusDot = View(context).apply { id = R.id.top_status_dot }
    private val deviceButton = makeLabel(context, 13f, CmTheme.TEXT_PRIMARY, CmTheme.sansMedium).apply {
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
    private val batteryLabel = makeLabel(context, 13f, CmTheme.TEXT_SECONDARY, CmTheme.sansMedium).apply {
        id = R.id.top_battery_label
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
        CmTheme.tabular(this)
    }
    private val storageIcon = ImageView(context).apply {
        id = R.id.top_storage_icon
        scaleType = ImageView.ScaleType.FIT_CENTER
        setImageDrawable(tintedIcon(context, R.drawable.ic_cm_storage, CmTheme.TEXT_SECONDARY))
    }
    private val storageLabel = makeLabel(context, 13f, CmTheme.TEXT_SECONDARY, CmTheme.sansMedium).apply {
        id = R.id.top_storage_label
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
        CmTheme.tabular(this)
        ellipsize = TextUtils.TruncateAt.END
    }
    private val networkLabel = makeLabel(context, 13f, CmTheme.TEXT_SECONDARY, CmTheme.sansMedium).apply {
        id = R.id.top_network_label
        CmTheme.tabular(this)
        gravity = Gravity.CENTER_VERTICAL or Gravity.END
    }
    val toolsButton = IconTextButton(context, vertical = true).apply { id = R.id.top_btn_tools }
    private val toolsDivider = View(context).apply { setBackgroundColor(CmTheme.HAIRLINE) }
    private val settingsButton = IconTextButton(context, vertical = true).apply { id = R.id.top_btn_settings }
    private val connectButton = IconTextButton(context, vertical = true).apply { id = R.id.top_btn_connect }
    private val statusDivider = View(context)

    private val slotViews = LinkedHashMap<TopParamSlot, ParamSlotView>()
    private val separators = ArrayList<View>()

    /** 中央时间码标签（契约 §2.4：A4 在参数编辑器 0–140ms 内将其 alpha 1→0 隐藏）。 */
    val timecodeLabel = makeLabel(context, 24f, CmTheme.TEXT_PRIMARY, CmTheme.sansBold).apply {
        id = R.id.top_timecode
        CmTheme.tabular(this)
        gravity = Gravity.CENTER
        isSingleLine = true
        setHorizontallyScrolling(false)
        setAutoSizeTextTypeUniformWithConfiguration(11, 22, 1, TypedValue.COMPLEX_UNIT_SP)
        letterSpacing = 0.02f
        ellipsize = TextUtils.TruncateAt.END
    }
    /** 时间码上方格式信息（A4 隐藏时间码时一并淡出）。 */
    val formatSubLabel = makeLabel(context, 10f, CmTheme.TEXT_SECONDARY, CmTheme.sansBold).apply {
        id = R.id.top_format_sub
        gravity = Gravity.CENTER
        ellipsize = TextUtils.TruncateAt.END
        letterSpacing = 0.015f
        isSingleLine = true
        setHorizontallyScrolling(false)
        setAutoSizeTextTypeUniformWithConfiguration(9, 11, 1, TypedValue.COMPLEX_UNIT_SP)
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
    private val resolution = makeLabel(context, 12f, CmTheme.TEXT_SECONDARY, CmTheme.sansMedium)
    var showResolutionInBand = false
        set(value) {
            if (value == field) return
            field = value
            resolution.visibility = if (value) VISIBLE else INVISIBLE
        }
    // This sibling of the top bar is independently visible in clean mode.
    val telemetryBand: ViewGroup = object : android.widget.FrameLayout(context) {
        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            val w = width
            val h = height
            val power = w>=dp(198f)
            val storage = w>=dp(396f)
            val network = w>=dp(520f)
            val codec = w>=dp(750f)
            val netW = if (network) min(dp(218f),(w*.35f).toInt()) else 0
            val detailW = if (codec) dp(178f) else 0
            val nx = w-dp(8f)-netW
            val bx = (nx-detailW-dp(if (storage) 252f else 82f)).coerceIn(dp(112f),dp(140f))
            place(statusDot,dp(10f),h/2-dp(4f),dp(8f),dp(8f))
            place(deviceButton,dp(26f),0,min(w-dp(32f),bx-dp(32f)),h)
            place(batteryIcon,bx,h/2-dp(12f),if(power) dp(27f) else 0,dp(24f))
            place(batteryLabel,bx+dp(32f),0,if(power) dp(48f) else 0,h)
            place(storageIcon,bx+dp(84f),h/2-dp(11f),if(storage) dp(22f) else 0,dp(22f))
            place(storageLabel,bx+dp(111f),0,if(storage) min(dp(194f),nx-detailW-bx-dp(115f)) else 0,h)
            place(resolution,nx-detailW,0,if(codec) dp(86f) else 0,h)
            place(codecTop,nx-dp(92f),0,if(codec) dp(48f) else 0,h)
            place(codecBottom,nx-dp(44f),0,if(codec) dp(44f) else 0,h)
            place(networkLabel,nx,0,netW,h)
        }
    }.apply {
        background = null
        for (label in listOf(deviceButton,batteryLabel,storageLabel,networkLabel,resolution,codecTop,codecBottom))
            label.setShadowLayer(dp(1f).toFloat(),0f,dp(1f).toFloat(),0xCC000000.toInt())
        resolution.visibility = INVISIBLE
        addView(resolution)
    }

    init {
        background = CmTheme.finish(CmTheme.Finish.HEADER)
        isClickable = true
        setOnClickListener { }
        statusDot.background = ovalBox(CmTheme.TEXT_DISABLED)
        recDot.background = ovalBox(CmTheme.RECORD_RED)
        reconnectCapsule.background = roundedBox(CmTheme.WARN_ORANGE, radiusPx = dp(3f).toFloat())
        codecTop.setBackgroundColor(Color.TRANSPARENT)
        statusDivider.setBackgroundColor(CmTheme.HAIRLINE)
        bottomDivider.setBackgroundColor(CmTheme.HAIRLINE)

        telemetryBand.addView(statusDot)
        telemetryBand.addView(deviceButton)
        telemetryBand.addView(batteryIcon)
        telemetryBand.addView(batteryLabel)
        telemetryBand.addView(storageIcon)
        telemetryBand.addView(storageLabel)
        telemetryBand.addView(networkLabel)
        addView(toolsButton)
        addView(toolsDivider)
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
            attachTap(v) { listener?.onTopParamSlotClick(slot) }
            slotViews[slot] = v
            addView(v)
        }
        addView(timecodeLabel)
        addView(formatSubLabel)
        addView(recDot)
        addView(reconnectCapsule)
        telemetryBand.addView(codecTop)
        telemetryBand.addView(codecBottom)
        for (i in 0 until 6) {
            val s = View(context)
            s.setBackgroundColor(CmTheme.HAIRLINE)
            separators.add(s)
            addView(s)
        }
        addView(bottomDivider)

        for (label in listOf(networkLabel,storageLabel)) {
            label.isSingleLine=true
            label.setHorizontallyScrolling(false)
            label.setAutoSizeTextTypeUniformWithConfiguration(10,13,1,TypedValue.COMPLEX_UNIT_SP)
        }
        attachTap(connectButton) { listener?.onTopConnectClick() }
        attachTap(settingsButton) { listener?.onTopSettingsClick() }

        refreshLanguage()
    }

    /** 语言切换时刷新静态标签（动态数值由 [bind] 刷新）。 */
    fun refreshLanguage() {
        for ((slot, view) in slotViews) {
            view.setMicro(
                when (slot) {
                    TopParamSlot.FPS -> "FPS"
                    TopParamSlot.SHUTTER -> L10n.string(context, "hud.param.shutter")
                    TopParamSlot.LENS -> L10n.string(context, "hud.param.lens")
                    TopParamSlot.ISO -> L10n.string(context, "hud.param.iso")
                    TopParamSlot.WB -> L10n.string(context, "hud.param.wb")
                },
            )
        }
        fun icon(button: IconTextButton, title: String, res: Int, tint: Int) {
            button.contentDescription = L10n.string(context, title)
            button.labelView.apply {
                text = button.contentDescription
                setTextColor(CmTheme.TEXT_PRIMARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP,12f)
                typeface = CmTheme.sansMedium
                gravity = Gravity.CENTER
                setAutoSizeTextTypeUniformWithConfiguration(9,12,1,TypedValue.COMPLEX_UNIT_SP)
            }
            button.setIcon(res, 26f, tint)
            button.background = null
        }
        icon(toolsButton, "tool.palette", R.drawable.ic_cm_tools_grid, CmTheme.TEXT_PRIMARY)
        icon(settingsButton, "hud.settings_button", R.drawable.ic_cm_settings, CmTheme.TEXT_PRIMARY)
        icon(connectButton, "hud.cam_button", R.drawable.ic_cm_link, CmTheme.SELECTED_INK)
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
        val hairline = max(1, (.5f*d).toInt())
        val stacked = height > dp(90f)
        val paramY = if (stacked) dp(48f) else 0
        val paramH = height-paramY
        val action = dp(if (W>=dp(700f)) 52f else 46f)
        val actionH = if(stacked) paramY else paramH
        val connectX = W-2*action
        place(connectButton,connectX,0,action,actionH)
        place(settingsButton,W-action,0,action,actionH)
        place(statusDivider,connectX,0,hairline,actionH)
        place(toolsButton,0,0,action,actionH)
        place(toolsDivider,action,0,hairline,actionH)
        val first = if (stacked) 0 else action
        val rowW = if (stacked) W else connectX-first
        val centerW = if (stacked || W<dp(565f)) 0 else min(dp(270f),(rowW*.26f).toInt())
        val leftSpan = if (centerW>0) (W-centerW)/2-first else (rowW*.6f).toInt()
        val rightSpan = rowW-centerW-leftSpan
        var x = first
        fun slot(key: TopParamSlot, span: Int, index: Int) {
            place(slotViews.getValue(key),x,paramY,span,paramH)
            x += span
            place(separators[index],x,paramY+dp(12f),if(index==5) 0 else hairline,paramH-dp(24f))
        }
        slot(TopParamSlot.FPS,(leftSpan*.26f).toInt(),0)
        slot(TopParamSlot.SHUTTER,(leftSpan*.32f).toInt(),1)
        slot(TopParamSlot.LENS,first+leftSpan-x,2)
        val cx = if (stacked) action else x
        val cw = if (stacked) connectX-action else centerW
        val cy = (actionH-dp(44f))/2
        place(formatSubLabel,cx+dp(3f),cy,cw-dp(6f),dp(16f))
        place(timecodeLabel,cx+dp(10f),cy+dp(16f),cw-dp(20f),dp(27f))
        place(recDot,cx+dp(3f),cy+dp(26f),if(cw>0) dp(7f) else 0,dp(7f))
        place(reconnectCapsule,cx+dp(8f),cy+dp(9f),cw-dp(16f),dp(26f))
        x += centerW
        place(separators[3],x,paramY+dp(12f),if(centerW>0) hairline else 0,paramH-dp(24f))
        slot(TopParamSlot.ISO,(rightSpan*.44f).toInt(),4)
        slot(TopParamSlot.WB,first+rowW-x,5)
        place(bottomDivider, 0, height - max(1, (0.5f * d).toInt()), W, max(1, (0.5f * d).toInt()))
    }

    private enum class ConnStatus { DISCONNECTED, CONNECTING, CONNECTED, RECONNECTING }

    /** 按 `MonitorUiState` 刷新全部遥测与参数文本（内部做变更比对，支持 50Hz 调用）。 */
    fun bind(state: MonitorUiState) {
        val cam = state.cameraState
        resolution.setTextIfChanged(if (cam.videoWidth>0 && cam.videoHeight>0) "${cam.videoWidth}×${cam.videoHeight}" else "")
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

        // 设备名（P2-1 / 契约 §3.3：已连接且解码后端已知时追加 ` · 硬解/软解`，后缀着色）
        val rawName = cam.deviceName?.takeIf { it.isNotEmpty() } ?: cam.modelName?.takeIf { it.isNotEmpty() }
        val name = when {
            rawName == null -> L10n.string(context, "hud.no_camera")
            !cam.slateName.isNullOrEmpty() && !sensitiveSlate.containsMatchIn(cam.slateName) -> "${cam.slateName} · $rawName"
            else -> rawName
        }
        val backend = state.mediaStats.decodeBackend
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
                String.format(Locale.US, "%s %.2fx", L10n.string(context, "lens.front"), realZoom)
            activeLens != null && activeLens.focalLengthMm > 0 ->
                String.format(Locale.US, "%dmm %.2fx", activeLens.focalLengthMm, realZoom)
            activeLens != null ->
                String.format(Locale.US, "%s %.2fx", LensNaming.shortLabel(context, activeLens), realZoom)
            cam.aperture > 0.1f -> String.format(Locale.US, "%.2fx f/%.1f", realZoom, cam.aperture)
            else -> String.format(Locale.US, "%.2fx", realZoom)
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
        val wbTitle = L10n.string(context,"hud.param.wb")
        slotViews[TopParamSlot.FPS]!!.setValue(fpsText)
        slotViews[TopParamSlot.SHUTTER]!!.setValue(shutterText)
        slotViews[TopParamSlot.LENS]!!.setValue(lensText)
        slotViews[TopParamSlot.ISO]!!.setValue(isoText)
        slotViews[TopParamSlot.WB]!!.apply {
            setValue(wbText)
            setMicro(if (hasCameraData && cam.tint!=0) "$wbTitle  ·  $tintText" else wbTitle)
        }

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
                timecodeLabel.setTextIfChanged("--:--:--:--")
                formatSubLabel.setTextColor(CmTheme.TEXT_DISABLED)
                val detail = state.sessionDetail?.takeIf { state.sessionState == SessionState.ERROR && it.isNotBlank() }
                formatSubLabel.setTextIfChanged(detail ?: "")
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
                timecodeLabel.textSize = if (width < dp(660f)) 17f else if (width < dp(860f)) 20f else 24f
                timecodeLabel.setTextColor(if (cam.isRecording) CmTheme.RECORD_RED else CmTheme.TEXT_PRIMARY)
                timecodeLabel.setTextIfChanged(cam.formattedTimecode())
                recDot.visibility = if (cam.isRecording) View.VISIBLE else View.INVISIBLE
                // 契约 §3.2 formatSubtitle：{STBY|REC} · {W}×{H}{ · colorSpace}
                val resText = if (cam.videoWidth > 0 && cam.videoHeight > 0) {
                    "${cam.videoWidth}×${cam.videoHeight}"
                } else {
                    "--"
                }
                val colorSpaceText = MediaTelemetryMath.colorSpaceDisplayText(cam.colorSpace)
                val stateLabel = L10n.string(context, if (cam.isRecording) "hud.status_rec" else "hud.status_stby")
                formatSubLabel.setTextColor(if (cam.isRecording) CmTheme.RECORD_RED else CmTheme.TEXT_SECONDARY)
                formatSubLabel.setTextIfChanged("$stateLabel · $resText · $colorSpaceText")
            }
        }

        // 编解码徽章（P2-1 / 契约 §3.3）：第一行真实编码格式，第二行硬解/软解（未连接 "--"）
        val stats = state.mediaStats
        val codec = if (stats.activeVideoCodec != MediaVideoCodec.UNKNOWN) {
            stats.activeVideoCodec
        } else {
            stats.supportedVideoCodecs.firstOrNull() ?: cam.supportedVideoCodecs.firstOrNull()?.let {
                when (it) {
                    com.dsh.cinemonitor.protocol.RemoteVideoCodec.H264 -> MediaVideoCodec.H264
                    com.dsh.cinemonitor.protocol.RemoteVideoCodec.H265_MAIN,
                    com.dsh.cinemonitor.protocol.RemoteVideoCodec.H265_MAIN_10,
                    com.dsh.cinemonitor.protocol.RemoteVideoCodec.H265_MAIN_422_10 -> MediaVideoCodec.HEVC
                    else -> MediaVideoCodec.UNKNOWN
                }
            } ?: MediaVideoCodec.UNKNOWN
        }
        val codecText = MediaTelemetryMath.videoCodecDisplayText(codec, stats.videoProfile)
        codecTop.setTextIfChanged(if (codec == MediaVideoCodec.UNKNOWN) "" else codecText)
        codecTop.setTextColor(if (codec == MediaVideoCodec.UNKNOWN) CmTheme.TEXT_SECONDARY else CmTheme.TEXT_PRIMARY)
        val decodeConnected = status == ConnStatus.CONNECTED && backend != DecodeBackend.NONE
        val decodeText = when {
            !decodeConnected -> ""
            backend == DecodeBackend.HARD -> L10n.string(context, "hud.decode.hw")
            backend == DecodeBackend.SOFT -> L10n.string(context, "hud.decode.sw")
            else -> "--"
        }
        val decodeColor = when {
            !decodeConnected -> CmTheme.TEXT_SECONDARY
            backend == DecodeBackend.HARD -> CmTheme.TEXT_SECONDARY
            backend == DecodeBackend.SOFT -> CmTheme.TEXT_SECONDARY
            else -> CmTheme.TEXT_SECONDARY
        }
        if (lastDecodeBadgeText != decodeText) {
            lastDecodeBadgeText = decodeText
            codecBottom.setTextIfChanged(decodeText)
        }
        if (codecBottom.currentTextColor != decodeColor) codecBottom.setTextColor(decodeColor)
        val colorSpaceDesc = MediaTelemetryMath.colorSpaceDisplayText(cam.colorSpace)
        val a11y = "$codecText $decodeText $colorSpaceDesc".trim()
        if (codecTop.contentDescription != a11y) {
            codecTop.contentDescription = a11y
            codecBottom.contentDescription = a11y
        }
    }

    private var lastDecodeBadgeText: String? = null

    /** 单个参数槽：上标微标签 + 大号数值 + 副值（Tint）。 */
    private class ParamSlotView(
        context: Context,
        val slot: TopParamSlot,
        idRes: Int,
        microKey: String,
    ) : ViewGroup(context) {

        private val microLabel: TextView = makeLabel(context, 11f, CmTheme.TEXT_SECONDARY, CmTheme.sansBold).apply {
            gravity = Gravity.CENTER
            letterSpacing = 0.035f
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            setAutoSizeTextTypeUniformWithConfiguration(9, 11, 1, TypedValue.COMPLEX_UNIT_SP)
            text = if (slot == TopParamSlot.FPS) "FPS" else L10n.string(context, microKey)
        }
        private val valueLabel: TextView = makeLabel(context, 18f, CmTheme.TEXT_PRIMARY, CmTheme.sansMedium).apply {
            gravity = Gravity.CENTER
            CmTheme.tabular(this)
            isSingleLine = true
            setHorizontallyScrolling(false)
            setAutoSizeTextTypeUniformWithConfiguration(11, 18, 1, TypedValue.COMPLEX_UNIT_SP)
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
            addView(activeBar)
        }

        fun setMicro(text: String) {
            microLabel.setTextIfChanged(text)
        }

        fun setValue(value: String) {
            valueLabel.setTextIfChanged(value)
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
            val offset = (h - (44f*d).toInt()) / 2
            place(microLabel, ml, offset, mw, (16f*d).toInt())
            place(valueLabel, ml, offset + (17f*d).toInt(), mw, (27f*d).toInt())
            val barH = max(2, (2.5f * d).toInt())
            place(activeBar, (12f * d).toInt(), h - barH, w - (24f * d).toInt(), barH)
        }
    }
}
