package com.dsh.cinemonitor.protocol

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** P1-13 变焦回读保护常量（契约 §5 P1-13）。 */
const val ZOOM_SETTLE_WINDOW_MS = 600L
const val ZOOM_CONFIRM_EPSILON = 0.03f
const val ZOOM_WRITE_TIMEOUT_MS = 500L
const val ZOOM_POST_RELEASE_CALIBRATE_MS = 280L

/** `CMZoomControllerTransport`：ZoomController 对协议引擎的低层调用钩子（均在协议状态线程执行）。 */
interface ZoomHost {
    fun currentCameraState(): CameraState
    fun isDataChannelOpen(): Boolean
    fun zoomSendSelectCamera(cameraId: String, isAuto: Boolean)

    /**
     * 发送 `CAM_ZOOM` 写（P1-13）。[msgId] 为写入消息 ID（由控制器生成，引擎按该 ID 记录 pending 并在写响应中
     * 用 `controller_message_id` 精确匹配后回调 [ZoomController.handleZoomWriteCompleted]）。
     * 返回是否成功写入 DataChannel（DC 关闭/发送异常 = false）。
     */
    fun zoomSendZoomFactor(globalZoom: Float, msgId: Long): Boolean
    fun zoomReadLightweightState(includeFullCapabilities: Boolean)
    fun zoomOptimisticActiveCameraId(cameraId: String)
    fun zoomOptimisticZoomFactor(zoomFactor: Float)
    fun zoomStateDidChange()

    /** 可选诊断日志（写入 perf/diag 日志，便于真机核对 ACTIVE_CAM/CAM_ZOOM 时序）。 */
    fun zoomLog(message: String) {}
}

/**
 * 统一双向跨镜头 / 无级变焦状态机（1:1 移植 iPad `CMZoomController.m`，并实现 P1-13 回读保护）。
 *
 * 关键规则（契约 §5 P1-13，双端一致）：
 * - 节流 0.036s（≈28Hz，最小延迟 0.015s）；镜头切换 settle 0.160s；静默重试 0.120s；
 *   切换看门狗 0.650s；松手后回读校准 0.280s；迟滞 0.03x 切镜；
 * - 切镜期间（[STATE_SWITCHING_LENS]）绝不发 `CAM_ZOOM`；只发一次 `ACTIVE_CAM`；
 * - 写发送前不清 pending：仅当 `zoomSendZoomFactor` 返回 true 才清 `hasPendingTarget`，
 *   节流等待 / in-flight 期间保留最新 pending 目标（latest-wins）；
 * - 同一时刻仅允许一个在途 `CAM_ZOOM` 写（in-flight）；等待 ACK 或 `ZOOM_WRITE_TIMEOUT_MS=500ms` 超时；
 * - 写 ACK 成功：清 in-flight；若仍有 pending 则发送最新（受节流约束）；否则进入 settle：
 *   `isSettling=true`、`settleTarget=lastSent`、`deadline=now+600ms`，并立刻启动 600ms 定时器；
 *   定时器到点（未被确认/取消）强制退出 settle、若 Idle 且无 pending 则 `userTarget=cameraActual` 并通知 UI 一次；
 * - `CAM_ZOOM` 回读仅在 `!isTargetAuthoritative`（非交互/非结算/无 pending/Idle）时覆盖 `userTarget`；
 *   settle 内回读与 `settleTarget` 误差 ≤0.03 立即确认并取消定时器（不触发 UI 覆盖）；≥ deadline 兜底超时；
 * - 写失败：切镜完成后 0.65s 内首次失败静默重试一次（0.120s，抑制 toast）；否则回滚目标、回读、通知 UI；
 * - 发送失败（DC 关闭/返回 false）：不进入 SendingZoom；回滚 pending 到 cameraActual（若非交互）；回读；
 * - 切镜完成 [finishLensSwitchForSeq]：删除乐观 zoom 更新；若 pending 目标≈光变基点（±0.02）→ 清 pending 并进入
 *   settle 等相机回读确认；否则立即应用最新 pending；
 * - 写成功且响应无 property：不再立即回读 `CAM_ZOOM`（仅由 280ms 校准/失败回读）；
 * - 交互结束 [endZoomInteraction]：松手必发最终目标（或已有 SendingZoom 在途），ACK 后进入 settle；
 *   启动 280ms 校准回读（校准丢失不影响 settle 定时器超时退出）。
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
    private var pendingTargetValue: Float = 1.0f
    /** 松手/快捷跳变/切镜等最终目标：ACK 后可绕过节流立即发送（仍保持单飞行）。 */
    private var pendingImmediate: Boolean = false

    // ---- P1-13 结算（settle）与在途写 ----
    private var isSettlingValue: Boolean = false
    private var settleTargetValue: Float = 1.0f
    private var settlementDeadlineMsValue: Long = 0L
    private var settleTimerSeq: Long = 0L

    private var inFlightZoom: Boolean = false
    private var inFlightZoomMsgId: Long = 0L
    private var zoomMsgSeq: Long = 0L
    private var writeTimeoutSeq: Long = 0L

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

    /** 写 ACK 后进入结算窗口；误差 <0.03 或 0.6s 超时退出。 */
    val isSettling: Boolean get() = isSettlingValue

    /** 待发送目标（节流等待/在途/切镜期间保持 true）。 */
    val hasPendingTarget: Boolean get() = hasPendingTargetZoom

    val pendingTargetGlobalZoom: Float get() = pendingTargetValue

    /** isInteracting || isSettling || hasPendingTarget || machineState != Idle。 */
    val isTargetAuthoritative: Boolean
        get() = isInteractingValue || isSettlingValue || hasPendingTargetZoom || machineStateValue != STATE_IDLE

    /** 结算截止单调时钟（ms）；未处于 settle 时为 0。 */
    val settlementDeadlineMs: Long get() = settlementDeadlineMsValue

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
            val cur = if (isTargetAuthoritative) userTargetGlobalZoomValue else cameraActualGlobalZoom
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
        isSettling = isSettlingValue,
        hasPendingTarget = hasPendingTargetZoom,
        pendingTargetGlobalZoom = pendingTargetValue,
        isTargetAuthoritative = isTargetAuthoritative,
    )

    // -------------------------------------------------------------------------
    // Settle helpers
    // -------------------------------------------------------------------------

    private fun cancelSettle() {
        isSettlingValue = false
        settlementDeadlineMsValue = 0L
        settleTimerSeq++
    }

    private fun enterSettle(target: Float) {
        isSettlingValue = true
        settleTargetValue = target
        settlementDeadlineMsValue = scheduler.nowMs() + ZOOM_SETTLE_WINDOW_MS
        val seq = ++settleTimerSeq
        scheduler.schedule(ZOOM_SETTLE_WINDOW_MS) {
            if (isSettlingValue && settleTimerSeq == seq) {
                finishSettleTimeout()
            }
        }
    }

    /** 规则 4/5 超时路径：即使从未收到 CAM_ZOOM 回读/校准响应也强制退出 settle 并通知 UI 恰一次。 */
    private fun finishSettleTimeout() {
        if (!isSettlingValue) return
        isSettlingValue = false
        settlementDeadlineMsValue = 0L
        settleTimerSeq++
        if (machineStateValue == STATE_IDLE && !hasPendingTargetZoom) {
            userTargetGlobalZoomValue = cameraActualGlobalZoom
            pendingTargetValue = cameraActualGlobalZoom
        }
        notifyDelegate()
    }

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
        cancelSettle()
        userTargetGlobalZoomValue = cameraActualGlobalZoom
        host.zoomLog("[ZOOM] begin actual=${fmt(cameraActualGlobalZoom)} range=[${fmt(effectiveMinGlobalZoom)},${fmt(effectiveMaxGlobalZoom)}]")
        notifyDelegate()
    }

    fun updateTargetGlobalZoom(globalZoom: Float) {
        val clamped = max(effectiveMinGlobalZoom, min(effectiveMaxGlobalZoom, globalZoom))
        cancelSettle()
        userTargetGlobalZoomValue = clamped
        pendingTargetValue = clamped
        hasPendingTargetZoom = true
        pendingImmediate = false
        driveStateMachineImmediate(immediate = false)
        notifyDelegate()
    }

    fun endZoomInteraction(finalGlobalZoom: Float) {
        val clamped = max(effectiveMinGlobalZoom, min(effectiveMaxGlobalZoom, finalGlobalZoom))
        isInteractingValue = false
        cancelSettle()
        userTargetGlobalZoomValue = clamped
        pendingTargetValue = clamped
        hasPendingTargetZoom = true
        pendingImmediate = true
        throttleSeq++ // 取消待触发的节流定时器，立即提交最终目标（或等待已是 SendingZoom 的在途写 ACK）
        host.zoomLog("[ZOOM] end target=${fmt(clamped)}")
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
        cancelSettle()
        userTargetGlobalZoomValue = clamped
        pendingTargetValue = clamped
        hasPendingTargetZoom = true
        pendingImmediate = true
        throttleSeq++
        host.zoomLog("[ZOOM] jump target=${fmt(globalZoom)} clamped=${fmt(clamped)} range=[${fmt(effectiveMinGlobalZoom)},${fmt(effectiveMaxGlobalZoom)}] active=$activeCameraId")
        driveStateMachineImmediate(immediate = true)
        schedulePostReleaseCalibration(full = false)
        notifyDelegate()
    }

    fun selectPhysicalLens(cameraId: String?, lockLens: Boolean) {
        if (cameraId.isNullOrEmpty()) return
        val cid = cameraId
        if (!host.isDataChannelOpen()) return
        val target = lensForCameraId(cid) ?: return

        cancelSettle()
        isLensLockedValue = lockLens && !target.isFront && !target.isAutoLens
        if (!target.isFront && !target.isAutoLens) {
            lastRearCameraId = target.cameraId
        }

        val baseZoom = opticalBase(target)
        userTargetGlobalZoomValue = baseZoom
        pendingTargetValue = baseZoom
        hasPendingTargetZoom = false
        pendingImmediate = false
        throttleSeq++

        if (host.currentCameraState().activeCameraId == target.cameraId) {
            if (abs(cameraActualGlobalZoom - baseZoom) > 0.02f) {
                pendingTargetValue = baseZoom
                hasPendingTargetZoom = true
                pendingImmediate = true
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
        cancelSettle()
        isLensLockedValue = false
        hasPendingTargetZoom = false
        throttleSeq++
        val baseZoom = opticalBase(resolved)
        userTargetGlobalZoomValue = baseZoom
        pendingTargetValue = baseZoom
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
        host.zoomLog("[ZOOM] ACTIVE_CAM -> ${target.cameraId} base=${fmt(opticalBase(target))} pending=${fmt(pendingTargetValue)} hasPending=$hasPendingTargetZoom")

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
            // 若 pending 目标已等于光变基点则跳过冗余 CAM_ZOOM 写（删除乐观更新），进入 settle 等相机回读确认。
            val state = host.currentCameraState()
            val active = state.activeLens
            val optBase = if (active != null && active.opticalZoomFactor > 0.0f) active.opticalZoomFactor else 1.0f
            if (active != null && abs(pendingTargetValue - optBase) <= 0.02f) {
                hasPendingTargetZoom = false
                pendingImmediate = false
                pendingTargetValue = optBase
                userTargetGlobalZoomValue = optBase
                host.zoomLog("[ZOOM] lens settled -> skip CAM_ZOOM write target=${fmt(optBase)} (optical base)")
                enterSettle(optBase)
            } else {
                host.zoomLog("[ZOOM] lens settled -> apply pending=${fmt(pendingTargetValue)}")
                driveStateMachineImmediate(immediate = true)
            }
        }
        notifyDelegate()
    }

    private fun driveStateMachineImmediate(immediate: Boolean) {
        if (!host.isDataChannelOpen()) return
        if (!hasPendingTargetZoom) return

        // 切镜进行中绝不发送 CAM_ZOOM —— 最新目标已保存在 pendingTargetValue。
        if (machineStateValue == STATE_SWITCHING_LENS) return

        // 同一时刻仅一个在途写：等待 ACK 或 500ms 超时；期间 latest-wins 保留 pending。
        if (inFlightZoom) return

        val targetZoom = pendingTargetValue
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
        if (!immediate && !pendingImmediate && elapsed < THROTTLE_INTERVAL_MS) {
            val seq = ++throttleSeq
            val delay = max(15L, THROTTLE_INTERVAL_MS - elapsed)
            scheduler.schedule(delay) {
                if (throttleSeq == seq && hasPendingTargetZoom) {
                    driveStateMachineImmediate(immediate = true)
                }
            }
            return
        }

        val msgId = ZOOM_MSG_ID_BASE + (++zoomMsgSeq)
        lastZoomSentMonotonicMs = now
        lastZoomSentValue = safeZoom
        machineStateValue = STATE_SENDING_ZOOM
        val sent = host.zoomSendZoomFactor(safeZoom, msgId)
        host.zoomLog("[ZOOM] CAM_ZOOM write global=${fmt(safeZoom)} msg=$msgId lens=${lens?.cameraId ?: activeCameraId} sent=$sent")
        if (!sent) {
            // 规则 7：发送失败不进入 SendingZoom；回滚 pending 到 cameraActual（若非交互）；回读。
            machineStateValue = STATE_IDLE
            hasPendingTargetZoom = false
            pendingImmediate = false
            val actual = cameraActualGlobalZoom
            pendingTargetValue = actual
            if (!isInteractingValue) userTargetGlobalZoomValue = actual
            host.zoomReadLightweightState(includeFullCapabilities = false)
            return
        }
        hasPendingTargetZoom = false
        pendingImmediate = false
        pendingTargetValue = safeZoom
        inFlightZoom = true
        inFlightZoomMsgId = msgId
        armZoomWriteTimeout(msgId)
    }

    private fun armZoomWriteTimeout(msgId: Long) {
        val seq = ++writeTimeoutSeq
        scheduler.schedule(ZOOM_WRITE_TIMEOUT_MS) {
            if (inFlightZoom && inFlightZoomMsgId == msgId && writeTimeoutSeq == seq) {
                inFlightZoom = false
                inFlightZoomMsgId = 0L
                if (machineStateValue == STATE_SENDING_ZOOM) machineStateValue = STATE_IDLE
                handleZoomWriteFailure()
            }
        }
    }

    private fun schedulePostReleaseCalibration(full: Boolean) {
        val seq = ++calibrateSeq
        scheduler.schedule(ZOOM_POST_RELEASE_CALIBRATE_MS) {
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
                val actual = cameraActualGlobalZoom
                if (isSettlingValue) {
                    if (abs(actual - settleTargetValue) <= ZOOM_CONFIRM_EPSILON) {
                        // 确认：提前退出 settle，不触发 UI 覆盖
                        isSettlingValue = false
                        settlementDeadlineMsValue = 0L
                        settleTimerSeq++
                        userTargetGlobalZoomValue = settleTargetValue
                        pendingTargetValue = settleTargetValue
                        notifyDelegate()
                    } else if (scheduler.nowMs() >= settlementDeadlineMsValue) {
                        // 兜底：超时以相机当前值为准
                        finishSettleTimeout()
                    }
                    // 否则：结算窗口内的旧回读，忽略（不覆盖目标）
                } else if (!isTargetAuthoritative) {
                    userTargetGlobalZoomValue = actual
                    pendingTargetValue = actual
                    notifyDelegate()
                }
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
            pendingImmediate = false
            pendingTargetValue = cameraActualGlobalZoom
            cancelSettle()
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
     * 兼容旧调用入口（不带 msgId）：等价于以当前在途 `CAM_ZOOM` 写的 msgId 调用 [handleZoomWriteCompleted]。
     * 返回 true 表示「切镜后瞬态失败已静默重试」，调用方应抑制错误 toast。
     */
    fun handleZoomWriteCompletedSuccess(success: Boolean): Boolean =
        handleZoomWriteCompleted(inFlightZoomMsgId, success)

    /**
     * `CAM_ZOOM` 写响应（按 `controller_message_id` 精确匹配；不匹配当前在途写则忽略）。
     * 返回 true 表示「切镜后瞬态失败已静默重试」，调用方应抑制错误 toast。
     */
    fun handleZoomWriteCompleted(msgId: Long, success: Boolean): Boolean {
        if (!inFlightZoom) return false
        if (msgId != 0L && msgId != inFlightZoomMsgId) return false // 过期/不匹配响应丢弃
        host.zoomLog("[ZOOM] CAM_ZOOM ack msg=$msgId ok=$success last=${fmt(lastZoomSentValue)}")
        inFlightZoom = false
        inFlightZoomMsgId = 0L
        writeTimeoutSeq++
        if (machineStateValue == STATE_SENDING_ZOOM) {
            machineStateValue = STATE_IDLE
        }
        if (!success) {
            return handleZoomWriteFailure()
        }
        postSwitchRetryCount = 0
        if (hasPendingTargetZoom) {
            // 仍有 pending：发送最新（松手/最终目标绕过节流；拖动中 pending 仍受节流约束）
            driveStateMachineImmediate(immediate = pendingImmediate)
            notifyDelegate()
            return false
        }
        // 无 pending：进入 600ms 结算窗口（按 msgId 匹配的 ACK 成功）
        enterSettle(lastZoomSentValue)
        notifyDelegate()
        return false
    }

    /** 规则 6：写失败（含 500ms 超时）——切镜后 0.65s 内静默重试一次，否则回滚 + 回读 + 通知 UI。 */
    private fun handleZoomWriteFailure(): Boolean {
        val now = scheduler.nowMs()
        val sinceSwitch = now - lastLensSwitchFinishedMonotonicMs
        if (sinceSwitch < POST_SWITCH_RETRY_WINDOW_MS && postSwitchRetryCount < 1) {
            // 物理切镜后的瞬态硬件拒绝：静默重试一次。
            postSwitchRetryCount++
            if (!hasPendingTargetZoom) {
                pendingTargetValue = lastZoomSentValue
                hasPendingTargetZoom = true
            }
            val seq = ++throttleSeq
            scheduler.schedule(LENS_RETRY_DELAY_MS) {
                if (throttleSeq == seq && hasPendingTargetZoom) {
                    driveStateMachineImmediate(immediate = true)
                }
            }
            notifyDelegate()
            return true
        }
        // 回滚：清 pending/settle，目标回到相机实际值，触发一次轻量回读并通知 UI 回弹
        machineStateValue = STATE_IDLE
        hasPendingTargetZoom = false
        pendingImmediate = false
        cancelSettle()
        val actual = cameraActualGlobalZoom
        userTargetGlobalZoomValue = actual
        pendingTargetValue = actual
        host.zoomReadLightweightState(includeFullCapabilities = false)
        notifyDelegate()
        return false
    }

    fun resetForDisconnect() {
        machineStateValue = STATE_IDLE
        isInteractingValue = false
        switchingToCameraId = null
        hasPendingTargetZoom = false
        pendingImmediate = false
        inFlightZoom = false
        inFlightZoomMsgId = 0L
        cancelSettle()
        val actual = cameraActualGlobalZoom
        pendingTargetValue = actual
        userTargetGlobalZoomValue = actual
        switchSeq++
        throttleSeq++
        calibrateSeq++
        writeTimeoutSeq++
        notifyDelegate()
    }

    private fun notifyDelegate() {
        host.zoomStateDidChange()
    }

    private fun fmt(v: Float): String = String.format(java.util.Locale.US, "%.3f", v)

    companion object {
        const val STATE_IDLE = 0
        const val STATE_SWITCHING_LENS = 1
        const val STATE_SENDING_ZOOM = 2

        /** 控制器自管的 `CAM_ZOOM` 消息 ID 基址（高位段，避免与引擎顺序 msgId 冲突）。 */
        const val ZOOM_MSG_ID_BASE = 1L shl 32

        const val THROTTLE_INTERVAL_MS = 36L // ~28Hz smooth continuous camera zoom
        const val LENS_SETTLE_DELAY_MS = 160L // ACTIVE_CAM ACK 后快速 settle
        const val LENS_RETRY_DELAY_MS = 120L // 切镜后首次 CAM_ZOOM 瞬态 code=2 的静默重试
        const val LENS_SWITCH_TIMEOUT_MS = 650L // 响应丢失看门狗
        const val POST_RELEASE_CALIBRATE_MS = ZOOM_POST_RELEASE_CALIBRATE_MS // 松手后的轻量回读校准（280ms）
        const val POST_SWITCH_RETRY_WINDOW_MS = 650L // 切镜完成后静默重试窗口
        const val DOWNWARD_SWITCH_HYSTERESIS = 0.03f // 如 1.0x → <0.97x 才下切超广角
    }
}
