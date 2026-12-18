package com.dsh.cinemonitor.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteAuthTest {

    // bytes(range(64)) 的十六进制
    private val nonceHex =
        "000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f" +
            "202122232425262728292a2b2c2d2e2f303132333435363738393a3b3c3d3e3f"

    @Test
    fun passwordHashMatchesIndependentPythonReference() {
        // 期望值由 tools/probe_bmd.py 同款算法（Python hashlib）独立计算
        assertEquals(
            "970efe7a554a11df43029332429043deea60e6fe2845e16449b130a5f6a48519",
            RemoteAuth.passwordHashForPIN("1234567890", nonceHex),
        )
        assertEquals(
            "9233488025835c3b0eb98d3f9184c1a3d918638409efd292748eb49ed0c05fe5",
            RemoteAuth.passwordHashForPIN("0000", nonceHex),
        )
        assertEquals(
            "a087ace733ed1418139e3601be0c1e6f0a4ed22ea784f02baf0cac7433adbb8e",
            RemoteAuth.passwordHashForPIN("CineMonitor-2026", nonceHex),
        )
        assertEquals(
            "6f5cd3be31a722a395d14be18d1908e8d6bf623a1a28b8568a9595023bce7336",
            RemoteAuth.passwordHashForPIN("", nonceHex),
        )
        assertEquals(
            "bedd11b62d4ac9cde938181f63d50a4d65d6709f30639d0574139eb9379e1843",
            RemoteAuth.passwordHashForPIN("中文PIN", nonceHex),
        )
    }

    @Test
    fun passwordHashAcceptsUppercaseNonceHex() {
        assertEquals(
            RemoteAuth.passwordHashForPIN("1234567890", nonceHex),
            RemoteAuth.passwordHashForPIN("1234567890", nonceHex.uppercase()),
        )
    }

    @Test
    fun passwordHashRejectsInvalidNonce() {
        assertNull(RemoteAuth.passwordHashForPIN("1234", null))
        assertNull(RemoteAuth.passwordHashForPIN("1234", ""))
        assertNull(RemoteAuth.passwordHashForPIN("1234", nonceHex.dropLast(2))) // 63 bytes
        assertNull(RemoteAuth.passwordHashForPIN("1234", nonceHex + "00")) // 65 bytes
        assertNull(RemoteAuth.passwordHashForPIN("1234", nonceHex.dropLast(1) + "z")) // 非法字符
        assertNull(RemoteAuth.passwordHashForPIN("1234", "abc")) // 奇数长度
    }

    @Test
    fun clientNonceIs64LowercaseHexCharsAndRandom() {
        val a = RemoteAuth.generateClientNonceHex()
        val b = RemoteAuth.generateClientNonceHex()
        assertEquals(64, a.length)
        assertTrue(a.matches(Regex("[0-9a-f]{64}")))
        assertEquals(64, b.length)
        assertFalse(a == b)
    }

    @Test
    fun hexHelpers() {
        assertEquals(ByteArray(4) { it.toByte() }.toList(), RemoteAuth.dataFromHexString("00010203")?.toList())
        assertNull(RemoteAuth.dataFromHexString("0001z3"))
        assertEquals("00010203", RemoteAuth.hexStringFromBytes(byteArrayOf(0, 1, 2, 3)))
    }

    @Test
    fun participantInfoMatchesIPadFieldsAndDefaults() {
        val info = RemoteAuth.participantInfo("UUID-1", "CineMonitor-iPad", "iPad Pro", "CineMonitor-iPad")
        assertEquals(listOf("uuid", "model_name", "device_name", "slate_name", "proto_major", "proto_minor"), info.keys.toList())
        assertEquals("UUID-1", info["uuid"])
        assertEquals("iPad Pro", info["model_name"])
        assertEquals("CineMonitor-iPad", info["device_name"])
        assertEquals("CineMonitor-iPad", info["slate_name"])
        assertEquals(5, info["proto_major"])
        assertEquals(0, info["proto_minor"])

        val defaults = RemoteAuth.participantInfo("u", null, null, null)
        assertEquals("iPad Pro", defaults["model_name"])
        assertEquals("CineMonitor", defaults["device_name"])
        assertEquals("CineMonitor", defaults["slate_name"])

        val slateFallback = RemoteAuth.participantInfo("u", "Dev", "M", "")
        assertEquals("Dev", slateFallback["slate_name"])
    }

    @Test
    fun helloRequestJsonMatchesIPadShape() {
        val info = RemoteAuth.participantInfo("AB-CD", "CineMonitor-iPad", "iPad Pro", "CineMonitor-iPad")
        val json = RemoteAuth.helloRequestJson(info, nonceHex)
        val msg = MiniJson.parseObjectOrNull(json)!!
        assertEquals("hello_request", msg["type"])
        val data = msg["data"] as Map<*, *>
        assertEquals(nonceHex, data["nonce"])
        val parsedInfo = data["info"] as Map<*, *>
        assertEquals("AB-CD", parsedInfo["uuid"])
        assertEquals("CineMonitor-iPad", parsedInfo["device_name"])
        assertEquals("iPad Pro", parsedInfo["model_name"])
        assertEquals(5, (parsedInfo["proto_major"] as Number).toInt())
        assertEquals(0, (parsedInfo["proto_minor"] as Number).toInt())
    }

    @Test
    fun signalingJsonBuilders() {
        val conn = MiniJson.parseObjectOrNull(RemoteAuth.connRequestJson("deadbeef"))!!
        assertEquals("conn_request", conn["type"])
        assertEquals("deadbeef", (conn["data"] as Map<*, *>)["password"])

        val sdp = MiniJson.parseObjectOrNull(RemoteAuth.sdpAnswerJson(RemoteAuth.EMPTY_SDP_ANSWER))!!
        assertEquals("sdp_answer", sdp["type"])
        assertEquals(RemoteAuth.EMPTY_SDP_ANSWER, (sdp["data"] as Map<*, *>)["value"])

        val ice = MiniJson.parseObjectOrNull(RemoteAuth.iceCandidateJson("candidate:1 1 udp 1 192.168.1.2 5000 typ host"))!!
        assertEquals("ice_candidate", ice["type"])
        assertEquals("candidate:1 1 udp 1 192.168.1.2 5000 typ host", (ice["data"] as Map<*, *>)["value"])

        val bye = MiniJson.parseObjectOrNull(RemoteAuth.byeMessageJson())!!
        assertEquals("bye_message", bye["type"])
        assertEquals("app_suspended", (bye["data"] as Map<*, *>)["reason"])
        assertNull(MiniJson.parse("{bad"))
        assertNotNull(MiniJson.parseObjectOrNull(RemoteAuth.byeMessageJson()))
    }

    @Test
    fun emptySdpAnswerExactBytes() {
        assertEquals(
            "v=0\r\no=- 1 0 IN IP4 0.0.0.0\r\ns=-\r\nt=0 0\r\na=group:BUNDLE\r\n",
            RemoteAuth.EMPTY_SDP_ANSWER,
        )
    }

    @Test
    fun miniJsonRoundTrip() {
        val obj = linkedMapOf<String, Any?>(
            "type" to "hello_response",
            "data" to linkedMapOf<String, Any?>(
                "status" to "ready",
                "info" to linkedMapOf<String, Any?>("device_name" to "Camera \"A\"\n线", "n" to 42L, "ok" to true, "none" to null),
                "arr" to listOf(1L, 2L),
            ),
        )
        val text = MiniJson.serialize(obj)
        val parsed = MiniJson.parseObjectOrNull(text)!!
        assertEquals("hello_response", parsed["type"])
        val data = parsed["data"] as Map<*, *>
        val info = data["info"] as Map<*, *>
        assertEquals("Camera \"A\"\n线", info["device_name"])
        assertEquals(42L, info["n"])
        assertEquals(true, info["ok"])
        assertNull(info["none"])
        assertEquals(listOf(1L, 2L), data["arr"])
    }
}
