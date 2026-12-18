package com.dsh.cinemonitor.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities

/**
 * 网络可用性监听（诊断日志 + 切网状态记录）。
 *
 * 说明：WebRTC 媒体层的 ICE/DTLS 失败检测与协议层的 12s 看门狗/指数退避重连负责真正的恢复；
 * 本类只负责把网络变化记入诊断（Wi-Fi ↔ 蜂窝/断网），不直接干预协议状态机（[ProtocolEngine] 冻结契约无网络事件入口）。
 * 回调在 ConnectivityManager 线程触发，调用方自行切主线程。
 */
class NetworkMonitor(context: Context, private val onEvent: (event: String) -> Unit) {

    private val cm: ConnectivityManager? = try {
        context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    } catch (_: Throwable) {
        null
    }

    @Volatile
    private var registered = false
    @Volatile
    private var lastTransport: String? = null

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            emit("available")
        }

        override fun onLost(network: Network) {
            emit("lost")
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            val name = transportName(networkCapabilities)
            if (name != lastTransport) {
                lastTransport = name
                emit("transport=$name")
            }
        }
    }

    private fun emit(event: String) {
        try {
            onEvent(event)
        } catch (_: Throwable) {
        }
    }

    fun start() {
        if (registered) return
        try {
            cm?.registerDefaultNetworkCallback(callback)
            registered = cm != null
        } catch (_: Throwable) {
            registered = false
        }
    }

    fun stop() {
        if (!registered) return
        try {
            cm?.unregisterNetworkCallback(callback)
        } catch (_: Throwable) {
        }
        registered = false
    }

    companion object {
        fun transportName(caps: NetworkCapabilities): String = when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "vpn"
            else -> "other"
        }
    }
}
