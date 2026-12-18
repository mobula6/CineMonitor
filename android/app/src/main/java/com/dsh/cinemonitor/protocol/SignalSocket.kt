package com.dsh.cinemonitor.protocol

/**
 * WebSocket 信令的可替换抽象（生产实现 [WebSocketClient]；JVM 单测注入假实现驱动状态机）。
 *
 * 回调 [SignalSocketListener] 可能来自 socket 线程；[RemoteControllerEngine] 会统一派发到协议状态线程，
 * 并通过 `socket === self.ws` 过滤过期连接的回调（对齐 iPad `CMRemoteController` 的 `client != self.ws` 判断）。
 */
interface SignalSocket {
    val isOpen: Boolean
    fun connect(host: String, port: Int, path: String = "/", timeoutSec: Double = 10.0)
    fun sendText(text: String): Boolean
    fun sendBinary(data: ByteArray): Boolean
    fun close()
}

interface SignalSocketListener {
    fun onOpen(socket: SignalSocket)
    fun onText(socket: SignalSocket, text: String)
    fun onBinary(socket: SignalSocket, data: ByteArray) {}
    fun onClose(socket: SignalSocket, code: Int, reason: String?)
    fun onError(socket: SignalSocket, code: Int, message: String)
}
