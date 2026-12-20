package com.dsh.cinemonitor.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NsdCameraDiscoveryTest {

    private val serviceType = "_bmd-cam-control._tcp.local"

    private fun discovered(
        serviceName: String,
        host: String = "192.0.2.6",
        port: Int = 42139,
        displayName: String = serviceName,
    ): DiscoveredCamera = DiscoveredCamera(
        cameraKey = CameraDiscovery.normalizedCameraKey(serviceName),
        serviceName = serviceName,
        displayName = displayName,
        host = host,
        port = port,
        isManual = false,
    )

    private fun response(vararg records: MdnsPacket.Record): MdnsPacket.Message =
        MdnsPacket.Message(id = 0, flags = 0x8400, records = records.toList())

    private fun ptr(
        target: String,
        ttl: Long = 120,
        cacheFlush: Boolean = false,
    ): MdnsPacket.Record = MdnsPacket.Record(
        name = serviceType,
        type = MdnsPacket.TYPE_PTR,
        recordClass = MdnsPacket.CLASS_IN,
        ttl = ttl,
        targetName = target,
        cacheFlush = cacheFlush,
    )

    private fun srv(
        instance: String,
        port: Int,
        host: String = "camera-1.local",
        ttl: Long = 120,
        cacheFlush: Boolean = true,
    ): MdnsPacket.Record = MdnsPacket.Record(
        name = "$instance.$serviceType",
        type = MdnsPacket.TYPE_SRV,
        recordClass = MdnsPacket.CLASS_IN,
        ttl = ttl,
        targetName = host,
        srvPort = port,
        cacheFlush = cacheFlush,
    )

    private fun txt(
        instance: String,
        entries: List<String>,
        ttl: Long = 120,
        cacheFlush: Boolean = true,
    ): MdnsPacket.Record = MdnsPacket.Record(
        name = "$instance.$serviceType",
        type = MdnsPacket.TYPE_TXT,
        recordClass = MdnsPacket.CLASS_IN,
        ttl = ttl,
        txtEntries = entries,
        cacheFlush = cacheFlush,
    )

    private fun a(
        host: String,
        ipv4: String,
        ttl: Long = 120,
        cacheFlush: Boolean = true,
    ): MdnsPacket.Record = MdnsPacket.Record(
        name = "$host.local",
        type = MdnsPacket.TYPE_A,
        recordClass = MdnsPacket.CLASS_IN,
        ttl = ttl,
        ipv4 = ipv4,
        cacheFlush = cacheFlush,
    )

    @Test
    fun registryDoesNotLetOldAliasOrLateCallbackOverwriteNewHighPort() {
        val registry = CameraDiscoveryRegistry()
        val old = discovered("UUID", port = 2222)
        val fresh = discovered("UUID (2)", port = 42139)

        assertTrue(registry.putDiscovered(old, "nsd:uuid", order = 1, expiresAtMs = null))
        assertTrue(registry.putDiscovered(fresh, "nsd:uuid (2)", order = 2, expiresAtMs = null))
        assertEquals(listOf(fresh), registry.cameras())

        // 原实例的迟到回调（低顺序）不得覆盖新实例
        assertFalse(registry.putDiscovered(old, "nsd:uuid", order = 1, expiresAtMs = null))
        // 即使原实例重复上报带更高事件号，host/port 未变化也不得抢占新实例
        assertFalse(registry.putDiscovered(old, "nsd:uuid", order = 3, expiresAtMs = null))
        assertEquals(42139, registry.cameras().single().port)
        assertEquals("UUID (2)", registry.cameras().single().serviceName)

        // 旧实例 lost 不影响当前新实例
        assertFalse(registry.removeDiscovered("nsd:uuid"))
        assertEquals(listOf(fresh), registry.cameras())

        // 新实例消失后不能复活已淘汰的旧条目
        assertTrue(registry.removeDiscovered("nsd:uuid (2)"))
        assertTrue(registry.cameras().isEmpty())
    }

    @Test
    fun exactSrvQueryRateLimiterDeduplicatesPerInstanceAndAllowsNewCandidate() {
        val limiter = ExactSrvQueryRateLimiter(minIntervalMs = 1_500)

        assertTrue(limiter.shouldSend("UUID", nowMs = 1_000))
        assertFalse(limiter.shouldSend(" uuid. ", nowMs = 1_500))
        assertTrue(limiter.shouldSend("UUID (2)", nowMs = 1_500))
        assertFalse(limiter.shouldSend("UUID", nowMs = 2_499))
        assertTrue(limiter.shouldSend("UUID", nowMs = 2_500))

        limiter.forget("UUID")
        assertTrue(limiter.shouldSend("UUID", nowMs = 2_600))
    }

    @Test
    fun registryReplacesChangedPortAndKeepsManualEntriesAcrossResetAndExpiry() {
        val registry = CameraDiscoveryRegistry()
        val first = discovered("Camera", port = 40001)
        val updated = discovered("Camera", port = 45678)
        val manualB = DiscoveredCamera.manual("192.0.2.20", 2222, "Manual B")
        val manualA = DiscoveredCamera.manual("192.0.2.10", 2222, "Manual A")

        assertTrue(registry.putDiscovered(first, "mdns:camera", order = 1, expiresAtMs = 5_000))
        assertTrue(registry.putDiscovered(updated, "mdns:camera", order = 2, expiresAtMs = 6_000))
        assertEquals(listOf(updated), registry.cameras())

        assertTrue(registry.putManual(manualB))
        assertTrue(registry.putManual(manualA))
        assertEquals(listOf(updated, manualA, manualB), registry.cameras())

        assertFalse(registry.pruneExpired(5_999))
        assertTrue(registry.pruneExpired(6_000))
        assertEquals(listOf(manualA, manualB), registry.cameras())

        assertTrue(registry.putDiscovered(first, "mdns:camera", order = 3, expiresAtMs = 9_000))
        assertTrue(registry.clearDiscovered())
        assertEquals(listOf(manualA, manualB), registry.cameras())
        assertTrue(registry.removeManual(manualA.cameraKey))
        assertEquals(listOf(manualB), registry.cameras())
    }

    @Test
    fun mdnsCacheResolvesSplitPacketsAndPrefersNewAliasHighPort() {
        val cache = MdnsDiscoveryCache(serviceType)
        val oldInstance = "UUID"
        val newInstance = "UUID (2)"

        assertTrue(cache.apply(response(ptr("$oldInstance.$serviceType")), nowMs = 1_000))
        assertTrue(cache.apply(response(srv(oldInstance, port = 2222)), nowMs = 1_000))
        assertTrue(cache.apply(response(txt(oldInstance, listOf("name=Old Camera"))), nowMs = 1_000))
        assertTrue(cache.apply(response(a("camera-1", "192.0.2.6")), nowMs = 1_000))
        assertEquals(2222, cache.snapshot(1_000)["uuid"]?.port)

        assertTrue(cache.apply(response(ptr("$newInstance.$serviceType")), nowMs = 2_000))
        assertTrue(cache.apply(response(srv(newInstance, port = 42139)), nowMs = 2_000))
        assertTrue(
            cache.apply(
                response(txt(newInstance, listOf("name=New Camera", "SLATE_NAME=Cam-2"))),
                nowMs = 2_000,
            ),
        )

        val current = cache.snapshot(2_000)["uuid"]
        assertEquals("UUID (2)", current?.serviceName)
        assertEquals(42139, current?.port)
        assertEquals("New Camera", current?.txt?.get("name"))
        assertEquals("Cam-2", current?.txt?.get("slate_name"))
        assertEquals(1, cache.snapshot(2_000).size)

        // 旧实例重复 SRV 只续期，不提升顺序，不覆盖新实例
        cache.apply(response(srv(oldInstance, port = 2222)), nowMs = 3_000)
        val afterOldRefresh = cache.snapshot(3_000)["uuid"]
        assertEquals("UUID (2)", afterOldRefresh?.serviceName)
        assertEquals(42139, afterOldRefresh?.port)

        // 旧实例真正换了端口才视为新的有效端点
        cache.apply(response(srv(oldInstance, port = 50000)), nowMs = 4_000)
        val changed = cache.snapshot(4_000)["uuid"]
        assertEquals("UUID", changed?.serviceName)
        assertEquals(50000, changed?.port)
    }

    @Test
    fun mdnsCacheExpiresStalePortAndRecoversFromNewSrv() {
        val cache = MdnsDiscoveryCache(serviceType)
        val instance = "UUID"
        cache.apply(response(ptr("$instance.$serviceType", ttl = 30), srv(instance, 41000, ttl = 2)), nowMs = 0)
        cache.apply(response(a("camera-1", "192.0.2.6", ttl = 30)), nowMs = 0)
        assertEquals(41000, cache.snapshot(1_999)["uuid"]?.port)

        assertTrue(cache.pruneExpired(2_000))
        assertNull(cache.snapshot(2_000)["uuid"])

        cache.apply(response(srv(instance, 43000, ttl = 120)), nowMs = 2_100)
        assertEquals(43000, cache.snapshot(2_100)["uuid"]?.port)
    }

    @Test
    fun mdnsCacheHonorsCacheFlushAndGoodbyePtr() {
        val cache = MdnsDiscoveryCache(serviceType)
        val oldInstance = "UUID"
        val newInstance = "UUID (2)"
        cache.apply(response(ptr("$oldInstance.$serviceType")), nowMs = 0)
        cache.apply(
            response(
                srv(oldInstance, 2222),
                txt(oldInstance, listOf("name=Old")),
                a("camera-1", "192.0.2.6"),
            ),
            nowMs = 0,
        )
        assertEquals(2222, cache.snapshot(0)["uuid"]?.port)

        // cache-flush PTR 只保留包内的新别名
        cache.apply(
            response(
                ptr("$newInstance.$serviceType", cacheFlush = true),
                srv(newInstance, 42139),
            ),
            nowMs = 1_000,
        )
        assertEquals(42139, cache.snapshot(1_000)["uuid"]?.port)
        assertEquals("UUID (2)", cache.snapshot(1_000)["uuid"]?.serviceName)

        // PTR goodbye(TTL=0) 立即移除服务
        cache.apply(response(ptr("$newInstance.$serviceType", ttl = 0)), nowMs = 2_000)
        assertNull(cache.snapshot(2_000)["uuid"])
    }
}
