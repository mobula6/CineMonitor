package com.dsh.cinemonitor.app

import com.dsh.cinemonitor.protocol.CameraDiscovery
import com.dsh.cinemonitor.protocol.DiscoveredCamera
import com.dsh.cinemonitor.settings.LastCamera
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SessionController 连接目标与凭据策略的纯 JVM 回归测试（不依赖 Android 运行时）。
 */
class SessionControllerTest {

    private fun discovered(
        serviceName: String,
        host: String,
        port: Int,
        displayName: String = serviceName,
        modelName: String? = null,
        slateName: String? = null,
    ): DiscoveredCamera = DiscoveredCamera(
        cameraKey = CameraDiscovery.normalizedCameraKey(serviceName),
        serviceName = serviceName,
        displayName = displayName,
        modelName = modelName,
        slateName = slateName,
        host = host,
        port = port,
        isManual = false,
    )

    @Test
    fun rejectSameNameWhenServiceIdentityChanges() {
        val other = discovered("new-id", "192.0.2.6", 45678, "Camera")
        val last = LastCamera("192.0.2.6", 2222, "Camera", null)
        assertNull(SessionConnectPolicy.targetForAutoConnect(last, false, "old-id", listOf(other)))
        assertNull(SessionConnectPolicy.targetForAutoConnect(last, false, null,
            listOf(other.copy(host = "192.0.2.7"))))
    }

    @Test
    fun hideCredentialsInCameraSlate() {
        assertTrue(com.dsh.cinemonitor.protocol.sensitiveSlate.containsMatchIn("PIN 123456"))
        assertTrue(com.dsh.cinemonitor.protocol.sensitiveSlate.containsMatchIn("密码为123456"))
        assertFalse(com.dsh.cinemonitor.protocol.sensitiveSlate.containsMatchIn("场记 123456"))
    }

    @Test
    fun offlineDiscoveredLastCameraDoesNotAutoConnectOrBlockNewCamera() {
        val last = LastCamera("192.0.2.6", 2222, "Blackmagic Camera", "TestCamera")
        val newCamera = discovered(
            serviceName = "Camera B",
            host = "192.0.2.20",
            port = 41000,
            displayName = "Camera B",
        )

        assertNull(
            "上次发现来源相机离线时不得自动连接",
            SessionConnectPolicy.targetForAutoConnect(
                last = last,
                manualRecord = false,
                savedKey = "blackmagic camera",
                cameras = emptyList(),
            ),
        )
        assertNull(
            "不能因列表中只有另一台相机就误自动连接",
            SessionConnectPolicy.targetForAutoConnect(
                last = last,
                manualRecord = false,
                savedKey = "blackmagic camera",
                cameras = listOf(newCamera),
            ),
        )
    }

    @Test
    fun discoveredLastCameraAutoConnectUsesLatestSameCameraSrvEndpoint() {
        val last = LastCamera("192.0.2.6", 2222, "Blackmagic Camera", "TestCamera")
        val sameCamera = discovered(
            serviceName = "Blackmagic Camera (2)",
            host = "192.0.2.7",
            port = 46821,
            displayName = "Blackmagic Camera",
            modelName = "TestCamera",
        )
        val otherCamera = discovered(
            serviceName = "Camera B",
            host = "192.0.2.20",
            port = 41000,
            displayName = "Camera B",
        )

        val target = SessionConnectPolicy.targetForAutoConnect(
            last = last,
            manualRecord = false,
            savedKey = "blackmagic camera",
            cameras = listOf(otherCamera, sameCamera),
        )
        assertNotNull("同一台已发现相机应允许自动连接", target)
        assertEquals("192.0.2.7", target!!.host)
        assertEquals("必须使用最新 SRV 端口", 46821, target.port)
        assertEquals("blackmagic camera", target.cameraKey)
        assertFalse(target.manual)
    }

    @Test
    fun explicitManualRecordAutoConnectsOfflineWithPreservedEndpoint() {
        val savedKey = "manual-192.0.2.9:2222"
        assertTrue(SessionConnectPolicy.isExplicitManualRecord(false, savedKey))
        assertTrue(SessionConnectPolicy.isExplicitManualRecord(true, null))

        val last = LastCamera("192.0.2.9", 2222, "Manual Camera", null)
        val target = SessionConnectPolicy.targetForAutoConnect(
            last = last,
            manualRecord = true,
            savedKey = savedKey,
            cameras = emptyList(),
        )
        assertNotNull("明确手动记录离线时仍允许自动连接", target)
        assertEquals("192.0.2.9", target!!.host)
        assertEquals(2222, target.port)
        assertTrue(target.manual)
        assertEquals(savedKey, target.cameraKey)
    }

    @Test
    fun connectManualRetryRefreshesLatestDiscoveredPortAndHost() {
        val previous = SessionTarget(
            host = "192.0.2.6",
            port = 42139,
            deviceName = "Blackmagic Camera",
            modelName = "TestCamera",
            manual = false,
            cameraKey = "blackmagic camera",
        )
        val updatedSameHost = discovered(
            serviceName = "Blackmagic Camera (2)",
            host = "192.0.2.6",
            port = 50321,
            displayName = "Blackmagic Camera",
            modelName = "TestCamera",
        )

        val sameHostRetry = SessionConnectPolicy.targetForManualConnect(
            host = "192.0.2.6",
            port = 42139,
            deviceName = "Blackmagic Camera",
            previous = previous,
            cameras = listOf(updatedSameHost),
        )
        assertEquals(50321, sameHostRetry.port)
        assertEquals("blackmagic camera", sameHostRetry.cameraKey)
        assertFalse(sameHostRetry.manual)

        val movedHost = discovered(
            serviceName = "Blackmagic Camera (2)",
            host = "192.0.2.7",
            port = 50321,
            displayName = "Blackmagic Camera",
            modelName = "TestCamera",
        )
        val movedRetry = SessionConnectPolicy.targetForManualConnect(
            host = "192.0.2.6",
            port = 42139,
            deviceName = "Blackmagic Camera",
            previous = previous,
            cameras = listOf(movedHost),
        )
        assertEquals("192.0.2.7", movedRetry.host)
        assertEquals(50321, movedRetry.port)
        assertFalse(movedRetry.manual)
    }

    @Test
    fun explicitManualConnectKeepsTypedEndpointEvenWhenDiscoveryHasHighPort() {
        val discoveredCamera = discovered(
            serviceName = "Blackmagic Camera",
            host = "192.0.2.6",
            port = 50321,
            displayName = "Blackmagic Camera",
        )
        val previousDiscovered = SessionTarget(
            host = "192.0.2.6",
            port = 42139,
            deviceName = "Blackmagic Camera",
            modelName = null,
            manual = false,
            cameraKey = "blackmagic camera",
        )
        val typedManual = SessionConnectPolicy.targetForManualConnect(
            host = "192.0.2.6",
            port = 2222,
            deviceName = "192.0.2.6",
            previous = previousDiscovered,
            cameras = listOf(discoveredCamera),
        )
        assertTrue("手动输入必须保持 manual 语义", typedManual.manual)
        assertEquals("手动输入端口不得被 SRV 高端口覆盖", 2222, typedManual.port)
        assertEquals("192.0.2.6", typedManual.host)

        val previousManual = SessionTarget(
            host = "192.0.2.6",
            port = 2222,
            deviceName = "192.0.2.6",
            modelName = null,
            manual = true,
            cameraKey = "manual-192.0.2.6:2222",
        )
        val manualRetry = SessionConnectPolicy.targetForManualConnect(
            host = "192.0.2.6",
            port = 2222,
            deviceName = "192.0.2.6",
            previous = previousManual,
            cameras = listOf(discoveredCamera),
        )
        assertTrue(manualRetry.manual)
        assertEquals(2222, manualRetry.port)
    }

    @Test
    fun discoveredMatchExcludesManualEntriesAndRejectsReusedHostByOtherName() {
        val manualOnly = DiscoveredCamera.manual("192.0.2.6", 50000, "Blackmagic Camera")
        val last = LastCamera("192.0.2.6", 2222, "Blackmagic Camera", null)
        assertNull(
            "发现来源自动连接不得用同 host 的手动列表条目替代",
            SessionConnectPolicy.targetForAutoConnect(
                last = last,
                manualRecord = false,
                savedKey = "blackmagic camera",
                cameras = listOf(manualOnly),
            ),
        )

        val differentCameraAtOldIp = discovered(
            serviceName = "Other Camera",
            host = "192.0.2.6",
            port = 40404,
            displayName = "Other Camera",
        )
        assertNull(
            "旧 IP 已被另一台命名不同的相机占用时不得误匹配",
            SessionConnectPolicy.matchDiscoveredTarget(
                host = "192.0.2.6",
                cameraKey = null,
                deviceName = "Blackmagic Camera",
                cameras = listOf(differentCameraAtOldIp),
                includeManual = false,
            ),
        )
    }

    @Test
    fun refreshDiscoveredTargetOnlyUpdatesSameCamera() {
        val previous = SessionTarget(
            host = "192.0.2.6",
            port = 42139,
            deviceName = "Blackmagic Camera",
            modelName = "TestCamera",
            manual = false,
            cameraKey = "blackmagic camera",
        )
        val other = discovered(
            serviceName = "Camera B",
            host = "192.0.2.20",
            port = 41000,
            displayName = "Camera B",
        )
        assertEquals(
            "其他相机上线不得改写当前目标",
            previous,
            SessionConnectPolicy.refreshDiscoveredTarget(previous, listOf(other)),
        )

        val refreshed = discovered(
            serviceName = "Blackmagic Camera (2)",
            host = "192.0.2.6",
            port = 51000,
            displayName = "Blackmagic Camera",
            modelName = "TestCamera",
        )
        val updated = SessionConnectPolicy.refreshDiscoveredTarget(previous, listOf(other, refreshed))
        assertEquals(51000, updated.port)
        assertEquals("blackmagic camera", updated.cameraKey)
    }

    @Test
    fun pinCredentialPolicyDefersSaveAndPreservesOldPinOnFailedNewPin() {
        assertEquals(
            "用户新输入 PIN 优先用于本次认证",
            "new-wrong-pin",
            SessionCredentialPolicy.resolvePin("new-wrong-pin", "old-good-pin"),
        )
        assertTrue(
            "新 PIN 仅在认证成功后才允许落盘",
            SessionCredentialPolicy.shouldPersistAfterAuth(true, "new-wrong-pin"),
        )
        assertFalse(
            "未输入新 PIN、复用已存 PIN 时无需重复写盘",
            SessionCredentialPolicy.shouldPersistAfterAuth(true, null),
        )
        assertFalse(
            "新输入的错误 PIN 失败不得删除旧的有效已存 PIN",
            SessionCredentialPolicy.shouldDeleteStoredOnAuthFailure("old-good-pin", "new-wrong-pin"),
        )
        assertTrue(
            "认证失败且尝试值正是已存 PIN 时才清除错误凭据",
            SessionCredentialPolicy.shouldDeleteStoredOnAuthFailure("same-pin", "same-pin"),
        )
        assertFalse(
            SessionCredentialPolicy.shouldDeleteStoredOnAuthFailure(null, "new-wrong-pin"),
        )
    }
}
