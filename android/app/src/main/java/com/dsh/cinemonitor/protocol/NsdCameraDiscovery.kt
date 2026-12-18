package com.dsh.cinemonitor.protocol

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import java.net.DatagramPacket
import java.net.MulticastSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.util.Locale
import java.util.Random

/**
 * 真实相机发现实现（对齐 iPad `CMBonjourDiscovery.m`）：
 * - 首选 `NsdManager.discoverServices("_bmd-cam-control._tcp.", PROTOCOL_DNS_SD)`，逐个 `resolveService`；
 * - 扫描期间持有 `WifiManager.MulticastLock`，`stopDiscovery()` 立即释放；
 * - TXT 解析 `name` / `model_name` / `slate_name`；显示名与 iPad 一致：
 *   `base = name ?: model_name ?: ipv4`，若 `slate_name` 非空且不等于 `base` 则为 `"$base ($slate_name)"`；
 * - `cameraKey = CameraDiscovery.normalizedCameraKey(serviceName)`；
 * - EMUI 上 NSD 失败或 2.5s 无响应时，回退自实现 mDNS 组播查询（224.0.0.251:5353，仅 IPv4）；
 * - 手动 IP 条目（key `manual-<host>:<port>`）与发现条目合并：发现条目在前、手动条目在后，组内按显示名忽略大小写排序；
 * - [Listener] 回调全部在主线程触发。
 */
class NsdCameraDiscovery(context: Context) : CameraDiscovery {

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val nsdManager: NsdManager? =
        try {
            appContext.getSystemService(Context.NSD_SERVICE) as? NsdManager
        } catch (_: Throwable) {
            null
        }
    private val wifiManager: WifiManager? =
        try {
            appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        } catch (_: Throwable) {
            null
        }

    private val stateLock = Any()
    private val manualMap = LinkedHashMap<String, DiscoveredCamera>()
    private val discoveredMap = LinkedHashMap<String, DiscoveredCamera>()

    override var listener: CameraDiscovery.Listener? = null

    @Volatile
    override var isSearching: Boolean = false
        private set

    private var multicastLock: WifiManager.MulticastLock? = null
    private var nsdStarted = false
    private var resolveInFlight = false
    private val resolveQueue = ArrayDeque<NsdServiceInfo>()
    private var fallbackProbe: MulticastMdnsProbe? = null
    private var startEpoch = 0L

    private val fallbackTrigger = Runnable {
        if (isSearching && snapshotDiscovered().isEmpty() && fallbackProbe == null) {
            startMulticastFallback()
        }
    }

    private val discoveryListener = object : NsdManager.DiscoveryListener {
        override fun onDiscoveryStarted(regType: String) = Unit

        override fun onServiceFound(serviceInfo: NsdServiceInfo) {
            mainHandler.post {
                if (!isSearching) return@post
                resolveQueue.addLast(serviceInfo)
                resolveNext()
            }
        }

        override fun onServiceLost(serviceInfo: NsdServiceInfo) {
            mainHandler.post {
                if (!isSearching) return@post
                val key = CameraDiscovery.normalizedCameraKey(serviceInfo.serviceName ?: "")
                synchronized(stateLock) { discoveredMap.remove(key) }
                notifyUpdated()
            }
        }

        override fun onDiscoveryStopped(serviceType: String) = Unit

        override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
            mainHandler.post {
                if (!isSearching) return@post
                nsdStarted = false
                notifyDiscoveryError("Bonjour 服务搜索失败（错误码 $errorCode）")
                // 回退自实现组播 mDNS 查询
                startMulticastFallback()
            }
        }

        override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
    }

    private val resolveListener = object : NsdManager.ResolveListener {
        override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
            mainHandler.post {
                resolveInFlight = false
                resolveNext()
            }
        }

        override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
            mainHandler.post {
                resolveInFlight = false
                if (isSearching) {
                    handleResolvedService(serviceInfo)
                }
                resolveNext()
            }
        }
    }

    override val cameras: List<DiscoveredCamera>
        get() {
            val merged = LinkedHashMap<String, DiscoveredCamera>()
            synchronized(stateLock) {
                merged.putAll(manualMap)
                merged.putAll(discoveredMap)
            }
            // 对齐 ObjC：discovered(false) 排在 manual(true) 之前；同组按 displayName 忽略大小写升序。
            return merged.values.sortedWith { a, b ->
                if (a.isManual != b.isManual) {
                    if (a.isManual) 1 else -1
                } else {
                    a.displayName.compareTo(b.displayName, ignoreCase = true)
                }
            }
        }

    override fun startDiscovery() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            startDiscoveryInternal()
        } else {
            mainHandler.post { startDiscoveryInternal() }
        }
    }

    private fun startDiscoveryInternal() {
        stopDiscoveryInternal()
        isSearching = true
        val epoch = ++startEpoch
        acquireMulticastLock()

        val mgr = nsdManager
        if (mgr == null) {
            notifyDiscoveryError("设备不支持 NSD 服务发现，已切换组播发现")
            startMulticastFallback()
            notifyUpdated()
            return
        }
        nsdStarted = false
        try {
            mgr.discoverServices(CameraDiscovery.SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discoveryListener)
            nsdStarted = true
        } catch (_: Throwable) {
            notifyDiscoveryError("Bonjour 服务搜索失败，已切换组播发现")
            startMulticastFallback()
        }
        mainHandler.postDelayed(fallbackTrigger, NSD_FALLBACK_DELAY_MS)
        notifyUpdated()
        if (epoch != startEpoch) return
    }

    override fun stopDiscovery() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            stopDiscoveryInternal()
        } else {
            mainHandler.post { stopDiscoveryInternal() }
        }
    }

    private fun stopDiscoveryInternal() {
        isSearching = false
        startEpoch++
        mainHandler.removeCallbacks(fallbackTrigger)
        if (nsdStarted) {
            nsdStarted = false
            try {
                nsdManager?.stopServiceDiscovery(discoveryListener)
            } catch (_: Throwable) {
            }
        }
        resolveQueue.clear()
        resolveInFlight = false
        fallbackProbe?.stop()
        fallbackProbe = null
        releaseMulticastLock()
    }

    private fun resolveNext() {
        if (!isSearching || resolveInFlight) return
        val info = resolveQueue.removeFirstOrNull() ?: return
        val mgr = nsdManager ?: return
        resolveInFlight = true
        try {
            @Suppress("DEPRECATION")
            mgr.resolveService(info, resolveListener)
        } catch (_: Throwable) {
            resolveInFlight = false
            resolveNext()
        }
    }

    private fun handleResolvedService(info: NsdServiceInfo) {
        val ipv4 = extractIPv4(info) ?: return
        val port = if (info.port > 0) info.port else CameraDiscovery.DEFAULT_PORT
        val attrs: Map<String, ByteArray>? = try {
            @Suppress("DEPRECATION")
            info.attributes
        } catch (_: Throwable) {
            null
        }
        fun txt(key: String): String? {
            val raw = attrs?.get(key) ?: attrs?.entries?.firstOrNull { it.key.equals(key, ignoreCase = true) }?.value
            if (raw == null || raw.isEmpty()) return null
            return String(raw, Charsets.UTF_8).takeIf { it.isNotEmpty() }
        }
        val serviceName = info.serviceName ?: return
        val camera = buildCamera(
            serviceName = serviceName,
            host = ipv4,
            port = port,
            txtName = txt("name"),
            modelName = txt("model_name"),
            slateName = txt("slate_name"),
        )
        synchronized(stateLock) { discoveredMap[camera.cameraKey] = camera }
        notifyUpdated()
    }

    private fun extractIPv4(info: NsdServiceInfo): String? {
        return try {
            @Suppress("DEPRECATION")
            val host: InetAddress? = info.host
            when (host) {
                is Inet4Address -> host.hostAddress
                else -> null // 仅接受 IPv4（与 iPad extractIPv4AddressFromAddresses 一致）
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun buildCamera(
        serviceName: String,
        host: String,
        port: Int,
        txtName: String?,
        modelName: String?,
        slateName: String?,
    ): DiscoveredCamera {
        val baseName = when {
            !txtName.isNullOrEmpty() -> txtName
            !modelName.isNullOrEmpty() -> modelName
            else -> host
        }
        val displayName = if (!slateName.isNullOrEmpty() && slateName != baseName) {
            "$baseName ($slateName)"
        } else {
            baseName
        }
        val key = CameraDiscovery.normalizedCameraKey(serviceName)
        return DiscoveredCamera(
            cameraKey = key,
            serviceName = serviceName,
            displayName = displayName,
            modelName = modelName,
            slateName = slateName,
            host = host,
            port = if (port > 0) port else CameraDiscovery.DEFAULT_PORT,
            isManual = false,
        )
    }

    override fun addManualCamera(host: String, port: Int, name: String?): DiscoveredCamera {
        val resolvedPort = if (port > 0) port else CameraDiscovery.DEFAULT_PORT
        val cam = DiscoveredCamera.manual(host, resolvedPort, name)
        synchronized(stateLock) { manualMap[cam.cameraKey] = cam }
        notifyUpdated()
        return cam
    }

    override fun removeManualCamera(key: String) {
        if (key.isEmpty()) return
        val removed = synchronized(stateLock) { manualMap.remove(key) != null }
        if (removed) notifyUpdated()
    }

    override fun localWifiIp(): String? {
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return null
            var fallback: String? = null
            for (nif in java.util.Collections.list(ifaces)) {
                try {
                    if (!nif.isUp || nif.isLoopback) continue
                    val name = nif.name.lowercase(Locale.ROOT)
                    for (addr in java.util.Collections.list(nif.inetAddresses)) {
                        if (addr is Inet4Address && !addr.isLoopbackAddress) {
                            val ip = addr.hostAddress ?: continue
                            if (name.startsWith("wlan") || name.startsWith("swlan")) return ip
                            if (name.startsWith("eth") || name.startsWith("ap") || name.startsWith("wifi")) {
                                if (fallback == null) fallback = ip
                            } else if (fallback == null && !addr.isLinkLocalAddress) {
                                fallback = ip
                            }
                        }
                    }
                } catch (_: Throwable) {
                }
            }
            if (fallback != null) return fallback
        } catch (_: Throwable) {
        }
        return try {
            @Suppress("DEPRECATION")
            val ip = wifiManager?.connectionInfo?.ipAddress ?: 0
            if (ip == 0) null
            else String.format(
                Locale.US, "%d.%d.%d.%d",
                ip and 0xff, (ip shr 8) and 0xff, (ip shr 16) and 0xff, (ip shr 24) and 0xff,
            )
        } catch (_: Throwable) {
            null
        }
    }

    // -------------------------------------------------------------------------
    // MulticastLock / fallback mDNS
    // -------------------------------------------------------------------------

    private fun acquireMulticastLock() {
        releaseMulticastLock()
        try {
            val lock = wifiManager?.createMulticastLock("cm_nsd_discovery")
            if (lock != null) {
                lock.setReferenceCounted(false)
                lock.acquire()
                multicastLock = lock
            }
        } catch (_: Throwable) {
            multicastLock = null
        }
    }

    private fun releaseMulticastLock() {
        val lock = multicastLock ?: return
        multicastLock = null
        try {
            if (lock.isHeld) lock.release()
        } catch (_: Throwable) {
        }
    }

    private fun snapshotDiscovered(): List<DiscoveredCamera> = synchronized(stateLock) { discoveredMap.values.toList() }

    private fun startMulticastFallback() {
        if (fallbackProbe != null || !isSearching) return
        val probe = MulticastMdnsProbe(CameraDiscovery.SERVICE_TYPE) { serviceName, host, port, txt ->
            mainHandler.post {
                if (!isSearching) return@post
                val camera = buildCamera(
                    serviceName = serviceName,
                    host = host,
                    port = port,
                    txtName = txt["name"]?.takeIf { it.isNotEmpty() },
                    modelName = txt["model_name"]?.takeIf { it.isNotEmpty() },
                    slateName = txt["slate_name"]?.takeIf { it.isNotEmpty() },
                )
                synchronized(stateLock) { discoveredMap[camera.cameraKey] = camera }
                notifyUpdated()
            }
        }
        fallbackProbe = probe
        probe.start()
    }

    private fun notifyDiscoveryError(message: String) {
        val l = listener ?: return
        if (Looper.myLooper() == Looper.getMainLooper()) {
            l.onDiscoveryError(message)
        } else {
            mainHandler.post { listener?.onDiscoveryError(message) }
        }
    }

    private fun notifyUpdated() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            listener?.onCamerasUpdated(cameras)
        } else {
            mainHandler.post { listener?.onCamerasUpdated(cameras) }
        }
    }

    companion object {
        const val NSD_FALLBACK_DELAY_MS = 2500L
    }
}

/**
 * 自实现 mDNS 组播发现回退（224.0.0.251:5353，仅 IPv4）。
 * 周期发送 `_bmd-cam-control._tcp.local` PTR 查询（QU 位置 1，可收单播应答；若 5353 可绑定则同时收组播应答），
 * 汇集 SRV/TXT/A 记录；解析出完整相机后回调 `(serviceName, ipv4, port, txt)`。
 */
internal class MulticastMdnsProbe(
    private val serviceType: String,
    private val onService: (serviceName: String, host: String, port: Int, txt: Map<String, String>) -> Unit,
) {
    private val running = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile
    private var socket: MulticastSocket? = null
    private var thread: Thread? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        val t = Thread({ runLoop() }, "cm-mdns-probe")
        t.isDaemon = true
        thread = t
        t.start()
    }

    fun stop() {
        running.set(false)
        try {
            socket?.close()
        } catch (_: Throwable) {
        }
        thread?.interrupt()
        thread = null
    }

    private class SrvEntry(val port: Int, val target: String, val instanceName: String)

    private fun runLoop() {
        val baseName = serviceType.trimEnd('.').lowercase(Locale.ROOT) + ".local"
        val instanceSuffix = ".$baseName"
        val group = try {
            InetAddress.getByName(MdnsPacket.MDNS_GROUP)
        } catch (_: Throwable) {
            running.set(false)
            return
        }
        val sock = openSocket(group) ?: run {
            running.set(false)
            return
        }
        socket = sock
        val groupAddr = InetSocketAddress(group, MdnsPacket.MDNS_PORT)
        val srvMap = HashMap<String, SrvEntry>()
        val txtMap = HashMap<String, Map<String, String>>()
        val aMap = HashMap<String, String>()
        val random = Random()
        var txId = random.nextInt(0x10000)
        var lastSend = 0L
        val buf = ByteArray(9000)
        try {
            while (running.get()) {
                val now = System.nanoTime() / 1_000_000L
                if (lastSend == 0L || now - lastSend >= QUERY_INTERVAL_MS) {
                    val query = MdnsPacket.buildPtrQuery(serviceType, txId)
                    txId = (txId + 1) and 0xFFFF
                    try {
                        sock.send(DatagramPacket(query, query.size, groupAddr))
                    } catch (_: Throwable) {
                    }
                    lastSend = now
                }
                val packet = DatagramPacket(buf, buf.size)
                try {
                    sock.soTimeout = 300
                    sock.receive(packet)
                } catch (_: SocketTimeoutException) {
                    continue
                } catch (_: Throwable) {
                    if (!running.get()) break else continue
                }
                val msg = MdnsPacket.parse(buf.copyOf(packet.length)) ?: continue
                if (!msg.isResponse) continue
                var changed = false
                for (rec in msg.records) {
                    val recNameLower = rec.name.lowercase(Locale.ROOT)
                    when (rec.type) {
                        MdnsPacket.TYPE_PTR -> {
                            // PTR 记录名称可能被压缩指针表示，比较时忽略大小写
                            if (recNameLower == baseName && rec.targetName != null) {
                                changed = true
                            }
                        }
                        MdnsPacket.TYPE_SRV -> if (rec.targetName != null && recNameLower.endsWith(instanceSuffix)) {
                            srvMap[recNameLower] = SrvEntry(rec.srvPort, rec.targetName.lowercase(Locale.ROOT), rec.name)
                            changed = true
                        }
                        MdnsPacket.TYPE_TXT -> if (recNameLower.endsWith(instanceSuffix)) {
                            txtMap[recNameLower] = parseTxt(rec.txtEntries)
                            changed = true
                        }
                        MdnsPacket.TYPE_A -> if (rec.ipv4 != null) {
                            aMap[recNameLower] = rec.ipv4
                            changed = true
                        }
                    }
                }
                if (!changed) continue
                for ((instanceLower, srv) in srvMap) {
                    val ip = aMap[srv.target] ?: continue
                    val rawInstance = srv.instanceName
                    val serviceName = if (rawInstance.length > instanceSuffix.length) {
                        rawInstance.substring(0, rawInstance.length - instanceSuffix.length)
                    } else {
                        instanceLower.removeSuffix(instanceSuffix).ifEmpty { instanceLower }
                    }
                    val port = if (srv.port > 0) srv.port else CameraDiscovery.DEFAULT_PORT
                    onService(serviceName, ip, port, txtMap[instanceLower] ?: emptyMap())
                }
            }
        } finally {
            try {
                sock.close()
            } catch (_: Throwable) {
            }
        }
    }

    private fun parseTxt(entries: List<String>): Map<String, String> {
        val out = HashMap<String, String>()
        for (e in entries) {
            val idx = e.indexOf('=')
            if (idx < 0) {
                if (e.isNotEmpty()) out[e] = ""
            } else {
                val k = e.substring(0, idx)
                val v = e.substring(idx + 1)
                if (k.isNotEmpty()) out[k] = v
            }
        }
        return out
    }

    private fun openSocket(group: InetAddress): MulticastSocket? {
        // 先尝试绑定 5353（可收到组播应答）；失败则绑定临时端口（借助 QU 位获得单播应答）。
        try {
            val s = MulticastSocket(null)
            s.reuseAddress = true
            s.bind(InetSocketAddress(MdnsPacket.MDNS_PORT))
            try {
                s.joinGroup(group)
            } catch (_: Throwable) {
            }
            return s
        } catch (_: Throwable) {
        }
        try {
            val s = MulticastSocket()
            try {
                s.joinGroup(group)
            } catch (_: Throwable) {
            }
            return s
        } catch (_: Throwable) {
            return null
        }
    }

    companion object {
        const val QUERY_INTERVAL_MS = 2000L
    }
}
