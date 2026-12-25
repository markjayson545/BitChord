package com.music.bitchord.playback.karaoke

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import com.music.bitchord.data.Http
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request

data class DiscoveredKaraokeServer(
    val url: String,
    val host: String,
    val port: Int,
    val backend: String,
    val format: String?,
    val cachedTracks: Int,
    val latencyMs: Long,
    val requiresAuth: Boolean = false,
    val source: String = "LAN",
)

data class KaraokeDiscoveryState(
    val scanning: Boolean,
    val scanned: Int,
    val total: Int,
    val servers: List<DiscoveredKaraokeServer>,
)

/**
 * Discovers BitChord Docker Karaoke servers on the local network via:
 * 1. Explicit candidate URLs (e.g. currently saved server URL)
 * 2. Fast bounded TCP + HTTP `/v1/health` scan across local private `/24` subnets
 *    (plus `10.0.2.2` when running inside the Android emulator)
 * 3. Optional mDNS / NSD browsing for `_bitchord-karaoke._tcp.`
 */
object RemoteKaraokeDiscovery {

    const val SERVICE_TYPE = "_bitchord-karaoke._tcp."
    private const val TCP_TIMEOUT_MS = 260
    private const val MAX_CONCURRENCY = 64
    private const val EMIT_INTERVAL = 16

    private val json = Json { ignoreUnknownKeys = true }

    private val probeClient: OkHttpClient by lazy {
        Http.transportClient.newBuilder()
            .connectTimeout(700, TimeUnit.MILLISECONDS)
            .readTimeout(1_200, TimeUnit.MILLISECONDS)
            .writeTimeout(700, TimeUnit.MILLISECONDS)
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
        token: String = "",
        port: Int = RemoteKaraokeClient.DEFAULT_PORT,
        extraCandidateUrls: List<String> = emptyList(),
    ): Flow<KaraokeDiscoveryState> = channelFlow {
        val candidates = buildCandidates(port, extraCandidateUrls)
        val total = candidates.size
        val found = ConcurrentHashMap<String, DiscoveredKaraokeServer>()
        val scanned = AtomicInteger(0)

        fun sortedServers(): List<DiscoveredKaraokeServer> = found.values.sortedWith(
            compareBy<DiscoveredKaraokeServer> { it.requiresAuth }
                .thenBy { it.latencyMs }
                .thenBy { it.url },
        )

        fun recordServer(server: DiscoveredKaraokeServer) {
            found.merge(server.url, server) { existing, incoming ->
                if (incoming.latencyMs < existing.latencyMs || (existing.requiresAuth && !incoming.requiresAuth)) {
                    incoming
                } else {
                    existing
                }
            }
            trySend(
                KaraokeDiscoveryState(
                    scanning = true,
                    scanned = scanned.get().coerceAtMost(total),
                    total = total,
                    servers = sortedServers(),
                ),
            )
        }

        trySend(
            KaraokeDiscoveryState(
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
                    resolveNsdService(nsdManager, info) { host, resolvedPort ->
                        launch(Dispatchers.IO) {
                            val url = "http://$host:$resolvedPort"
                            probeUrl(url, token, source = "mDNS", client = probeClient)?.let(::recordServer)
                        }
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
            val semaphore = Semaphore(MAX_CONCURRENCY)
            coroutineScope {
                candidates.map { candidate ->
                    async(Dispatchers.IO) {
                        semaphore.withPermit {
                            val hit = if (candidate.requireTcpPrecheck && candidate.host != null) {
                                if (isTcpPortOpen(candidate.host, candidate.port, TCP_TIMEOUT_MS)) {
                                    probeUrl(candidate.url, token, candidate.source, probeClient)
                                } else {
                                    null
                                }
                            } else {
                                probeUrl(candidate.url, token, candidate.source, probeClient)
                            }
                            val done = scanned.incrementAndGet()
                            if (hit != null) {
                                recordServer(hit)
                            } else if (done % EMIT_INTERVAL == 0 || done == total) {
                                trySend(
                                    KaraokeDiscoveryState(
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
            if (nsdManager != null && discoveryListener != null && nsdStarted.compareAndSet(true, false)) {
                runCatching { nsdManager.stopServiceDiscovery(discoveryListener) }
            }
        }

        send(
            KaraokeDiscoveryState(
                scanning = false,
                scanned = total,
                total = total,
                servers = sortedServers(),
            ),
        )
    }.flowOn(Dispatchers.IO)

    @Suppress("DEPRECATION")
    private fun resolveNsdService(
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

    private fun buildCandidates(port: Int, extraCandidateUrls: List<String>): List<Candidate> {
        val seen = LinkedHashSet<String>()
        val result = ArrayList<Candidate>(260)

        fun addExplicit(rawUrl: String, source: String) {
            val normalized = RemoteKaraokeClient.normalizeUrl(rawUrl)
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
            // Check .1 (gateway / common host) first, then .2..254.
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

    internal fun probeUrl(
        url: String,
        token: String = "",
        source: String = "LAN",
        client: OkHttpClient = probeClient,
    ): DiscoveredKaraokeServer? {
        val base = RemoteKaraokeClient.normalizeUrl(url)
        if (base.isBlank()) return null
        val parsed = runCatching { URI(base) }.getOrNull() ?: return null
        val host = parsed.host ?: return null
        val port = when {
            parsed.port > 0 -> parsed.port
            parsed.scheme.equals("https", ignoreCase = true) -> 443
            else -> 80
        }

        val reqBuilder = Request.Builder()
            .url("$base/v1/health")
            .get()
        if (token.isNotBlank()) {
            reqBuilder.header("Authorization", "Bearer ${token.trim()}")
        }

        val startedNs = System.nanoTime()
        return runCatching {
            client.newCall(reqBuilder.build()).execute().use { resp ->
                val latency = ((System.nanoTime() - startedNs) / 1_000_000L).coerceAtLeast(0L)
                val body = resp.body.string()
                when (resp.code) {
                    200 -> {
                        val obj = json.parseToJsonElement(body).jsonObject
                        val status = obj["status"]?.jsonPrimitive?.content.orEmpty()
                        val backend = obj["backend"]?.jsonPrimitive?.content.orEmpty()
                        if (status != "ok" || backend.isBlank()) return@use null
                        DiscoveredKaraokeServer(
                            url = base,
                            host = host,
                            port = port,
                            backend = backend,
                            format = obj["format"]?.jsonPrimitive?.content,
                            cachedTracks = obj["cached_tracks"]?.jsonPrimitive?.intOrNull ?: 0,
                            latencyMs = latency,
                            requiresAuth = false,
                            source = source,
                        )
                    }
                    401 -> {
                        val wwwAuth = resp.header("WWW-Authenticate").orEmpty()
                        if (wwwAuth.contains("Bearer", ignoreCase = true) &&
                            body.contains("token", ignoreCase = true)
                        ) {
                            DiscoveredKaraokeServer(
                                url = base,
                                host = host,
                                port = port,
                                backend = "Auth required",
                                format = null,
                                cachedTracks = 0,
                                latencyMs = latency,
                                requiresAuth = true,
                                source = source,
                            )
                        } else {
                            null
                        }
                    }
                    else -> null
                }
            }
        }.getOrNull()
    }
}
