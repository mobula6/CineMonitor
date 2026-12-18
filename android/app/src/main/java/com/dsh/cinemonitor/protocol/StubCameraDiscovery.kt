package com.dsh.cinemonitor.protocol

import android.content.Context
import android.net.wifi.WifiManager
import java.util.Locale

/**
 * 相机发现占位实现：不做 NSD/mDNS 扫描（协议工程师用真实 `NsdCameraDiscovery` 替换
 * [ProtocolModule.createDiscovery]），但保留手动 IP 条目管理与本机 Wi-Fi IP 读取，便于界面联调。
 */
class StubCameraDiscovery(context: Context) : CameraDiscovery {

    private val appContext = context.applicationContext
    private val manual = LinkedHashMap<String, DiscoveredCamera>()

    override var listener: CameraDiscovery.Listener? = null
    override var isSearching: Boolean = false
        private set

    override val cameras: List<DiscoveredCamera>
        get() = manual.values.toList()

    override fun startDiscovery() {
        isSearching = false
        listener?.onCamerasUpdated(cameras)
    }

    override fun stopDiscovery() {
        isSearching = false
    }

    override fun addManualCamera(host: String, port: Int, name: String?): DiscoveredCamera {
        val cam = DiscoveredCamera.manual(host, port, name)
        manual[cam.cameraKey] = cam
        listener?.onCamerasUpdated(cameras)
        return cam
    }

    override fun removeManualCamera(key: String) {
        if (manual.remove(key) != null) listener?.onCamerasUpdated(cameras)
    }

    override fun localWifiIp(): String? {
        return try {
            val wm = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return null
            @Suppress("DEPRECATION")
            val ip = wm.connectionInfo?.ipAddress ?: 0
            if (ip == 0) return null
            String.format(
                Locale.US, "%d.%d.%d.%d",
                ip and 0xff, (ip shr 8) and 0xff, (ip shr 16) and 0xff, (ip shr 24) and 0xff,
            )
        } catch (_: Throwable) {
            null
        }
    }
}
