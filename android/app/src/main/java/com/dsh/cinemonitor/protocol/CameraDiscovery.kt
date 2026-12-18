package com.dsh.cinemonitor.protocol

import java.util.Locale

/**
 * 相机发现契约（实现方：协议工程师；默认占位 [StubCameraDiscovery]）。
 * 对齐 iPad 版 `CMBonjourDiscovery.h`：NsdManager 发现 `_bmd-cam-control._tcp.`，失败时可用自实现
 * mDNS 组播查询（224.0.0.251:5353）兜底；扫描期间持有 `WifiManager.MulticastLock`，结束即释放。
 *
 * 线程模型：[Listener] 回调在主线程触发。
 */
interface CameraDiscovery {

    interface Listener {
        fun onCamerasUpdated(cameras: List<DiscoveredCamera>)
        fun onDiscoveryError(message: String) {}
    }

    var listener: Listener?

    val cameras: List<DiscoveredCamera>
    val isSearching: Boolean

    fun startDiscovery()
    fun stopDiscovery()

    /** 添加/更新手动 IP 条目，返回并入列表后的对象。 */
    fun addManualCamera(host: String, port: Int = DEFAULT_PORT, name: String? = null): DiscoveredCamera

    fun removeManualCamera(key: String)

    /** 本机 Wi-Fi IPv4 地址；不可用时返回 null。 */
    fun localWifiIp(): String?

    companion object {
        const val SERVICE_TYPE = "_bmd-cam-control._tcp."
        const val DEFAULT_PORT = 2222

        /** 服务名去 `" ("` 后缀并小写，得到稳定 cameraKey（如 "Blackmagic Camera (2)" → "blackmagic camera"）。 */
        fun normalizedCameraKey(serviceName: String): String =
            serviceName.substringBefore(" (").trim().lowercase(Locale.ROOT)
    }
}
