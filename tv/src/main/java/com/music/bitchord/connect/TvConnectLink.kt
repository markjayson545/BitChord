package com.music.bitchord.connect

import android.util.Log
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.WebSocketSession
import io.ktor.websocket.close
import io.ktor.websocket.readBytes
import io.ktor.websocket.readReason
import io.ktor.websocket.readText
import java.net.Proxy
import java.security.interfaces.ECPublicKey
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * One connection to a phone, from this TV's side (acting as BitChord PC):
 * the TV dials, the phone listens.
 *
 * Kotlin port of `desktop/src/connect/link.ts` in TeamBitChord/BitChord-PC.
 * Uses [java.util.Base64] so pure JVM unit tests run without Android stubs.
 */
internal class TvConnectLink private constructor(
    private val ws: DefaultClientWebSocketSession,
    private val channel: ConnectCrypto.Channel,
    val peer: Hello,
    private val scope: CoroutineScope,
    private val onMessage: (ConnectMessage) -> Unit,
    private val onClosed: (String) -> Unit,
) {
    data class OwnDevice(
        val id: String,
        val name: String,
        val platform: String,
        val form: String,
        val app: String,
    )

    class HandshakeError(
        val code: Code,
        message: String? = null,
    ) : Exception(message ?: code.wire) {
        enum class Code(val wire: String) {
            UNREACHABLE("unreachable"),
            TIMEOUT("timeout"),
            PROTOCOL("protocol"),
            VERSION("version"),
            UNPAIRED("unpaired"),
            DECLINED("declined"),
            BUSY("busy"),
            CLOSED("closed"),
        }
    }

    /** A phone's answer to [Hello]: who it is, and whether it still holds a key for us. */
    class Greeting(
        internal val ws: DefaultClientWebSocketSession,
        val hello: Hello,
        internal val clientNonce: ByteArray,
        internal val serverNonce: ByteArray,
    ) {
        fun close(reason: String = "bye") {
            closeAsync(ws, reason)
        }
    }

    private val closed = AtomicBoolean(false)
    private val outbox = Channel<ConnectMessage>(Channel.UNLIMITED)
    private val writerJob: Job
    private val readerJob: Job

    init {
        writerJob = scope.launch {
            try {
                for (message in outbox) {
                    val plain = ConnectProtocol.json
                        .encodeToString(ConnectMessage.serializer(), message)
                        .toByteArray()
                    ws.send(Frame.Binary(true, channel.seal(plain)))
                }
            } catch (_: Throwable) {
                // Socket closed; reader tears down the session.
            }
        }
        readerJob = scope.launch {
            var reason = "closed"
            try {
                for (frame in ws.incoming) {
                    if (frame !is Frame.Binary) continue
                    val plain = channel.open(frame.readBytes()) ?: continue
                    val message = decodeMessage(plain.decodeToString()) ?: continue
                    onMessage(message)
                }
                reason = runCatching { ws.closeReason.await()?.message?.takeIf { it.isNotBlank() } }
                    .getOrNull() ?: "closed"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                reason = e.message?.takeIf { it.isNotBlank() } ?: "error"
            } finally {
                if (closed.compareAndSet(false, true)) {
                    outbox.close()
                    writerJob.cancel()
                    runCatching { ws.close(CloseReason(CloseReason.Codes.NORMAL, reason)) }
                    onClosed(reason)
                }
            }
        }
    }

    fun send(message: ConnectMessage): Boolean {
        if (closed.get()) return false
        return outbox.trySend(message).isSuccess
    }

    fun close(reason: String = "bye") {
        if (closed.compareAndSet(false, true)) {
            outbox.close()
            writerJob.cancel()
            readerJob.cancel()
            scope.launch {
                runCatching { ws.close(CloseReason(CloseReason.Codes.NORMAL, reason)) }
                onClosed(reason)
            }
        }
    }

    companion object {
        private const val TAG = "BitChordConnect"
        private const val READY_TIMEOUT_MS = 5_000L

        /** Shared Ktor OkHttp WebSocket client bypassing HTTP proxies on LAN. */
        val defaultClient: HttpClient by lazy {
            HttpClient(OkHttp) {
                engine {
                    config {
                        proxy(Proxy.NO_PROXY)
                        connectTimeout(8, TimeUnit.SECONDS)
                        readTimeout(0, TimeUnit.SECONDS)
                    }
                }
                install(WebSockets) {
                    pingIntervalMillis = 15_000
                }
            }
        }

        /** Dials and says [Hello]; returns the phone's [Hello] back on the open socket. */
        suspend fun greet(
            client: HttpClient,
            host: String,
            port: Int,
            own: OwnDevice,
            timeoutMs: Long = 3_000L,
        ): Greeting {
            val urlHost = if (host.contains(':') && !host.startsWith('[')) "[$host]" else host
            val ws: DefaultClientWebSocketSession = try {
                withTimeoutOrNull(timeoutMs) {
                    client.webSocketSession(urlString = "ws://$urlHost:$port${ConnectProtocol.PATH}")
                } ?: throw HandshakeError(HandshakeError.Code.UNREACHABLE, "timed out")
            } catch (e: CancellationException) {
                throw e
            } catch (e: HandshakeError) {
                throw e
            } catch (e: Throwable) {
                throw HandshakeError(HandshakeError.Code.UNREACHABLE, e.message)
            }

            try {
                val clientNonce = ConnectCrypto.nonce()
                val hello = Hello(
                    v = ConnectProtocol.VERSION,
                    id = own.id,
                    name = own.name,
                    platform = own.platform,
                    form = own.form,
                    app = own.app,
                    nonce = Base64.getEncoder().encodeToString(clientNonce),
                )
                ws.sendText(hello)

                val answer = withTimeoutOrNull(timeoutMs) {
                    ws.incoming.receiveCatching().getOrNull()
                } ?: throw HandshakeError(HandshakeError.Code.TIMEOUT)

                val back = parseText(answer)
                if (back !is Hello) {
                    failFrom(answer)
                }
                if (back.v != ConnectProtocol.VERSION) {
                    throw HandshakeError(
                        HandshakeError.Code.VERSION,
                        "The phone speaks Connect v${back.v}",
                    )
                }
                val serverNonce = runCatching { Base64.getDecoder().decode(back.nonce) }
                    .getOrNull() ?: throw HandshakeError(HandshakeError.Code.PROTOCOL, "bad nonce")
                return Greeting(ws, back, clientNonce, serverNonce)
            } catch (e: CancellationException) {
                runCatching { ws.close(CloseReason(CloseReason.Codes.NORMAL, "cancelled")) }
                throw e
            } catch (e: Throwable) {
                runCatching { ws.close(CloseReason(CloseReason.Codes.NORMAL, "error")) }
                if (e is HandshakeError) throw e
                throw HandshakeError(HandshakeError.Code.PROTOCOL, e.message)
            }
        }

        /** A known phone: both sides prove the pairing key with a sealed [Ready]. */
        suspend fun resume(
            greeting: Greeting,
            key: ByteArray,
            own: OwnDevice,
            scope: CoroutineScope,
            onMessage: (ConnectMessage) -> Unit,
            onClosed: (String) -> Unit,
        ): TvConnectLink {
            val ws = greeting.ws
            if (greeting.hello.known != true) {
                closeNow(ws, "unpaired")
                throw HandshakeError(HandshakeError.Code.UNPAIRED)
            }
            val (c2s, s2c) = ConnectCrypto.sessionKeys(key, greeting.clientNonce, greeting.serverNonce)
            val channel = ConnectCrypto.Channel(sendKey = c2s, receiveKey = s2c)
            try {
                val readyBytes = ConnectProtocol.json
                    .encodeToString(ConnectMessage.serializer(), Ready(own.name))
                    .toByteArray()
                ws.send(Frame.Binary(true, channel.seal(readyBytes)))

                val answer = withTimeoutOrNull(READY_TIMEOUT_MS) {
                    ws.incoming.receiveCatching().getOrNull()
                } ?: throw HandshakeError(HandshakeError.Code.TIMEOUT)

                if (answer !is Frame.Binary) {
                    failFrom(answer)
                }
                val plain = channel.open(answer.readBytes())
                val msg = plain?.let { decodeMessage(it.decodeToString()) }
                if (msg !is Ready) {
                    throw HandshakeError(HandshakeError.Code.UNPAIRED)
                }
                return TvConnectLink(ws, channel, greeting.hello, scope, onMessage, onClosed)
            } catch (e: CancellationException) {
                closeNow(ws, "cancelled")
                throw e
            } catch (e: Throwable) {
                closeNow(ws, "unpaired")
                if (e is HandshakeError) throw e
                throw HandshakeError(HandshakeError.Code.UNPAIRED, e.message)
            }
        }

        /**
         * A new phone: the P-256 code comparison. [onCode] runs once both sides
         * can show the 6 digits; the phone's listener then has 90 seconds to accept.
         * The derived pairing key is passed to [onPaired] before our sealed [Ready].
         */
        suspend fun pair(
            greeting: Greeting,
            own: OwnDevice,
            scope: CoroutineScope,
            onCode: (String) -> Unit,
            onPaired: (ByteArray) -> Unit,
            onMessage: (ConnectMessage) -> Unit,
            onClosed: (String) -> Unit,
            pairingTimeoutMs: Long = 95_000L,
        ): TvConnectLink {
            val ws = greeting.ws
            try {
                val mine = ConnectCrypto.generateKeyPair()
                val myPub = ConnectCrypto.encodePublic(mine.public as ECPublicKey)
                ws.sendText(PairOffer(Base64.getEncoder().encodeToString(myPub)))

                val offered = withTimeoutOrNull(READY_TIMEOUT_MS) {
                    ws.incoming.receiveCatching().getOrNull()
                } ?: throw HandshakeError(HandshakeError.Code.TIMEOUT)

                val theirs = parseText(offered)
                if (theirs !is PairOffer) {
                    failFrom(offered)
                }
                val serverPub = runCatching { Base64.getDecoder().decode(theirs.pub) }.getOrNull()
                    ?: throw HandshakeError(HandshakeError.Code.PROTOCOL, "bad key")
                val serverKey = runCatching {
                    ConnectCrypto.decodePublic(serverPub, mine.public as ECPublicKey)
                }.getOrNull() ?: throw HandshakeError(HandshakeError.Code.PROTOCOL, "invalid key")

                val shared = ConnectCrypto.agree(mine, serverKey)
                val transcript = ConnectCrypto.transcript(
                    own.id,
                    greeting.hello.id,
                    greeting.clientNonce,
                    greeting.serverNonce,
                    myPub,
                    serverPub,
                )
                onCode(ConnectCrypto.pairingCode(shared, transcript))

                val decided = withTimeoutOrNull(pairingTimeoutMs) {
                    ws.incoming.receiveCatching().getOrNull()
                } ?: throw HandshakeError(HandshakeError.Code.TIMEOUT)

                if (decided !is Frame.Binary) {
                    failFrom(decided)
                }
                val key = ConnectCrypto.pairingKey(shared, transcript)
                val (c2s, s2c) = ConnectCrypto.sessionKeys(key, greeting.clientNonce, greeting.serverNonce)
                val channel = ConnectCrypto.Channel(sendKey = c2s, receiveKey = s2c)
                val plain = channel.open(decided.readBytes())
                val msg = plain?.let { decodeMessage(it.decodeToString()) }
                if (msg !is Ready) {
                    throw HandshakeError(HandshakeError.Code.PROTOCOL, "expected ready")
                }
                onPaired(key)
                val readyBytes = ConnectProtocol.json
                    .encodeToString(ConnectMessage.serializer(), Ready(own.name))
                    .toByteArray()
                ws.send(Frame.Binary(true, channel.seal(readyBytes)))
                return TvConnectLink(ws, channel, greeting.hello, scope, onMessage, onClosed)
            } catch (e: CancellationException) {
                closeNow(ws, "cancelled")
                throw e
            } catch (e: Throwable) {
                closeNow(ws, "error")
                if (e is HandshakeError) throw e
                throw HandshakeError(HandshakeError.Code.PROTOCOL, e.message)
            }
        }

        internal fun decodeMessage(text: String): ConnectMessage? =
            runCatching { ConnectProtocol.json.decodeFromString(ConnectMessage.serializer(), text) }
                .onFailure { Log.d(TAG, "unreadable frame: ${it.message}") }
                .getOrNull()

        private fun parseText(frame: Frame): ConnectMessage? =
            if (frame is Frame.Text) decodeMessage(frame.readText()) else null

        private fun failFrom(frame: Frame): Nothing {
            if (frame is Frame.Close) {
                throw HandshakeError(
                    HandshakeError.Code.CLOSED,
                    frame.readReason()?.message?.takeIf { it.isNotBlank() } ?: "closed",
                )
            }
            val msg = parseText(frame)
            if (msg is ConnectError) {
                val code = HandshakeError.Code.entries.firstOrNull { it.wire == msg.code }
                    ?: HandshakeError.Code.PROTOCOL
                throw HandshakeError(code, msg.message)
            }
            throw HandshakeError(HandshakeError.Code.PROTOCOL)
        }

        private suspend fun WebSocketSession.sendText(message: ConnectMessage) {
            send(Frame.Text(ConnectProtocol.json.encodeToString(ConnectMessage.serializer(), message)))
        }

        private suspend fun closeNow(ws: WebSocketSession, reason: String) {
            runCatching { ws.close(CloseReason(CloseReason.Codes.NORMAL, reason)) }
        }

        private val closeScope = kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO,
        )

        private fun closeAsync(ws: WebSocketSession, reason: String) {
            closeScope.launch { closeNow(ws, reason) }
        }
    }
}
