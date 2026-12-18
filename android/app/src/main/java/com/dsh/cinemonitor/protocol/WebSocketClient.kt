package com.dsh.cinemonitor.protocol

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.Locale

/**
 * 纯 Java Socket 的 RFC 6455 明文 WebSocket 客户端（1:1 移植 iPad `CMWebSocketClient.m`）。
 *
 * - 握手：`GET <path> HTTP/1.1`、`Host: host:port`、`Upgrade: websocket`、`Connection: Upgrade`、
 *   `Sec-WebSocket-Key`（16B 随机数 base64）、`Sec-WebSocket-Version: 13`；
 * - 校验 HTTP ` 101 ` 与 `Sec-WebSocket-Accept = base64(SHA1(key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"))`（大小写不敏感）；
 * - 客户端帧全部 mask；支持文本/二进制、分片重组（continuation）、ping→pong、Close（解析 code/reason，客户端关闭发 1000）；
 * - 单帧上限 16 MiB（对齐 ObjC `payloadLen > 16MB` 断开）；任意长度消息编码（126/127 扩展长度）；
 * - 错误码 -1..-6 与 ObjC 一一对应（消息文案本地化为中文）；异常断开回调 Close 1006 "Connection closed"；
 * - [close] 主动关闭不回调 onClose（对齐 ObjC `wasClosing` 判断）。
 */
class WebSocketClient(
    private val listener: SignalSocketListener,
) : SignalSocket {

    @Volatile
    private var socket: Socket? = null

    @Volatile
    private var open: Boolean = false

    @Volatile
    private var closing: Boolean = false

    private val writeLock = Any()
    private val random = SecureRandom()

    override val isOpen: Boolean get() = open

    override fun connect(host: String, port: Int, path: String, timeoutSec: Double) {
        val resolvedPath = if (path.isNotEmpty()) path else "/"
        val effectiveTimeoutMs = ((if (timeoutSec > 0.5) timeoutSec else 10.0) * 1000.0).toInt()
        closing = false
        open = false
        val t = Thread({ runConnection(host, port, resolvedPath, effectiveTimeoutMs) }, "cm-ws-io")
        t.isDaemon = true
        t.start()
    }

    private fun runConnection(host: String, port: Int, path: String, timeoutMs: Int) {
        val s = openTcpSocket(host, port, timeoutMs)
        if (s == null) {
            notifyError(ERR_TCP_CONNECT, "TCP 连接失败")
            return
        }
        if (closing) {
            try {
                s.close()
            } catch (_: Throwable) {
            }
            return
        }
        try {
            s.tcpNoDelay = true
        } catch (_: Throwable) {
        }
        socket = s

        val keyBytes = ByteArray(16)
        random.nextBytes(keyBytes)
        val wsKey = Base64.getEncoder().encodeToString(keyBytes)
        val handshake = "GET $path HTTP/1.1\r\n" +
            "Host: $host:$port\r\n" +
            "Upgrade: websocket\r\n" +
            "Connection: Upgrade\r\n" +
            "Sec-WebSocket-Key: $wsKey\r\n" +
            "Sec-WebSocket-Version: 13\r\n\r\n"
        if (!writeAll(s, handshake.toByteArray(Charsets.UTF_8))) {
            closeSocketImmediate()
            notifyError(ERR_SEND_HANDSHAKE, "WebSocket 握手发送失败")
            return
        }

        // 读取 HTTP 响应头直到 \r\n\r\n（上限 16 KiB）
        val readBuf = ByteArrayOutputStream(4096)
        var delimPos = -1
        val tmp = ByteArray(2048)
        try {
            s.soTimeout = timeoutMs
            val input = s.getInputStream()
            while (delimPos < 0 && readBuf.size() < MAX_HEADER_BYTES) {
                val n = input.read(tmp)
                if (n <= 0) {
                    closeSocketImmediate()
                    notifyError(ERR_HANDSHAKE_TIMEOUT, "WebSocket 握手超时或连接已关闭")
                    return
                }
                readBuf.write(tmp, 0, n)
                delimPos = indexOfHeaderDelimiter(readBuf.toByteArray())
            }
        } catch (_: Throwable) {
            closeSocketImmediate()
            notifyError(ERR_HANDSHAKE_TIMEOUT, "WebSocket 握手超时或连接已关闭")
            return
        }
        if (delimPos < 0) {
            closeSocketImmediate()
            notifyError(ERR_MALFORMED_HTTP, "HTTP 升级响应格式错误")
            return
        }
        val all = readBuf.toByteArray()
        val headerStr = String(all, 0, delimPos, Charsets.ISO_8859_1)
        if (!headerStr.contains(" 101 ")) {
            closeSocketImmediate()
            notifyError(ERR_UPGRADE_REJECTED, "服务器拒绝 WebSocket 升级")
            return
        }
        val expectedAccept = expectedAcceptForKey(wsKey)
        if (!headerStr.lowercase(Locale.ROOT).contains(expectedAccept.lowercase(Locale.ROOT))) {
            closeSocketImmediate()
            notifyError(ERR_BAD_ACCEPT, "Sec-WebSocket-Accept 校验失败")
            return
        }
        if (closing) {
            closeSocketImmediate()
            return
        }
        val bodyStart = delimPos + 4
        val leftover = if (bodyStart < all.size) all.copyOfRange(bodyStart, all.size) else ByteArray(0)

        try {
            s.soTimeout = 0
        } catch (_: Throwable) {
        }
        open = true
        listener.onOpen(this)
        readLoop(s, leftover)
    }

    private fun readLoop(s: Socket, leftover: ByteArray) {
        val queue = ByteQueue(leftover)
        var fragPayload = ByteArrayOutputStream()
        var fragOpcode = 0
        val input = try {
            s.getInputStream()
        } catch (_: Throwable) {
            null
        }
        if (input != null) {
            while (!closing && socket === s) {
                val header = readExact(input, queue, s, 2) ?: break
                val fin = (header[0].toInt() and 0x80) != 0
                val opcode = header[0].toInt() and 0x0F
                val masked = (header[1].toInt() and 0x80) != 0
                var payloadLen = (header[1].toInt() and 0x7F).toLong()
                if (payloadLen == 126L) {
                    val ext = readExact(input, queue, s, 2) ?: break
                    payloadLen = (((ext[0].toInt() and 0xFF) shl 8) or (ext[1].toInt() and 0xFF)).toLong()
                } else if (payloadLen == 127L) {
                    val ext = readExact(input, queue, s, 8) ?: break
                    if ((ext[0].toInt() and 0x80) != 0) break // 超出 63 位无符号范围
                    var l = 0L
                    for (i in 0 until 8) l = (l shl 8) or (ext[i].toLong() and 0xFF)
                    payloadLen = l
                }
                if (payloadLen < 0 || payloadLen > MAX_FRAME_BYTES) break
                var maskKey = ByteArray(4)
                if (masked) {
                    maskKey = readExact(input, queue, s, 4) ?: break
                }
                val payload = ByteArray(payloadLen.toInt())
                if (payload.isNotEmpty()) {
                    val read = readExact(input, queue, s, payloadLen.toInt()) ?: break
                    System.arraycopy(read, 0, payload, 0, payload.size)
                    if (masked) {
                        for (i in payload.indices) {
                            payload[i] = (payload[i].toInt() xor (maskKey[i and 3].toInt() and 0xFF)).toByte()
                        }
                    }
                }

                if (opcode == 0x08) { // Close
                    var code = 1000
                    var reason: String? = null
                    if (payload.size >= 2) {
                        code = ((payload[0].toInt() and 0xFF) shl 8) or (payload[1].toInt() and 0xFF)
                        if (payload.size > 2) {
                            reason = String(payload, 2, payload.size - 2, Charsets.UTF_8)
                        }
                    }
                    closeSocketImmediate()
                    listener.onClose(this, code, reason)
                    return
                } else if (opcode == 0x09) { // Ping → Pong
                    sendFrame(0x0A, payload)
                    continue
                } else if (opcode == 0x0A) { // Pong
                    continue
                }

                if (opcode != 0x00) {
                    fragOpcode = opcode
                    fragPayload = ByteArrayOutputStream()
                }
                fragPayload.write(payload)

                if (fin) {
                    val complete = fragPayload.toByteArray()
                    val finalOp = fragOpcode
                    fragPayload = ByteArrayOutputStream()
                    fragOpcode = 0
                    if (finalOp == 0x01) {
                        listener.onText(this, String(complete, Charsets.UTF_8))
                    } else if (finalOp == 0x02) {
                        listener.onBinary(this, complete)
                    }
                }
            }
        }
        val wasClosing = closing
        closeSocketImmediate()
        if (!wasClosing) {
            listener.onClose(this, 1006, "Connection closed")
        }
    }

    override fun sendText(text: String): Boolean {
        if (!open) return false
        return sendFrame(0x01, text.toByteArray(Charsets.UTF_8))
    }

    override fun sendBinary(data: ByteArray): Boolean {
        if (!open) return false
        return sendFrame(0x02, data)
    }

    private fun sendFrame(opcode: Int, payload: ByteArray): Boolean {
        val s = socket ?: return false
        val len = payload.size
        val frame = ByteArrayOutputStream(len + 14)
        frame.write(0x80 or (opcode and 0x0F))
        if (len < 126) {
            frame.write(0x80 or len)
        } else if (len < 65536) {
            frame.write(0x80 or 126)
            frame.write((len shr 8) and 0xFF)
            frame.write(len and 0xFF)
        } else {
            frame.write(0x80 or 127)
            var l64 = len.toLong()
            val ext = ByteArray(8)
            for (i in 7 downTo 0) {
                ext[i] = (l64 and 0xFF).toByte()
                l64 = l64 ushr 8
            }
            frame.write(ext)
        }
        val mask = ByteArray(4)
        random.nextBytes(mask)
        frame.write(mask)
        if (len > 0) {
            val masked = ByteArray(len)
            for (i in 0 until len) {
                masked[i] = (payload[i].toInt() xor (mask[i and 3].toInt() and 0xFF)).toByte()
            }
            frame.write(masked)
        }
        val bytes = frame.toByteArray()
        synchronized(writeLock) {
            if (closing && opcode != 0x08) return false
            return writeAll(socket ?: return false, bytes)
        }
    }

    override fun close() {
        closing = true
        if (open && socket != null) {
            sendFrame(0x08, byteArrayOf(0x03, 0xE8.toByte())) // 1000 Normal Closure
        }
        closeSocketImmediate()
    }

    private fun closeSocketImmediate() {
        open = false
        val s = socket
        if (s != null) {
            socket = null
            try {
                s.close()
            } catch (_: Throwable) {
            }
        }
    }

    // -------------------------------------------------------------------------
    // Low-level socket I/O
    // -------------------------------------------------------------------------

    private fun openTcpSocket(host: String, port: Int, timeoutMs: Int): Socket? {
        val addresses: Array<InetAddress> = try {
            InetAddress.getAllByName(host)
        } catch (_: Throwable) {
            return null
        }
        for (addr in addresses) {
            val s = Socket()
            try {
                s.tcpNoDelay = true
                s.connect(InetSocketAddress(addr, port), timeoutMs)
                return s
            } catch (_: Throwable) {
                try {
                    s.close()
                } catch (_: Throwable) {
                }
            }
        }
        return null
    }

    private fun readExact(input: InputStream, queue: ByteQueue, s: Socket, count: Int): ByteArray? {
        val tmp = ByteArray(4096)
        try {
            while (queue.size < count) {
                if (closing || socket !== s) return null
                val n = input.read(tmp)
                if (n <= 0) return null
                queue.append(tmp, 0, n)
            }
            return queue.take(count)
        } catch (_: Throwable) {
            return null
        }
    }

    private fun writeAll(s: Socket, bytes: ByteArray): Boolean {
        return try {
            val out = s.getOutputStream()
            out.write(bytes)
            out.flush()
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun expectedAcceptForKey(key: String): String {
        val sha1 = MessageDigest.getInstance("SHA-1")
        val digest = sha1.digest((key + WS_GUID).toByteArray(Charsets.US_ASCII))
        return Base64.getEncoder().encodeToString(digest)
    }

    private fun notifyError(code: Int, message: String) {
        if (closing) return
        listener.onError(this, code, message)
    }

    private fun indexOfHeaderDelimiter(bytes: ByteArray): Int {
        if (bytes.size < 4) return -1
        for (i in 0..bytes.size - 4) {
            if (bytes[i] == 0x0D.toByte() && bytes[i + 1] == 0x0A.toByte() &&
                bytes[i + 2] == 0x0D.toByte() && bytes[i + 3] == 0x0A.toByte()
            ) {
                return i
            }
        }
        return -1
    }

    private class ByteQueue(initial: ByteArray) {
        private var arr: ByteArray = if (initial.isEmpty()) ByteArray(8192) else initial.copyOf(maxOf(initial.size * 2, 8192))
        private var start: Int = 0
        var size: Int = initial.size
            private set

        init {
            System.arraycopy(initial, 0, arr, 0, initial.size)
        }

        fun append(src: ByteArray, off: Int, len: Int) {
            if (size + len > arr.size) {
                val newCap = maxOf(arr.size * 2, size + len)
                val n = ByteArray(newCap)
                val first = minOf(size, arr.size - start)
                if (first > 0) System.arraycopy(arr, start, n, 0, first)
                if (size > first) System.arraycopy(arr, 0, n, first, size - first)
                arr = n
                start = 0
            }
            val tail = (start + size) % arr.size
            if (tail + len <= arr.size) {
                System.arraycopy(src, off, arr, tail, len)
            } else {
                val first = arr.size - tail
                System.arraycopy(src, off, arr, tail, first)
                System.arraycopy(src, off + first, arr, 0, len - first)
            }
            size += len
        }

        fun take(count: Int): ByteArray {
            val out = ByteArray(count)
            val first = minOf(count, arr.size - start)
            System.arraycopy(arr, start, out, 0, first)
            if (count > first) {
                System.arraycopy(arr, 0, out, first, count - first)
            }
            start = (start + count) % arr.size
            size -= count
            return out
        }
    }

    companion object {
        const val WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
        const val MAX_FRAME_BYTES: Long = 16L * 1024L * 1024L
        private const val MAX_HEADER_BYTES = 16384

        /** 错误码与 iPad `CMWebSocketClient` 一一对应。 */
        const val ERR_TCP_CONNECT = -1
        const val ERR_SEND_HANDSHAKE = -2
        const val ERR_HANDSHAKE_TIMEOUT = -3
        const val ERR_MALFORMED_HTTP = -4
        const val ERR_UPGRADE_REJECTED = -5
        const val ERR_BAD_ACCEPT = -6
    }
}
