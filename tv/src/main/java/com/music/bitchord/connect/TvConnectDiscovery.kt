package com.music.bitchord.connect

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.util.Log
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Finding phones running BitChord on this TV's networks.
 *
 * Kotlin port of `desktop/src/connect/discovery.ts` in TeamBitChord/BitChord-PC:
 * - mDNS browsing for `_bitchord._tcp` via Android [NsdManager] (API 34+
 *   [NsdManager.ServiceInfoCallback] and legacy serialized `resolveService`).
 * - Default gateways from [ConnectivityManager.getLinkProperties] plus each
 *   local IPv4 subnet's `.1` (and `10.0.2.2` when running on an Android emulator).
 * - Network change watcher comparing [networkSignature] so stale addresses are
 *   dropped and a rescan runs immediately when the TV switches networks.
 *
 * Nothing here trusts what it finds: a candidate is only an address to dial,
 * and who answers is settled by the handshake's keys.
 */
internal class TvConnectDiscovery(
    private val context: Context,
    private val scope: CoroutineScope,
    private val onMdnsFound: (FoundPhone) -> Unit,
    private val onNetworkChanged: () -> Unit,
) {
    enum class Via { MDNS, GATEWAY, REMEMBERED, MANUAL }

    data class FoundPhone(
        /** The phone's Connect id (TXT `id`); null from a gateway guess until it says hello. */
        val id: String?,
        val name: String?,
        val host: String,
        val port: Int,
        val via: Via,
    )

    private val lock = Any()
    private var running = false
    private var nsdManager: NsdManager? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private var resolveQueue: Channel<NsdServiceInfo>? = null
    private var resolveWorker: Job? = null
    private var connectivityManager: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private val serviceCallbacks = ConcurrentHashMap<String, Any>()
    private val resolvedByServiceName = ConcurrentHashMap<String, FoundPhone>()
    private val callbackExecutor by lazy { Executors.newSingleThreadExecutor() }
    @Volatile private var lastNetwork = ""

    fun start() {
        synchronized(lock) {
            if (running) return
            running = true
            lastNetwork = networkSignature()
            startMdns()
            startNetworkCallback()
        }
    }

    fun stop() {
        synchronized(lock) {
            if (!running) return
            running = false
            stopNetworkCallback()
            stopMdns()
            resolvedByServiceName.clear()
        }
    }

    /** Currently resolved `_bitchord._tcp` services from mDNS. */
    fun currentMdns(): List<FoundPhone> = resolvedByServiceName.values.toList()

    /**
     * Candidate default gateways on the current network, plus each subnet's `.1`
     * (matching `gateways()` in `discovery.ts`), minus this TV's own addresses.
     */
    fun gateways(): List<String> {
        val localIps = ipv4Interfaces()
        val out = LinkedHashSet<String>()
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val activeNetwork = cm?.activeNetwork
        val routes = activeNetwork?.let { runCatching { cm.getLinkProperties(it)?.routes }.getOrNull() }.orEmpty()
        for (route in routes) {
            if (!route.isDefaultRoute) continue
            val gw = route.gateway as? Inet4Address ?: continue
            gw.hostAddress?.let(out::add)
        }
        for (address in localIps) {
            val parts = address.split('.')
            if (parts.size == 4) {
                out.add("${parts[0]}.${parts[1]}.${parts[2]}.1")
            }
            if (address.startsWith("10.0.2.")) {
                out.add(EMULATOR_HOST)
            }
        }
        out.removeAll(localIps.toSet())
        return out.filter { ip ->
            !ip.startsWith("0.") && !ip.startsWith("255.") && !ip.startsWith("127.")
        }
    }

    /** Fingerprint of the active IPv4 interfaces to detect network moves. */
    fun networkSignature(): String = ipv4Interfaces().sorted().joinToString(",")

    private fun startMdns() {
        val nsd = context.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return
        nsdManager = nsd

        val queue = Channel<NsdServiceInfo>(Channel.UNLIMITED)
        resolveQueue = queue
        resolveWorker = scope.launch {
            for (info in queue) {
                resolveLegacy(nsd, info)
            }
        }

        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String?) {
                Log.d(TAG, "mDNS discovery started for $serviceType")
            }

            override fun onDiscoveryStopped(serviceType: String?) {
                Log.d(TAG, "mDNS discovery stopped for $serviceType")
            }

            override fun onStartDiscoveryFailed(serviceType: String?, errorCode: Int) {
                Log.w(TAG, "mDNS start discovery failed: $errorCode")
            }

            override fun onStopDiscoveryFailed(serviceType: String?, errorCode: Int) {
                Log.w(TAG, "mDNS stop discovery failed: $errorCode")
            }

            override fun onServiceFound(serviceInfo: NsdServiceInfo?) {
                val info = serviceInfo ?: return
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    registerModernCallback(nsd, info)
                } else {
                    queue.trySend(info)
                }
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo?) {
                val name = serviceInfo?.serviceName ?: return
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    unregisterModernCallback(nsd, name)
                }
                resolvedByServiceName.remove(name)
            }
        }
        discoveryListener = listener
        runCatching {
            nsd.discoverServices(ConnectProtocol.SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        }.onFailure {
            Log.w(TAG, "mDNS discoverServices failed: ${it.message}")
            discoveryListener = null
        }
    }

    private fun stopMdns() {
        val nsd = nsdManager
        val listener = discoveryListener
        discoveryListener = null
        nsdManager = null
        resolveWorker?.cancel()
        resolveWorker = null
        resolveQueue?.close()
        resolveQueue = null

        if (nsd != null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                serviceCallbacks.values.forEach { cb ->
                    runCatching {
                        nsd.unregisterServiceInfoCallback(cb as NsdManager.ServiceInfoCallback)
                    }
                }
            }
            serviceCallbacks.clear()
            if (listener != null) {
                runCatching { nsd.stopServiceDiscovery(listener) }
            }
        } else {
            serviceCallbacks.clear()
        }
    }

    private fun registerModernCallback(nsd: NsdManager, info: NsdServiceInfo) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
        val key = info.serviceName ?: return
        unregisterModernCallback(nsd, key)
        val callback = object : NsdManager.ServiceInfoCallback {
            override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                Log.w(TAG, "mDNS callback registration failed for $key: $errorCode")
                serviceCallbacks.remove(key)
            }

            override fun onServiceUpdated(serviceInfo: NsdServiceInfo) {
                onServiceResolved(serviceInfo)
            }

            override fun onServiceLost() {
                resolvedByServiceName.remove(key)
            }

            override fun onServiceInfoCallbackUnregistered() = Unit
        }
        serviceCallbacks[key] = callback
        runCatching {
            nsd.registerServiceInfoCallback(info, callbackExecutor, callback)
        }.onFailure {
            serviceCallbacks.remove(key)
            Log.w(TAG, "mDNS registerServiceInfoCallback failed: ${it.message}")
        }
    }

    private fun unregisterModernCallback(nsd: NsdManager, serviceName: String) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
        val removed = serviceCallbacks.remove(serviceName) ?: return
        runCatching {
            nsd.unregisterServiceInfoCallback(removed as NsdManager.ServiceInfoCallback)
        }
    }

    @Suppress("DEPRECATION")
    private suspend fun resolveLegacy(nsd: NsdManager, serviceInfo: NsdServiceInfo) {
        val done = CompletableDeferred<Unit>()
        val listener = object : NsdManager.ResolveListener {
            override fun onResolveFailed(info: NsdServiceInfo?, errorCode: Int) {
                Log.d(TAG, "mDNS resolve failed for ${info?.serviceName}: $errorCode")
                done.complete(Unit)
            }

            override fun onServiceResolved(info: NsdServiceInfo?) {
                if (info != null) this@TvConnectDiscovery.onServiceResolved(info)
                done.complete(Unit)
            }
        }
        val started = runCatching {
            nsd.resolveService(serviceInfo, listener)
        }.onFailure {
            Log.d(TAG, "mDNS resolveService threw: ${it.message}")
        }.isSuccess
        if (started) {
            withTimeoutOrNull(RESOLVE_TIMEOUT_MS) { done.await() }
        }
    }

    private fun onServiceResolved(info: NsdServiceInfo) {
        val resolvedPort = info.port
        if (resolvedPort <= 0) return
        val host = pickBestHost(info) ?: return
        val serviceName = info.serviceName ?: "$host:$resolvedPort"
        val txtId = info.txtAttribute("id")?.takeIf { it.isNotBlank() }
        val found = FoundPhone(
            id = txtId,
            name = serviceName,
            host = host,
            port = resolvedPort,
            via = Via.MDNS,
        )
        resolvedByServiceName[serviceName] = found
        onMdnsFound(found)
    }

    private fun startNetworkCallback() {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        connectivityManager = cm
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = checkNetworkChanged()
            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) = checkNetworkChanged()
            override fun onLost(network: Network) = checkNetworkChanged()
        }
        networkCallback = callback
        runCatching { cm.registerDefaultNetworkCallback(callback) }
            .onFailure {
                networkCallback = null
                Log.w(TAG, "network callback failed: ${it.message}")
            }
    }

    private fun stopNetworkCallback() {
        val cm = connectivityManager
        val callback = networkCallback
        networkCallback = null
        connectivityManager = null
        if (cm != null && callback != null) {
            runCatching { cm.unregisterNetworkCallback(callback) }
        }
    }

    private fun checkNetworkChanged() {
        val now = networkSignature()
        if (now == lastNetwork) return
        lastNetwork = now
        resolvedByServiceName.clear()
        onNetworkChanged()
    }

    private fun pickBestHost(info: NsdServiceInfo): String? {
        val addresses: List<InetAddress> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            info.hostAddresses
        } else {
            @Suppress("DEPRECATION")
            listOfNotNull(info.host)
        }
        if (addresses.isEmpty()) return null
        val picked = addresses.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
            ?: addresses.firstOrNull { it is Inet6Address && !it.isLinkLocalAddress && !it.isLoopbackAddress }
            ?: addresses.first()
        return picked.hostAddress?.substringBefore('%')
    }

    private fun NsdServiceInfo.txtAttribute(key: String): String? {
        val bytes = runCatching { attributes[key] }.getOrNull() ?: return null
        return runCatching { bytes.decodeToString() }.getOrNull()
    }

    companion object {
        private const val TAG = "BitChordConnect"
        private const val EMULATOR_HOST = "10.0.2.2"
        private val RESOLVE_TIMEOUT_MS = TimeUnit.SECONDS.toMillis(5)

        /** Non-loopback, non-link-local IPv4 addresses on up interfaces. */
        fun ipv4Interfaces(): List<String> = runCatching {
            val out = ArrayList<String>()
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        if (!ip.startsWith("169.254.")) out.add(ip)
                    }
                }
            }
            out
        }.getOrDefault(emptyList())

        /**
         * Parses a manual endpoint input like `192.168.1.50`, `192.168.1.50:47231`,
         * `ws://192.168.1.50:47231/connect`, `[::1]`, or `[::1]:47231`.
         */
        fun parseManualEndpoint(
            input: String,
            defaultPort: Int = ConnectProtocol.DEFAULT_PORT,
        ): Pair<String, Int>? {
            val cleaned = input.trim()
                .removePrefix("ws://")
                .removePrefix("wss://")
                .removePrefix("http://")
                .removePrefix("https://")
                .substringBefore('/')
                .substringBefore('?')
                .trim()
            if (cleaned.isEmpty()) return null

            if (cleaned.startsWith('[')) {
                val close = cleaned.indexOf(']')
                if (close <= 1) return null
                val host = cleaned.substring(1, close).trim()
                if (host.isEmpty()) return null
                val rest = cleaned.substring(close + 1)
                val port = when {
                    rest.isEmpty() -> defaultPort
                    rest.startsWith(':') -> rest.substring(1).toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
                    else -> return null
                }
                return host to port
            }

            val firstColon = cleaned.indexOf(':')
            val lastColon = cleaned.lastIndexOf(':')
            return when {
                firstColon < 0 -> cleaned to defaultPort
                firstColon == lastColon -> {
                    val host = cleaned.substring(0, firstColon).trim()
                    val portStr = cleaned.substring(firstColon + 1).trim()
                    if (host.isEmpty() || portStr.isEmpty()) return null
                    val port = portStr.toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
                    host to port
                }
                // Bare IPv6 address without brackets.
                else -> cleaned to defaultPort
            }
        }
    }
}
