package com.dsh.cinemonitor.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ZoomControllerTest {

    private class FakeZoomHost(initial: CameraState) : ZoomHost {
        var state = initial
        var connected = true
        val selected = ArrayList<Pair<String, Boolean>>()
        val zooms = ArrayList<Float>()
        val reads = ArrayList<Boolean>()
        val optimisticActives = ArrayList<String>()
        val optimisticZooms = ArrayList<Float>()
        var notifyCount = 0

        override fun currentCameraState(): CameraState = state
        override fun isDataChannelOpen(): Boolean = connected
        override fun zoomSendSelectCamera(cameraId: String, isAuto: Boolean) {
            selected.add(cameraId to isAuto)
        }

        override fun zoomSendZoomFactor(globalZoom: Float) {
            zooms.add(globalZoom)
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

    @Test
    fun bidirectionalSwitchToLongerLensSkipsZoomWriteAtOpticalBase() {
        val (host, scheduler, ctrl) = fixture()
        ctrl.jumpToGlobalZoom(1.0f)

        assertEquals(listOf("Lens24mm" to false), host.selected)
        assertEquals(emptyList<Float>(), host.zooms)
        assertEquals(ZoomController.STATE_SWITCHING_LENS, ctrl.machineState)
        assertEquals("Lens13mm", ctrl.snapshot().activeCameraId)

        // ACTIVE_CAM 写成功 → 乐观更新 activeCameraId → 160ms settle
        ctrl.handleActiveCamWriteCompletedSuccess(true)
        assertEquals(listOf("Lens24mm"), host.optimisticActives)
        assertEquals("Lens24mm", host.state.activeCameraId)

        scheduler.advance(159)
        assertEquals(ZoomController.STATE_SWITCHING_LENS, ctrl.machineState)
        scheduler.advance(1)
        assertEquals(ZoomController.STATE_IDLE, ctrl.machineState)
        // pending 1.0 等于 24mm 光变基点 1.0 → 跳过 CAM_ZOOM 写，仅乐观更新
        assertEquals(emptyList<Float>(), host.zooms)
        assertEquals(listOf(1.0f), host.optimisticZooms)
        assertEquals(1.0f, host.state.zoomFactor)
        val snap = ctrl.snapshot()
        assertEquals(1.0f, snap.userTargetGlobalZoom)
        assertEquals(1.0f, snap.cameraActualGlobalZoom)
        assertEquals(0, snap.machineState)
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

        ctrl.handleActiveCamWriteCompletedSuccess(true)
        scheduler.advance(159)
        assertEquals("settle 未到期不得发 CAM_ZOOM", emptyList<Float>(), host.zooms)
        scheduler.advance(1)
        // settle 后应用最新 pending 2.0（latest-target-wins）
        assertEquals(listOf(2.0f), host.zooms)
        assertEquals(ZoomController.STATE_SENDING_ZOOM, ctrl.machineState)
        assertEquals(2.0f, ctrl.userTargetGlobalZoom)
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
        val (host, scheduler, ctrl) = fixture(
            cameraState(listOf(lens13, lens24Hyst, lensFront, lensAuto), active = "Lens24mm", zoom = 1.0f)
        )
        ctrl.beginZoomInteraction()
        // 0.98 落在当前镜头范围且未越过 0.03x 迟滞 → 不切镜，直接写同镜头 CAM_ZOOM
        ctrl.updateTargetGlobalZoom(0.98f)
        assertEquals(emptyList<Pair<String, Boolean>>(), host.selected)
        assertEquals(listOf(0.98f), host.zooms)

        // 0.96 < 1.0 - 0.03 → 需要向下切换；跨镜头切换先于 36ms 节流判定（对齐 C 367-396 行）
        ctrl.updateTargetGlobalZoom(0.96f)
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
        ctrl.updateTargetGlobalZoom(2.2f) // 节流 36ms
        scheduler.advance(10)
        ctrl.updateTargetGlobalZoom(2.4f) // 覆盖未触发的节流定时器
        scheduler.advance(25)
        assertEquals("节流未到期不得发送", listOf(2.0f), host.zooms)
        scheduler.advance(1)
        assertEquals(listOf(2.0f, 2.4f), host.zooms)

        ctrl.endZoomInteraction(2.5f)
        assertEquals("松手立即提交最终目标", listOf(2.0f, 2.4f, 2.5f), host.zooms)
        assertFalse(ctrl.isInteracting)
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
        val retried = ctrl.handleZoomWriteCompletedSuccess(false)
        assertTrue("切镜后 0.65s 内首次失败应静默重试", retried)
        assertEquals(ZoomController.STATE_IDLE, ctrl.machineState)
        scheduler.advance(119)
        assertEquals(listOf(1.2f), host.zooms)
        scheduler.advance(1)
        assertEquals("120ms 后重试同一目标", listOf(1.2f, 1.2f), host.zooms)

        val retriedAgain = ctrl.handleZoomWriteCompletedSuccess(false)
        assertFalse("静默重试仅一次，第二次失败必须上抛", retriedAgain)
        assertEquals(ZoomController.STATE_IDLE, ctrl.machineState)

        // 成功会重置重试计数；窗口外失败不再重试
        assertFalse(ctrl.handleZoomWriteCompletedSuccess(true))
        scheduler.advance(700)
        ctrl.jumpToGlobalZoom(1.5f)
        assertEquals(listOf(1.2f, 1.2f, 1.5f), host.zooms)
        assertFalse(ctrl.handleZoomWriteCompletedSuccess(false))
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
        val (host, scheduler, ctrl) = fixture(cameraState(active = "Lens24mm", zoom = 1.0f))
        ctrl.selectPhysicalLens("Lens24mm", lockLens = true)
        assertTrue(ctrl.isLensLocked)
        assertEquals(1.0f, ctrl.effectiveMinGlobalZoom)
        assertEquals(15.0f, ctrl.effectiveMaxGlobalZoom)

        ctrl.beginZoomInteraction()
        ctrl.updateTargetGlobalZoom(0.6f)
        assertEquals(1.0f, ctrl.userTargetGlobalZoom)
        assertEquals(listOf(1.0f), host.zooms)
        assertEquals(emptyList<Pair<String, Boolean>>(), host.selected)

        // 解除锁定后恢复跨镜头范围
        ctrl.enableAutoLensSwitching()
        assertFalse(ctrl.isLensLocked)
        assertEquals(0.5f, ctrl.effectiveMinGlobalZoom)
        assertEquals(15.0f, ctrl.effectiveMaxGlobalZoom)

        ctrl.updateTargetGlobalZoom(0.6f)
        scheduler.advance(36)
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
    }

    @Test
    fun propertyUpdatesSyncUserTargetOnlyWhenIdleAndNotInteracting() {
        val (host, _, ctrl) = fixture(cameraState(listOf(lens24, lensAuto), active = "Lens24mm", zoom = 1.0f))
        host.state = host.state.copy(zoomFactor = 1.2f)
        ctrl.handleCameraPropertyUpdated(PropId.CAM_ZOOM)
        assertEquals(1.2f, ctrl.userTargetGlobalZoom)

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
        ctrl.handleZoomWriteCompletedSuccess(true)
        host.state = host.state.copy(zoomFactor = 3.0f)
        ctrl.handleCameraPropertyUpdated(PropId.CAM_ZOOM)
        assertEquals(3.0f, ctrl.userTargetGlobalZoom)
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
