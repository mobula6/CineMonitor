package com.dsh.cinemonitor.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class WebSocketClientTest {

    private class ClientFrame(val fin: Boolean, val opcode: Int, val masked: Boolean, val payload: ByteArray)

    private fun readClientFrame(input: InputStream): ClientFrame {
        fun readByte(): Int = input.read().also { if (it < 0) error("EOF") }
        val b0 = readByte()
        val b1 = readByte()
        val fin = (b0 and 0x80) != 0
        val opcode = b0 and 0x0F
        val masked = (b1 and 0x80) != 0
        var len = (b1 and 0x7F).toLong()
        if (len == 126L) {
            len = ((readByte() shl 8) or readByte()).toLong()
        } else if (len == 127L) {
            var l = 0L
            repeat(8) { l = (l shl 8) or readByte().toLong() }
            len = l
        }
        val mask = ByteArray(4)
        if (masked) {
            for (i in 0 until 4) mask[i] = readByte().toByte()
        }
        val payload = ByteArray(len.toInt())
        var got = 0
        while (got < payload.size) {
            val n = input.read(payload, got, payload.size - got)
            if (n < 0) error("EOF in payload")
            got += n
        }
        if (masked) {
            for (i in payload.indices) payload[i] = (payload[i].toInt() xor (mask[i and 3].toInt() and 0xFF)).toByte()
        }
        return ClientFrame(fin, opcode, masked, payload)
    }

    private fun serverFrame(opcode: Int, payload: ByteArray, fin: Boolean = true): ByteArray {
        val out = ByteArrayOutputStream()
        out.write((if (fin) 0x80 else 0) or (opcode and 0x0F))
        val len = payload.size
        if (len < 126) {
            out.write(len)
        } else if (len < 65536) {
            out.write(126)
            out.write((len ushr 8) and 0xFF)
            out.write(len and 0xFF)
        } else {
            out.write(127)
            var l = len.toLong()
            val ext = ByteArray(8)
            for (i in 7 downTo 0) {
                ext[i] = (l and 0xFF).toByte()
                l = l ushr 8
            }
            out.write(ext)
        }
        out.write(payload)
        return out.toByteArray()
    }

    private fun readRequestHeaders(input: InputStream): Map<String, String> {
        val sb = StringBuilder()
        while (!sb.endsWith("\r\n\r\n")) {
            val b = input.read()
            if (b < 0) error("EOF in handshake")
            sb.append(b.toChar())
        }
        val lines = sb.toString().split("\r\n")
        val map = HashMap<String, String>()
        for (i in 1 until lines.size) {
            val idx = lines[i].indexOf(':')
            if (idx > 0) map[lines[i].substring(0, idx).trim().lowercase()] = lines[i].substring(idx + 1).trim()
        }
        return map
    }

    private fun acceptFor(key: String): String {
        val sha1 = MessageDigest.getInstance("SHA-1")
        return Base64.getEncoder().encodeToString(sha1.digest((key + WebSocketClient.WS_GUID).toByteArray(Charsets.US_ASCII)))
    }

    private class RecordingListener : SignalSocketListener {
        val opened = CountDownLatch(1)
        val texts = CopyOnWriteArrayList<String>()
        val binaries = CopyOnWriteArrayList<ByteArray>()
        val errors = CopyOnWriteArrayList<Pair<Int, String>>()
        val closed = CopyOnWriteArrayList<Pair<Int, String?>>()
        val closeLatch = CountDownLatch(1)
        val errorLatch = CountDownLatch(1)
        val bigTextLatch = CountDownLatch(1)
        @Volatile
        var socket: SignalSocket? = null

        override fun onOpen(socket: SignalSocket) {
            this.socket = socket
            opened.countDown()
        }

        override fun onText(socket: SignalSocket, text: String) {
            texts.add(text)
            if (text.length == LARGE_LEN) bigTextLatch.countDown()
        }

        override fun onBinary(socket: SignalSocket, data: ByteArray) {
            binaries.add(data)
        }

        override fun onClose(socket: SignalSocket, code: Int, reason: String?) {
            closed.add(code to reason)
            closeLatch.countDown()
        }

        override fun onError(socket: SignalSocket, code: Int, message: String) {
            errors.add(code to message)
            errorLatch.countDown()
        }
    }

    companion object {
        private const val LARGE_LEN = 70000
    }

    @Test
    fun fullRfc6455ExchangeAgainstLocalServer() {
        val server = ServerSocket(0)
        val serverError = AtomicReference<Throwable?>(null)
        val serverThread = Thread {
            try {
                server.soTimeout = 10000
                server.accept().use { sock ->
                    sock.soTimeout = 10000
                    val input = sock.getInputStream()
                    val out = sock.getOutputStream()
                    val headers = readRequestHeaders(input)
                    val key = headers["sec-websocket-key"]!!
                    assertEquals("websocket", headers["upgrade"])
                    assertEquals("13", headers["sec-websocket-version"])
                    assertTrue(key.isNotEmpty())
                    out.write(
                        ("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                            "Sec-WebSocket-Accept: ${acceptFor(key)}\r\n\r\n").toByteArray(Charsets.US_ASCII)
                    )
                    out.flush()

                    // 1) 读取客户端第一条文本，必须 mask
                    val hello = readClientFrame(input)
                    assertTrue(hello.masked)
                    assertTrue(hello.fin)
                    assertEquals(0x01, hello.opcode)
                    assertEquals("hello", String(hello.payload, Charsets.UTF_8))

                    // 2) 服务器下发文本
                    out.write(serverFrame(0x01, "response".toByteArray())); out.flush()
                    // 3) Ping → 期待客户端 Pong
                    out.write(serverFrame(0x09, "pp".toByteArray())); out.flush()
                    val pong = readClientFrame(input)
                    assertTrue(pong.masked)
                    assertEquals(0x0A, pong.opcode)
                    assertEquals("pp", String(pong.payload, Charsets.UTF_8))

                    // 4) 分片文本
                    out.write(serverFrame(0x01, "frag".toByteArray(), fin = false))
                    out.write(serverFrame(0x00, "ment".toByteArray(), fin = true))
                    // 5) 二进制
                    out.write(serverFrame(0x02, byteArrayOf(1, 2, 3)))
                    // 6) 大消息（127 长度）
                    out.write(serverFrame(0x01, ByteArray(LARGE_LEN) { 'A'.code.toByte() }))
                    out.flush()

                    // 7) 读取客户端大消息（127 长度、mask）
                    val big = readClientFrame(input)
                    assertTrue(big.masked)
                    assertEquals(0x01, big.opcode)
                    assertEquals(LARGE_LEN + 1, big.payload.size)
                    assertEquals('Z'.code.toByte(), big.payload.last())

                    // 8) 服务器 Close 1000
                    out.write(serverFrame(0x08, byteArrayOf(0x03, 0xE8.toByte(), 'b'.code.toByte(), 'y'.code.toByte(), 'e'.code.toByte())))
                    out.flush()
                }
            } catch (t: Throwable) {
                serverError.set(t)
            } finally {
                try {
                    server.close()
                } catch (_: Throwable) {
                }
            }
        }
        serverThread.isDaemon = true
        serverThread.start()

        val listener = RecordingListener()
        val client = WebSocketClient(listener)
        client.connect("127.0.0.1", server.localPort, "/", 5.0)
        assertTrue("onOpen", listener.opened.await(5, TimeUnit.SECONDS))
        assertTrue(client.isOpen)
        assertTrue(client.sendText("hello"))
        assertTrue("big text serverErr=${serverError.get()} errors=${listener.errors} texts=${listener.texts.map { it.length }}", listener.bigTextLatch.await(5, TimeUnit.SECONDS))
        assertTrue(client.sendText("Z".repeat(LARGE_LEN + 1)))
        assertTrue("close", listener.closeLatch.await(5, TimeUnit.SECONDS))
        serverThread.join(5000)

        assertNull("server error: ${serverError.get()}", serverError.get())
        assertEquals(3, listener.texts.size)
        assertEquals("response", listener.texts[0])
        assertEquals("fragment", listener.texts[1])
        assertEquals(LARGE_LEN, listener.texts[2].length)
        assertEquals(1, listener.binaries.size)
        assertArrayEquals(byteArrayOf(1, 2, 3), listener.binaries[0])
        assertEquals(listOf(1000 to "bye"), listener.closed.toList())
        assertTrue(listener.errors.isEmpty())
        assertFalse(client.isOpen)
    }

    private fun assertNotNullOrNull(key: String) {
        assertTrue(key.isNotEmpty())
    }

    @Test
    fun rejectsBadAcceptHeaderWithMinus6() {
        val server = ServerSocket(0)
        Thread {
            try {
                server.accept().use { sock ->
                    val input = sock.getInputStream()
                    readRequestHeaders(input)
                    sock.getOutputStream().write(
                        "HTTP/1.1 101 Switching Protocols\r\nSec-WebSocket-Accept: bogus\r\n\r\n".toByteArray(Charsets.US_ASCII)
                    )
                    sock.getOutputStream().flush()
                    Thread.sleep(200)
                }
            } catch (_: Throwable) {
            } finally {
                try {
                    server.close()
                } catch (_: Throwable) {
                }
            }
        }.also { it.isDaemon = true; it.start() }
        val listener = RecordingListener()
        WebSocketClient(listener).connect("127.0.0.1", server.localPort, "/", 3.0)
        assertTrue(listener.errorLatch.await(5, TimeUnit.SECONDS))
        assertEquals(WebSocketClient.ERR_BAD_ACCEPT, listener.errors[0].first)
        assertEquals(1, listener.opened.count) // 不应回调 onOpen
    }

    @Test
    fun rejectsNon101ResponseWithMinus5() {
        val server = ServerSocket(0)
        Thread {
            try {
                server.accept().use { sock ->
                    readRequestHeaders(sock.getInputStream())
                    sock.getOutputStream().write("HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\n\r\n".toByteArray(Charsets.US_ASCII))
                    sock.getOutputStream().flush()
                    Thread.sleep(200)
                }
            } catch (_: Throwable) {
            } finally {
                try {
                    server.close()
                } catch (_: Throwable) {
                }
            }
        }.also { it.isDaemon = true; it.start() }
        val listener = RecordingListener()
        WebSocketClient(listener).connect("127.0.0.1", server.localPort, "/", 3.0)
        assertTrue(listener.errorLatch.await(5, TimeUnit.SECONDS))
        assertEquals(WebSocketClient.ERR_UPGRADE_REJECTED, listener.errors[0].first)
    }

    @Test
    fun tcpConnectFailureReportsMinus1() {
        val tmp = ServerSocket(0)
        val port = tmp.localPort
        tmp.close()
        val listener = RecordingListener()
        WebSocketClient(listener).connect("127.0.0.1", port, "/", 1.0)
        assertTrue(listener.errorLatch.await(5, TimeUnit.SECONDS))
        assertEquals(WebSocketClient.ERR_TCP_CONNECT, listener.errors[0].first)
    }

    @Test
    fun clientCloseSendsClose1000AndSuppressesOnCloseCallback() {
        val server = ServerSocket(0)
        val gotClose = CountDownLatch(1)
        val frameRef = AtomicReference<ClientFrame?>()
        val serverErr = AtomicReference<Throwable?>()
        Thread {
            try {
                server.accept().use { sock ->
                    sock.soTimeout = 5000
                    val input = sock.getInputStream()
                    val headers = readRequestHeaders(input)
                    val key = headers["sec-websocket-key"]!!
                    val out = sock.getOutputStream()
                    out.write(
                        ("HTTP/1.1 101 Switching Protocols\r\nSec-WebSocket-Accept: ${acceptFor(key)}\r\n\r\n")
                            .toByteArray(Charsets.US_ASCII)
                    )
                    out.flush()
                    val frame = readClientFrame(input)
                    frameRef.set(frame)
                    gotClose.countDown()
                }
            } catch (t: Throwable) {
                serverErr.set(t)
            } finally {
                try {
                    server.close()
                } catch (_: Throwable) {
                }
            }
        }.also { it.isDaemon = true; it.start() }

        val listener = RecordingListener()
        val client = WebSocketClient(listener)
        client.connect("127.0.0.1", server.localPort, "/", 3.0)
        assertTrue(listener.opened.await(5, TimeUnit.SECONDS))
        client.close()
        assertTrue("gotClose serverErr=${serverErr.get()}", gotClose.await(5, TimeUnit.SECONDS))
        val frame = frameRef.get()!!
        assertEquals(0x08, frame.opcode)
        assertTrue(frame.masked)
        assertArrayEquals(byteArrayOf(0x03, 0xE8.toByte()), frame.payload)
        Thread.sleep(150)
        assertTrue("主动 close 不应回调 onClose", listener.closed.isEmpty())
        assertFalse(client.isOpen)
    }

    @Test
    fun unexpectedServerDisconnectReportsClose1006() {
        val server = ServerSocket(0)
        Thread {
            try {
                server.accept().use { sock ->
                    val headers = readRequestHeaders(sock.getInputStream())
                    val key = headers["sec-websocket-key"]!!
                    sock.getOutputStream().write(
                        ("HTTP/1.1 101 Switching Protocols\r\nSec-WebSocket-Accept: ${acceptFor(key)}\r\n\r\n")
                            .toByteArray(Charsets.US_ASCII)
                    )
                    sock.getOutputStream().flush()
                    sock.getOutputStream().write(serverFrame(0x01, "x".toByteArray()))
                    sock.getOutputStream().flush()
                    // 直接断开（无 Close 帧）
                }
            } catch (_: Throwable) {
            } finally {
                try {
                    server.close()
                } catch (_: Throwable) {
                }
            }
        }.also { it.isDaemon = true; it.start() }
        val listener = RecordingListener()
        val client = WebSocketClient(listener)
        client.connect("127.0.0.1", server.localPort, "/", 3.0)
        assertTrue(listener.closeLatch.await(5, TimeUnit.SECONDS))
        assertEquals(1006 to "Connection closed", listener.closed[0])
        assertEquals(listOf("x"), listener.texts.toList())
        assertFalse(client.isOpen)
    }
}
