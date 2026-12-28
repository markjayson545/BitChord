package com.music.bitchord.connect

import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.music.bitchord.BuildConfig
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** A phone this TV knows of: paired, discovered on the network, or both. */
data class TvConnectDevice(
    val id: String,
    val name: String,
    val platform: String,
    val form: String,
    val paired: Boolean,
    val connected: Boolean,
    val state: State? = null,
    /** elapsedRealtime when [state] arrived, to run its playhead on from. */
    val stateAt: Long = 0L,
    val queue: Queue? = null,
    val addons: List<ConnectAddon>? = null,
)

enum class TvPairingStatus {
    CONNECTING,
    WAITING,
    PAIRED,
    DECLINED,
    FAILED,
}

/** A pairing in progress, initiated by this TV (acting as BitChord PC). */
data class TvConnectPairing(
    val deviceId: String,
    val name: String,
    /** Six digits once both sides have exchanged keys; null while connecting. */
    val code: String? = null,
    val status: TvPairingStatus,
    val message: String? = null,
)

/**
 * BitChord Connect on Android TV, acting entirely as the official desktop app
 * (`desktop/src/connect/manager.ts` in TeamBitChord/BitChord-PC).
 *
 * The TV NEVER listens on a server socket or advertises `_bitchord._tcp`: it
 * discovers BitChord phones via mDNS, remembered last IP, default gateway, and
 * optional manual IP, then dials and pairs/resumes using the exact PC protocol.
 */
internal class TvConnectManager(
    private val context: Context,
    private val onMessage: (from: String, message: ConnectMessage) -> Unit,
    private val onPeerConnected: (id: String) -> Unit,
    private val onPeerDisconnected: (id: String) -> Unit,
) {
    private data class Live(
        var found: TvConnectDiscovery.FoundPhone? = null,
        var link: TvConnectLink? = null,
        var hello: Hello? = null,
        var state: State? = null,
        var stateAt: Long = 0L,
        var queue: Queue? = null,
        var addons: List<ConnectAddon>? = null,
    )

    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO +
            CoroutineExceptionHandler { _, e -> Log.w(TAG, "manager: ${e.message}", e) },
    )
    private val discovery = TvConnectDiscovery(
        context = context,
        scope = scope,
        onMdnsFound = { found ->
            scope.launch {
                if (enabled.value) {
                    consider(found)
                    emitSnapshot()
                }
            }
        },
        onNetworkChanged = {
            if (enabled.value) {
                // New network: every cached non-connected address is stale.
                live.entries.removeIf { it.value.link == null }
                emitSnapshot()
                rescan()
            }
        },
    )

    private var store: TvConnectStore? = null
    private val live = ConcurrentHashMap<String, Live>()
    private val dialling = ConcurrentHashMap.newKeySet<String>()
    private var scanJob: Job? = null
    private var scanTimerJob: Job? = null
    private var pairingJob: Job? = null
    @Volatile private var pairingCancel: (() -> Unit)? = null
    @Volatile private var pairingCancelled = false

    private val _enabled = MutableStateFlow(false)
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    private val _name = MutableStateFlow("")
    val name: StateFlow<String> = _name.asStateFlow()

    private val _devices = MutableStateFlow<List<TvConnectDevice>>(emptyList())
    val devices: StateFlow<List<TvConnectDevice>> = _devices.asStateFlow()

    private val _peers = MutableStateFlow<List<LanConnect.Peer>>(emptyList())
    val peers: StateFlow<List<LanConnect.Peer>> = _peers.asStateFlow()

    private val _paired = MutableStateFlow<List<PairedDevice>>(emptyList())
    val paired: StateFlow<List<PairedDevice>> = _paired.asStateFlow()

    private val _pairing = MutableStateFlow<TvConnectPairing?>(null)
    val pairing: StateFlow<TvConnectPairing?> = _pairing.asStateFlow()

    private val _scanning = MutableStateFlow(false)
    val scanning: StateFlow<Boolean> = _scanning.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    private val started = AtomicBoolean(false)
    private var startupDelayJob: Job? = null
    @Volatile private var cachedPaired: List<TvPairedPhone> = emptyList()

    /**
     * Opens secure storage and starts discovery off the main thread, delaying
     * active mDNS/IP scanning by [initialDelayMs] so cold start stays uncontested.
     */
    fun startAsync(initialDelayMs: Long = 3_000L) {
        if (!started.compareAndSet(false, true)) return
        startupDelayJob = scope.launch {
            val opened = TvConnectStore.open(context)
            if (opened == null) {
                Log.w(TAG, "no secure storage for pairing keys; Connect stays off")
                return@launch
            }
            store = opened
            cachedPaired = opened.paired()
            _name.value = opened.customName ?: TvConnectStore.defaultName(context)
            _paired.value = cachedPaired.map { it.toPairedDevice() }
            withContext(Dispatchers.Main.immediate) {
                runCatching {
                    ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
                        override fun onStart(owner: LifecycleOwner) {
                            if (_enabled.value) rescan()
                        }
                    })
                }
            }
            if (opened.enabled) {
                _enabled.value = true
                if (initialDelayMs > 0L) delay(initialDelayMs)
                if (_enabled.value) run()
            } else {
                _enabled.value = false
                emitSnapshot()
            }
        }
    }

    private fun run() {
        _enabled.value = true
        discovery.start()
        emitSnapshot()
        rescan()
        scanTimerJob?.cancel()
        scanTimerJob = scope.launch {
            while (isActive) {
                val hasOfflinePaired = cachedPaired.any { live[it.id]?.link == null }
                delay(if (hasOfflinePaired) SCAN_MS else IDLE_SCAN_MS)
                if (cachedPaired.any { live[it.id]?.link == null }) {
                    rescan()
                }
            }
        }
    }

    private fun halt() {
        startupDelayJob?.cancel()
        startupDelayJob = null
        _enabled.value = false
        discovery.stop()
        scanTimerJob?.cancel()
        scanTimerJob = null
        scanJob?.cancel()
        scanJob = null
        _scanning.value = false
        cancelPairing()
        live.values.forEach { entry ->
            entry.link?.close("off")
            entry.link = null
        }
        live.clear()
        emitSnapshot()
    }

    // ---- Settings ---------------------------------------------------------------

    fun setEnabled(on: Boolean) {
        startupDelayJob?.cancel()
        startupDelayJob = null
        val s = store ?: return
        s.enabled = on
        if (on) run() else halt()
    }

    fun rename(newName: String?) {
        val s = store ?: return
        s.customName = newName
        _name.value = s.customName ?: TvConnectStore.defaultName(context)
        val info = DeviceInfo(_name.value)
        live.values.forEach { it.link?.send(info) }
        emitSnapshot()
    }

    fun forget(id: String) {
        val s = store ?: return
        s.forget(id)
        cachedPaired = s.paired()
        _paired.value = cachedPaired.map { it.toPairedDevice() }
        live.remove(id)?.link?.close("forgotten")
        emitSnapshot()
    }

    fun send(id: String, message: ConnectMessage): Boolean =
        live[id]?.link?.send(message) ?: false

    fun connectedIds(): List<String> =
        live.entries.filter { it.value.link != null }.map { it.key }

    fun peerName(id: String): String =
        store?.find(id)?.name ?: live[id]?.hello?.name ?: live[id]?.found?.name ?: "Phone"

    fun deviceOf(id: String?): TvConnectDevice? =
        if (id == null) null else _devices.value.firstOrNull { it.id == id }

    fun clearError() {
        _error.value = null
    }

    fun clearPairingResult() {
        val current = _pairing.value ?: return
        if (current.status == TvPairingStatus.WAITING || current.status == TvPairingStatus.CONNECTING) return
        _pairing.value = null
    }

    // ---- Discovery & Dialing ----------------------------------------------------

    fun rescan() {
        if (!_enabled.value) return
        if (scanJob?.isActive == true) return
        scanJob = scope.launch {
            _scanning.value = true
            try {
                scan()
            } finally {
                _scanning.value = false
                emitSnapshot()
            }
        }
    }

    private suspend fun scan() {
        val s = store ?: return
        val pairedPhones = s.paired().also { cachedPaired = it }
        val candidates = ArrayList<TvConnectDiscovery.FoundPhone>()
        candidates += discovery.currentMdns()
        // Last remembered IP for each paired phone not already found via mDNS.
        for (phone in pairedPhones) {
            val host = phone.host
            if (!host.isNullOrBlank() && candidates.none { it.id == phone.id }) {
                candidates += TvConnectDiscovery.FoundPhone(
                    id = phone.id,
                    name = phone.name,
                    host = host,
                    port = phone.port ?: ConnectProtocol.DEFAULT_PORT,
                    via = TvConnectDiscovery.Via.REMEMBERED,
                )
            }
        }
        // Default gateways (phone hotspot or USB tether, plus emulator bridge)
        // only when there are still offline paired phones or no phones paired yet.
        val allPairedConnected = pairedPhones.isNotEmpty() && pairedPhones.all { live[it.id]?.link != null }
        if (!allPairedConnected) {
            for (host in discovery.gateways()) {
                if (candidates.none { it.host == host }) {
                    candidates += TvConnectDiscovery.FoundPhone(
                        id = null,
                        name = null,
                        host = host,
                        port = ConnectProtocol.DEFAULT_PORT,
                        via = TvConnectDiscovery.Via.GATEWAY,
                    )
                }
            }
        }
        candidates.map { candidate ->
            scope.async { consider(candidate) }
        }.awaitAll()
    }

    private suspend fun consider(candidate: TvConnectDiscovery.FoundPhone) {
        val s = store ?: return
        if (candidate.id != null && live[candidate.id]?.link != null) return
        val key = "${candidate.host}:${candidate.port}"
        if (!dialling.add(key)) return
        try {
            val timeout = when (candidate.via) {
                TvConnectDiscovery.Via.MDNS, TvConnectDiscovery.Via.MANUAL -> 3_000L
                TvConnectDiscovery.Via.GATEWAY, TvConnectDiscovery.Via.REMEMBERED -> 1_500L
            }
            val greeting = TvConnectLink.greet(
                client = TvConnectLink.defaultClient,
                host = candidate.host,
                port = candidate.port,
                own = own(s),
                timeoutMs = timeout,
            )
            val id = greeting.hello.id
            if (id == s.deviceId) {
                greeting.close("self")
                return
            }
            val found = candidate.copy(id = id, name = greeting.hello.name)
            val entry = entryFor(id)
            entry.found = found
            entry.hello = greeting.hello
            if (entry.link != null) {
                greeting.close("duplicate")
                return
            }
            val phone = s.find(id)
            if (phone == null) {
                // Unpaired: listed so the user can pair from TV.
                greeting.close("later")
                emitSnapshot()
                return
            }
            if (greeting.hello.known != true) {
                // Phone forgot this TV: drop our stale key and list as unpaired.
                greeting.close("unpaired")
                s.forget(id)
                _paired.value = s.paired().map { it.toPairedDevice() }
                emitSnapshot()
                return
            }
            val phoneKey = s.keyOf(id) ?: run {
                greeting.close("unpaired")
                return
            }
            val link = TvConnectLink.resume(
                greeting = greeting,
                key = phoneKey,
                own = own(s),
                scope = scope,
                onMessage = { msg -> handleMessage(id, msg) },
                onClosed = { handleClosed(id, entry) },
            )
            attach(id, link, found)
        } catch (e: CancellationException) {
            throw e
        } catch (e: TvConnectLink.HandshakeError) {
            if (e.code == TvConnectLink.HandshakeError.Code.UNPAIRED && candidate.id != null) {
                s.forget(candidate.id)
                _paired.value = s.paired().map { it.toPairedDevice() }
                emitSnapshot()
            } else if (candidate.via != TvConnectDiscovery.Via.GATEWAY) {
                Log.w(TAG, "could not reach ${candidate.host}:${candidate.port} (${candidate.via}): ${e.message}")
            }
        } catch (e: Throwable) {
            if (candidate.via != TvConnectDiscovery.Via.GATEWAY) {
                Log.w(TAG, "could not reach ${candidate.host}:${candidate.port} (${candidate.via}): ${e.message}")
            }
        } finally {
            dialling.remove(key)
        }
    }

    // ---- Pairing ----------------------------------------------------------------

    fun pair(id: String) {
        val s = store ?: run {
            _error.value = "Connect is unavailable on this TV"
            return
        }
        val entry = live[id] ?: return
        val found = entry.found ?: return
        val current = _pairing.value
        if (current?.status == TvPairingStatus.WAITING || current?.status == TvPairingStatus.CONNECTING) return
        val displayName = entry.hello?.name ?: found.name ?: "Phone"
        startPairingWith(s, id, displayName, found)
    }

    fun connectManual(input: String) {
        val s = store ?: run {
            _error.value = "Connect is unavailable on this TV"
            return
        }
        val parsed = TvConnectDiscovery.parseManualEndpoint(input)
        if (parsed == null) {
            _error.value = "Enter a valid IP address (e.g. 192.168.1.50)"
            return
        }
        val current = _pairing.value
        if (current?.status == TvPairingStatus.WAITING || current?.status == TvPairingStatus.CONNECTING) return
        val (host, port) = parsed
        _error.value = null
        pairingCancelled = false
        pairingJob?.cancel()
        _pairing.value = TvConnectPairing(
            deviceId = "$host:$port",
            name = "$host:$port",
            code = null,
            status = TvPairingStatus.CONNECTING,
        )
        pairingJob = scope.launch {
            var greeting: TvConnectLink.Greeting? = null
            try {
                val g = TvConnectLink.greet(
                    client = TvConnectLink.defaultClient,
                    host = host,
                    port = port,
                    own = own(s),
                    timeoutMs = 5_000L,
                )
                greeting = g
                pairingCancel = {
                    pairingCancelled = true
                    g.close("cancelled")
                }
                val id = g.hello.id
                if (id == s.deviceId) {
                    g.close("self")
                    _pairing.value = null
                    return@launch
                }
                val found = TvConnectDiscovery.FoundPhone(
                    id = id,
                    name = g.hello.name,
                    host = host,
                    port = port,
                    via = TvConnectDiscovery.Via.MANUAL,
                )
                val entry = entryFor(id)
                entry.found = found
                entry.hello = g.hello
                if (entry.link != null) {
                    g.close("duplicate")
                    _pairing.value = null
                    emitSnapshot()
                    return@launch
                }
                val existingKey = s.keyOf(id)
                if (existingKey != null && g.hello.known == true) {
                    val link = TvConnectLink.resume(
                        greeting = g,
                        key = existingKey,
                        own = own(s),
                        scope = scope,
                        onMessage = { msg -> handleMessage(id, msg) },
                        onClosed = { handleClosed(id, entry) },
                    )
                    greeting = null
                    attach(id, link, found)
                    _pairing.value = null
                    return@launch
                }
                if (existingKey != null) {
                    s.forget(id)
                    _paired.value = s.paired().map { it.toPairedDevice() }
                }
                val displayName = g.hello.name.ifBlank { "$host:$port" }
                runPairOnGreeting(s, g, displayName, found)
                greeting = null
            } catch (e: CancellationException) {
                greeting?.close("cancelled")
                throw e
            } catch (e: TvConnectLink.HandshakeError) {
                greeting?.close("error")
                if (pairingCancelled) {
                    _pairing.value = null
                } else {
                    val msg = friendlyHandshakeError(e)
                    _error.value = msg
                    _pairing.value = TvConnectPairing(
                        deviceId = "$host:$port",
                        name = "$host:$port",
                        status = if (e.code == TvConnectLink.HandshakeError.Code.DECLINED) {
                            TvPairingStatus.DECLINED
                        } else {
                            TvPairingStatus.FAILED
                        },
                        message = msg,
                    )
                }
            } catch (e: Throwable) {
                greeting?.close("error")
                if (!pairingCancelled) {
                    val msg = e.message?.takeIf { it.isNotBlank() } ?: "Couldn't reach $host:$port"
                    _error.value = msg
                    _pairing.value = TvConnectPairing(
                        deviceId = "$host:$port",
                        name = "$host:$port",
                        status = TvPairingStatus.FAILED,
                        message = msg,
                    )
                } else {
                    _pairing.value = null
                }
            } finally {
                pairingCancel = null
                emitSnapshot()
            }
        }
    }

    private fun startPairingWith(
        s: TvConnectStore,
        id: String,
        displayName: String,
        found: TvConnectDiscovery.FoundPhone,
    ) {
        _error.value = null
        pairingCancelled = false
        pairingJob?.cancel()
        _pairing.value = TvConnectPairing(
            deviceId = id,
            name = displayName,
            code = null,
            status = TvPairingStatus.CONNECTING,
        )
        pairingJob = scope.launch {
            try {
                val greeting = TvConnectLink.greet(
                    client = TvConnectLink.defaultClient,
                    host = found.host,
                    port = found.port,
                    own = own(s),
                    timeoutMs = 5_000L,
                )
                pairingCancel = {
                    pairingCancelled = true
                    greeting.close("cancelled")
                }
                runPairOnGreeting(s, greeting, displayName, found)
            } catch (e: CancellationException) {
                throw e
            } catch (e: TvConnectLink.HandshakeError) {
                _pairing.value = if (pairingCancelled) {
                    null
                } else {
                    TvConnectPairing(
                        deviceId = id,
                        name = displayName,
                        status = if (e.code == TvConnectLink.HandshakeError.Code.DECLINED) {
                            TvPairingStatus.DECLINED
                        } else {
                            TvPairingStatus.FAILED
                        },
                        message = friendlyHandshakeError(e),
                    )
                }
            } catch (e: Throwable) {
                _pairing.value = if (pairingCancelled) {
                    null
                } else {
                    TvConnectPairing(
                        deviceId = id,
                        name = displayName,
                        status = TvPairingStatus.FAILED,
                        message = e.message,
                    )
                }
            } finally {
                pairingCancel = null
                emitSnapshot()
            }
        }
    }

    private suspend fun runPairOnGreeting(
        s: TvConnectStore,
        greeting: TvConnectLink.Greeting,
        displayName: String,
        found: TvConnectDiscovery.FoundPhone,
    ) {
        val peerId = greeting.hello.id
        var lastCode: String? = null
        val link = TvConnectLink.pair(
            greeting = greeting,
            own = own(s),
            scope = scope,
            onCode = { code ->
                lastCode = code
                _pairing.value = TvConnectPairing(
                    deviceId = peerId,
                    name = displayName,
                    code = code,
                    status = TvPairingStatus.WAITING,
                )
            },
            onPaired = { key ->
                s.remember(
                    TvPairedPhone(
                        id = peerId,
                        name = greeting.hello.name,
                        platform = greeting.hello.platform,
                        form = greeting.hello.form,
                        key = Base64.getEncoder().encodeToString(key),
                        pairedAt = System.currentTimeMillis(),
                        host = found.host,
                        port = found.port,
                    ),
                )
                _paired.value = s.paired().map { it.toPairedDevice() }
            },
            onMessage = { msg -> handleMessage(peerId, msg) },
            onClosed = { handleClosed(peerId, entryFor(peerId)) },
        )
        attach(peerId, link, found.copy(id = peerId, name = greeting.hello.name))
        _pairing.value = TvConnectPairing(
            deviceId = peerId,
            name = displayName,
            code = lastCode,
            status = TvPairingStatus.PAIRED,
        )
        scope.launch {
            delay(1_800)
            val current = _pairing.value
            if (current?.deviceId == peerId && current.status == TvPairingStatus.PAIRED) {
                _pairing.value = null
            }
        }
    }

    fun cancelPairing() {
        pairingCancelled = true
        pairingCancel?.invoke()
        pairingCancel = null
        pairingJob?.cancel()
        pairingJob = null
        _pairing.value = null
    }

    // ---- Session Lifecycle ------------------------------------------------------

    private fun attach(id: String, link: TvConnectLink, found: TvConnectDiscovery.FoundPhone) {
        val entry = entryFor(id)
        val previous = entry.link
        entry.link = link
        entry.found = found
        entry.hello = link.peer
        if (previous != null && previous !== link) {
            previous.close("replaced")
        }
        store?.let { s ->
            s.updateEndpoint(id, found.host, found.port, link.peer.name)
            _paired.value = s.paired().map { it.toPairedDevice() }
        }
        link.send(AddonsRequest)
        link.send(Control("sync"))
        emitSnapshot()
        onPeerConnected(id)
    }

    private fun handleClosed(id: String, entry: Live) {
        val current = live[id]
        if (current !== entry) return
        val hadLink = entry.link != null
        entry.link = null
        entry.state = null
        entry.queue = null
        if (!hadLink) return
        emitSnapshot()
        onPeerDisconnected(id)
        // Reconnect quickly in case it was a blip; the 12 s timer covers the rest.
        scope.launch {
            delay(RECONNECT_DELAY_MS)
            if (_enabled.value && live[id]?.link == null) rescan()
        }
    }

    private fun handleMessage(from: String, message: ConnectMessage) {
        val entry = entryFor(from)
        when (message) {
            is State -> {
                entry.state = message
                entry.stateAt = SystemClock.elapsedRealtime()
            }
            is Queue -> entry.queue = message
            is Addons -> entry.addons = message.addons
            is DeviceInfo -> {
                store?.let { s ->
                    s.rename(from, message.name)
                    _paired.value = s.paired().map { it.toPairedDevice() }
                }
                entry.hello = entry.hello?.copy(name = message.name)
            }
            is Ping -> {
                entry.link?.send(Pong(message.at))
                return
            }
            else -> Unit
        }
        onMessage(from, message)
        emitSnapshot()
    }

    private fun entryFor(id: String): Live = live.computeIfAbsent(id) { Live() }

    private fun emitSnapshot() {
        val storedPhones = cachedPaired
        val ids = LinkedHashSet<String>()
        storedPhones.forEach { ids += it.id }
        ids.addAll(live.keys)
        val deviceList = ids.map { id ->
            val phone = storedPhones.firstOrNull { it.id == id }
            val entry = live[id]
            TvConnectDevice(
                id = id,
                name = phone?.name ?: entry?.hello?.name ?: entry?.found?.name ?: "Phone",
                platform = phone?.platform ?: entry?.hello?.platform ?: "android",
                form = phone?.form ?: entry?.hello?.form ?: "phone",
                paired = phone != null,
                connected = entry?.link != null,
                state = entry?.state,
                stateAt = entry?.stateAt ?: 0L,
                queue = entry?.queue,
                addons = entry?.addons,
            )
        }
        if (_devices.value != deviceList) {
            _devices.value = deviceList
        }
        val peerList = deviceList
            .filter { it.connected }
            .map { d ->
                LanConnect.Peer(
                    id = d.id,
                    name = d.name,
                    platform = d.platform,
                    form = d.form,
                    state = d.state,
                    stateAt = d.stateAt,
                    queue = d.queue,
                    addons = d.addons,
                )
            }
        if (_peers.value != peerList) {
            _peers.value = peerList
        }
    }

    private fun own(s: TvConnectStore): TvConnectLink.OwnDevice = TvConnectLink.OwnDevice(
        id = s.deviceId,
        name = _name.value.ifBlank { TvConnectStore.defaultName(context) },
        platform = "android",
        // Advertise as "desktop" so unmodified BitChord phone apps display the PC icon cleanly.
        form = "desktop",
        app = BuildConfig.VERSION_NAME,
    )

    private fun friendlyHandshakeError(e: TvConnectLink.HandshakeError): String = when (e.code) {
        TvConnectLink.HandshakeError.Code.DECLINED -> "Pairing declined on phone"
        TvConnectLink.HandshakeError.Code.BUSY -> "Phone is busy pairing with another device"
        TvConnectLink.HandshakeError.Code.UNPAIRED -> "Phone is no longer paired"
        TvConnectLink.HandshakeError.Code.VERSION -> e.message ?: "Incompatible Connect version"
        TvConnectLink.HandshakeError.Code.TIMEOUT -> "Connection timed out"
        TvConnectLink.HandshakeError.Code.UNREACHABLE -> e.message ?: "Could not reach phone"
        else -> e.message ?: e.code.wire
    }

    companion object {
        private const val TAG = "BitChordConnect"
        private const val SCAN_MS = 12_000L
        private const val IDLE_SCAN_MS = 60_000L
        private const val RECONNECT_DELAY_MS = 2_000L
    }
}
