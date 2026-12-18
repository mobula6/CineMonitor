package com.dsh.cinemonitor.protocol

import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock

/**
 * 协议层单线程调度器抽象（生产实现 [AndroidProtocolScheduler]：独立 `cm-protocol` HandlerThread；
 * JVM 单测注入虚拟时钟实现以确定性推进定时器）。
 *
 * 语义与 iPad `dispatch_queue_create("com.cinemonitor.protocol.state", DISPATCH_QUEUE_SERIAL)` +
 * `dispatch_after(..., stateQueue, ...)` + `dispatch_async(main_queue, ...)` 对应：
 * - [runOnState]：异步投递到协议状态线程（串行 FIFO）；公开方法可在任意线程调用；
 * - [runOnMain]：把回调投递到 Android 主线程（严格有序）；
 * - [schedule]：延迟后在协议状态线程执行（不做取消，业务代码用序号/代际令牌失效，与 iPad 一致）；
 * - [nowMs]：单调时钟毫秒（`SystemClock.elapsedRealtime()`，对应 `CACurrentMediaTime()`）。
 */
interface ProtocolScheduler {
    fun runOnState(block: () -> Unit)
    fun runOnMain(block: () -> Unit)
    fun schedule(delayMs: Long, block: () -> Unit)
    fun nowMs(): Long
    fun shutdown()
}

/** Android 默认实现：HandlerThread("cm-protocol") + 主线程 Handler。 */
class AndroidProtocolScheduler(threadName: String = "cm-protocol") : ProtocolScheduler {

    private val thread = HandlerThread(threadName).apply { start() }
    private val stateHandler = Handler(thread.looper)
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun runOnState(block: () -> Unit) {
        stateHandler.post(block)
    }

    override fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() === Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    override fun schedule(delayMs: Long, block: () -> Unit) {
        stateHandler.postDelayed(block, if (delayMs < 0L) 0L else delayMs)
    }

    override fun nowMs(): Long = SystemClock.elapsedRealtime()

    override fun shutdown() {
        stateHandler.removeCallbacksAndMessages(null)
        thread.quitSafely()
    }
}
