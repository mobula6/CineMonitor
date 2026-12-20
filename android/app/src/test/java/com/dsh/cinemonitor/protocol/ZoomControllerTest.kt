package com.dsh.cinemonitor.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ZoomController 单测：既有跨镜头/节流/重试/TTL 语义 + P1-13 回读保护
 * （isSettling/pendingTarget/isTargetAuthoritative、600ms 结算、0.03 确认、旧回读不覆盖、
 * 无移动 ACTION_DOWN→UP 恰一次提交、发送失败/超时回滚、切镜后无乐观 zoom 更新）。
 */
class ZoomControllerTest {

    private class FakeZoomHost(initial: CameraState) : ZoomHost {
        var state = initial
        var connected = true
        var sendZoomResult = true
        val selected = ArrayList<Pair<String, Boolean>>()
        val zooms = ArrayList<Float>()
        val zoomMessages = ArrayList<Pair<Long, Float>>()
        val reads = ArrayList<Boolean>()
        val optimisticActives = ArrayList<String>()
        val optimisticZooms = ArrayList<Float>()
        var notifyCount = 0

        override fun currentCameraState(): CameraState = state
        override fun isDataChannelOpen(): Boolean = connected
        override fun zoomSendSelectCamera(cameraId: String, isAuto: Boolean) {
            selected.add(cameraId to isAuto)
        }

        override fun zoomSendZoomFactor(globalZoom: Float, msgId: Long): Boolean {
            if (!connected || !sendZoomResult) return false
            zooms.add(globalZoom)
            zoomMessages.add(msgId to globalZoom)
            return true
        }

        override fun zoomReadLightweightState(includeFullCapabilities: Boolean) {
            reads.add(includeFullCapabilities)
        }

        override fun zoomOptimisticActiveCameraId(cameraId: String) {
            optimisticActives.add(cameraId)
            state = state.copy(activeCameraId = cameraId)
        }

        override fun zoomOptimisticZoomFactor(zoomFactor: Float) {
            optimisticZooms.add(zoomFactor)
            state = state.copy(zoomFactor = zoomFactor)
        }

        override fun zoomStateDidChange() {
            notifyCount++
        }

        val lastZoomMsgId: Long get() = zoomMessages.last().first
        val lastZoomValue: Float get() = zoomMessages.last().second
    }

    private fun lens(
        id: String,
        lensType: Int,
        focalMm: Int,
        optical: Float,
        zoomMin: Float,
        zoomMax: Float,
        disabled: Boolean = false,
        unavailable: Boolean = false,
    ) = CameraLens(
        cameraId = id, lensType = lensType, focalLengthMm = focalMm,
        opticalZoomFactor = optical, zoomMin = zoomMin, zoomMax = zoomMax, maxAperture = 1.8f,
        isDisabled = disabled, isUnavailable = unavailable,
    )

    private val lens13 = lens("Lens13mm", 1, 13, 0.5f, 0.5f, 1.0f)
    private val lens24 = lens("Lens24mm", 2, 26, 1.0f, 1.0f, 15.0f)
    private val lensFront = lens("LensFront", 4, 23, 1.0f, 1.0f, 1.0f)
    private val lensAuto = lens("LensAuto", 0, 0, 1.0f, 0.5f, 15.0f)

    private fun cameraState(
        lenses: List<CameraLens> = listOf(lens13, lens24, lensFront, lensAuto),
        active: String? = "Lens13mm",
        zoom: Float = 0.5f,
    ) = CameraState(availableLenses = lenses, activeCameraId = active, zoomFactor = zoom)

    private fun fixture(
        state: CameraState = cameraState(),
        startMs: Long = 100_000L,
    ): Triple<FakeZoomHost, ManualScheduler, ZoomController> {
        val host = FakeZoomHost(state)
        val scheduler = ManualScheduler()
        scheduler.advanceTo(startMs)
        return Triple(host, scheduler, ZoomController(host, scheduler))
    }

    private fun ackLastZoom(host: FakeZoomHost, ctrl: ZoomController, success: Boolean = true): Boolean =
        ctrl.handleZoomWriteCompleted(host.lastZoomMsgId, success)

    @Test
    fun bidirectionalSwitchToLongerLensSkipsZoomWriteAtOpticalBaseAndAwaitsSettle() {
        val (host, scheduler, ctrl) = fixture()
        ctrl.jumpToGlobalZoom(1.0f)

        assertEquals(listOf("Lens24mm" to false), host.selected)
        assertEquals(emptyList<Float>(), host.zooms)
        assertEquals(ZoomController.STATE_SWITCHING_LENS, ctrl.machineState)
        assertTrue(ctrl.hasPendingTarget)
        assertEquals(1.0f, ctrl.pendingTargetGlobalZoom)
        assertTrue(ctrl.isTargetAuthoritative)
        assertEquals("Lens13mm", ctrl.snapshot().activeCameraId)

        // ACTIVE_CAM 写成功 → 乐观更新 activeCameraId → 160ms settle
        ctrl.handleActiveCamWriteCompletedSuccess(true)
        assertEquals(listOf("Lens24mm"), host.optimisticActives)
        assertEquals("Lens24mm", host.state.activeCameraId)

        scheduler.advance(159)
        assertEquals(ZoomController.STATE_SWITCHING_LENS, ctrl.machineState)
        scheduler.advance(1)
        assertEquals(ZoomController.STATE_IDLE, ctrl.machineState)
        // pending 1.0 等于 24mm 光变基点 1.0 → 跳过 CAM_ZOOM 写，无乐观 zoom 更新，进入 settle 等相机回读
        assertEquals(emptyList<Float>(), host.zooms)
        assertEquals("P1-13：删除乐观 zoom 更新", emptyList<Float>(), host.optimisticZooms)
        assertEquals(0.5f, host.state.zoomFactor)
        var snap = ctrl.snapshot()
        assertTrue(snap.isSettling)
        assertTrue(snap.isTargetAuthoritative)
        assertFalse(snap.hasPendingTarget)
        assertEquals(1.0f, snap.userTargetGlobalZoom)
        assertEquals(1.0f, snap.pendingTargetGlobalZoom)
        assertEquals(0.5f, snap.cameraActualGlobalZoom)
        assertEquals(100_160L + ZOOM_SETTLE_WINDOW_MS, ctrl.settlementDeadlineMs)

        // 结算窗口内 camera 回报 1.0（误差 ≤0.03）→ 确认，不触发 UI 覆盖
        host.state = host.state.copy(zoomFactor = 1.0f)
        ctrl.handleCameraPropertyUpdated(PropId.CAM_ZOOM)
        snap = ctrl.snapshot()
        assertFalse(snap.isSettling)
        assertEquals(0L, ctrl.settlementDeadlineMs)
        assertEquals(1.0f, snap.userTargetGlobalZoom)
        assertEquals(1.0f, snap.cameraActualGlobalZoom)
        assertFalse(snap.isTargetAuthoritative)
    }

    @Test
    fun neverSendsZoomWriteDuringLensSwitchAndAppliesLatestTargetAfterSettle() {
        val (host, scheduler, ctrl) = fixture()
        ctrl.beginZoomInteraction()
        ctrl.updateTargetGlobalZoom(1.25f)
        assertEquals(listOf("Lens24mm" to false), host.selected)
        assertEquals(ZoomController.STATE_SWITCHING_LENS, ctrl.machineState)

        ctrl.updateTargetGlobalZoom(1.6f)
        ctrl.updateTargetGlobalZoom(2.0f)
        assertEquals("切镜期间绝不发 CAM_ZOOM", emptyList<Float>(), host.zooms)
        assertTrue(ctrl.hasPendingTarget)
        assertEquals(2.0f, ctrl.pendingTargetGlobalZoom)

        ctrl.handleActiveCamWriteCompletedSuccess(true)
        scheduler.advance(159)
        assertEquals("settle 未到期不得发 CAM_ZOOM", emptyList<Float>(), host.zooms)
        scheduler.advance(1)
        // settle 后应用最新 pending 2.0（latest-target-wins）
        assertEquals(listOf(2.0f), host.zooms)
        assertEquals(ZoomController.STATE_SENDING_ZOOM, ctrl.machineState)
        assertEquals(2.0f, ctrl.userTargetGlobalZoom)
        assertFalse(ctrl.hasPendingTarget)
    }

    @Test
    fun propertyEchoOfActiveCamTriggersSettleDelay() {
        val (host, scheduler, ctrl) = fixture()
        ctrl.beginZoomInteraction()
        ctrl.updateTargetGlobalZoom(1.25f)
        assertEquals(listOf("Lens24mm" to false), host.selected)

        // 相机直接回报 ACTIVE_CAM 变化（无写响应）
        host.state = host.state.copy(activeCameraId = "Lens24mm")
        ctrl.handleCameraPropertyUpdated(PropId.ACTIVE_CAM)
        scheduler.advance(159)
        assertEquals(emptyList<Float>(), host.zooms)
        scheduler.advance(1)
        assertEquals(listOf(1.25f), host.zooms)
    }

    @Test
    fun downwardSwitchHysteresisAndLongerLensSelection() {
        val lens24Hyst = lens("Lens24mm", 2, 26, 1.0f, 0.95f, 15f)
        val (host, _, ctrl) = fixture(
            cameraState(listOf(lens13, lens24Hyst, lensFront, lensAuto), active = "Lens24mm", zoom = 1.0f)
        )
        ctrl.beginZoomInteraction()
        // 0.98 落在当前镜头范围且未越过 0.03x 迟滞 → 不切镜，直接写同镜头 CAM_ZOOM
        ctrl.updateTargetGlobalZoom(0.98f)
        assertEquals(emptyList<Pair<String, Boolean>>(), host.selected)
        assertEquals(listOf(0.98f), host.zooms)
        assertTrue(ctrl.hasPendingTarget.not())

        // 0.96 < 1.0 - 0.03 → 需要向下切换；首个写在途期间只更新 pending（latest-wins）
        ctrl.updateTargetGlobalZoom(0.96f)
        assertEquals("单飞行期间不发新写/不切换", listOf(0.98f), host.zooms)
        assertEquals(emptyList<Pair<String, Boolean>>(), host.selected)
        assertTrue(ctrl.hasPendingTarget)
        assertEquals(0.96f, ctrl.pendingTargetGlobalZoom)

        // 0.98 ACK 成功 → 送出 pending 0.96 → 跨镜头切换（先于 36ms 节流判定）
        ackLastZoom(host, ctrl, true)
        assertEquals(listOf("Lens13mm" to false), host.selected)
        assertEquals(listOf(0.98f), host.zooms)
        assertEquals(ZoomController.STATE_SWITCHING_LENS, ctrl.machineState)
        assertEquals("切镜期间不追加 CAM_ZOOM", listOf(0.98f), host.zooms)
    }

    @Test
    fun switchUpAtOpticalStopBoundary() {
        val (host, _, ctrl) = fixture(cameraState(active = "Lens13mm", zoom = 0.99f))
        // 0.995 以上（含）切入 24mm
        ctrl.updateTargetGlobalZoom(0.996f)
        assertEquals(listOf("Lens24mm" to false), host.selected)
        // 低于 0.995 且仍在 13mm 范围内 → 留 13mm
        val (host2, _, ctrl2) = fixture(cameraState(active = "Lens13mm", zoom = 0.99f))
        ctrl2.updateTargetGlobalZoom(0.99f)
        assertEquals(emptyList<Pair<String, Boolean>>(), host2.selected)
        assertEquals(listOf(0.99f), host2.zooms)
    }

    @Test
    fun throttleCoalescesLatestWinsAndPostReleaseCalibration280ms() {
        val (host, scheduler, ctrl) = fixture(cameraState(listOf(lens24, lensAuto), active = "Lens24mm", zoom = 1.0f))
        ctrl.beginZoomInteraction()
        ctrl.updateTargetGlobalZoom(2.0f)
        assertEquals(listOf(2.0f), host.zooms) // 首次立即发送
        // 在途期间只保留最新 pending
        ctrl.updateTargetGlobalZoom(2.2f)
        scheduler.advance(10)
        ctrl.updateTargetGlobalZoom(2.4f)
        assertTrue(ctrl.hasPendingTarget)
        assertEquals(2.4f, ctrl.pendingTargetGlobalZoom)
        scheduler.advance(25)
        assertEquals("节流/在途期间不得发送", listOf(2.0f), host.zooms)

        // t=35 ACK 2.0：pending 2.4 受节流（delay = max(15, 66-35)=31 → t=66? 实际 THROTTLE=36 → delay=max(15,36-35)=15 → t=50）
        ackLastZoom(host, ctrl, true)
        scheduler.advance(14)
        assertEquals(listOf(2.0f), host.zooms)
        scheduler.advance(1)
        assertEquals(listOf(2.0f, 2.4f), host.zooms)
        assertFalse(ctrl.hasPendingTarget)
        assertEquals(ZoomController.STATE_SENDING_ZOOM, ctrl.machineState)

        // 松手：当前有 2.4 在途 → 最终目标 2.5 保留为 pending；ACK 后立即补发（绕过节流）
        ctrl.endZoomInteraction(2.5f)
        assertFalse(ctrl.isInteracting)
        assertTrue(ctrl.hasPendingTarget)
        assertEquals(2.5f, ctrl.pendingTargetGlobalZoom)
        assertEquals(listOf(2.0f, 2.4f), host.zooms)
        ackLastZoom(host, ctrl, true)
        assertEquals("松手后 ACK 到达立即补发最终值", listOf(2.0f, 2.4f, 2.5f), host.zooms)
        ackLastZoom(host, ctrl, true)

        assertEquals(emptyList<Boolean>(), host.reads)
        scheduler.advance(279)
        assertEquals("280ms 前不得回读", emptyList<Boolean>(), host.reads)
        scheduler.advance(1)
        assertEquals(listOf(false), host.reads)

        // 新手势取消尚未触发的回读校准
        ctrl.beginZoomInteraction()
        scheduler.advance(1000)
        assertEquals(listOf(false), host.reads)
    }

    @Test
    fun throttleTimerFiresWithoutAckWhenNoInFlight() {
        val (host, scheduler, ctrl) = fixture(cameraState(listOf(lens24, lensAuto), active = "Lens24mm", zoom = 1.0f))
        ctrl.beginZoomInteraction()
        ctrl.updateTargetGlobalZoom(2.0f)
        ackLastZoom(host, ctrl, true) // 无 pending → 进入 settle；随后在新交互中继续拖
        ctrl.updateTargetGlobalZoom(2.1f)
        // 仍在 36ms 节流窗口内（elapsed=0 → delay=36ms）→ 调度 trailing
        assertEquals(listOf(2.0f), host.zooms)
        scheduler.advance(35)
        assertEquals(listOf(2.0f), host.zooms)
        scheduler.advance(1)
        assertEquals(listOf(2.0f, 2.1f), host.zooms)
    }

    @Test
    fun selectPhysicalLensSchedulesFullCapabilityReadbackAndResetsToBase() {
        val (host, scheduler, ctrl) = fixture(cameraState(active = "Lens24mm", zoom = 2.0f))
        ctrl.selectPhysicalLens("Lens13mm", lockLens = false)
        assertEquals(listOf("Lens13mm" to false), host.selected)
        assertEquals(0.5f, ctrl.userTargetGlobalZoom)
        scheduler.advance(280)
        assertEquals(listOf(true), host.reads)

        // 已在目标镜头：仅当实际变焦偏离光变基点 >0.02 才写回基点
        val (host2, scheduler2, ctrl2) = fixture(cameraState(active = "Lens24mm", zoom = 2.0f))
        ctrl2.selectPhysicalLens("Lens24mm", lockLens = false)
        assertEquals(emptyList<Pair<String, Boolean>>(), host2.selected)
        assertEquals(listOf(1.0f), host2.zooms)
        scheduler2.advance(280)
        // iPad 原实现在「已在目标镜头」分支提前 return，不调度松手回读校准
        assertEquals(emptyList<Boolean>(), host2.reads)

        // 已在目标镜头且在光变基点 ±0.02 内：不发任何写入
        val (host3, _, ctrl3) = fixture(cameraState(active = "Lens24mm", zoom = 1.01f))
        ctrl3.selectPhysicalLens("Lens24mm", lockLens = false)
        assertEquals(emptyList<Float>(), host3.zooms)
        assertEquals(emptyList<Pair<String, Boolean>>(), host3.selected)
    }

    @Test
    fun postSwitchZoomWriteFailureRetriesSilentlyOnceThenSurfaces() {
        val (host, scheduler, ctrl) = fixture(startMs = 5_000L)
        ctrl.jumpToGlobalZoom(1.2f)
        assertEquals(listOf("Lens24mm" to false), host.selected)
        ctrl.handleActiveCamWriteCompletedSuccess(true)
        scheduler.advance(160) // t=5160 finish + drive → CAM_ZOOM 1.2
        assertEquals(listOf(1.2f), host.zooms)
        assertEquals(ZoomController.STATE_SENDING_ZOOM, ctrl.machineState)

        scheduler.advance(100) // t=5260 仍在 0.65s 窗口内
        val msg1 = host.lastZoomMsgId
        val retried = ctrl.handleZoomWriteCompleted(msg1, false)
        assertTrue("切镜后 0.65s 内首次失败应静默重试", retried)
        assertEquals(ZoomController.STATE_IDLE, ctrl.machineState)
        scheduler.advance(119)
        assertEquals(listOf(1.2f), host.zooms)
        scheduler.advance(1)
        assertEquals("120ms 后重试同一目标", listOf(1.2f, 1.2f), host.zooms)

        val msg2 = host.lastZoomMsgId
        assertTrue(msg1 != msg2)
        val retriedAgain = ctrl.handleZoomWriteCompleted(msg2, false)
        assertFalse("静默重试仅一次，第二次失败必须上抛", retriedAgain)
        assertEquals(ZoomController.STATE_IDLE, ctrl.machineState)
        assertEquals("失败回滚目标到相机实际值", 0.5f, ctrl.userTargetGlobalZoom)
        assertFalse(ctrl.isInteracting)
        assertFalse(ctrl.isSettling)
        assertFalse(ctrl.hasPendingTarget)
        assertTrue("失败触发轻量回读", host.reads.isNotEmpty())
        assertTrue(host.optimisticZooms.isEmpty())

        // 窗口外失败不再重试：新写入在同一时间轴继续可用
        scheduler.advance(700)
        ctrl.jumpToGlobalZoom(1.5f)
        assertEquals(listOf(1.2f, 1.2f, 1.5f), host.zooms)
        val msg3 = host.lastZoomMsgId
        assertFalse(ctrl.handleZoomWriteCompleted(msg3, false))
        assertFalse(ctrl.isSettling)
        assertEquals(0.5f, ctrl.userTargetGlobalZoom)
    }

    @Test
    fun lensSwitchWatchdog650msRestartsPendingSwitch() {
        val (host, scheduler, ctrl) = fixture()
        ctrl.jumpToGlobalZoom(1.0f)
        assertEquals(1, host.selected.size)
        scheduler.advance(649)
        assertEquals(1, host.selected.size)
        assertEquals(ZoomController.STATE_SWITCHING_LENS, ctrl.machineState)
        scheduler.advance(1)
        // 响应丢失：0.65s 看门狗结束切镜；pending 目标仍需切镜 → 再次请求（active 未变）
        assertEquals(2, host.selected.size)
        assertEquals("Lens24mm" to false, host.selected[1])
        assertEquals(ZoomController.STATE_SWITCHING_LENS, ctrl.machineState)
    }

    @Test
    fun activeCamWriteRejectedAbortsSwitchAndReadsState() {
        val (host, scheduler, ctrl) = fixture()
        ctrl.beginZoomInteraction()
        ctrl.updateTargetGlobalZoom(1.0f)
        assertEquals(listOf("Lens24mm" to false), host.selected)
        ctrl.handleActiveCamWriteCompletedSuccess(false)
        assertEquals(ZoomController.STATE_IDLE, ctrl.machineState)
        assertEquals(listOf(false), host.reads)
        assertEquals(emptyList<String>(), host.optimisticActives)
        scheduler.advance(2000)
        assertEquals(emptyList<Float>(), host.zooms)
        assertEquals(1, host.selected.size)
    }

    @Test
    fun lensLockClampsContinuousZoomToActiveLensRange() {
        val (host, _, ctrl) = fixture(cameraState(active = "Lens24mm", zoom = 1.0f))
        ctrl.selectPhysicalLens("Lens24mm", lockLens = true)
        assertTrue(ctrl.isLensLocked)
        assertEquals(1.0f, ctrl.effectiveMinGlobalZoom)
        assertEquals(15.0f, ctrl.effectiveMaxGlobalZoom)

        ctrl.beginZoomInteraction()
        ctrl.updateTargetGlobalZoom(0.6f)
        assertEquals(1.0f, ctrl.userTargetGlobalZoom)
        assertEquals(listOf(1.0f), host.zooms)
        assertEquals(emptyList<Pair<String, Boolean>>(), host.selected)

        // 解除锁定后恢复跨镜头范围；在途写 ACK 后 pending 0.6 触发切镜
        ctrl.enableAutoLensSwitching()
        assertFalse(ctrl.isLensLocked)
        assertEquals(0.5f, ctrl.effectiveMinGlobalZoom)
        assertEquals(15.0f, ctrl.effectiveMaxGlobalZoom)

        ctrl.updateTargetGlobalZoom(0.6f)
        ackLastZoom(host, ctrl, true)
        assertEquals(listOf("Lens13mm" to false), host.selected)
    }

    @Test
    fun frontRearSwitchRemembersLastRearLens() {
        val (host, scheduler, ctrl) = fixture(cameraState(active = "Lens24mm", zoom = 1.0f))
        ctrl.handleCameraPropertyUpdated(PropId.ACTIVE_CAM) // 记录 lastRearCameraId = Lens24mm

        ctrl.switchToFrontCamera(true)
        assertEquals(listOf("LensFront" to false), host.selected)
        ctrl.handleActiveCamWriteCompletedSuccess(true)
        scheduler.advance(160)
        assertEquals(ZoomController.STATE_IDLE, ctrl.machineState)

        ctrl.switchToFrontCamera(false)
        assertEquals("Lens24mm" to false, host.selected.last())
        assertEquals(1.0f, ctrl.userTargetGlobalZoom)

        // 没有记忆时回退后置广角主摄
        val (host2, _, ctrl2) = fixture(cameraState(active = "LensFront", zoom = 1.0f))
        ctrl2.switchToFrontCamera(false)
        assertEquals(listOf("Lens24mm" to false), host2.selected)

        // toggle 从后置切前置
        val (host3, _, ctrl3) = fixture(cameraState(active = "Lens24mm", zoom = 1.0f))
        ctrl3.toggleFrontRearCamera()
        assertEquals(listOf("LensFront" to false), host3.selected)
    }

    @Test
    fun snapshotDerivedValues() {
        val (host, _, ctrl) = fixture()
        ctrl.beginZoomInteraction()
        var snap = ctrl.snapshot()
        assertEquals(ZoomController.STATE_IDLE, snap.machineState)
        assertTrue(snap.isInteracting)
        assertFalse(snap.isLensLocked)
        assertTrue(snap.isTargetAuthoritative)
        assertFalse(snap.isSettling)
        assertFalse(snap.hasPendingTarget)
        assertEquals("Lens13mm", snap.activeCameraId)
        assertFalse(snap.isFrontCamera)
        assertEquals(0.5f, snap.userTargetGlobalZoom)
        assertEquals(0.5f, snap.cameraActualGlobalZoom)
        assertEquals(0.5f, snap.effectiveMinGlobalZoom)
        assertEquals(15.0f, snap.effectiveMaxGlobalZoom)
        assertEquals(1.0f, snap.lensLocalZoomFactor)
        assertEquals(13, snap.equivalentFocalLengthMm)

        ctrl.updateTargetGlobalZoom(1.0f)
        snap = ctrl.snapshot()
        assertEquals(1.0f, snap.userTargetGlobalZoom)
        assertEquals("镜头本地倍率按当前镜头光变基点计算", 2.0f, snap.lensLocalZoomFactor)
        assertEquals(26, snap.equivalentFocalLengthMm)

        // 前置：有效范围仅前置镜头自身
        host.state = cameraState(active = "LensFront", zoom = 1.0f)
        ctrl.resetForDisconnect()
        snap = ctrl.snapshot()
        assertTrue(snap.isFrontCamera)
        assertEquals(1.0f, snap.effectiveMinGlobalZoom)
        assertEquals(1.0f, snap.effectiveMaxGlobalZoom)
        assertEquals(1.0f, snap.lensLocalZoomFactor)
        assertEquals(23, snap.equivalentFocalLengthMm)
        assertFalse(snap.isTargetAuthoritative)
    }

    @Test
    fun propertyUpdatesSyncUserTargetOnlyWhenIdleAndNotInteracting() {
        val (host, scheduler, ctrl) = fixture(cameraState(listOf(lens24, lensAuto), active = "Lens24mm", zoom = 1.0f))
        host.state = host.state.copy(zoomFactor = 1.2f)
        ctrl.handleCameraPropertyUpdated(PropId.CAM_ZOOM)
        assertEquals(1.2f, ctrl.userTargetGlobalZoom)
        assertEquals(1.2f, ctrl.pendingTargetGlobalZoom)

        ctrl.beginZoomInteraction()
        ctrl.updateTargetGlobalZoom(2.0f)
        assertEquals(listOf(2.0f), host.zooms)
        host.state = host.state.copy(zoomFactor = 4.0f)
        ctrl.handleCameraPropertyUpdated(PropId.CAM_ZOOM)
        assertEquals("交互中不被相机回报覆盖", 2.0f, ctrl.userTargetGlobalZoom)
        ctrl.endZoomInteraction(2.0f)

        // 写响应未回来前仍处于 SendingZoom，不覆盖
        host.state = host.state.copy(zoomFactor = 3.0f)
        ctrl.handleCameraPropertyUpdated(PropId.CAM_ZOOM)
        assertEquals(2.0f, ctrl.userTargetGlobalZoom)

        // 首次 ACK：仍有松手 pending 2.0 → 立即补发最终值，仍处于权威态
        ackLastZoom(host, ctrl, true)
        assertEquals(listOf(2.0f, 2.0f), host.zooms)
        assertEquals(ZoomController.STATE_SENDING_ZOOM, ctrl.machineState)
        host.state = host.state.copy(zoomFactor = 3.0f)
        ctrl.handleCameraPropertyUpdated(PropId.CAM_ZOOM)
        assertEquals(2.0f, ctrl.userTargetGlobalZoom)

        // 最终写 ACK → 进入 600ms settle：旧回读 3.0 (误差 1.0 > 0.03) 不覆盖
        ackLastZoom(host, ctrl, true)
        assertTrue(ctrl.isSettling)
        assertTrue(ctrl.isTargetAuthoritative)
        host.state = host.state.copy(zoomFactor = 3.0f)
        ctrl.handleCameraPropertyUpdated(PropId.CAM_ZOOM)
        assertEquals("结算窗口内旧回读不覆盖目标", 2.0f, ctrl.userTargetGlobalZoom)
        assertTrue(ctrl.isSettling)

        // 600ms 超时：以相机当前读回为准
        scheduler.advance(599)
        assertTrue(ctrl.isSettling)
        assertEquals(2.0f, ctrl.userTargetGlobalZoom)
        scheduler.advance(1)
        assertFalse(ctrl.isSettling)
        assertEquals(3.0f, ctrl.userTargetGlobalZoom)
        assertFalse(ctrl.isTargetAuthoritative)

        // settle 退出后回读正常同步
        host.state = host.state.copy(zoomFactor = 3.4f)
        ctrl.handleCameraPropertyUpdated(PropId.CAM_ZOOM)
        assertEquals(3.4f, ctrl.userTargetGlobalZoom)
    }

    @Test
    fun settleConfirmsWithinEpsilonAndIgnoresStaleReadback() {
        val (host, scheduler, ctrl) = fixture(cameraState(listOf(lens24, lensAuto), active = "Lens24mm", zoom = 1.0f))
        ctrl.beginZoomInteraction()
        ctrl.updateTargetGlobalZoom(2.0f)
        ackLastZoom(host, ctrl, true)
        assertTrue(ctrl.isSettling)
        assertEquals(2.0f, ctrl.userTargetGlobalZoom)

        // 结算内旧回读 1.2 → 忽略
        host.state = host.state.copy(zoomFactor = 1.2f)
        ctrl.handleCameraPropertyUpdated(PropId.CAM_ZOOM)
        assertTrue(ctrl.isSettling)
        assertEquals(2.0f, ctrl.userTargetGlobalZoom)
        assertEquals(1.2f, ctrl.cameraActualGlobalZoom)

        // 误差 0.02 ≤ 0.03 → 确认，提前退出并取消 600ms 定时器
        host.state = host.state.copy(zoomFactor = 2.02f)
        ctrl.handleCameraPropertyUpdated(PropId.CAM_ZOOM)
        assertFalse(ctrl.isSettling)
        assertEquals(0L, ctrl.settlementDeadlineMs)
        assertEquals(2.0f, ctrl.userTargetGlobalZoom)
        assertEquals(2.02f, ctrl.cameraActualGlobalZoom)
        val notifyAfterConfirm = host.notifyCount

        // 原定时器到点不得再触发超时覆盖/额外通知
        host.state = host.state.copy(zoomFactor = 2.5f)
        scheduler.advance(700)
        assertEquals(notifyAfterConfirm, host.notifyCount)
        assertEquals(2.0f, ctrl.userTargetGlobalZoom)
    }

    @Test
    fun settleTimeoutExitsAndNotifiesOnceWithoutAnyReadback() {
        val (host, scheduler, ctrl) = fixture(cameraState(listOf(lens24, lensAuto), active = "Lens24mm", zoom = 1.0f))
        ctrl.beginZoomInteraction()
        ctrl.updateTargetGlobalZoom(2.0f)
        ackLastZoom(host, ctrl, true)
        assertTrue(ctrl.isSettling)
        val deadline = ctrl.settlementDeadlineMs
        assertEquals(100_000L + ZOOM_SETTLE_WINDOW_MS, deadline)
        val notifyAtEnter = host.notifyCount

        // 完全无 CAM_ZOOM 回读/校准响应
        scheduler.advance(599)
        assertTrue(ctrl.isSettling)
        assertEquals(notifyAtEnter, host.notifyCount)
        scheduler.advance(1)
        assertFalse("600ms 后必须强制退出 settling", ctrl.isSettling)
        assertEquals(0L, ctrl.settlementDeadlineMs)
        assertEquals("UI 恰通知一次", notifyAtEnter + 1, host.notifyCount)
        assertEquals(cameraActual(host), ctrl.userTargetGlobalZoom)
        // 之后继续推进不再重复通知
        scheduler.advance(5_000)
        assertEquals(notifyAtEnter + 1, host.notifyCount)
    }

    private fun cameraActual(host: FakeZoomHost): Float {
        val z = host.state.zoomFactor
        return if (z > 0f) z else 1f
    }

    @Test
    fun staleAckWithWrongMsgIdIsIgnored() {
        val (host, scheduler, ctrl) = fixture(cameraState(listOf(lens24, lensAuto), active = "Lens24mm", zoom = 1.0f))
        ctrl.beginZoomInteraction()
        ctrl.updateTargetGlobalZoom(2.0f)
        val msgId = host.lastZoomMsgId
        assertFalse(ctrl.handleZoomWriteCompleted(msgId - 1, true))
        assertEquals(ZoomController.STATE_SENDING_ZOOM, ctrl.machineState)
        assertFalse(ctrl.isSettling)
        scheduler.advance(10)
        // 正确 msgId 到达 → 进入 settle
        assertFalse(ctrl.handleZoomWriteCompleted(msgId, true))
        assertTrue(ctrl.isSettling)
    }

    @Test
    fun zoomWriteTimeout500msRollsBackAndReadsState() {
        val (host, scheduler, ctrl) = fixture(cameraState(listOf(lens24, lensAuto), active = "Lens24mm", zoom = 1.0f))
        ctrl.beginZoomInteraction()
        ctrl.updateTargetGlobalZoom(2.0f)
        assertEquals(ZoomController.STATE_SENDING_ZOOM, ctrl.machineState)
        scheduler.advance(499)
        assertEquals(ZoomController.STATE_SENDING_ZOOM, ctrl.machineState)
        assertTrue(host.reads.isEmpty())
        scheduler.advance(1) // 500ms 写超时
        assertEquals(ZoomController.STATE_IDLE, ctrl.machineState)
        assertFalse(ctrl.hasPendingTarget)
        assertFalse(ctrl.isSettling)
        assertEquals(1.0f, ctrl.userTargetGlobalZoom)
        assertEquals(listOf(false), host.reads)
    }

    @Test
    fun sendFailureDoesNotEnterSendingZoomAndRollsBackOrKeepsUserTargetWhileInteracting() {
        val (host, _, ctrl) = fixture(cameraState(listOf(lens24, lensAuto), active = "Lens24mm", zoom = 1.0f))
        host.sendZoomResult = false
        ctrl.beginZoomInteraction()
        ctrl.updateTargetGlobalZoom(2.0f)
        assertTrue(host.zooms.isEmpty())
        assertEquals(ZoomController.STATE_IDLE, ctrl.machineState)
        assertFalse("发送失败不保留 pending", ctrl.hasPendingTarget)
        assertEquals("交互中保留用户目标", 2.0f, ctrl.userTargetGlobalZoom)
        assertEquals("pending 回滚到 cameraActual", 1.0f, ctrl.pendingTargetGlobalZoom)
        assertEquals(listOf(false), host.reads)

        // 松手时发送仍失败：非交互 → 用户目标也回滚到 cameraActual
        ctrl.endZoomInteraction(2.5f)
        assertFalse(ctrl.isInteracting)
        assertEquals(1.0f, ctrl.userTargetGlobalZoom)
        assertTrue(ctrl.snapshot().isTargetAuthoritative.not())
        assertEquals(2, host.reads.size)

        // DC 关闭：不发送任何写
        val (host2, _, ctrl2) = fixture(cameraState(listOf(lens24, lensAuto), active = "Lens24mm", zoom = 1.0f))
        host2.connected = false
        ctrl2.beginZoomInteraction()
        ctrl2.updateTargetGlobalZoom(2.0f)
        assertTrue(host2.zooms.isEmpty())
        assertTrue(ctrl2.hasPendingTarget)
        assertEquals(ZoomController.STATE_IDLE, ctrl2.machineState)
    }

    @Test
    fun beginInteractionCancelsSettleTimerAndResetForDisconnectClearsAll() {
        val (host, scheduler, ctrl) = fixture(cameraState(listOf(lens24, lensAuto), active = "Lens24mm", zoom = 1.0f))
        ctrl.beginZoomInteraction()
        ctrl.updateTargetGlobalZoom(2.0f)
        ackLastZoom(host, ctrl, true)
        assertTrue(ctrl.isSettling)

        // 新手势取消 settle 定时器
        ctrl.beginZoomInteraction()
        assertFalse(ctrl.isSettling)
        assertEquals(0L, ctrl.settlementDeadlineMs)
        assertEquals(1.0f, ctrl.userTargetGlobalZoom) // begin 时记录 cameraActual
        scheduler.advance(1000)
        assertFalse(ctrl.isSettling)

        // 再次进入 settle 后 resetForDisconnect（end 为最终目标，绕过节流立即发送）
        ctrl.endZoomInteraction(2.0f)
        assertEquals(listOf(2.0f, 2.0f), host.zooms)
        ackLastZoom(host, ctrl, true)
        assertTrue(ctrl.isSettling)
        val notifyBefore = host.notifyCount
        ctrl.resetForDisconnect()
        assertFalse(ctrl.isSettling)
        assertFalse(ctrl.isInteracting)
        assertFalse(ctrl.hasPendingTarget)
        assertEquals(0L, ctrl.settlementDeadlineMs)
        assertEquals(ZoomController.STATE_IDLE, ctrl.machineState)
        scheduler.advance(5_000)
        assertEquals("reset 后旧 settle 定时器不得触发通知", notifyBefore + 1, host.notifyCount)
    }

    @Test
    fun tapDownUpWithoutMovementEndsInteractionAndCommitsExactlyOnce() {
        val (host, scheduler, ctrl) = fixture(cameraState(listOf(lens24, lensAuto), active = "Lens24mm", zoom = 1.0f))
        // ACTION_DOWN → begin；ACTION_UP 无移动 → end 当前值
        ctrl.beginZoomInteraction()
        ctrl.endZoomInteraction(1.0f)
        assertFalse(ctrl.isInteracting)
        assertEquals("松手必发最终 CAM_ZOOM（即使无移动）恰一次", listOf(1.0f), host.zooms)
        assertFalse(ctrl.hasPendingTarget)

        // ACK → 进入 settle；280ms 校准回读照常调度
        ackLastZoom(host, ctrl, true)
        assertTrue(ctrl.isSettling)
        scheduler.advance(279)
        assertTrue(host.reads.isEmpty())
        scheduler.advance(1)
        assertEquals(listOf(false), host.reads)

        // 再次 begin/end 同一值仍各提交一次（幂等语义由 UI 层保证，控制器不吞掉最终值）
        ctrl.beginZoomInteraction()
        ctrl.endZoomInteraction(1.0f)
        assertEquals(listOf(1.0f, 1.0f), host.zooms)
    }

    @Test
    fun lensSwitchFinishEntersSettleAtBaseWithoutOptimisticZoomAndProtectsOldReadback() {
        val (host, scheduler, ctrl) = fixture(cameraState(active = "Lens13mm", zoom = 0.5f))
        ctrl.jumpToGlobalZoom(1.0f)
        ctrl.handleActiveCamWriteCompletedSuccess(true)
        scheduler.advance(160)
        assertTrue(ctrl.isSettling)
        assertTrue(host.optimisticZooms.isEmpty())
        assertEquals("旧镜头缩放值尚未被乐观覆盖", 0.5f, host.state.zoomFactor)
        assertTrue(host.zooms.isEmpty())
        assertEquals(1.0f, ctrl.userTargetGlobalZoom)

        // settle 内旧值 0.5 回读不覆盖目标
        host.state = host.state.copy(zoomFactor = 0.5f)
        ctrl.handleCameraPropertyUpdated(PropId.CAM_ZOOM)
        assertEquals(1.0f, ctrl.userTargetGlobalZoom)
        assertTrue(ctrl.isSettling)

        // 相机回读 1.02 在 0.03 内 → 确认
        host.state = host.state.copy(zoomFactor = 1.02f)
        ctrl.handleCameraPropertyUpdated(PropId.CAM_ZOOM)
        assertFalse(ctrl.isSettling)
        assertEquals(1.0f, ctrl.userTargetGlobalZoom)
        assertEquals(1.02f, ctrl.cameraActualGlobalZoom)
    }

    @Test
    fun writeFailureDuringInteractionRollsBackAndReadsState() {
        val (host, _, ctrl) = fixture(cameraState(listOf(lens24, lensAuto), active = "Lens24mm", zoom = 1.0f))
        ctrl.beginZoomInteraction()
        ctrl.updateTargetGlobalZoom(2.0f)
        val retried = ctrl.handleZoomWriteCompleted(host.lastZoomMsgId, false)
        assertFalse("非切镜窗口失败不静默重试", retried)
        assertFalse(ctrl.isSettling)
        assertFalse(ctrl.hasPendingTarget)
        assertEquals(1.0f, ctrl.userTargetGlobalZoom)
        assertEquals(ZoomController.STATE_IDLE, ctrl.machineState)
        assertEquals(listOf(false), host.reads)
    }

    // =========================================================================
    // Xiaomi Blackmagic Camera 3.3.2 镜头/原生 CAM_ZOOM 语义（P1-13/P1-6 真机修复回归）
    // =========================================================================

    @Test
    fun xiaomiLensMetadataMapsMainWideAndGlobalZoomRange() {
        val l15 = lens("Lens15mm", 1, 15, 0.6f, 1.0f, 10.0f)
        val l25 = lens("Lens25mm", 5, 25, 1.0f, 1.0f, 10.0f)
        val l49 = lens("Lens49mm", 3, 49, 2.0f, 1.0f, 10.0f)
        val auto = lens("LensAuto", 2, 25, 1.0f, 0.6f, 10.0f)
        val front = lens("LensFront26mm", 4, 26, 1.0f, 1.0f, 10.0f)
        val iphoneUltra = lens("Lens13mm", 1, 13, 0.5f, 0.5f, 15.0f)

        // lens_type=5（Lens25mm）是广角主摄，不是超广角（右轨徽标不再误显“超广”）
        assertEquals(CameraLensKind.ULTRA_WIDE, l15.lensKind)
        assertEquals(CameraLensKind.WIDE_MAIN, l25.lensKind)
        assertEquals(CameraLensKind.TELEPHOTO, l49.lensKind)
        assertEquals(CameraLensKind.AUTO, auto.lensKind)
        assertEquals(CameraLensKind.FRONT, front.lensKind)
        assertEquals(CameraLensKind.ULTRA_WIDE, iphoneUltra.lensKind)

        // 全局倍率范围：Xiaomi 镜头本地 1..10 × optical；iPhone 已是全局 0.5..15
        assertEquals(0.6f, l15.minZoomFactor, 1e-4f)
        assertEquals(6.0f, l15.maxZoomFactor, 1e-4f)
        assertEquals(1.0f, l25.minZoomFactor, 1e-4f)
        assertEquals(10.0f, l25.maxZoomFactor, 1e-4f)
        assertEquals(2.0f, l49.minZoomFactor, 1e-4f)
        assertEquals(20.0f, l49.maxZoomFactor, 1e-4f)
        assertEquals(0.6f, auto.minZoomFactor, 1e-4f)
        assertEquals(10.0f, auto.maxZoomFactor, 1e-4f)
        assertEquals(0.5f, iphoneUltra.minZoomFactor, 1e-4f)
        assertEquals(15.0f, iphoneUltra.maxZoomFactor, 1e-4f)
        assertEquals(0.6f, l15.cameraToGlobalZoom(1.0f), 1e-4f)
        assertEquals(2.0f, l15.globalToCameraZoom(1.2f), 1e-4f)
        assertEquals(0.5f, iphoneUltra.cameraToGlobalZoom(0.5f), 1e-4f)
        assertEquals(0.55f, iphoneUltra.globalToCameraZoom(0.55f), 1e-4f)
    }

    @Test
    fun xiaomiJumpToUltraWideReaches060AndDragBackTo120SwitchesToMain() {
        val l15 = lens("Lens15mm", 1, 15, 0.6f, 1.0f, 10.0f)
        val l25 = lens("Lens25mm", 5, 25, 1.0f, 1.0f, 10.0f)
        val l49 = lens("Lens49mm", 3, 49, 2.0f, 1.0f, 10.0f)
        val auto = lens("LensAuto", 2, 25, 1.0f, 0.6f, 10.0f)
        val front = lens("LensFront26mm", 4, 26, 1.0f, 1.0f, 10.0f)
        val (host, scheduler, ctrl) = fixture(
            cameraState(listOf(l15, l25, l49, auto, front), active = "Lens25mm", zoom = 1.0f)
        )
        assertEquals(0.6f, ctrl.effectiveMinGlobalZoom, 1e-4f)
        assertEquals(20.0f, ctrl.effectiveMaxGlobalZoom, 1e-4f)

        // 点 0.6x 快捷档：真切到 Lens15mm，不发送 0.6 的 CAM_ZOOM（相机本地最小 1.0），进入 settle 等回读
        ctrl.jumpToGlobalZoom(0.6f)
        assertEquals(listOf("Lens15mm" to false), host.selected)
        assertEquals(0.6f, ctrl.userTargetGlobalZoom, 1e-4f)
        assertTrue(host.zooms.isEmpty())
        ctrl.handleActiveCamWriteCompletedSuccess(true)
        scheduler.advance(160)
        assertEquals(ZoomController.STATE_IDLE, ctrl.machineState)
        assertTrue(ctrl.isSettling)
        assertTrue("基点切镜不得发 CAM_ZOOM", host.zooms.isEmpty())

        // 相机回读（reducer 已按 Lens15mm 换算为全局 0.6）确认 settle
        host.state = host.state.copy(zoomFactor = 0.6f)
        ctrl.handleCameraPropertyUpdated(PropId.CAM_ZOOM)
        assertFalse(ctrl.isSettling)
        assertEquals(0.6f, ctrl.cameraActualGlobalZoom, 1e-4f)
        assertEquals(0.6f, ctrl.userTargetGlobalZoom, 1e-4f)

        // 继续向下拖不再低于 0.6（全局下限）；同镜写 0.6 被相机 ACK 后进入 settle
        ctrl.beginZoomInteraction()
        ctrl.updateTargetGlobalZoom(0.5f)
        assertEquals(0.6f, ctrl.userTargetGlobalZoom, 1e-4f)
        assertEquals(0.6f, host.lastZoomValue, 1e-4f)
        ctrl.handleZoomWriteCompleted(host.lastZoomMsgId, true)

        // 向上拖到 1.2x：跨镜切回 Lens25mm，切镜完成后发送全局 1.2（引擎写入时换算为相机本地 1.2）
        ctrl.updateTargetGlobalZoom(1.2f)
        ctrl.endZoomInteraction(1.2f)
        assertEquals("Lens25mm", host.selected.last().first)
        ctrl.handleActiveCamWriteCompletedSuccess(true)
        scheduler.advance(160)
        assertEquals(1.2f, host.lastZoomValue, 1e-4f)
        ctrl.handleZoomWriteCompleted(host.lastZoomMsgId, true)
        assertTrue(ctrl.isSettling)
        host.state = host.state.copy(zoomFactor = 1.2f)
        ctrl.handleCameraPropertyUpdated(PropId.CAM_ZOOM)
        assertFalse(ctrl.isSettling)
        assertEquals(1.2f, ctrl.userTargetGlobalZoom, 1e-4f)
    }

    @Test
    fun disconnectedHostIgnoresCommands() {
        val host = FakeZoomHost(cameraState())
        host.connected = false
        val scheduler = ManualScheduler()
        val ctrl = ZoomController(host, scheduler)
        ctrl.jumpToGlobalZoom(2.0f)
        ctrl.selectPhysicalLens("Lens24mm", lockLens = true)
        ctrl.switchToFrontCamera(true)
        assertTrue(host.zooms.isEmpty())
        assertTrue(host.selected.isEmpty())
        assertEquals(ZoomController.STATE_IDLE, ctrl.machineState)
        // enableAutoLensSwitching 不受连接状态限制
        ctrl.enableAutoLensSwitching()
        assertFalse(ctrl.isLensLocked)
    }
}
