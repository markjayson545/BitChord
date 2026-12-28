package com.music.bitchord.ui.tv.guest

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import com.music.bitchord.data.Http
import com.music.bitchord.ui.tv.DeviceType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

data class DiscoveredGuestWebServer(
    val url: String,
    val host: String,
    val port: Int,
    val lanUrl: String,
    val tvConnected: Boolean,
    val guestCount: Int,
    val latencyMs: Long,
    val source: String = "LAN",
)

data class GuestWebDiscoveryState(
    val scanning: Boolean,
    val scanned: Int,
    val total: Int,
    val servers: List<DiscoveredGuestWebServer>,
)

/**
 * Discovers companion `bitchord-karaoke-web` servers on the local network via:
 * 1. Explicit candidate URLs (saved URL or host derived from the Karaoke stem server URL)
 * 2. Fast bounded TCP + HTTP `GET /api/health` scan across private `/24` LAN subnets
 *    (plus `10.0.2.2` when running inside the Android emulator)
 * 3. Optional mDNS / NSD browsing for `_bitchord-karaoke-web._tcp.`
 */
object GuestWebDiscovery {

    const val DEFAULT_PORT = TvGuestBridge.DEFAULT_PORT
    const val SERVICE_TYPE = "_bitchord-karaoke-web._tcp."

    private const val TCP_TIMEOUT_MS = 260
    private const val MAX_CONCURRENCY = 48
    private const val LOW_RAM_MAX_CONCURRENCY = 16
    private const val EMIT_INTERVAL = 16

    private val json = Json { ignoreUnknownKeys = true }

    private val probeClient: OkHttpClient by lazy {
        Http.transportClient.newBuilder()
            .connectTimeout(1_100, TimeUnit.MILLISECONDS)
            .readTimeout(1_400, TimeUnit.MILLISECONDS)
            .callTimeout(1_800, TimeUnit.MILLISECONDS)
            .build()
    }

    private data class Candidate(
        val url: String,
        val host: String?,
        val port: Int,
        val requireTcpPrecheck: Boolean,
        val source: String,
    )

    fun discover(
        context: Context,
        extraCandidateUrls: List<String> = emptyList(),
        port: Int = DEFAULT_PORT,
        maxConcurrency: Int = if (DeviceType.isLowRam(context)) LOW_RAM_MAX_CONCURRENCY else MAX_CONCURRENCY,
    ): Flow<GuestWebDiscoveryState> = channelFlow {
        val explicitCandidates = buildExplicitCandidates(port, extraCandidateUrls)
        val found = ConcurrentHashMap<String, DiscoveredGuestWebServer>()
        val scanned = AtomicInteger(0)

        // Probe explicit saved/derived candidates first so a hit never sweeps the /24 subnet.
        if (explicitCandidates.isNotEmpty()) {
            for (candidate in explicitCandidates) {
                val hit = probeUrl(candidate.url, candidate.source, probeClient)
                if (hit != null) {
                    found[hit.url] = hit
                    send(
                        GuestWebDiscoveryState(
                            scanning = false,
                            scanned = 1,
                            total = explicitCandidates.size,
                            servers = listOf(hit),
                        ),
                    )
                    return@channelFlow
                }
            }
        }

        val candidates = buildCandidates(port, extraCandidateUrls)
        val total = candidates.size

        fun sortedServers(): List<DiscoveredGuestWebServer> = found.values.sortedWith(
            compareBy<DiscoveredGuestWebServer> {
                when (it.source) {
                    "Saved" -> 0
                    "mDNS" -> 1
                    else -> 2
                }
            }
                .thenBy { it.latencyMs }
                .thenBy { it.url },
        )

        fun recordServer(server: DiscoveredGuestWebServer) {
            found.merge(server.url, server) { existing, incoming ->
                if (incoming.latencyMs < existing.latencyMs || existing.source != "Saved" && incoming.source == "Saved") {
                    incoming
                } else {
                    existing
                }
            }
            trySend(
                GuestWebDiscoveryState(
                    scanning = true,
                    scanned = scanned.get().coerceAtMost(total),
                    total = total,
                    servers = sortedServers(),
                ),
            )
        }

        trySend(
            GuestWebDiscoveryState(
                scanning = true,
                scanned = 0,
                total = total,
                servers = emptyList(),
            ),
        )

        val nsdManager = runCatching {
            context.applicationContext.getSystemService(Context.NSD_SERVICE) as? NsdManager
        }.getOrNull()
        val nsdStarted = AtomicBoolean(false)
        val resolveQueue = Channel<NsdServiceInfo>(Channel.UNLIMITED)
        val activeCallbacks = ConcurrentHashMap<String, Any>()
        val mdnsExecutor = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            Executors.newSingleThreadExecutor()
        } else {
            null
        }

        val resolveWorker = if (nsdManager != null && Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            launch(Dispatchers.IO) {
                for (info in resolveQueue) {
                    resolveLegacyNsdService(nsdManager, info) { host, resolvedPort ->
                        launch(Dispatchers.IO) {
                            probeUrl("http://$host:$resolvedPort", source = "mDNS", client = probeClient)
                                ?.let(::recordServer)
                        }
                    }
                }
            }
        } else {
            null
        }

        val discoveryListener = if (nsdManager != null) {
            object : NsdManager.DiscoveryListener {
                override fun onStartDiscoveryFailed(serviceType: String?, errorCode: Int) {
                    nsdStarted.set(false)
                }

                override fun onStopDiscoveryFailed(serviceType: String?, errorCode: Int) {
                    nsdStarted.set(false)
                }

                override fun onDiscoveryStarted(serviceType: String?) = Unit
                override fun onDiscoveryStopped(serviceType: String?) = Unit
                override fun onServiceLost(serviceInfo: NsdServiceInfo?) = Unit

                override fun onServiceFound(serviceInfo: NsdServiceInfo?) {
                    val info = serviceInfo ?: return
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && mdnsExecutor != null) {
                        val callback = object : NsdManager.ServiceInfoCallback {
                            override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) = Unit
                            override fun onServiceLost() = Unit
                            override fun onServiceInfoCallbackUnregistered() = Unit
                            override fun onServiceUpdated(updated: NsdServiceInfo) {
                                val host = updated.hostAddresses.firstOrNull { it is Inet4Address }?.hostAddress
                                    ?: updated.hostAddresses.firstOrNull()?.hostAddress
                                    ?: return
                                val resolvedPort = updated.port
                                if (resolvedPort > 0) {
                                    launch(Dispatchers.IO) {
                                        probeUrl("http://$host:$resolvedPort", source = "mDNS", client = probeClient)
                                            ?.let(::recordServer)
                                    }
                                }
                            }
                        }
                        activeCallbacks[info.serviceName] = callback
                        runCatching {
                            nsdManager.registerServiceInfoCallback(info, mdnsExecutor, callback)
                        }
                    } else {
                        resolveQueue.trySend(info)
                    }
                }
            }
        } else {
            null
        }

        if (nsdManager != null && discoveryListener != null) {
            runCatching {
                nsdManager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discoveryListener)
                nsdStarted.set(true)
            }
        }

        try {
            val semaphore = Semaphore(maxConcurrency.coerceAtLeast(1))
            coroutineScope {
                candidates.map { candidate ->
                    async(Dispatchers.IO) {
                        semaphore.withPermit {
                            val hit = if (candidate.requireTcpPrecheck && candidate.host != null) {
                                if (isTcpPortOpen(candidate.host, candidate.port, TCP_TIMEOUT_MS)) {
                                    probeUrl(candidate.url, candidate.source, probeClient)
                                } else {
                                    null
                                }
                            } else {
                                probeUrl(candidate.url, candidate.source, probeClient)
                            }
                            val done = scanned.incrementAndGet()
                            if (hit != null) {
                                recordServer(hit)
                            } else if (done % EMIT_INTERVAL == 0 || done == total) {
                                trySend(
                                    GuestWebDiscoveryState(
                                        scanning = true,
                                        scanned = done,
                                        total = total,
                                        servers = sortedServers(),
                                    ),
                                )
                            }
                        }
                    }
                }.awaitAll()
            }
        } finally {
            resolveQueue.close()
            resolveWorker?.cancel()
            if (nsdManager != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                activeCallbacks.values.forEach { cb ->
                    runCatching {
                        nsdManager.unregisterServiceInfoCallback(cb as NsdManager.ServiceInfoCallback)
                    }
                }
            }
            mdnsExecutor?.shutdownNow()
            if (nsdManager != null && discoveryListener != null && nsdStarted.compareAndSet(true, false)) {
                runCatching { nsdManager.stopServiceDiscovery(discoveryListener) }
            }
        }

        send(
            GuestWebDiscoveryState(
                scanning = false,
                scanned = total,
                total = total,
                servers = sortedServers(),
            ),
        )
    }.flowOn(Dispatchers.IO)

    /** Returns the first discovered Guest Karaoke Web server and cancels scanning immediately. */
    suspend fun findFirst(
        context: Context,
        extraCandidateUrls: List<String> = emptyList(),
        port: Int = DEFAULT_PORT,
    ): DiscoveredGuestWebServer? {
        return discover(context, extraCandidateUrls, port)
            .firstOrNull { state -> state.servers.isNotEmpty() || !state.scanning }
            ?.servers
            ?.firstOrNull()
    }

    @Suppress("DEPRECATION")
    private fun resolveLegacyNsdService(
        nsdManager: NsdManager,
        serviceInfo: NsdServiceInfo,
        onResolved: (host: String, port: Int) -> Unit,
    ) {
        val resolveListener = object : NsdManager.ResolveListener {
            override fun onResolveFailed(info: NsdServiceInfo?, errorCode: Int) = Unit
            override fun onServiceResolved(info: NsdServiceInfo?) {
                val resolved = info ?: return
                val host = resolved.host?.hostAddress ?: return
                val resolvedPort = resolved.port
                if (resolvedPort > 0) onResolved(host, resolvedPort)
            }
        }
        runCatching {
            nsdManager.resolveService(serviceInfo, resolveListener)
        }
    }

    private fun buildExplicitCandidates(port: Int, extraCandidateUrls: List<String>): List<Candidate> {
        val seen = LinkedHashSet<String>()
        val result = ArrayList<Candidate>(extraCandidateUrls.size)
        extraCandidateUrls.forEach { rawUrl ->
            val normalized = TvGuestBridge.normalizeHttpUrl(rawUrl)
            if (normalized.isBlank() || !seen.add(normalized)) return@forEach
            val parsed = runCatching { URI(normalized) }.getOrNull()
            val resolvedPort = when {
                parsed == null -> port
                parsed.port > 0 -> parsed.port
                parsed.scheme.equals("https", ignoreCase = true) -> 443
                else -> 80
            }
            result.add(Candidate(normalized, parsed?.host, resolvedPort, requireTcpPrecheck = false, source = "Saved"))
        }
        return result
    }

    private fun buildCandidates(port: Int, extraCandidateUrls: List<String>): List<Candidate> {
        val seen = LinkedHashSet<String>()
        val result = ArrayList<Candidate>(260)

        fun addExplicit(rawUrl: String, source: String) {
            val normalized = TvGuestBridge.normalizeHttpUrl(rawUrl)
            if (normalized.isBlank() || !seen.add(normalized)) return
            val parsed = runCatching { URI(normalized) }.getOrNull()
            val host = parsed?.host
            val resolvedPort = when {
                parsed == null -> port
                parsed.port > 0 -> parsed.port
                parsed.scheme.equals("https", ignoreCase = true) -> 443
                else -> 80
            }
            result.add(
                Candidate(
                    url = normalized,
                    host = host,
                    port = resolvedPort,
                    requireTcpPrecheck = false,
                    source = source,
                ),
            )
        }

        extraCandidateUrls.forEach { addExplicit(it, "Saved") }

        val localIps = enumerateLocalIpv4Addresses()
        val isEmulatorSubnet = localIps.any { it.startsWith("10.0.2.") }
        if (isEmulatorSubnet) {
            val emuUrl = "http://10.0.2.2:$port"
            if (seen.add(emuUrl)) {
                result.add(Candidate(emuUrl, "10.0.2.2", port, requireTcpPrecheck = true, source = "LAN"))
            }
        }

        val prefixes = LinkedHashSet<String>()
        for (ip in localIps) {
            if (ip.startsWith("10.0.2.")) continue
            val lastDot = ip.lastIndexOf('.')
            if (lastDot > 0) {
                prefixes.add(ip.substring(0, lastDot + 1))
            }
        }
        val ownIps = localIps.toSet()
        for (prefix in prefixes) {
            for (octet in 1..254) {
                val host = "$prefix$octet"
                if (host in ownIps) continue
                val url = "http://$host:$port"
                if (seen.add(url)) {
                    result.add(Candidate(url, host, port, requireTcpPrecheck = true, source = "LAN"))
                }
            }
        }
        return result
    }

    private fun enumerateLocalIpv4Addresses(): List<String> = runCatching {
        val out = ArrayList<String>()
        val interfaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
        while (interfaces.hasMoreElements()) {
            val iface = interfaces.nextElement()
            if (!iface.isUp || iface.isLoopback) continue
            val addrs = iface.inetAddresses
            while (addrs.hasMoreElements()) {
                val addr = addrs.nextElement()
                if (addr is Inet4Address && !addr.isLoopbackAddress && addr.isSiteLocalAddress) {
                    addr.hostAddress?.let(out::add)
                }
            }
        }
        out
    }.getOrDefault(emptyList())

    private fun isTcpPortOpen(host: String, port: Int, timeoutMs: Int): Boolean = runCatching {
        Socket().use { socket ->
            socket.connect(InetSocketAddress(host, port), timeoutMs)
            true
        }
    }.getOrDefault(false)

    /**
     * Strictly validates a `/api/health` response from `bitchord-karaoke-web` so it is
     * never confused with the `:8765` stem server or other LAN HTTP services.
     */
    internal fun parseHealthJson(
        body: String,
        baseUrl: String,
        host: String,
        port: Int,
        latencyMs: Long,
        source: String,
    ): DiscoveredGuestWebServer? = runCatching {
        val obj = json.parseToJsonElement(body).jsonObject
        val status = obj["status"]?.jsonPrimitive?.contentOrNull.orEmpty()
        if (status != "ok") return@runCatching null
        val lanUrl = obj["lanUrl"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val hasTvConnectedField = obj["tvConnected"]?.jsonPrimitive?.booleanOrNull != null
        if (lanUrl.isBlank() && !hasTvConnectedField) return@runCatching null
        DiscoveredGuestWebServer(
            url = baseUrl,
            host = host,
            port = port,
            lanUrl = lanUrl.ifBlank { baseUrl },
            tvConnected = obj["tvConnected"]?.jsonPrimitive?.booleanOrNull ?: false,
            guestCount = obj["guestCount"]?.jsonPrimitive?.intOrNull ?: 0,
            latencyMs = latencyMs,
            source = source,
        )
    }.getOrNull()

    internal fun probeUrl(
        url: String,
        source: String = "LAN",
        client: OkHttpClient = probeClient,
    ): DiscoveredGuestWebServer? {
        val base = TvGuestBridge.normalizeHttpUrl(url)
        if (base.isBlank()) return null
        val parsed = runCatching { URI(base) }.getOrNull() ?: return null
        val host = parsed.host ?: return null
        val port = when {
            parsed.port > 0 -> parsed.port
            parsed.scheme.equals("https", ignoreCase = true) -> 443
            else -> 80
        }

        val request = Request.Builder()
            .url("$base/api/health")
            .get()
            .build()

        val startedNs = System.nanoTime()
        return runCatching {
            client.newCall(request).execute().use { resp ->
                if (resp.code != 200) return@use null
                val latency = ((System.nanoTime() - startedNs) / 1_000_000L).coerceAtLeast(0L)
                val body = resp.body.string()
                parseHealthJson(body, base, host, port, latency, source)
            }
        }.getOrNull()
    }
}
