package com.dsh.cinemonitor.protocol

/**
 * 协议层总契约（实现方：协议工程师；默认占位 [StubProtocolEngine]）。
 * 对齐 iPad 版 `CMRemoteController` + `CMCameraState` + `CMZoomController`：
 * 明文 WebSocket 信令、SHA-256 双盐挑战响应认证、WebRTC 交接、Protobuf v5.0 控制面、
 * 2s 心跳 / 12s 看门狗、写后回读、预览档位热切换（StopPreview→120ms→StartPreview，4.5s 回滚）、
 * 录制 5s 在途保护、指数退避重连（2s→15s，健康 >30s 重置）、优雅断连（DisconnectEvent→150ms→关 DC→100ms→关 PC）。
 *
 * ### 线程模型（冻结）
 * - 公开方法：任意线程可调用；实现内部统一 post 到单线程串行 Dispatcher（等价 iOS `com.cinemonitor.protocol.state`）。
 * - [Listener] 所有回调：**Android 主线程**，严格有序。
 * - 与媒体层交互全部经 [transport]（[WebRtcTransport]）。
 *
 * ### 关键状态机约定（冻结）
 * - `CONNECTED`：DataChannel Hello 完成 + 28 个核心属性读取完毕。此时**不**自动发 StartPreview；
 *   由 App 会话层收到 `CONNECTED` 后调用 [startPreview]（fps=0, audioChannels=2）一次。
 * - `PREVIEWING`：收到 `WEBRTC_SDP_REQUEST` 并已交给 [transport] 处理（与 iPad `CMRemoteController.m:604-608` 一致）。
 * - 预览档位切换（[applyPreviewProfile]）：`StopPreview` → 等 `StopPreviewResponse` **或** 450ms 兜底（二者互斥，
 *   谁先到谁触发）→ 120ms 后 `StartPreview` → 4.5s 恢复看门狗。成功只能由 [notifyPreviewStreamRecovered]
 *   确认（由 App 在媒体层首帧解码恢复后调用）；失败/超时自动回滚到上一档。切换期间保留 DC 与最后一帧。
 * - 写属性：status 0/1 成功，2 越界/不支持，3 只读，4 告警，5 需相机确认；失败必须回读真实值并回调
 *   [Listener.onWritePropertyFailed]；录制命令失败回调 [Listener.onRecordingCommandFailed]。
 * - 错误 PIN（HTTP/status -100）：进入 `ERROR`，**不**自动重连。
 * - 重连：`RECONNECTING` 时指数退避 2s→4s→…→15s 上限；健康连接 >30s 重置退避；`autoReconnect=false` 时直接 `DISCONNECTED`。
 * - 优雅断连（[disconnect] clean=true）：DC 已开 → `DisconnectEvent` → 150ms → 关 DataChannel → 100ms → 关 PeerConnection；
 *   DC 未开 → 发 WS `bye_message`（reason `app_suspended`）→ 0.3s 后关闭。
 *
 * ### 协议常量
 * - controllerName 常量：[CONTROLLER_NAME]（iPad 原值 `"CineMonitor-iPad"`；Android 保持该互操作标识并在文档记录差异）。
 * - 盐值：SALT1=`0e7b97a67bd5d0ed`，SALT2=`55813b6755c037b1`；conn 响应 `password = SHA256_hex(nonce64B || SHA256(UTF8(pin) || SALT1) || SALT2)`。
 */
interface ProtocolEngine {

    /** 协议层 → App 的回调（主线程）。 */
    interface Listener {
        fun onSessionStateChanged(state: SessionState, detail: String?)

        /** 任一相机属性更新后的完整新快照。`propertyId` 为 cm_pb_property_id_t wire 值。 */
        fun onCameraStateChanged(state: CameraState, propertyId: Int)

        fun onError(errorCode: Int, message: String)

        /** 参数写失败（已自动回读/回滚）；reason 为中文原因。保留兼容旧调用方/日志。 */
        fun onWritePropertyFailed(propertyId: Int, statusCode: Int, reason: String)

        /** P1-1：连接步骤（WS→HELLO→PIN→SDP→ICE→DTLS→DATA_CHANNEL→PROTO_HELLO→PREVIEW）。 */
        fun onConnectionStep(step: ConnectionStep) {}

        /** P1-14：结构化参数写失败信息（含 paramKey/target/range/errorCode/statusCode）。 */
        fun onParameterWriteFailed(info: WriteFailureInfo) {}

        /** 开始/停止/暂停录制命令失败；reason 为中文原因。 */
        fun onRecordingCommandFailed(isStart: Boolean, statusCode: Int, reason: String)

        fun onPreviewSwitchBegan(targetProfile: PreviewProfile)

        /** 切换结束：成功（新流恢复）或失败并已回滚；effectiveProfile 为当前生效档位。 */
        fun onPreviewSwitchCompleted(effectiveProfile: PreviewProfile, success: Boolean, reason: String?)

        /** 变焦/镜头状态机可观察状态变化。 */
        fun onZoomStateChanged(zoomState: ZoomState) {}

        /** 可选诊断事件（debug 开关开启时才有）。 */
        fun onProtocolDiagEvent(message: String) {}
    }

    var listener: Listener?

    /** 媒体层传输实现，由 App 装配注入（[com.dsh.cinemonitor.media.MediaEngine]）。 */
    var transport: WebRtcTransport?

    /** 可选诊断事件回调（debug 开关开启时生效）。 */
    var diagEventHandler: ((String) -> Unit)?

    val cameraState: CameraState
    val zoomState: ZoomState
    val sessionState: SessionState
    val isSwitchingPreviewProfile: Boolean
    /** P1-14 / P2-4：相机端只读属性集合（写响应 status==3 时记录），供扩展面板/参数编辑器置灰。 */
    val readOnlyProps: Set<Int> get() = emptySet()

    var autoReconnect: Boolean

    /** 当前生效的监看档位（默认 [PreviewProfile.AUTO_CAP30]）。 */
    var previewProfile: PreviewProfile

    // ---- 连接生命周期 ----
    fun connect(request: ConnectionRequest)

    /** clean=true 走优雅断连（DisconnectEvent→150ms→关 DC→100ms→关 PC）；false 立即关闭。 */
    fun disconnect(clean: Boolean = true)
    /** Attempt one full media re-negotiation after first-frame retries fail. */
    fun retryMissingStream(): Boolean = false

    // ---- 预览 ----
    /** fps=0 时按 [previewProfile] 解析；优先 H.264（若相机宣告）否则 H265_MAIN；audioChannels=2。 */
    fun startPreview(fps: Int = 0, audioChannels: Int = 2)
    fun stopPreview()
    fun applyPreviewProfile(profile: PreviewProfile)

    /** App 在媒体层首帧解码恢复后调用，用于确认当前预览切换成功。 */
    fun notifyPreviewStreamRecovered()

    fun readAllProperties()

    // ---- 录制 ----
    fun startRecording(dimScreen: Boolean = true)
    fun stopRecording()
    fun pauseRecording()
    fun identifyCamera()

    // ---- 曝光 / 色彩 / 对焦（P1-7/P1-14：final=false 为拖动中，final=true 为松手/提交；默认 true 保持旧语义） ----
    fun setIso(iso: Int, isAuto: Boolean, final: Boolean = true)
    fun setShutterDisplayMode(mode: ShutterDisplayMode)
    fun setShutterSpeedDenominator(den: Int, isAuto: Boolean, final: Boolean = true)
    fun setShutterAngle(angleDegrees: Float, isAuto: Boolean, final: Boolean = true)
    fun setWhiteBalanceKelvin(kelvin: Int, isAuto: Boolean, final: Boolean = true)
    fun setTint(tint: Int, isAuto: Boolean, final: Boolean = true)
    fun setExposureCompensation(stops: Float, final: Boolean = true)
    fun setFocusValue(value: Float, isAuto: Boolean, final: Boolean = true)
    fun setFocusLocked(locked: Boolean)

    /** P2-4：光圈写（CAM_APERTURE 33，field1 float32；值须在 availableApertures 内）。 */
    fun setAperture(aperture: Float)

    /** P2-4：AE 偏好写（CAM_AUTO_EXPOSURE_PREFERENCE 39，field1 varint）。 */
    fun setAutoExposurePreference(pref: Int)

    /** 视口点按对焦：POI SINGLE_SHOT_AF，归一化坐标 [0,1]。 */
    fun tapFocus(x: Float, y: Float)

    /** 视口长按 0.45s：POI SINGLE_SHOT_AE_AF（单次点测，与 iPad v0.4.4 一致）。 */
    fun singleShotAeAf(x: Float, y: Float)

    /** POI LOCK_AE_AF（iPad v0.4.4 已实现但未绑定 UI，保留接口）。 */
    fun lockExposureAndFocus(x: Float, y: Float)
    fun unlockFocusAndExposure()

    // ---- 镜头与无级变焦（CMZoomController 状态机） ----
    fun beginZoomInteraction()
    fun updateTargetGlobalZoom(globalZoom: Float)
    fun endZoomInteraction(finalGlobalZoom: Float)
    fun jumpToGlobalZoom(globalZoom: Float)
    fun selectPhysicalLens(cameraId: String, lockLens: Boolean)
    fun enableAutoLensSwitching()
    fun switchToFrontCamera(front: Boolean)
    fun toggleFrontRearCamera()
    fun selectCameraId(cameraId: String)

    // ---- 拍摄格式 / 其他 ----
    /** 拍摄帧率（录像）；录制中相机拒绝修改（失败回调会给出原因）。 */
    fun setFrameRate(num: Int, den: Int)
    fun setStabilizationLevel(level: Int)
    fun setTorchEnabled(enabled: Boolean, level: Int)
    fun setLutName(name: String?, display: Boolean, record: Boolean)

    /** 读取并清零每秒协议诊断计数（线程安全）。 */
    fun consumeDiagSnapshot(): ProtocolDiagSnapshot

    /** 释放所有线程/连接资源（进程退出）。 */
    fun release()

    companion object {
        /** 互操作标识：与 iPad 版 `CMSessionCoordinator.m:97` 一致，用作 hello_request.device_name 与 Protobuf HelloRequest app.device_model。 */
        const val CONTROLLER_NAME = "CineMonitor-iPad"
        const val PROTO_MAJOR = 5
        const val PROTO_MINOR = 0
        const val DEFAULT_PORT = 2222
        /** 核心属性读取列表数量（28 项，见 CMRemoteController.m:14-42）。 */
        const val CORE_PROPERTY_COUNT = 28
    }
}
