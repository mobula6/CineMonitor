package com.dsh.cinemonitor.protocol

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** `CMZoomControllerTransport`：ZoomController 对协议引擎的低层调用钩子（均在协议状态线程执行）。 */
interface ZoomHost {
    fun currentCameraState(): CameraState
    fun isDataChannelOpen(): Boolean
    fun zoomSendSelectCamera(cameraId: String, isAuto: Boolean)
    fun zoomSendZoomFactor(globalZoom: Float)
    fun zoomReadLightweightState(includeFullCapabilities: Boolean)
    fun zoomOptimisticActiveCameraId(cameraId: String)
    fun zoomOptimisticZoomFactor(zoomFactor: Float)
    fun zoomStateDidChange()
}

/**
 * 统一双向跨镜头 / 无级变焦状态机（1:1 移植 iPad `CMZoomController.m`）。
 *
 * 关键常数与规则（与 iPad v0.4.4 核对）：
 * - 节流 0.036s（≈28Hz，最小延迟 0.015s）；镜头切换 settle 0.160s；静默重试 0.120s；
 *   切换看门狗 0.650s；松手后回读校准 0.280s；迟滞 0.03x 切镜；
 * - 切镜期间（[STATE_SWITCHING_LENS]）绝不发 `CAM_ZOOM`；只发一次 `ACTIVE_CAM`；
 * - `ACTIVE_CAM` 写成功后可乐观更新 `activeCameraId` 再等 settle；写失败回到 Idle 并入轻量回读；
 * - 切镜完成后若 pending 目标等于当前镜头光变基点（±0.02）则跳过 `CAM_ZOOM` 写；
 * - 切换成功后 0.65s 内首次 `CAM_ZOOM` 写失败静默重试一次（[handleZoomWriteCompletedSuccess] 返回 true 抑制 toast）；
 * - 锁镜（[isLensLocked]）时连续变焦钳制在当前镜头范围；前后摄切换记忆最后后置镜头。
 *
 * 线程模型：所有方法必须在协议状态线程调用；通知经 [ZoomHost.zoomStateDidChange] 回传。
 */
class ZoomController(
    private val host: ZoomHost,
    private val scheduler: ProtocolScheduler,
) {

    private var machineStateValue: Int = STATE_IDLE
    private var isInteractingValue: Boolean = false
    private var isLensLockedValue: Boolean = false
    private var userTargetGlobalZoomValue: Float = 1.0f

    private var lastRearCameraId: String? = null
    private var switchingToCameraId: String? = null
    private var hasPendingTargetZoom: Boolean = false
    private var pendingTargetGlobalZoom: Float = 1.0f

    private var lastZoomSentMonotonicMs: Long = -1_000_000L
    private var lastLensSwitchFinishedMonotonicMs: Long = -1_000_000L
    private var lastZoomSentValue: Float = 1.0f
    private var postSwitchRetryCount: Int = 0
    private var switchSeq: Long = 0L
    private var throttleSeq: Long = 0L
    private var calibrateSeq: Long = 0L

    // -------------------------------------------------------------------------
    // 可观察属性（对应 iPad CMZoomController readonly properties）
    // -------------------------------------------------------------------------

    val machineState: Int get() = machineStateValue
    val isInteracting: Boolean get() = isInteractingValue
    val isLensLocked: Boolean get() = isLensLockedValue
    val userTargetGlobalZoom: Float get() = userTargetGlobalZoomValue

    val activeCameraId: String? get() = host.currentCameraState().activeCameraId
    val isFrontCamera: Boolean get() = host.currentCameraState().isFrontCameraActive

    val cameraActualGlobalZoom: Float
        get() {
            val z = host.currentCameraState().zoomFactor
            return if (z > 0.0f) z else 1.0f
        }

    val effectiveMinGlobalZoom: Float
        get() {
            val state = host.currentCameraState()
            val active = state.activeLens
            if (isLensLockedValue || (active != null && active.isFront)) {
                return active?.minZoomFactor ?: 1.0f
            }
            return state.currentZoomMin
        }

    val effectiveMaxGlobalZoom: Float
        get() {
            val state = host.currentCameraState()
            val active = state.activeLens
            if (isLensLockedValue || (active != null && active.isFront)) {
                return active?.maxZoomFactor ?: 1.0f
            }
            return state.currentZoomMax
        }

    /** 相对当前镜头光变基点的变焦倍率（如超广角 0.5x 时为 1.0x）。 */
    val lensLocalZoomFactor: Float
        get() {
            val active = host.currentCameraState().activeLens
            val base = if (active != null && active.opticalZoomFactor > 0.0f) active.opticalZoomFactor else 1.0f
            val cur = if (isInteractingValue) userTargetGlobalZoomValue else cameraActualGlobalZoom
            return max(1.0f, cur / base)
        }

    val equivalentFocalLengthMm: Int
        get() {
            val active = host.currentCameraState().activeLens ?: return 0
            val baseFl = active.focalLengthMm
            if (baseFl == 0) return 0
            return Math.round(baseFl.toFloat() * lensLocalZoomFactor)
        }

    /** 生成对外可观察的不可变 [ZoomState] 快照。 */
    fun snapshot(): ZoomState = ZoomState(
        machineState = machineStateValue,
        isInteracting = isInteractingValue,
        isLensLocked = isLensLockedValue,
        activeCameraId = activeCameraId,
        isFrontCamera = isFrontCamera,
        userTargetGlobalZoom = userTargetGlobalZoomValue,
        cameraActualGlobalZoom = cameraActualGlobalZoom,
        effectiveMinGlobalZoom = effectiveMinGlobalZoom,
        effectiveMaxGlobalZoom = effectiveMaxGlobalZoom,
        lensLocalZoomFactor = lensLocalZoomFactor,
        equivalentFocalLengthMm = equivalentFocalLengthMm,
    )

    // -------------------------------------------------------------------------
    // Rear lens resolution (100% dynamic)
    // -------------------------------------------------------------------------

    private fun opticalBase(lens: CameraLens): Float =
        if (lens.opticalZoomFactor > 0.0f) lens.opticalZoomFactor else lens.minZoomFactor

    private fun rearPhysicalLensesSorted(): List<CameraLens> {
        val rear = host.currentCameraState().availableLenses
            .filter { !it.isFront && !it.isAutoLens && it.isUsable }
            .toMutableList()
        rear.sortWith { a, b ->
            val za = opticalBase(a)
            val zb = opticalBase(b)
            if (abs(za - zb) > 0.01f) {
                if (za < zb) -1 else 1
            } else {
                a.cameraId.compareTo(b.cameraId)
            }
        }
        return rear
    }

    private fun lensForCameraId(cameraId: String?): CameraLens? {
        if (cameraId.isNullOrEmpty()) return null
        return host.currentCameraState().availableLenses.firstOrNull { it.cameraId == cameraId }
    }

    /**
     * 双向自动模式下选择后置物理镜头：
     * - `targetGlobalZoom >= 更长镜头光变基点`（±0.005）时立即向上切换（如 >=1.00x → 24mm）；
     * - `targetGlobalZoom < 当前镜头光变基点 - 0.03` 时向下切换（如 <0.97x → 13mm）。
     */
    private fun desiredRearLensForGlobalZoom(targetGlobalZoom: Float): CameraLens? {
        val state = host.currentCameraState()
        val rear = rearPhysicalLensesSorted()
        if (rear.isEmpty()) return state.activeLens

        val current = state.activeLens
        if (isLensLockedValue && current != null && !current.isFront) {
            return current
        }

        if (current != null && !current.isFront && !current.isAutoLens) {
            val curBase = opticalBase(current)
            var nextLonger: CameraLens? = null
            for (cand in rear) {
                if (opticalBase(cand) > curBase + 0.05f) {
                    nextLonger = cand
                    break
                }
            }
            val shouldSwitchUp = nextLonger != null && targetGlobalZoom >= (opticalBase(nextLonger) - 0.005f)
            val shouldSwitchDown = targetGlobalZoom < (curBase - DOWNWARD_SWITCH_HYSTERESIS)
            if (!shouldSwitchUp && !shouldSwitchDown &&
                targetGlobalZoom >= current.minZoomFactor - 0.005f &&
                targetGlobalZoom <= current.maxZoomFactor + 0.005f
            ) {
                return current
            }
        }

        var best = rear.first()
        for (cand in rear) {
            if (targetGlobalZoom + 0.005f >= opticalBase(cand)) {
                best = cand
            }
        }
        return best
    }

    // -------------------------------------------------------------------------
    // Public control actions (called on state thread)
    // -------------------------------------------------------------------------

    fun beginZoomInteraction() {
        isInteractingValue = true
        calibrateSeq++ // 取消尚未触发的松手回读校准
        userTargetGlobalZoomValue = cameraActualGlobalZoom
        notifyDelegate()
    }

    fun updateTargetGlobalZoom(globalZoom: Float) {
        val clamped = max(effectiveMinGlobalZoom, min(effectiveMaxGlobalZoom, globalZoom))
        userTargetGlobalZoomValue = clamped
        pendingTargetGlobalZoom = clamped
        hasPendingTargetZoom = true
        driveStateMachineImmediate(immediate = false)
    }

    fun endZoomInteraction(finalGlobalZoom: Float) {
        val clamped = max(effectiveMinGlobalZoom, min(effectiveMaxGlobalZoom, finalGlobalZoom))
        isInteractingValue = false
        userTargetGlobalZoomValue = clamped
        pendingTargetGlobalZoom = clamped
        hasPendingTargetZoom = true
        throttleSeq++ // 取消待触发的节流定时器，立即提交
        driveStateMachineImmediate(immediate = true)
        schedulePostReleaseCalibration(full = false)
        notifyDelegate()
    }

    fun jumpToGlobalZoom(globalZoom: Float) {
        if (!host.isDataChannelOpen()) return
        // 快捷档位（0.5x / 1x）属于后置光变跳变：解除单镜锁定，保证 0.5x <-> 1x 干净切镜。
        if (!isFrontCamera) {
            isLensLockedValue = false
        }
        val clamped = max(effectiveMinGlobalZoom, min(effectiveMaxGlobalZoom, globalZoom))
        userTargetGlobalZoomValue = clamped
        pendingTargetGlobalZoom = clamped
        hasPendingTargetZoom = true
        throttleSeq++
        driveStateMachineImmediate(immediate = true)
        schedulePostReleaseCalibration(full = false)
        notifyDelegate()
    }

    fun selectPhysicalLens(cameraId: String?, lockLens: Boolean) {
        if (cameraId.isNullOrEmpty()) return
        val cid = cameraId
        if (!host.isDataChannelOpen()) return
        val target = lensForCameraId(cid) ?: return

        isLensLockedValue = lockLens && !target.isFront && !target.isAutoLens
        if (!target.isFront && !target.isAutoLens) {
            lastRearCameraId = target.cameraId
        }

        val baseZoom = opticalBase(target)
        userTargetGlobalZoomValue = baseZoom
        hasPendingTargetZoom = false
        throttleSeq++

        if (host.currentCameraState().activeCameraId == target.cameraId) {
            if (abs(cameraActualGlobalZoom - baseZoom) > 0.02f) {
                pendingTargetGlobalZoom = baseZoom
                hasPendingTargetZoom = true
                driveStateMachineImmediate(immediate = true)
            }
            notifyDelegate()
            return
        }

        startLensSwitchToLens(target)
        schedulePostReleaseCalibration(full = true)
        notifyDelegate()
    }

    fun enableAutoLensSwitching() {
        isLensLockedValue = false
        notifyDelegate()
    }

    fun switchToFrontCamera(front: Boolean) {
        if (!host.isDataChannelOpen()) return
        val state = host.currentCameraState()
        var target: CameraLens? = null
        if (front) {
            for (lens in state.availableLenses) {
                if (lens.isFront && lens.isUsable) {
                    target = lens
                    break
                }
            }
        } else {
            val savedId = lastRearCameraId
            if (!savedId.isNullOrEmpty()) {
                val saved = lensForCameraId(savedId)
                if (saved != null && !saved.isFront && saved.isUsable) {
                    target = saved
                }
            }
            if (target == null) {
                for (lens in rearPhysicalLensesSorted()) {
                    if (lens.lensKind == CameraLensKind.WIDE_MAIN) {
                        target = lens
                        break
                    }
                }
            }
            if (target == null) {
                target = rearPhysicalLensesSorted().firstOrNull()
            }
        }
        val resolved = target ?: return
        isLensLockedValue = false
        hasPendingTargetZoom = false
        throttleSeq++
        val baseZoom = opticalBase(resolved)
        userTargetGlobalZoomValue = baseZoom
        startLensSwitchToLens(resolved)
        schedulePostReleaseCalibration(full = true)
        notifyDelegate()
    }

    fun toggleFrontRearCamera() {
        val wantFront = !isFrontCamera
        switchToFrontCamera(wantFront)
    }

    // -------------------------------------------------------------------------
    // Core state machine (always on state thread)
    // -------------------------------------------------------------------------

    private fun startLensSwitchToLens(target: CameraLens) {
        machineStateValue = STATE_SWITCHING_LENS
        switchingToCameraId = target.cameraId
        if (!target.isFront && !target.isAutoLens) {
            lastRearCameraId = target.cameraId
        }
        val seq = ++switchSeq

        // 只发送 ACTIVE_CAM；物理切镜稳定前绝不发送 CAM_ZOOM。
        host.zoomSendSelectCamera(target.cameraId, target.isAutoLens)

        // WritePropertyResponse 丢失时的安全看门狗。
        scheduler.schedule(LENS_SWITCH_TIMEOUT_MS) {
            if (switchSeq == seq && machineStateValue == STATE_SWITCHING_LENS) {
                finishLensSwitchForSeq(seq)
            }
        }
    }

    private fun finishLensSwitchForSeq(seq: Long) {
        if (switchSeq != seq || machineStateValue != STATE_SWITCHING_LENS) return
        machineStateValue = STATE_IDLE
        switchingToCameraId = null
        lastLensSwitchFinishedMonotonicMs = scheduler.nowMs()
        postSwitchRetryCount = 0
        if (hasPendingTargetZoom) {
            // 切镜后相机自动处于该镜头光变基点（Lens13mm 0.50x / Lens24mm 1.00x）；
            // 若 pending 目标已等于光变基点则跳过冗余的 CAM_ZOOM 写。
            val state = host.currentCameraState()
            val active = state.activeLens
            val optBase = if (active != null && active.opticalZoomFactor > 0.0f) active.opticalZoomFactor else 1.0f
            if (active != null && abs(pendingTargetGlobalZoom - optBase) <= 0.02f) {
                hasPendingTargetZoom = false
                host.zoomOptimisticZoomFactor(optBase)
            } else {
                driveStateMachineImmediate(immediate = true)
            }
        }
        notifyDelegate()
    }

    private fun driveStateMachineImmediate(immediate: Boolean) {
        if (!host.isDataChannelOpen()) return
        if (!hasPendingTargetZoom) return

        // 切镜进行中绝不发送 CAM_ZOOM —— 最新目标已保存在 pendingTargetGlobalZoom。
        if (machineStateValue == STATE_SWITCHING_LENS) return

        val targetZoom = pendingTargetGlobalZoom
        val state = host.currentCameraState()
        val active = state.activeLens
        val desired = if (active != null && active.isFront) active else desiredRearLensForGlobalZoom(targetZoom)

        if (desired != null && active != null && desired.cameraId != active.cameraId) {
            // 需要双向跨镜头切换：保持 hasPendingTargetZoom=true，待新镜头 settle 后应用 targetZoom。
            startLensSwitchToLens(desired)
            return
        }

        // 同镜头：严格钳制在当前镜头硬件范围内，避免 ERROR_INVALID_VALUE。
        val lens = desired ?: active
        var safeZoom = targetZoom
        if (lens != null) {
            safeZoom = max(lens.minZoomFactor, min(lens.maxZoomFactor, targetZoom))
        }

        val now = scheduler.nowMs()
        val elapsed = now - lastZoomSentMonotonicMs
        if (!immediate && elapsed < THROTTLE_INTERVAL_MS) {
            val seq = ++throttleSeq
            val delay = max(15L, THROTTLE_INTERVAL_MS - elapsed)
            scheduler.schedule(delay) {
                if (throttleSeq == seq && hasPendingTargetZoom) {
                    driveStateMachineImmediate(immediate = true)
                }
            }
            return
        }

        hasPendingTargetZoom = false
        machineStateValue = STATE_SENDING_ZOOM
        lastZoomSentMonotonicMs = now
        lastZoomSentValue = safeZoom
        host.zoomSendZoomFactor(safeZoom)
    }

    private fun schedulePostReleaseCalibration(full: Boolean) {
        val seq = ++calibrateSeq
        scheduler.schedule(POST_RELEASE_CALIBRATE_MS) {
            if (calibrateSeq != seq || isInteractingValue) return@schedule
            if (!host.isDataChannelOpen()) return@schedule
            host.zoomReadLightweightState(full)
        }
    }

    // -------------------------------------------------------------------------
    // Camera feedback hooks (called on state thread by RemoteControllerEngine)
    // -------------------------------------------------------------------------

    fun handleCameraPropertyUpdated(propId: Int) {
        when (propId) {
            PropId.ACTIVE_CAM -> {
                val active = host.currentCameraState().activeLens
                if (active != null && !active.isFront && !active.isAutoLens) {
                    lastRearCameraId = active.cameraId
                }
                if (machineStateValue == STATE_SWITCHING_LENS &&
                    !switchingToCameraId.isNullOrEmpty() &&
                    host.currentCameraState().activeCameraId == switchingToCameraId
                ) {
                    val seq = switchSeq
                    scheduler.schedule(LENS_SETTLE_DELAY_MS) {
                        finishLensSwitchForSeq(seq)
                    }
                }
                notifyDelegate()
            }
            PropId.CAM_ZOOM -> {
                if (!isInteractingValue && machineStateValue == STATE_IDLE) {
                    userTargetGlobalZoomValue = cameraActualGlobalZoom
                }
                notifyDelegate()
            }
            PropId.AVAILABLE_CAMS -> notifyDelegate()
            else -> Unit
        }
    }

    fun handleActiveCamWriteCompletedSuccess(success: Boolean) {
        if (machineStateValue != STATE_SWITCHING_LENS) return
        if (!success) {
            // 切换被拒绝：回到 Idle 并读取权威状态。
            machineStateValue = STATE_IDLE
            switchingToCameraId = null
            hasPendingTargetZoom = false
            host.zoomReadLightweightState(includeFullCapabilities = false)
            notifyDelegate()
            return
        }
        // 写成功后可乐观更新本地 activeCameraId（相机不回声），再等待 settle。
        val switching = switchingToCameraId
        if (!switching.isNullOrEmpty()) {
            host.zoomOptimisticActiveCameraId(switching)
        }
        val seq = switchSeq
        scheduler.schedule(LENS_SETTLE_DELAY_MS) {
            finishLensSwitchForSeq(seq)
        }
    }

    /**
     * 返回 true 表示「切镜后瞬态失败已静默重试」，调用方应抑制错误 toast（对齐 iPad 返回值语义）。
     */
    fun handleZoomWriteCompletedSuccess(success: Boolean): Boolean {
        if (machineStateValue == STATE_SENDING_ZOOM) {
            machineStateValue = STATE_IDLE
        }
        if (!success) {
            val sinceSwitch = scheduler.nowMs() - lastLensSwitchFinishedMonotonicMs
            if (sinceSwitch < POST_SWITCH_RETRY_WINDOW_MS && postSwitchRetryCount < 1) {
                // 物理切镜后的瞬态硬件拒绝：静默重试一次。
                postSwitchRetryCount++
                if (!hasPendingTargetZoom) {
                    pendingTargetGlobalZoom = lastZoomSentValue
                    hasPendingTargetZoom = true
                }
                val seq = ++throttleSeq
                scheduler.schedule(LENS_RETRY_DELAY_MS) {
                    if (throttleSeq == seq && hasPendingTargetZoom) {
                        driveStateMachineImmediate(immediate = true)
                    }
                }
                return true
            }
            return false
        }
        postSwitchRetryCount = 0
        if (hasPendingTargetZoom) {
            driveStateMachineImmediate(immediate = false)
        }
        return false
    }

    fun resetForDisconnect() {
        machineStateValue = STATE_IDLE
        isInteractingValue = false
        switchingToCameraId = null
        hasPendingTargetZoom = false
        switchSeq++
        throttleSeq++
        calibrateSeq++
        notifyDelegate()
    }

    private fun notifyDelegate() {
        host.zoomStateDidChange()
    }

    companion object {
        const val STATE_IDLE = 0
        const val STATE_SWITCHING_LENS = 1
        const val STATE_SENDING_ZOOM = 2

        const val THROTTLE_INTERVAL_MS = 36L // ~28Hz smooth continuous camera zoom
        const val LENS_SETTLE_DELAY_MS = 160L // ACTIVE_CAM ACK 后快速 settle
        const val LENS_RETRY_DELAY_MS = 120L // 切镜后首次 CAM_ZOOM 瞬态 code=2 的静默重试
        const val LENS_SWITCH_TIMEOUT_MS = 650L // 响应丢失看门狗
        const val POST_RELEASE_CALIBRATE_MS = 280L // 松手后的轻量回读校准（不是 250ms）
        const val POST_SWITCH_RETRY_WINDOW_MS = 650L // 切镜完成后静默重试窗口
        const val DOWNWARD_SWITCH_HYSTERESIS = 0.03f // 如 1.0x → <0.97x 才下切超广角
    }
}
