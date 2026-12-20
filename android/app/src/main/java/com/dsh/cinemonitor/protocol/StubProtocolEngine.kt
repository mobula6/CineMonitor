package com.dsh.cinemonitor.protocol

import android.os.Handler
import android.os.Looper

/**
 * 协议层占位实现（脚手架阶段）。
 * 不打开任何 socket/线程；`connect()` 直接返回 `ERROR` 并给出明确原因，避免界面误以为在连接。
 * 协议工程师用真实实现替换 [ProtocolModule.createEngine] 返回值后即可删除本文件（或保留作降级）。
 */
class StubProtocolEngine(
    override var listener: ProtocolEngine.Listener? = null,
) : ProtocolEngine {

    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    override var cameraState: CameraState = CameraState()

    @Volatile
    override var zoomState: ZoomState = ZoomState()

    @Volatile
    override var sessionState: SessionState = SessionState.IDLE
        private set

    @Volatile
    override var isSwitchingPreviewProfile: Boolean = false
        private set

    override var transport: WebRtcTransport? = null
    override var diagEventHandler: ((String) -> Unit)? = null
    override var autoReconnect: Boolean = true
    override var previewProfile: PreviewProfile = PreviewProfile.AUTO_CAP30

    private fun setState(state: SessionState, detail: String?) {
        sessionState = state
        mainHandler.post { listener?.onSessionStateChanged(state, detail) }
    }

    override fun connect(request: ConnectionRequest) {
        diagEventHandler?.invoke("[STUB] connect ${request.host}:${request.port} ignored (protocol not implemented)")
        setState(SessionState.ERROR, "协议层占位实现：尚未接入真实相机协议")
    }

    override fun disconnect(clean: Boolean) {
        setState(SessionState.DISCONNECTED, null)
    }

    override fun startPreview(fps: Int, audioChannels: Int) = Unit
    override fun stopPreview() = Unit

    override fun applyPreviewProfile(profile: PreviewProfile) {
        previewProfile = profile
        mainHandler.post {
            listener?.onPreviewSwitchBegan(profile)
            listener?.onPreviewSwitchCompleted(profile, true, null)
        }
    }

    override fun notifyPreviewStreamRecovered() = Unit
    override fun readAllProperties() = Unit

    override fun startRecording(dimScreen: Boolean) = Unit
    override fun stopRecording() = Unit
    override fun pauseRecording() = Unit
    override fun identifyCamera() = Unit

    override fun setIso(iso: Int, isAuto: Boolean, final: Boolean) = Unit
    override fun setShutterDisplayMode(mode: ShutterDisplayMode) {
        cameraState = cameraState.copy(shutterDisplayMode = mode)
    }

    override fun setShutterSpeedDenominator(den: Int, isAuto: Boolean, final: Boolean) = Unit
    override fun setShutterAngle(angleDegrees: Float, isAuto: Boolean, final: Boolean) = Unit
    override fun setWhiteBalanceKelvin(kelvin: Int, isAuto: Boolean, final: Boolean) = Unit
    override fun setTint(tint: Int, isAuto: Boolean, final: Boolean) = Unit
    override fun setExposureCompensation(stops: Float, final: Boolean) = Unit
    override fun setFocusValue(value: Float, isAuto: Boolean, final: Boolean) = Unit
    override fun setFocusLocked(locked: Boolean) = Unit
    override fun setAperture(aperture: Float) = Unit
    override fun setAutoExposurePreference(pref: Int) = Unit
    override fun tapFocus(x: Float, y: Float) = Unit
    override fun singleShotAeAf(x: Float, y: Float) = Unit
    override fun lockExposureAndFocus(x: Float, y: Float) = Unit
    override fun unlockFocusAndExposure() = Unit

    override fun beginZoomInteraction() = Unit
    override fun updateTargetGlobalZoom(globalZoom: Float) = Unit
    override fun endZoomInteraction(finalGlobalZoom: Float) = Unit
    override fun jumpToGlobalZoom(globalZoom: Float) = Unit
    override fun selectPhysicalLens(cameraId: String, lockLens: Boolean) = Unit
    override fun enableAutoLensSwitching() = Unit
    override fun switchToFrontCamera(front: Boolean) = Unit
    override fun toggleFrontRearCamera() = Unit
    override fun selectCameraId(cameraId: String) = Unit

    override fun setFrameRate(num: Int, den: Int) = Unit
    override fun setStabilizationLevel(level: Int) = Unit
    override fun setTorchEnabled(enabled: Boolean, level: Int) = Unit
    override fun setLutName(name: String?, display: Boolean, record: Boolean) = Unit

    override fun consumeDiagSnapshot(): ProtocolDiagSnapshot = ProtocolDiagSnapshot()

    override fun release() {
        setState(SessionState.IDLE, null)
    }
}
