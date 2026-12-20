package com.dsh.cinemonitor.protocol

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.net.DatagramPacket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.util.Collections
import java.util.Locale
import java.util.Random
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 真实相机发现实现（NsdManager + MulticastLock + 组播 mDNS 回退）。
 *
 * 每次扫描拥有独立代际，旧 NSD/解析/回退回调会被丢弃；归一化 cameraKey 下保留最新有效
 * 服务实例，避免同 UUID 的 `(2)` 别名或迟到回调覆盖动态 SRV 端口。回退缓存按 TTL 过期，
 * 网络变化时重建传输并清除旧发现结果，手动条目始终保留。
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
    private val connectivityManager: ConnectivityManager? =
        try {
            appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        } catch (_: Throwable) {
            null
        }

    private val stateLock = Any()
    private val registry = CameraDiscoveryRegistry()
    private val updateLock = Any()

    @Volatile
    override var listener: CameraDiscovery.Listener? = null

    @Volatile
    override var isSearching: Boolean = false
        private set

    private var multicastLock: WifiManager.MulticastLock? = null

    private var discoveryGeneration = 0L
    private var orderSeq = 0L

    private var nsdListenerToken = 0L
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private var nsdStarted = false
    private var nsdRetries = 0
    private var nsdRetryScheduled = false
    private val knownNsdServices = HashSet<String>()
    private val knownNsdServiceNames = LinkedHashMap<String, String>()
    private val resolvedOrders = HashMap<String, Long>()
    private val exactSrvQueryLimiter = ExactSrvQueryRateLimiter(EXACT_SRV_QUERY_MIN_INTERVAL_MS)

    private val resolveQueue = ArrayDeque<PendingResolve>()
    private var activeResolve: ActiveResolve? = null
    private var resolveTokenSeq = 0L

    private var fallbackProbe: MulticastMdnsProbe? = null
    private var fallbackTokenSeq = 0L
    private var fallbackToken = 0L
    private var fallbackRestartAttempt = 0
    private var fallbackRestartScheduled = false

    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var currentNetwork: Network? = null
    private var currentNetworkFingerprint: String? = null

    private val scheduledTasks = LinkedHashSet<Runnable>()
    private var updateScheduled = false
    private var lastNotifiedListener: CameraDiscovery.Listener? = null
    private var lastNotifiedCameras: List<DiscoveredCamera>? = null
    private var lastErrorGeneration = -1L
    private var lastErrorMessage: String? = null

    private val updateRunnable = Runnable { deliverLatestUpdate() }

    override val cameras: List<DiscoveredCamera>
        get() = synchronized(stateLock) { registry.cameras() }

    override fun startDiscovery() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            startDiscoveryInternal()
        } else {
            mainHandler.post { startDiscoveryInternal() }
        }
    }

    private fun startDiscoveryInternal() {
        resetTransport(clearDiscovered = true, releaseLock = true)
        isSearching = true
        orderSeq = 0
        lastErrorGeneration = -1
        lastErrorMessage = null
        val generation = discoveryGeneration
        startTransport(generation)
        notifyUpdated()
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
        resetTransport(clearDiscovered = true, releaseLock = true)
    }

    private fun startTransport(generation: Long) {
        acquireMulticastLock()
        startNetworkMonitor(generation)
        nsdRetries = 0
        nsdRetryScheduled = false
        fallbackRestartAttempt = 0
        fallbackRestartScheduled = false
        startNsd(generation)
        nextSrvRefreshMs = monotonicMs() + 6000L
        scheduleTask(generation, NSD_FALLBACK_DELAY_MS) { startFallback(generation) }
        scheduleExpirySweep(generation)
    }

    private fun resetTransport(clearDiscovered: Boolean, releaseLock: Boolean): Boolean {
        discoveryGeneration++
        stopNetworkMonitor()
        cancelScheduledTasks()

        nsdListenerToken++
        stopNsdListenerInternal()
        knownNsdServices.clear()
        knownNsdServiceNames.clear()
        exactSrvQueryLimiter.clear()
        resolvedOrders.clear()
        resolveQueue.clear()
        activeResolve = null
        resolveTokenSeq++

        stopFallbackInternal()

        val changed = if (clearDiscovered) {
            synchronized(stateLock) { registry.clearDiscovered() }
        } else {
            false
        }
        if (releaseLock) releaseMulticastLock()
        return changed
    }

    private fun isCurrent(generation: Long): Boolean =
        isSearching && generation == discoveryGeneration

    private fun scheduleTask(generation: Long, delayMs: Long, block: () -> Unit) {
        val runnable = object : Runnable {
            override fun run() {
                scheduledTasks.remove(this)
                if (isCurrent(generation)) block()
            }
        }
        scheduledTasks.add(runnable)
        mainHandler.postDelayed(runnable, delayMs)
    }

    private fun cancelScheduledTasks() {
        val tasks = scheduledTasks.toList()
        scheduledTasks.clear()
        for (task in tasks) mainHandler.removeCallbacks(task)
        nsdRetryScheduled = false
        fallbackRestartScheduled = false
    }

    // -------------------------------------------------------------------------
    // NSD discovery / resolve
    // -------------------------------------------------------------------------

    private fun startNsd(generation: Long) {
        if (!isCurrent(generation)) return
        val manager = nsdManager
        if (manager == null) {
            notifyErrorOnce(generation, "设备不支持 NSD 服务发现，已切换组播发现")
            startFallback(generation)
            return
        }

        val listenerToken = ++nsdListenerToken
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {
                mainHandler.post {
                    if (!isCurrentListener(generation, listenerToken)) return@post
                    nsdStarted = true
                    nsdRetries = 0
                }
            }

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                mainHandler.post {
                    if (!isCurrentListener(generation, listenerToken)) return@post
                    handleServiceFound(serviceInfo)
                }
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                mainHandler.post {
                    if (!isCurrentListener(generation, listenerToken)) return@post
                    handleServiceLost(serviceInfo)
                }
            }

            override fun onDiscoveryStopped(serviceType: String) {
                mainHandler.post {
                    if (!isCurrentListener(generation, listenerToken)) return@post
                    nsdListenerToken++
                    nsdStarted = false
                    discoveryListener = null
                    startFallback(generation)
                    scheduleNsdRetry(generation)
                }
            }

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                mainHandler.post {
                    if (!isCurrentListener(generation, listenerToken)) return@post
                    nsdListenerToken++
                    nsdStarted = false
                    discoveryListener = null
                    notifyErrorOnce(generation, "Bonjour 服务搜索失败（错误码 $errorCode），已切换组播发现")
                    startFallback(generation)
                    scheduleNsdRetry(generation)
                }
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                mainHandler.post {
                    if (isCurrentListener(generation, listenerToken)) {
                        nsdStarted = false
                    }
                }
            }
        }

        discoveryListener = listener
        nsdStarted = false
        try {
            manager.discoverServices(CameraDiscovery.SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
            nsdStarted = true
        } catch (_: Throwable) {
            if (nsdListenerToken == listenerToken) discoveryListener = null
            nsdStarted = false
            notifyErrorOnce(generation, "Bonjour 服务搜索失败，已切换组播发现")
            startFallback(generation)
            scheduleNsdRetry(generation)
        }
    }

    private fun isCurrentListener(generation: Long, listenerToken: Long): Boolean =
        isCurrent(generation) && listenerToken == nsdListenerToken

    private fun stopNsdListenerInternal() {
        nsdListenerToken++
        val listener = discoveryListener
        discoveryListener = null
        val wasStarted = nsdStarted
        nsdStarted = false
        if (listener != null && wasStarted) {
            try {
                nsdManager?.stopServiceDiscovery(listener)
            } catch (_: Throwable) {
            }
        }
    }

    private fun scheduleNsdRetry(generation: Long) {
        if (!isCurrent(generation) || nsdRetryScheduled || nsdRetries >= MAX_NSD_START_RETRIES) return
        nsdRetries++
        nsdRetryScheduled = true
        scheduleTask(generation, NSD_RETRY_DELAY_MS) {
            nsdRetryScheduled = false
            stopNsdListenerInternal()
            startNsd(generation)
        }
    }

    private fun handleServiceFound(info: NsdServiceInfo) {
        val serviceName = safeServiceName(info) ?: return
        val identity = nsdIdentity(serviceName)
        knownNsdServices.add(identity)
        knownNsdServiceNames[identity] = serviceName
        requestExactSrvQuery(discoveryGeneration, serviceName)
        val order = ++orderSeq
        val request = PendingResolve(info, identity, serviceName, order, 0)

        val active = activeResolve
        if (active != null && active.request.identity == identity) {
            active.pendingRefresh = request
            return
        }

        val iterator = resolveQueue.iterator()
        while (iterator.hasNext()) {
            if (iterator.next().identity == identity) iterator.remove()
        }
        if (resolveQueue.size >= MAX_PENDING_RESOLVES) resolveQueue.removeFirst()
        resolveQueue.addLast(request)
        resolveNext()
    }

    private fun handleServiceLost(info: NsdServiceInfo) {
        val serviceName = safeServiceName(info) ?: return
        val identity = nsdIdentity(serviceName)
        knownNsdServices.remove(identity)
        knownNsdServiceNames.remove(identity)
        exactSrvQueryLimiter.forget(serviceName)
        resolvedOrders.remove(identity)

        val iterator = resolveQueue.iterator()
        while (iterator.hasNext()) {
            if (iterator.next().identity == identity) iterator.remove()
        }

        val active = activeResolve
        if (active != null) {
            if (active.request.identity == identity) {
                activeResolve = null
                resolveTokenSeq++
            } else if (active.pendingRefresh?.identity == identity) {
                active.pendingRefresh = null
            }
        }

        val changed = synchronized(stateLock) { registry.removeDiscovered(identity) }
        if (changed) notifyUpdated()
        resolveNext()
    }

    private fun resolveNext() {
        if (!isSearching || activeResolve != null) return
        val manager = nsdManager ?: return
        val generation = discoveryGeneration

        while (resolveQueue.isNotEmpty()) {
            val request = resolveQueue.removeFirst()
            if (request.identity !in knownNsdServices) continue
            if ((resolvedOrders[request.identity] ?: Long.MIN_VALUE) >= request.order) continue

            val token = ++resolveTokenSeq
            val active = ActiveResolve(request, token)
            activeResolve = active
            val listener = object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    mainHandler.post {
                        if (!isCurrent(generation) || activeResolve?.token != token) return@post
                        val refresh = activeResolve?.pendingRefresh
                        activeResolve = null
                        retryResolve(generation, request)
                        enqueueRefresh(refresh)
                        resolveNext()
                    }
                }

                override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                    mainHandler.post {
                        if (!isCurrent(generation) || activeResolve?.token != token) return@post
                        val refresh = activeResolve?.pendingRefresh
                        activeResolve = null
                        val resolved = handleResolvedService(serviceInfo, request)
                        if (!resolved) retryResolve(generation, request)
                        enqueueRefresh(refresh)
                        resolveNext()
                    }
                }
            }

            try {
                @Suppress("DEPRECATION")
                manager.resolveService(request.info, listener)
            } catch (_: Throwable) {
                if (activeResolve?.token == token) activeResolve = null
                retryResolve(generation, request)
                continue
            }

            scheduleTask(generation, RESOLVE_TIMEOUT_MS) {
                if (activeResolve?.token == token) {
                    val refresh = activeResolve?.pendingRefresh
                    activeResolve = null
                    retryResolve(generation, request)
                    enqueueRefresh(refresh)
                    resolveNext()
                }
            }
            return
        }
    }

    private fun retryResolve(generation: Long, request: PendingResolve) {
        val nextAttempt = request.attempt + 1
        if (nextAttempt >= MAX_RESOLVE_ATTEMPTS) return
        scheduleTask(generation, RESOLVE_RETRY_BASE_MS * nextAttempt) {
            if (request.identity !in knownNsdServices) return@scheduleTask
            if ((resolvedOrders[request.identity] ?: Long.MIN_VALUE) >= request.order) return@scheduleTask
            if (resolveQueue.none { it.identity == request.identity && it.order > request.order }) {
                resolveQueue.addFirst(request.copy(attempt = nextAttempt))
            }
            resolveNext()
        }
    }

    private fun enqueueRefresh(refresh: PendingResolve?) {
        if (refresh == null) return
        if (refresh.identity !in knownNsdServices) return
        if ((resolvedOrders[refresh.identity] ?: Long.MIN_VALUE) >= refresh.order) return
        resolveQueue.addFirst(refresh)
    }

    private fun handleResolvedService(info: NsdServiceInfo, request: PendingResolve): Boolean {
        val serviceName = safeServiceName(info) ?: request.serviceName
        requestExactSrvQuery(discoveryGeneration, serviceName)
        val ipv4 = extractIPv4(info) ?: return false
        val port = info.port
        if (port !in 1..65535) return false

        val attrs = readTxtAttributes(info)
        val camera = buildCamera(
            serviceName = serviceName,
            host = ipv4,
            port = port,
            txtName = attrs["name"],
            modelName = attrs["model_name"],
            slateName = attrs["slate_name"],
        )
        val identity = request.identity
        val changed = synchronized(stateLock) {
            registry.putDiscovered(camera, identity, request.order, expiresAtMs = null)
        }
        resolvedOrders[identity] = maxOf(resolvedOrders[identity] ?: Long.MIN_VALUE, request.order)
        if (changed) notifyUpdated()
        return true
    }

    private fun safeServiceName(info: NsdServiceInfo): String? =
        try {
            info.serviceName?.takeIf { it.isNotBlank() }
        } catch (_: Throwable) {
            null
        }

    private fun extractIPv4(info: NsdServiceInfo): String? {
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                val address = info.hostAddresses?.firstOrNull {
                    it is Inet4Address && !it.isAnyLocalAddress && !it.isLoopbackAddress
                }
                if (address != null) return address.hostAddress
            }
        } catch (_: Throwable) {
        }
        return try {
            @Suppress("DEPRECATION")
            val host: InetAddress? = info.host
            if (host is Inet4Address && !host.isAnyLocalAddress && !host.isLoopbackAddress) {
                host.hostAddress
            } else {
                null
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun readTxtAttributes(info: NsdServiceInfo): Map<String, String> {
        val attrs = try {
            @Suppress("DEPRECATION")
            info.attributes
        } catch (_: Throwable) {
            null
        } ?: return emptyMap()
        val result = HashMap<String, String>(attrs.size)
        for ((key, raw) in attrs) {
            val normalizedKey = key.lowercase(Locale.ROOT)
            val value = String(raw, Charsets.UTF_8).trimEnd('\u0000')
            result[normalizedKey] = value
        }
        return result
    }

    private fun buildCamera(
        serviceName: String,
        host: String,
        port: Int,
        txtName: String?,
        modelName: String?,
        slateName: String?,
    ): DiscoveredCamera {
        val cleanTxtName = txtName?.takeIf { it.isNotEmpty() && !sensitiveSlate.containsMatchIn(it) }
        val cleanModelName = modelName?.takeIf { it.isNotEmpty() }
        val cleanSlateName = slateName?.takeIf { it.isNotEmpty() && !sensitiveSlate.containsMatchIn(it) }
        val baseName = cleanTxtName ?: cleanModelName ?: host
        val displayName = if (!cleanSlateName.isNullOrEmpty() && cleanSlateName != baseName) {
            "$baseName ($cleanSlateName)"
        } else {
            baseName
        }
        return DiscoveredCamera(
            cameraKey = CameraDiscovery.normalizedCameraKey(serviceName),
            serviceName = serviceName,
            displayName = displayName,
            modelName = cleanModelName,
            slateName = cleanSlateName,
            host = host,
            port = port,
            isManual = false,
        )
    }

    // -------------------------------------------------------------------------
    // Manual cameras / network
    // -------------------------------------------------------------------------

    override fun addManualCamera(host: String, port: Int, name: String?): DiscoveredCamera {
        val resolvedPort = if (port > 0) port else CameraDiscovery.DEFAULT_PORT
        val camera = DiscoveredCamera.manual(host, resolvedPort, name)
        val changed = synchronized(stateLock) { registry.putManual(camera) }
        if (changed) notifyUpdated()
        return camera
    }

    override fun removeManualCamera(key: String) {
        if (key.isEmpty()) return
        val removed = synchronized(stateLock) { registry.removeManual(key) }
        if (removed) notifyUpdated()
    }

    override fun localWifiIp(): String? {
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
            var fallback: String? = null
            for (nif in Collections.list(interfaces)) {
                try {
                    if (!nif.isUp || nif.isLoopback) continue
                    val name = nif.name.lowercase(Locale.ROOT)
                    for (addr in Collections.list(nif.inetAddresses)) {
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
            if (ip == 0) {
                null
            } else {
                String.format(
                    Locale.US,
                    "%d.%d.%d.%d",
                    ip and 0xff,
                    (ip shr 8) and 0xff,
                    (ip shr 16) and 0xff,
                    (ip shr 24) and 0xff,
                )
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun startNetworkMonitor(generation: Long) {
        val manager = connectivityManager ?: return
        try {
            val initial = try {
                manager.activeNetwork
            } catch (_: Throwable) {
                null
            }
            currentNetwork = initial
            currentNetworkFingerprint = initial?.let {
                networkFingerprint(it, safeLinkProperties(manager, it))
            }
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    mainHandler.post {
                        if (isCurrent(generation)) handleNetworkAvailable(generation, network)
                    }
                }

                override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                    mainHandler.post {
                        if (isCurrent(generation)) handleNetworkLinkChanged(generation, network, linkProperties)
                    }
                }

                override fun onLost(network: Network) {
                    mainHandler.post {
                        if (isCurrent(generation)) handleNetworkLost(generation, network)
                    }
                }
            }
            networkCallback = callback
            manager.registerDefaultNetworkCallback(callback)
        } catch (_: Throwable) {
            networkCallback = null
            currentNetwork = null
            currentNetworkFingerprint = null
        }
    }

    private fun stopNetworkMonitor() {
        val callback = networkCallback
        networkCallback = null
        currentNetwork = null
        currentNetworkFingerprint = null
        if (callback != null) {
            try {
                connectivityManager?.unregisterNetworkCallback(callback)
            } catch (_: Throwable) {
            }
        }
    }

    private fun handleNetworkAvailable(generation: Long, network: Network) {
        val fingerprint = networkFingerprint(network, safeLinkProperties(connectivityManager, network))
        if (currentNetwork == network && currentNetworkFingerprint == fingerprint) return
        restartForNetworkChange(generation)
    }

    private fun handleNetworkLinkChanged(generation: Long, network: Network, linkProperties: LinkProperties) {
        val fingerprint = networkFingerprint(network, linkProperties)
        if (currentNetwork == network && currentNetworkFingerprint == fingerprint) return
        restartForNetworkChange(generation)
    }

    private fun handleNetworkLost(generation: Long, network: Network) {
        val active = currentNetwork
        if (active != null && active != network) return
        currentNetwork = null
        currentNetworkFingerprint = null
        restartForNetworkChange(generation)
    }

    private fun restartForNetworkChange(generation: Long) {
        if (!isCurrent(generation)) return
        val changed = resetTransport(clearDiscovered = true, releaseLock = false)
        val newGeneration = discoveryGeneration
        orderSeq = 0
        if (changed) notifyUpdated()
        startTransport(newGeneration)
    }

    private fun safeLinkProperties(manager: ConnectivityManager?, network: Network): LinkProperties? =
        try {
            manager?.getLinkProperties(network)
        } catch (_: Throwable) {
            null
        }

    private fun networkFingerprint(network: Network, linkProperties: LinkProperties?): String {
        val builder = StringBuilder(network.toString())
        if (linkProperties != null) {
            builder.append('|').append(linkProperties.interfaceName ?: "")
            for (address in linkProperties.linkAddresses) {
                builder.append('|').append(address.toString())
            }
            for (dns in linkProperties.dnsServers) {
                builder.append('|').append(dns.hostAddress ?: "")
            }
        }
        return builder.toString()
    }

    // -------------------------------------------------------------------------
    // MulticastLock / fallback mDNS
    // -------------------------------------------------------------------------

    private fun acquireMulticastLock() {
        try {
            if (multicastLock?.isHeld == true) return
        } catch (_: Throwable) {
        }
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

    private fun startFallback(generation: Long) {
        if (!isCurrent(generation) || fallbackProbe != null) return
        val token = ++fallbackTokenSeq
        fallbackToken = token
        val probe = MulticastMdnsProbe(
            serviceType = CameraDiscovery.SERVICE_TYPE,
            onService = { service ->
                mainHandler.post {
                    if (isCurrent(generation) && fallbackToken == token) {
                        handleFallbackService(service)
                    }
                }
            },
            onServiceRemoved = { _, serviceName ->
                mainHandler.post {
                    if (isCurrent(generation) && fallbackToken == token) {
                        handleFallbackRemoved(serviceName)
                    }
                }
            },
            onStopped = {
                mainHandler.post {
                    if (isCurrent(generation) && fallbackToken == token) {
                        fallbackProbe = null
                        fallbackToken = 0
                        scheduleFallbackRestart(generation)
                    }
                }
            },
        )
        fallbackProbe = probe
        if (probe.start()) {
            for (serviceName in knownNsdServiceNames.values) {
                probe.requestSrvQuery(serviceName)
            }
        } else {
            fallbackProbe = null
            fallbackToken = 0
            scheduleFallbackRestart(generation)
        }
    }

    private fun stopFallbackInternal() {
        fallbackTokenSeq++
        fallbackToken = 0
        val probe = fallbackProbe
        fallbackProbe = null
        try {
            probe?.stop()
        } catch (_: Throwable) {
        }
    }

    private fun scheduleFallbackRestart(generation: Long) {
        if (!isCurrent(generation) || fallbackRestartScheduled) return
        fallbackRestartScheduled = true
        val attempt = fallbackRestartAttempt.coerceAtMost(3)
        val delay = (FALLBACK_RESTART_BASE_MS shl attempt).coerceAtMost(FALLBACK_RESTART_MAX_MS)
        fallbackRestartAttempt = (attempt + 1).coerceAtMost(3)
        scheduleTask(generation, delay) {
            fallbackRestartScheduled = false
            startFallback(generation)
        }
    }

    private fun handleFallbackService(service: MdnsService) {
        if (service.port !in 1..65535 || service.host.isBlank() || service.serviceName.isBlank()) return
        fallbackRestartAttempt = 0
        val camera = buildCamera(
            serviceName = service.serviceName,
            host = service.host,
            port = service.port,
            txtName = service.txt["name"],
            modelName = service.txt["model_name"],
            slateName = service.txt["slate_name"],
        )
        val order = ++orderSeq
        val identity = mdnsIdentity(service.serviceName)
        val changed = synchronized(stateLock) {
            registry.putDiscovered(camera, identity, order, service.expiresAtMs)
        }
        if (changed) notifyUpdated()
    }

    private fun handleFallbackRemoved(serviceName: String) {
        val identity = mdnsIdentity(serviceName)
        val changed = synchronized(stateLock) { registry.removeDiscovered(identity) }
        if (changed) notifyUpdated()
    }

    private fun requestExactSrvQuery(generation: Long, serviceName: String) {
        if (!isCurrent(generation) || serviceName.isBlank()) return
        val probe = fallbackProbe ?: run {
            startFallback(generation)
            fallbackProbe
        } ?: return
        if (!exactSrvQueryLimiter.shouldSend(serviceName, monotonicMs())) return
        probe.requestSrvQuery(serviceName)
    }

    private var nextSrvRefreshMs = 0L

    private fun scheduleExpirySweep(generation: Long) {
        scheduleTask(generation, EXPIRY_SWEEP_MS) {
            val now = monotonicMs()
            if (now >= nextSrvRefreshMs) {
                nextSrvRefreshMs = now + 6000L
                val live = cameras.filterNot { it.isManual }
                if (live.isEmpty() && activeResolve == null && !nsdRetryScheduled) {
                    // A long-running empty NSD browse can miss a camera launched later.
                    // Keep the multicast listener alive while restarting only Android NSD.
                    stopNsdListenerInternal()
                    knownNsdServices.clear()
                    knownNsdServiceNames.clear()
                    resolvedOrders.clear()
                    resolveQueue.clear()
                    startNsd(generation)
                }
                live.take(16).forEach { requestExactSrvQuery(generation, it.serviceName) }
            }
            val changed = synchronized(stateLock) { registry.pruneExpired(now) }
            if (changed) notifyUpdated()
            scheduleExpirySweep(generation)
        }
    }

    // -------------------------------------------------------------------------
    // Main-thread callbacks / notifications
    // -------------------------------------------------------------------------

    private fun notifyErrorOnce(generation: Long, message: String) {
        if (!isCurrent(generation)) return
        if (lastErrorGeneration == generation && lastErrorMessage == message) return
        lastErrorGeneration = generation
        lastErrorMessage = message
        if (Looper.myLooper() == Looper.getMainLooper()) {
            if (isCurrent(generation)) listener?.onDiscoveryError(message)
        } else {
            mainHandler.post {
                if (isCurrent(generation)) listener?.onDiscoveryError(message)
            }
        }
    }

    private fun notifyUpdated() {
        synchronized(updateLock) {
            if (updateScheduled) return
            updateScheduled = true
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            deliverLatestUpdate()
        } else {
            mainHandler.post(updateRunnable)
        }
    }

    private fun deliverLatestUpdate() {
        synchronized(updateLock) { updateScheduled = false }
        val currentListener = listener ?: return
        val snapshot = cameras
        synchronized(updateLock) {
            if (currentListener === lastNotifiedListener && snapshot == lastNotifiedCameras) return
            lastNotifiedListener = currentListener
            lastNotifiedCameras = snapshot
        }
        currentListener.onCamerasUpdated(snapshot)
    }

    private fun nsdIdentity(serviceName: String): String =
        "nsd:" + serviceName.trim().lowercase(Locale.ROOT)

    private fun mdnsIdentity(serviceName: String): String =
        "mdns:" + serviceName.trim().lowercase(Locale.ROOT)

    companion object {
        const val NSD_FALLBACK_DELAY_MS = 2500L
        private const val RESOLVE_TIMEOUT_MS = 3000L
        private const val RESOLVE_RETRY_BASE_MS = 350L
        private const val MAX_RESOLVE_ATTEMPTS = 3
        private const val MAX_PENDING_RESOLVES = 64
        private const val NSD_RETRY_DELAY_MS = 700L
        private const val MAX_NSD_START_RETRIES = 2
        private const val FALLBACK_RESTART_BASE_MS = 1000L
        private const val FALLBACK_RESTART_MAX_MS = 5000L
        private const val EXPIRY_SWEEP_MS = 1000L
        private const val EXACT_SRV_QUERY_MIN_INTERVAL_MS = 1500L

        private fun monotonicMs(): Long = System.nanoTime() / 1_000_000L
    }

    private data class PendingResolve(
        val info: NsdServiceInfo,
        val identity: String,
        val serviceName: String,
        val order: Long,
        val attempt: Int,
    )

    private class ActiveResolve(
        val request: PendingResolve,
        val token: Long,
        var pendingRefresh: PendingResolve? = null,
    )
}

internal class ExactSrvQueryRateLimiter(
    private val minIntervalMs: Long = 1500L,
    private val maxEntries: Int = 64,
) {
    private val lastSentAt = LinkedHashMap<String, Long>()

    fun shouldSend(serviceName: String, nowMs: Long): Boolean {
        val key = normalize(serviceName)
        if (key.isEmpty()) return false
        val last = lastSentAt[key]
        if (last != null && nowMs >= last && nowMs - last < minIntervalMs) return false
        lastSentAt.remove(key)
        lastSentAt[key] = nowMs
        trim(nowMs)
        return true
    }

    fun forget(serviceName: String) {
        lastSentAt.remove(normalize(serviceName))
    }

    fun clear() {
        lastSentAt.clear()
    }

    private fun trim(nowMs: Long) {
        val limit = maxEntries.coerceAtLeast(1)
        if (lastSentAt.size <= limit) return
        val iterator = lastSentAt.entries.iterator()
        while (iterator.hasNext() && lastSentAt.size > limit) {
            val entry = iterator.next()
            val expired = nowMs < entry.value || nowMs - entry.value >= minIntervalMs
            if (expired) iterator.remove()
        }
        while (lastSentAt.size > limit) {
            val iterator = lastSentAt.entries.iterator()
            if (!iterator.hasNext()) break
            iterator.next()
            iterator.remove()
        }
    }

    private fun normalize(serviceName: String): String =
        serviceName.trim().trimEnd('.').lowercase(Locale.ROOT)
}

/**
 * 归一化 cameraKey 下的发现条目表。同一标识且 host/port 未变化时刷新不提升顺序，
 * 因而旧别名重复上报不会压过新的 `(2)` 实例或动态高端口；新的有效端点才会覆盖旧条目。
 */
internal class CameraDiscoveryRegistry {

    private data class Entry(
        val camera: DiscoveredCamera,
        val identity: String,
        val order: Long,
        val expiresAtMs: Long?,
    )

    private val manual = LinkedHashMap<String, DiscoveredCamera>()
    private val discovered = LinkedHashMap<String, Entry>()
    private val superseded = HashSet<String>()

    fun putManual(camera: DiscoveredCamera): Boolean {
        if (!camera.isManual || camera.cameraKey.isEmpty()) return false
        val previous = manual[camera.cameraKey]
        if (previous == camera) return false
        manual[camera.cameraKey] = camera
        return true
    }

    fun removeManual(key: String): Boolean = manual.remove(key) != null

    fun putDiscovered(
        camera: DiscoveredCamera,
        identity: String,
        order: Long,
        expiresAtMs: Long?,
    ): Boolean {
        if (camera.isManual || camera.cameraKey.isEmpty() || identity.isEmpty()) return false
        val before = cameras()
        val old = discovered[identity]
        val sameEndpoint = old != null &&
            old.camera.host.equals(camera.host, ignoreCase = true) &&
            old.camera.port == camera.port
        val wasSuperseded = identity in superseded

        val effectiveOrder = if (old != null && sameEndpoint) {
            old.order
        } else {
            if (old != null && order <= old.order) return false
            val current = bestEntry(camera.cameraKey)
            if (current != null && current.identity != identity && order < current.order) return false
            order
        }

        discovered[identity] = Entry(camera, identity, effectiveOrder, expiresAtMs)
        if (!(wasSuperseded && sameEndpoint)) {
            superseded.remove(identity)
            val competing = discovered.values.filter {
                it.identity != identity &&
                    it.camera.cameraKey == camera.cameraKey &&
                    it.identity !in superseded
            }
            val bestOther = competing.maxByOrNull { it.order }
            if (bestOther != null && effectiveOrder < bestOther.order) {
                superseded.add(identity)
            } else {
                for (other in competing) {
                    if (other.order <= effectiveOrder) superseded.add(other.identity)
                }
            }
        }
        return cameras() != before
    }

    fun removeDiscovered(identity: String): Boolean {
        val before = cameras()
        discovered.remove(identity)
        superseded.remove(identity)
        return cameras() != before
    }

    fun clearDiscovered(): Boolean {
        if (discovered.isEmpty()) return false
        discovered.clear()
        superseded.clear()
        return true
    }

    fun pruneExpired(nowMs: Long): Boolean {
        val before = cameras()
        val iterator = discovered.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next().value
            val expiresAt = entry.expiresAtMs
            if (expiresAt != null && expiresAt <= nowMs) {
                superseded.remove(entry.identity)
                iterator.remove()
            }
        }
        return cameras() != before
    }

    fun cameras(): List<DiscoveredCamera> {
        val discoveredCameras = discovered.values
            .asSequence()
            .filter { it.identity !in superseded }
            .map { it.camera }
            .sortedWith(CAMERA_ORDER)
            .toList()
        val manualCameras = manual.values.sortedWith(CAMERA_ORDER)
        return discoveredCameras + manualCameras
    }

    private fun bestEntry(cameraKey: String): Entry? =
        discovered.values
            .asSequence()
            .filter { it.camera.cameraKey == cameraKey && it.identity !in superseded }
            .maxByOrNull { it.order }

    companion object {
        private val CAMERA_ORDER = Comparator<DiscoveredCamera> { left, right ->
            var result = left.displayName.compareTo(right.displayName, ignoreCase = true)
            if (result == 0) result = left.cameraKey.compareTo(right.cameraKey)
            if (result == 0) result = left.host.compareTo(right.host)
            if (result == 0) result = left.port.compareTo(right.port)
            if (result == 0) result = left.serviceName.compareTo(right.serviceName)
            result
        }
    }
}

internal data class MdnsService(
    val cameraKey: String,
    val serviceName: String,
    val host: String,
    val port: Int,
    val txt: Map<String, String>,
    val expiresAtMs: Long,
    val order: Long,
)

/**
 * 汇总跨报文的 PTR/SRV/TXT/A，按 TTL 过期并合并同 cameraKey 的最新 SRV。
 * 未变化的重复记录只续期、不提升顺序，避免旧实例或旧端口反复抢占新条目。
 */
internal class MdnsDiscoveryCache(serviceType: String) {

    private data class SrvRecord(
        val instanceName: String,
        val targetHost: String,
        val port: Int,
        val expiresAtMs: Long,
        val order: Long,
    )

    private data class TxtRecord(
        val entries: Map<String, String>,
        val expiresAtMs: Long,
        val order: Long,
    )

    private data class AddressRecord(
        val host: String,
        val ipv4: String,
        val expiresAtMs: Long,
        val order: Long,
    )

    private data class PtrRecord(
        val targetName: String,
        val expiresAtMs: Long,
        val order: Long,
    )

    private val baseName: String = normalizeName(serviceType).let {
        if (it.endsWith(".local")) it else "$it.local"
    }
    private val instanceSuffix: String = ".$baseName"
    private val srvs = LinkedHashMap<String, SrvRecord>()
    private val txts = LinkedHashMap<String, TxtRecord>()
    private val ips = LinkedHashMap<String, AddressRecord>()
    private val ptrs = LinkedHashMap<String, PtrRecord>()
    private val seenPtrInstances = HashSet<String>()
    private var sequence = 0L

    fun apply(message: MdnsPacket.Message, nowMs: Long): Boolean {
        if (!message.isResponse) return false
        var changed = false

        val flushedPtrs = message.records.filter {
            it.type == MdnsPacket.TYPE_PTR &&
                it.cacheFlush &&
                isInClass(it) &&
                normalizeName(it.name) == baseName
        }
        if (flushedPtrs.isNotEmpty()) {
            val incoming = flushedPtrs
                .filter { it.ttl > 0L && it.targetName != null }
                .mapNotNull { record -> record.targetName?.let(::normalizeName) }
                .toSet()
            val removed = ptrs.keys.filter { it !in incoming }
            for (instance in removed) {
                ptrs.remove(instance)
                srvs.remove(instance)
                txts.remove(instance)
                changed = true
            }
        }

        for (record in message.records) {
            if (!isInClass(record)) continue
            val recordName = normalizeName(record.name)
            when (record.type) {
                MdnsPacket.TYPE_PTR -> {
                    if (recordName != baseName) continue
                    val target = record.targetName ?: continue
                    val instance = normalizeName(target)
                    if (!isInstance(instance)) continue
                    seenPtrInstances.add(instance)
                    if (record.ttl <= 0L) {
                        val removedPtr = ptrs.remove(instance) != null
                        val removedSrv = srvs.remove(instance) != null
                        val removedTxt = txts.remove(instance) != null
                        if (removedPtr || removedSrv || removedTxt) changed = true
                    } else {
                        val expiresAt = expiry(record.ttl, nowMs)
                        val old = ptrs[instance]?.takeIf { it.expiresAtMs > nowMs }
                        val order = old?.order ?: ++sequence
                        ptrs[instance] = PtrRecord(target.trimEnd('.'), expiresAt, order)
                        if (old?.expiresAtMs != expiresAt) changed = true
                    }
                }

                MdnsPacket.TYPE_SRV -> {
                    if (!isInstance(recordName)) continue
                    val target = record.targetName?.let(::normalizeName)
                    if (record.ttl <= 0L || record.srvPort !in 1..65535 || target.isNullOrEmpty()) {
                        if (srvs.remove(recordName) != null) changed = true
                        continue
                    }
                    val expiresAt = expiry(record.ttl, nowMs)
                    val old = srvs[recordName]?.takeIf { it.expiresAtMs > nowMs }
                    val same = old != null && old.targetHost == target && old.port == record.srvPort
                    val order = if (same) old!!.order else ++sequence
                    srvs[recordName] = SrvRecord(
                        instanceName = record.name.trimEnd('.'),
                        targetHost = target,
                        port = record.srvPort,
                        expiresAtMs = expiresAt,
                        order = order,
                    )
                    if (!same || old?.expiresAtMs != expiresAt) changed = true
                }

                MdnsPacket.TYPE_TXT -> {
                    if (!isInstance(recordName)) continue
                    if (record.ttl <= 0L) {
                        if (txts.remove(recordName) != null) changed = true
                        continue
                    }
                    val expiresAt = expiry(record.ttl, nowMs)
                    val entries = parseTxt(record.txtEntries)
                    val old = txts[recordName]?.takeIf { it.expiresAtMs > nowMs }
                    val same = old != null && old.entries == entries
                    val order = if (same) old!!.order else ++sequence
                    txts[recordName] = TxtRecord(entries, expiresAt, order)
                    if (!same || old?.expiresAtMs != expiresAt) changed = true
                }

                MdnsPacket.TYPE_A -> {
                    val ipv4 = record.ipv4 ?: continue
                    if (recordName.isEmpty()) continue
                    if (record.ttl <= 0L) {
                        if (ips.remove(recordName) != null) changed = true
                        continue
                    }
                    val expiresAt = expiry(record.ttl, nowMs)
                    val old = ips[recordName]?.takeIf { it.expiresAtMs > nowMs }
                    val same = old != null && old.ipv4 == ipv4
                    val order = if (same) old!!.order else ++sequence
                    ips[recordName] = AddressRecord(recordName, ipv4, expiresAt, order)
                    if (!same || old?.expiresAtMs != expiresAt) changed = true
                }
            }
        }
        return changed
    }

    fun pruneExpired(nowMs: Long): Boolean {
        var changed = false
        changed = pruneMap(srvs, nowMs) { it.expiresAtMs } || changed
        changed = pruneMap(txts, nowMs) { it.expiresAtMs } || changed
        changed = pruneMap(ips, nowMs) { it.expiresAtMs } || changed
        changed = pruneMap(ptrs, nowMs) { it.expiresAtMs } || changed
        return changed
    }

    fun snapshot(nowMs: Long): Map<String, MdnsService> {
        val result = LinkedHashMap<String, MdnsService>()
        for ((instance, srv) in srvs) {
            if (srv.expiresAtMs <= nowMs) continue
            val ptrExpires = if (instance in seenPtrInstances) {
                ptrs[instance]?.takeIf { it.expiresAtMs > nowMs }?.expiresAtMs ?: continue
            } else {
                Long.MAX_VALUE
            }
            val address = ips[srv.targetHost]?.takeIf { it.expiresAtMs > nowMs } ?: continue
            val txtRecord = txts[instance]?.takeIf { it.expiresAtMs > nowMs }
            val serviceName = serviceNameOf(srv.instanceName, instance) ?: continue
            val cameraKey = CameraDiscovery.normalizedCameraKey(serviceName)
            if (cameraKey.isEmpty()) continue
            val candidate = MdnsService(
                cameraKey = cameraKey,
                serviceName = serviceName,
                host = address.ipv4,
                port = srv.port,
                txt = txtRecord?.entries ?: emptyMap(),
                expiresAtMs = minOf(srv.expiresAtMs, address.expiresAtMs, ptrExpires),
                order = srv.order,
            )
            val existing = result[cameraKey]
            if (existing == null || candidate.order > existing.order) {
                result[cameraKey] = candidate
            }
        }
        return result
    }

    private fun isInClass(record: MdnsPacket.Record): Boolean =
        (record.recordClass and 0x7FFF) == MdnsPacket.CLASS_IN

    private fun isInstance(name: String): Boolean =
        name.endsWith(instanceSuffix) && name.length > instanceSuffix.length

    private fun serviceNameOf(instanceName: String, normalizedInstance: String): String? {
        val trimmed = instanceName.trimEnd('.')
        val lower = trimmed.lowercase(Locale.ROOT)
        if (lower.endsWith(instanceSuffix) && lower.length > instanceSuffix.length) {
            return trimmed.substring(0, lower.length - instanceSuffix.length).takeIf { it.isNotBlank() }
        }
        return normalizedInstance.removeSuffix(instanceSuffix).takeIf { it.isNotBlank() }
    }

    private fun parseTxt(entries: List<String>): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        for (raw in entries) {
            val entry = raw.trimEnd('\u0000')
            if (entry.isEmpty()) continue
            val separator = entry.indexOf('=')
            if (separator < 0) {
                result[entry.lowercase(Locale.ROOT)] = ""
            } else {
                val key = entry.substring(0, separator).lowercase(Locale.ROOT)
                if (key.isNotEmpty()) result[key] = entry.substring(separator + 1)
            }
        }
        return result
    }

    private fun expiry(ttlSeconds: Long, nowMs: Long): Long =
        nowMs + ttlSeconds * 1000L

    private fun <T> pruneMap(
        map: LinkedHashMap<String, T>,
        nowMs: Long,
        expiresAt: (T) -> Long,
    ): Boolean {
        var changed = false
        val iterator = map.entries.iterator()
        while (iterator.hasNext()) {
            if (expiresAt(iterator.next().value) <= nowMs) {
                iterator.remove()
                changed = true
            }
        }
        return changed
    }

    companion object {
        private fun normalizeName(name: String): String =
            name.trim().trimEnd('.').lowercase(Locale.ROOT)
    }
}

/**
 * 自实现 mDNS 组播发现回退（224.0.0.251:5353，仅 IPv4）。
 * 周期性查询，缓存按 TTL 更新；socket 失败或无应答时重建绑定，线程异常退出会通知上层重启。
 */
internal class MulticastMdnsProbe(
    private val serviceType: String,
    private val onService: (MdnsService) -> Unit,
    private val onServiceRemoved: (cameraKey: String, serviceName: String) -> Unit = { _, _ -> },
    private val onStopped: () -> Unit = {},
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    constructor(
        serviceType: String,
        onService: (String, String, Int, Map<String, String>) -> Unit,
    ) : this(
        serviceType = serviceType,
        onService = { service -> onService(service.serviceName, service.host, service.port, service.txt) },
    )

    private val running = AtomicBoolean(false)

    @Volatile
    private var stopRequested = false

    @Volatile
    private var socket: MulticastSocket? = null

    private var thread: Thread? = null
    private val pendingSrvQueries = ConcurrentLinkedQueue<String>()
    private val queuedSrvQueries = ConcurrentHashMap.newKeySet<String>()

    fun start(): Boolean {
        if (!running.compareAndSet(false, true)) return false
        stopRequested = false
        val worker = Thread({ runLoop() }, "cm-mdns-probe")
        worker.isDaemon = true
        thread = worker
        return try {
            worker.start()
            true
        } catch (_: Throwable) {
            running.set(false)
            thread = null
            false
        }
    }

    fun requestSrvQuery(serviceName: String): Boolean {
        if (!running.get()) return false
        val name = serviceName.trim().trimEnd('.')
        if (name.isEmpty()) return false
        val key = srvQueryKey(name)
        if (!queuedSrvQueries.add(key)) return true
        pendingSrvQueries.offer(name)
        return true
    }

    fun stop() {
        stopRequested = true
        running.set(false)
        closeSocket(socket)
        socket = null
        val worker = thread
        thread = null
        worker?.interrupt()
        if (worker != null && worker !== Thread.currentThread()) {
            try {
                worker.join(STOP_JOIN_TIMEOUT_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    private fun runLoop() {
        val cache = MdnsDiscoveryCache(serviceType)
        val delivered = LinkedHashMap<String, MdnsService>()
        val random = Random()
        var txId = random.nextInt(0x10000)
        var localSocket: MulticastSocket? = null
        var lastSend = 0L
        var lastReceive = 0L
        val buffer = ByteArray(MAX_PACKET_SIZE)

        try {
            val group = InetAddress.getByName(MdnsPacket.MDNS_GROUP)
            val groupAddress = InetSocketAddress(group, MdnsPacket.MDNS_PORT)
            while (running.get()) {
                if (localSocket == null) {
                    val opened = openSocket(group)
                    if (opened == null) {
                        if (!pause(SOCKET_RETRY_DELAY_MS)) break
                        continue
                    }
                    localSocket = opened
                    socket = opened
                    val openedAt = clockMs()
                    lastSend = 0L
                    lastReceive = openedAt
                }

                val exactName = pendingSrvQueries.poll()
                if (exactName != null) {
                    val key = srvQueryKey(exactName)
                    val exactQuery = try {
                        MdnsPacket.buildSrvQuery(exactName, serviceType, transactionId = 0)
                    } catch (_: Throwable) {
                        queuedSrvQueries.remove(key)
                        null
                    }
                    if (exactQuery != null) {
                        try {
                            localSocket.send(DatagramPacket(exactQuery, exactQuery.size, groupAddress))
                        } catch (_: Throwable) {
                            pendingSrvQueries.offer(exactName)
                            closeSocket(localSocket)
                            if (socket === localSocket) socket = null
                            localSocket = null
                            if (!pause(SOCKET_RETRY_DELAY_MS)) break
                            continue
                        }
                        queuedSrvQueries.remove(key)
                    }
                    continue
                }

                val now = clockMs()
                if (lastSend == 0L || now - lastSend >= QUERY_INTERVAL_MS) {
                    val query = MdnsPacket.buildPtrQuery(serviceType, txId)
                    txId = (txId + 1) and 0xFFFF
                    try {
                        localSocket.send(DatagramPacket(query, query.size, groupAddress))
                        lastSend = clockMs()
                    } catch (_: Throwable) {
                        closeSocket(localSocket)
                        if (socket === localSocket) socket = null
                        localSocket = null
                        if (!pause(SOCKET_RETRY_DELAY_MS)) break
                        continue
                    }
                }

                if (now - lastReceive >= SOCKET_REOPEN_INTERVAL_MS) {
                    closeSocket(localSocket)
                    if (socket === localSocket) socket = null
                    localSocket = null
                    continue
                }

                val packet = DatagramPacket(buffer, buffer.size)
                try {
                    localSocket.soTimeout = RECEIVE_TIMEOUT_MS
                    localSocket.receive(packet)
                    lastReceive = clockMs()
                } catch (_: SocketTimeoutException) {
                    val time = clockMs()
                    if (cache.pruneExpired(time)) {
                        deliver(cache.snapshot(time), delivered)
                    }
                    continue
                } catch (_: Throwable) {
                    if (!running.get()) break
                    closeSocket(localSocket)
                    if (socket === localSocket) socket = null
                    localSocket = null
                    if (!pause(SOCKET_RETRY_DELAY_MS)) break
                    continue
                }

                val receivedAt = clockMs()
                val message = MdnsPacket.parse(buffer.copyOf(packet.length))
                if (message == null || !message.isResponse) {
                    if (cache.pruneExpired(receivedAt)) {
                        deliver(cache.snapshot(receivedAt), delivered)
                    }
                    continue
                }
                cache.apply(message, receivedAt)
                cache.pruneExpired(receivedAt)
                deliver(cache.snapshot(receivedAt), delivered)
            }
        } catch (_: Throwable) {
        } finally {
            closeSocket(localSocket)
            if (socket === localSocket) socket = null
            val unexpected = running.get() && !stopRequested
            running.set(false)
            thread = null
            if (unexpected) onStopped()
        }
    }

    private fun deliver(current: Map<String, MdnsService>, delivered: MutableMap<String, MdnsService>) {
        val iterator = delivered.entries.iterator()
        while (iterator.hasNext()) {
            val (key, old) = iterator.next()
            if (key !in current) {
                iterator.remove()
                onServiceRemoved(key, old.serviceName)
            }
        }
        for ((key, service) in current) {
            if (delivered[key] != service) {
                delivered[key] = service
                onService(service)
            }
        }
    }

    private fun openSocket(group: InetAddress): MulticastSocket? {
        try {
            val s = MulticastSocket(null)
            s.reuseAddress = true
            applyMdnsOptions(s)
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
            applyMdnsOptions(s)
            try {
                s.joinGroup(group)
            } catch (_: Throwable) {
            }
            return s
        } catch (_: Throwable) {
            return null
        }
    }

    private fun pause(milliseconds: Long): Boolean {
        try {
            Thread.sleep(milliseconds)
            return running.get()
        } catch (_: InterruptedException) {
            return false
        }
    }

    private fun closeSocket(target: MulticastSocket?) {
        try {
            target?.close()
        } catch (_: Throwable) {
        }
    }

    private fun applyMdnsOptions(target: MulticastSocket) {
        try {
            target.timeToLive = MDNS_TTL
        } catch (_: Throwable) {
        }
    }

    private fun srvQueryKey(serviceName: String): String =
        serviceName.trim().trimEnd('.').lowercase(Locale.ROOT)

    companion object {
        const val QUERY_INTERVAL_MS = 2000L
        private const val MDNS_TTL = 255
        private const val RECEIVE_TIMEOUT_MS = 300
        private const val SOCKET_RETRY_DELAY_MS = 500L
        private const val SOCKET_REOPEN_INTERVAL_MS = 15_000L
        private const val STOP_JOIN_TIMEOUT_MS = 200L
        private const val MAX_PACKET_SIZE = 9000
    }
}

internal val sensitiveSlate = Regex("(密码|口令|pass(word|code)|pin)[^0-9]{0,8}[0-9]{4,}", RegexOption.IGNORE_CASE)
