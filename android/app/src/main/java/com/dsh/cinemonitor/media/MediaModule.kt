package com.dsh.cinemonitor.media

/**
 * 媒体模块工厂（唯一装配点）。
 *
 * 优先返回真实 [WebRtcMediaEngine]（需要 `libcmcore.so` 可加载且 `nativeSelfTest() == 0`）；
 * 若 native 库不可用（ABI 不匹配/加载失败/自检失败），降级为 [StubMediaEngine]（`preparePeerConnection()` 返回 false，
 * 上层可明确感知媒体不可用），不崩溃。
 */
object MediaModule {
    fun createEngine(listener: MediaEngine.Listener? = null): MediaEngine {
        if (!NativeWebRtc.isLoaded) return StubMediaEngine(listener)
        val selfTestOk = try {
            NativeWebRtc.nativeSelfTest() == 0
        } catch (_: Throwable) {
            false
        }
        if (!selfTestOk) return StubMediaEngine(listener)
        return WebRtcMediaEngine(listener)
    }
}
