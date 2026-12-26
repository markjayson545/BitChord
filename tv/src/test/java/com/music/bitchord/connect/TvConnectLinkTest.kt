package com.music.bitchord.connect

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.routing.routing
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.server.websocket.WebSockets as ServerWebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readBytes
import io.ktor.websocket.readText
import java.security.interfaces.ECPublicKey
import java.util.Base64
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class TvConnectLinkTest {

    private val tvOwn = TvConnectLink.OwnDevice(
        id = "tv-pc-1",
        name = "Living Room TV",
        platform = "android",
        form = "desktop",
        app = "1.12",
    )

    private fun newClient() = HttpClient(OkHttp) {
        install(ClientWebSockets)
    }

    private fun startMockPhone(
        knownKey: ByteArray? = null,
        acceptPairing: Boolean = true,
        sendUnpairedError: Boolean = false,
        onPhoneCode: ((String) -> Unit)? = null,
        onServerMessage: (suspend (ConnectMessage, suspend (ConnectMessage) -> Unit) -> Unit)? = null,
    ): Pair<Int, () -> Unit> {
        val server = embeddedServer(CIO, port = 0, host = "127.0.0.1") {
            install(ServerWebSockets)
            routing {
                webSocket(ConnectProtocol.PATH) {
                    val hello = (incoming.receive() as? Frame.Text)
                        ?.let { TvConnectLink.decodeMessage(it.readText()) } as? Hello
                        ?: return@webSocket close(CloseReason(CloseReason.Codes.PROTOCOL_ERROR, "hello"))
                    val clientNonce = Base64.getDecoder().decode(hello.nonce)
                    val serverNonce = ConnectCrypto.nonce()
                    sendText(
                        Hello(
                            v = ConnectProtocol.VERSION,
                            id = "phone-1",
                            name = "Pixel 9 Pro",
                            platform = "android",
                            form = "phone",
                            app = "1.12",
                            nonce = Base64.getEncoder().encodeToString(serverNonce),
                            known = knownKey != null,
                        ),
                    )
                    when (val next = incoming.receive()) {
                        is Frame.Binary -> {
                            if (knownKey == null || sendUnpairedError) {
                                sendText(ConnectError("unpaired"))
                                return@webSocket close(CloseReason(CloseReason.Codes.NORMAL, "unpaired"))
                            }
                            val (c2s, s2c) = ConnectCrypto.sessionKeys(knownKey, clientNonce, serverNonce)
                            val ch = ConnectCrypto.Channel(sendKey = s2c, receiveKey = c2s)
                            val ready = ch.open(next.readBytes())
                                ?.let { TvConnectLink.decodeMessage(it.decodeToString()) } as? Ready
                            if (ready == null) {
                                sendText(ConnectError("unpaired"))
                                return@webSocket close(CloseReason(CloseReason.Codes.NORMAL, "unpaired"))
                            }
                            sendSealed(ch, Ready("Pixel 9 Pro"))
                            relayMessages(ch, onServerMessage)
                        }
                        is Frame.Text -> {
                            val offer = TvConnectLink.decodeMessage(next.readText()) as? PairOffer
                                ?: return@webSocket
                            val own = ConnectCrypto.generateKeyPair()
                            val ownPub = ConnectCrypto.encodePublic(own.public as ECPublicKey)
                            val clientPub = Base64.getDecoder().decode(offer.pub)
                            val clientKey = ConnectCrypto.decodePublic(clientPub, own.public as ECPublicKey)
                            sendText(PairOffer(Base64.getEncoder().encodeToString(ownPub)))
                            val shared = ConnectCrypto.agree(own, clientKey)
                            val transcript = ConnectCrypto.transcript(
                                hello.id,
                                "phone-1",
                                clientNonce,
                                serverNonce,
                                clientPub,
                                ownPub,
                            )
                            onPhoneCode?.invoke(ConnectCrypto.pairingCode(shared, transcript))
                            if (!acceptPairing) {
                                sendText(ConnectError("declined"))
                                return@webSocket close(CloseReason(CloseReason.Codes.NORMAL, "declined"))
                            }
                            val key = ConnectCrypto.pairingKey(shared, transcript)
                            val (c2s, s2c) = ConnectCrypto.sessionKeys(key, clientNonce, serverNonce)
                            val ch = ConnectCrypto.Channel(sendKey = s2c, receiveKey = c2s)
                            sendSealed(ch, Ready("Pixel 9 Pro"))
                            val tvReady = (incoming.receive() as? Frame.Binary)
                                ?.let { ch.open(it.readBytes()) }
                                ?.let { TvConnectLink.decodeMessage(it.decodeToString()) } as? Ready
                            if (tvReady == null) return@webSocket
                            relayMessages(ch, onServerMessage)
                        }
                        else -> Unit
                    }
                }
            }
        }.start(wait = false)
        val port = runBlocking { server.engine.resolvedConnectors().first().port }
        return port to { server.stop(100, 300) }
    }

    private suspend fun DefaultWebSocketServerSession.relayMessages(
        ch: ConnectCrypto.Channel,
        onMessage: (suspend (ConnectMessage, suspend (ConnectMessage) -> Unit) -> Unit)?,
    ) {
        val reply: suspend (ConnectMessage) -> Unit = { msg -> sendSealed(ch, msg) }
        for (frame in incoming) {
            if (frame !is Frame.Binary) continue
            val plain = ch.open(frame.readBytes()) ?: return
            val msg = TvConnectLink.decodeMessage(plain.decodeToString()) ?: continue
            onMessage?.invoke(msg, reply)
        }
    }

    private suspend fun DefaultWebSocketServerSession.sendText(msg: ConnectMessage) {
        send(Frame.Text(ConnectProtocol.json.encodeToString(ConnectMessage.serializer(), msg)))
    }

    private suspend fun DefaultWebSocketServerSession.sendSealed(ch: ConnectCrypto.Channel, msg: ConnectMessage) {
        val plain = ConnectProtocol.json.encodeToString(ConnectMessage.serializer(), msg).toByteArray()
        send(Frame.Binary(true, ch.seal(plain)))
    }

    @Test
    fun pairHandshakeMatchesCodePersistsKeyAndRelaysSealedMessages() = runBlocking {
        val phoneCode = AtomicReference<String?>(null)
        val tvCode = AtomicReference<String?>(null)
        val pairedKey = AtomicReference<ByteArray?>(null)
        val serverGotPing = CompletableDeferred<Long>()
        val tvGotPong = CompletableDeferred<Long>()

        val (port, stop) = startMockPhone(
            knownKey = null,
            acceptPairing = true,
            onPhoneCode = { phoneCode.set(it) },
            onServerMessage = { msg, reply ->
                if (msg is Ping) {
                    serverGotPing.complete(msg.at)
                    reply(Pong(msg.at))
                }
            },
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val client = newClient()
        try {
            val greeting = TvConnectLink.greet(client, "127.0.0.1", port, tvOwn, timeoutMs = 5_000)
            assertEquals("phone-1", greeting.hello.id)
            assertEquals(false, greeting.hello.known)

            val link = TvConnectLink.pair(
                greeting = greeting,
                own = tvOwn,
                scope = scope,
                onCode = { tvCode.set(it) },
                onPaired = { pairedKey.set(it) },
                onMessage = { msg -> if (msg is Pong) tvGotPong.complete(msg.at) },
                onClosed = {},
                pairingTimeoutMs = 5_000,
            )
            assertNotNull(phoneCode.get())
            assertEquals(phoneCode.get(), tvCode.get())
            assertEquals(32, pairedKey.get()?.size)

            assertTrue(link.send(Ping(42L)))
            assertEquals(42L, withTimeout(5_000) { serverGotPing.await() })
            assertEquals(42L, withTimeout(5_000) { tvGotPong.await() })
            link.close("done")
        } finally {
            client.close()
            scope.cancel()
            stop()
        }
    }

    @Test
    fun resumeHandshakeWithKnownKeySucceeds() = runBlocking {
        val sharedKey = ByteArray(32) { (it + 1).toByte() }
        val tvGotState = CompletableDeferred<State>()
        val (port, stop) = startMockPhone(
            knownKey = sharedKey,
            onServerMessage = { msg, reply ->
                if (msg is Control && msg.action == "sync") {
                    reply(State(active = true, playing = true, positionMs = 12_000, durationMs = 180_000))
                }
            },
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val client = newClient()
        try {
            val greeting = TvConnectLink.greet(client, "127.0.0.1", port, tvOwn, timeoutMs = 5_000)
            assertEquals(true, greeting.hello.known)
            val link = TvConnectLink.resume(
                greeting = greeting,
                key = sharedKey,
                own = tvOwn,
                scope = scope,
                onMessage = { msg -> if (msg is State) tvGotState.complete(msg) },
                onClosed = {},
            )
            assertTrue(link.send(Control("sync")))
            val state = withTimeout(5_000) { tvGotState.await() }
            assertTrue(state.active)
            assertTrue(state.playing)
            assertEquals(12_000L, state.positionMs)
            link.close("done")
        } finally {
            client.close()
            scope.cancel()
            stop()
        }
    }

    @Test
    fun resumeThrowsUnpairedWhenPhoneForgotKey() = runBlocking {
        val sharedKey = ByteArray(32) { 9 }
        val (port, stop) = startMockPhone(knownKey = null)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val client = newClient()
        try {
            val greeting = TvConnectLink.greet(client, "127.0.0.1", port, tvOwn, timeoutMs = 5_000)
            try {
                TvConnectLink.resume(greeting, sharedKey, tvOwn, scope, {}, {})
                fail("Expected HandshakeError(UNPAIRED)")
            } catch (e: TvConnectLink.HandshakeError) {
                assertEquals(TvConnectLink.HandshakeError.Code.UNPAIRED, e.code)
            }
        } finally {
            client.close()
            scope.cancel()
            stop()
        }
    }

    @Test
    fun resumeThrowsUnpairedWhenServerRejectsKey() = runBlocking {
        val sharedKey = ByteArray(32) { 9 }
        val (port, stop) = startMockPhone(knownKey = sharedKey, sendUnpairedError = true)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val client = newClient()
        try {
            val greeting = TvConnectLink.greet(client, "127.0.0.1", port, tvOwn, timeoutMs = 5_000)
            try {
                TvConnectLink.resume(greeting, sharedKey, tvOwn, scope, {}, {})
                fail("Expected HandshakeError(UNPAIRED)")
            } catch (e: TvConnectLink.HandshakeError) {
                assertEquals(TvConnectLink.HandshakeError.Code.UNPAIRED, e.code)
            }
        } finally {
            client.close()
            scope.cancel()
            stop()
        }
    }

    @Test
    fun pairThrowsDeclinedWithoutPersistingKey() = runBlocking {
        val paired = AtomicReference<ByteArray?>(null)
        val (port, stop) = startMockPhone(knownKey = null, acceptPairing = false)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val client = newClient()
        try {
            val greeting = TvConnectLink.greet(client, "127.0.0.1", port, tvOwn, timeoutMs = 5_000)
            try {
                TvConnectLink.pair(
                    greeting = greeting,
                    own = tvOwn,
                    scope = scope,
                    onCode = {},
                    onPaired = { paired.set(it) },
                    onMessage = {},
                    onClosed = {},
                    pairingTimeoutMs = 5_000,
                )
                fail("Expected HandshakeError(DECLINED)")
            } catch (e: TvConnectLink.HandshakeError) {
                assertEquals(TvConnectLink.HandshakeError.Code.DECLINED, e.code)
            }
            assertNull(paired.get())
        } finally {
            client.close()
            scope.cancel()
            stop()
        }
    }

    @Test
    fun parseManualEndpointHandlesCommonFormats() {
        assertEquals("192.168.1.50" to ConnectProtocol.DEFAULT_PORT, TvConnectDiscovery.parseManualEndpoint("192.168.1.50"))
        assertEquals("192.168.1.50" to 12345, TvConnectDiscovery.parseManualEndpoint("192.168.1.50:12345"))
        assertEquals("192.168.1.50" to 47231, TvConnectDiscovery.parseManualEndpoint("ws://192.168.1.50:47231/connect"))
        assertEquals("::1" to 47231, TvConnectDiscovery.parseManualEndpoint("[::1]:47231"))
        assertEquals("fe80::1" to ConnectProtocol.DEFAULT_PORT, TvConnectDiscovery.parseManualEndpoint("fe80::1"))
        assertNull(TvConnectDiscovery.parseManualEndpoint(""))
        assertNull(TvConnectDiscovery.parseManualEndpoint("192.168.1.50:99999"))
        assertNull(TvConnectDiscovery.parseManualEndpoint(":47231"))
    }

    @Test
    fun sessionHelpersGuardTruncationAndStalePlayingAfterLoad() {
        val base = listOf("trkA0000001", "trkB0000002", "trkC0000003")
        assertFalse(TvConnectSession.shouldApplyUpcomingQueue(base, base))
        assertTrue(TvConnectSession.shouldApplyUpcomingQueue(listOf("trkX0000009") + base, base))
        assertTrue(TvConnectSession.shouldApplyUpcomingQueue(base + "trkY0000010", base))

        val longLocal = (1..200).map { "trk%08d".format(it) }
        val truncatedRemote = longLocal.take(ConnectProtocol.QUEUE_AHEAD)
        assertFalse(TvConnectSession.shouldApplyUpcomingQueue(truncatedRemote, longLocal))
        val modifiedRemote = truncatedRemote.dropLast(1) + "trkZZZZZZZZ"
        assertTrue(TvConnectSession.shouldApplyUpcomingQueue(modifiedRemote, longLocal))

        assertTrue(
            TvConnectSession.isStalePhonePlayingAfterLoad(
                phonePlayingNow = true,
                phoneYielded = false,
                elapsedSinceLoadMs = 500,
            ),
        )
        assertFalse(
            TvConnectSession.isStalePhonePlayingAfterLoad(
                phonePlayingNow = true,
                phoneYielded = true,
                elapsedSinceLoadMs = 500,
            ),
        )
        assertFalse(
            TvConnectSession.isStalePhonePlayingAfterLoad(
                phonePlayingNow = true,
                phoneYielded = false,
                elapsedSinceLoadMs = 2_500,
            ),
        )
        assertFalse(
            TvConnectSession.isStalePhonePlayingAfterLoad(
                phonePlayingNow = false,
                phoneYielded = false,
                elapsedSinceLoadMs = 100,
            ),
        )
    }
}
