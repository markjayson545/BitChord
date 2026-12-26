package com.music.bitchord.playback.karaoke

import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class RemoteKaraokeClientTest {

    private lateinit var server: MockWebServer
    private lateinit var client: OkHttpClient

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        client = OkHttpClient()
        RemoteKaraokeClient.configure(server.url("/").toString(), "secret-token")
    }

    @After
    fun tearDown() {
        RemoteKaraokeClient.configure("", "")
        server.shutdown()
    }

    @Test
    fun `checkHealth sends bearer token and parses JSON`() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"status":"ok","backend":"scnet_q8","format":"opus","cached_tracks":7,"version":1}"""),
        )
        val res = RemoteKaraokeClient.checkHealth(
            url = server.url("/").toString(),
            token = "secret-token",
            client = client,
        )
        assertTrue(res.isSuccess)
        val info = res.getOrThrow()
        assertEquals("scnet_q8", info.backend)
        assertEquals(7, info.cachedTracks)
        assertEquals(1, info.version)

        val recorded = server.takeRequest()
        assertEquals("GET", recorded.method)
        assertEquals("/v1/health", recorded.path)
        assertEquals("Bearer secret-token", recorded.getHeader("Authorization"))
    }

    @Test
    fun `checkHealth fails cleanly on 401`() = runTest {
        server.enqueue(MockResponse().setResponseCode(401).setBody("unauthorized"))
        val res = RemoteKaraokeClient.checkHealth(client = client)
        assertTrue(res.isFailure)
        assertTrue(res.exceptionOrNull()?.message?.contains("401") == true)
    }

    @Test
    fun `prepareTrack returns cache hit on HEAD 200 without uploading`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200))
        var uploaded = false
        val result = RemoteKaraokeClient.prepareTrack(
            videoId = "abc123",
            openAudioStream = {
                uploaded = true
                null
            },
            client = client,
        )
        assertTrue(result is RemoteKaraokeClient.PrepareResult.Ready)
        val ready = result as RemoteKaraokeClient.PrepareResult.Ready
        assertTrue(ready.fromCache)
        assertFalse(uploaded)
        val headReq = server.takeRequest()
        assertEquals("HEAD", headReq.method)
        assertEquals("/v1/stream/abc123", headReq.path)
    }

    @Test
    fun `prepareTrack uploads on HEAD 404 and polls 202 until ready`() = runTest {
        server.enqueue(MockResponse().setResponseCode(404)) // HEAD miss
        server.enqueue(
            MockResponse()
                .setResponseCode(202)
                .setBody("""{"videoId":"xyz","status":"queued","streamUrl":"/v1/stream/xyz"}"""),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"status":"processing","progress":0.5,"error":null}"""),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"status":"ready","progress":1.0,"error":null}"""),
        )

        val result = RemoteKaraokeClient.prepareTrack(
            videoId = "xyz",
            openAudioStream = {
                RemoteKaraokeClient.AudioUploadSource(
                    contentLength = 4,
                    writer = { sink -> sink.writeUtf8("test") },
                )
            },
            startPositionMs = 12_500L,
            client = client,
        )
        assertTrue(result is RemoteKaraokeClient.PrepareResult.Ready)
        val ready = result as RemoteKaraokeClient.PrepareResult.Ready
        assertFalse(ready.fromCache)
        assertFalse(ready.isHls)

        val r1 = server.takeRequest()
        assertEquals("HEAD", r1.method)
        val r2 = server.takeRequest()
        assertEquals("POST", r2.method)
        assertEquals("/v1/separate/xyz?stream=true&start_ms=12500", r2.path)
        assertEquals("test", r2.body.readUtf8())
        val r3 = server.takeRequest()
        assertEquals("GET", r3.method)
        assertEquals("/v1/status/xyz", r3.path)
        val r4 = server.takeRequest()
        assertEquals("GET", r4.method)
        assertEquals("/v1/status/xyz", r4.path)
    }

    @Test
    fun `prepareTrack returns HLS immediately when status is streaming`() = runTest {
        server.enqueue(MockResponse().setResponseCode(404)) // HEAD miss
        server.enqueue(
            MockResponse()
                .setResponseCode(202)
                .setBody("""{"videoId":"hls1","status":"queued","streamUrl":"/v1/hls/hls1/index.m3u8"}"""),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"status":"streaming","progress":0.05,"streamUrl":"/v1/hls/hls1/index.m3u8","readySegments":1,"totalSegments":20,"error":null}"""),
        )

        val result = RemoteKaraokeClient.prepareTrack(
            videoId = "hls1",
            openAudioStream = {
                RemoteKaraokeClient.AudioUploadSource(
                    contentLength = 4,
                    writer = { sink -> sink.writeUtf8("data") },
                )
            },
            startPositionMs = 18_000L,
            client = client,
        )
        assertTrue(result is RemoteKaraokeClient.PrepareResult.Ready)
        val ready = result as RemoteKaraokeClient.PrepareResult.Ready
        assertTrue(ready.isHls)
        assertFalse(ready.fromCache)
        assertTrue(ready.streamUrl.endsWith("/v1/hls/hls1/index.m3u8"))
    }

    @Test
    fun `prepareTrack reports failure on 500`() = runTest {
        server.enqueue(MockResponse().setResponseCode(500))
        val result = RemoteKaraokeClient.prepareTrack(
            videoId = "err1",
            openAudioStream = { null },
            client = client,
        )
        assertTrue(result is RemoteKaraokeClient.PrepareResult.Failed)
        assertTrue((result as RemoteKaraokeClient.PrepareResult.Failed).reason.contains("500"))
    }

    @Test
    fun `normalizeUrl defaults bare host to port 8765`() {
        assertEquals("http://192.168.1.50:8765", RemoteKaraokeClient.normalizeUrl("192.168.1.50"))
        assertEquals("http://192.168.1.50:9000", RemoteKaraokeClient.normalizeUrl("192.168.1.50:9000"))
        assertEquals("https://karaoke.home.arpa", RemoteKaraokeClient.normalizeUrl("https://karaoke.home.arpa/"))
        assertEquals("", RemoteKaraokeClient.normalizeUrl("   "))
    }

    @Test
    fun `discovery probeUrl parses ok health response`() {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"status":"ok","backend":"scnet_q8","format":"opus","cached_tracks":12,"version":1}"""),
        )
        val hit = RemoteKaraokeDiscovery.probeUrl(server.url("/").toString(), source = "LAN", client = client)
        assertTrue(hit != null)
        assertEquals("scnet_q8", hit!!.backend)
        assertEquals(12, hit.cachedTracks)
        assertFalse(hit.requiresAuth)
        assertEquals("LAN", hit.source)
    }

    @Test
    fun `discovery probeUrl detects bearer auth required on 401`() {
        server.enqueue(
            MockResponse()
                .setResponseCode(401)
                .setHeader("WWW-Authenticate", "Bearer")
                .setBody("""{"detail":"Invalid or missing Bearer token"}"""),
        )
        val hit = RemoteKaraokeDiscovery.probeUrl(server.url("/").toString(), source = "LAN", client = client)
        assertTrue(hit != null)
        assertTrue(hit!!.requiresAuth)
        assertEquals("Auth required", hit.backend)
    }

    @Test
    fun `discovery probeUrl ignores non karaoke endpoints`() {
        server.enqueue(MockResponse().setResponseCode(404).setBody("not found"))
        assertEquals(null, RemoteKaraokeDiscovery.probeUrl(server.url("/").toString(), client = client))

        server.enqueue(MockResponse().setResponseCode(200).setBody("<html>hello</html>"))
        assertEquals(null, RemoteKaraokeDiscovery.probeUrl(server.url("/").toString(), client = client))
    }

    @Test
    fun `preprocessTrack returns true on cache hit without uploading`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200))
        var uploaded = false
        val ok = RemoteKaraokeClient.preprocessTrack(
            videoId = "next1",
            openAudioStream = {
                uploaded = true
                null
            },
            client = client,
        )
        assertTrue(ok)
        assertFalse(uploaded)
        val req = server.takeRequest()
        assertEquals("HEAD", req.method)
        assertEquals("/v1/stream/next1", req.path)
    }

    @Test
    fun `preprocessTrack uploads with background priority and polls to ready`() = runTest {
        server.enqueue(MockResponse().setResponseCode(404)) // HEAD miss
        server.enqueue(
            MockResponse()
                .setResponseCode(202)
                .setBody("""{"videoId":"next2","status":"queued","streamUrl":"/v1/stream/next2"}"""),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"status":"processing","progress":0.5,"error":null}"""),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"status":"ready","progress":1.0,"error":null}"""),
        )

        val ok = RemoteKaraokeClient.preprocessTrack(
            videoId = "next2",
            openAudioStream = {
                RemoteKaraokeClient.AudioUploadSource(
                    contentLength = 4,
                    writer = { sink -> sink.writeUtf8("next") },
                )
            },
            client = client,
        )
        assertTrue(ok)
        assertEquals(null, RemoteKaraokeClient.progress.value)
        assertEquals(null, RemoteKaraokeClient.lastError.value)
        assertEquals("HEAD", server.takeRequest().method)
        val postReq = server.takeRequest()
        assertEquals("POST", postReq.method)
        assertEquals("/v1/separate/next2?priority=background", postReq.path)
        assertEquals("GET", server.takeRequest().method)
        assertEquals("GET", server.takeRequest().method)
    }

    @Test
    fun `prepareTrack tolerates transient poll error and succeeds`() = runTest {
        server.enqueue(MockResponse().setResponseCode(404)) // HEAD miss
        server.enqueue(
            MockResponse()
                .setResponseCode(202)
                .setBody("""{"videoId":"retry1","status":"queued","streamUrl":"/v1/hls/retry1/index.m3u8"}"""),
        )
        server.enqueue(MockResponse().setResponseCode(503).setBody("transient"))
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"status":"streaming","progress":0.1,"streamUrl":"/v1/hls/retry1/index.m3u8"}"""),
        )

        val result = RemoteKaraokeClient.prepareTrack(
            videoId = "retry1",
            openAudioStream = {
                RemoteKaraokeClient.AudioUploadSource(
                    contentLength = 4,
                    writer = { sink -> sink.writeUtf8("data") },
                )
            },
            client = client,
        )
        assertTrue(result is RemoteKaraokeClient.PrepareResult.Ready)
        assertTrue((result as RemoteKaraokeClient.PrepareResult.Ready).isHls)
    }

    @Test
    fun `preloadCount clamps to 0 through 5 and stemPlaybackActive toggles cleanly`() {
        RemoteKaraokeClient.setPreloadCount(99)
        assertEquals(5, RemoteKaraokeClient.preloadCount.value)
        RemoteKaraokeClient.setPreloadCount(-3)
        assertEquals(0, RemoteKaraokeClient.preloadCount.value)
        RemoteKaraokeClient.setPreloadCount(2)
        assertEquals(2, RemoteKaraokeClient.preloadCount.value)

        RemoteKaraokeClient.setStemPlaybackActive(true)
        assertTrue(RemoteKaraokeClient.stemPlaybackActive.value)
        RemoteKaraokeClient.setStemPlaybackActive(false)
        assertEquals(false, RemoteKaraokeClient.stemPlaybackActive.value)
    }

    @Test
    fun `checkHealth parses avg_seg_ms and updates cached metric`() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"status":"ok","backend":"scnet_q8","format":"opus","cached_tracks":12,"avg_seg_ms":215.5,"version":1}"""),
        )
        val info = RemoteKaraokeClient.checkHealth(client = client).getOrThrow()
        assertEquals(215.5f, info.avgSegMs)
        assertEquals(215.5f, RemoteKaraokeClient.lastServerAvgSegMs.value)
    }

    @Test
    fun `preprocessTrack passes keep query param and cancelPreload sends DELETE`() = runTest {
        server.enqueue(MockResponse().setResponseCode(404))
        server.enqueue(
            MockResponse()
                .setResponseCode(202)
                .setBody("""{"videoId":"n1","status":"queued","streamUrl":"/v1/stream/n1"}"""),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"status":"ready","progress":1.0}"""),
        )
        val ok = RemoteKaraokeClient.preprocessTrack(
            videoId = "n1",
            openAudioStream = {
                RemoteKaraokeClient.AudioUploadSource(
                    contentLength = 2,
                    writer = { sink -> sink.writeUtf8("ok") },
                )
            },
            client = client,
            keepVideoIds = listOf("n1", "n2", "n3"),
        )
        assertTrue(ok)
        assertEquals("HEAD", server.takeRequest().method)
        val postReq = server.takeRequest()
        assertEquals("/v1/separate/n1?priority=background&keep=n1,n2,n3", postReq.path)
        assertEquals("GET", server.takeRequest().method)

        server.enqueue(MockResponse().setResponseCode(204))
        assertTrue(RemoteKaraokeClient.cancelPreload("n2", client = client))
        val delReq = server.takeRequest()
        assertEquals("DELETE", delReq.method)
        assertEquals("/v1/preload/n2", delReq.path)
    }

    @Test
    fun `alwaysWaitForKaraoke defaults false and toggles cleanly`() {
        RemoteKaraokeClient.setAlwaysWaitForKaraoke(false)
        assertEquals(false, RemoteKaraokeClient.alwaysWaitForKaraoke.value)
        RemoteKaraokeClient.setAlwaysWaitForKaraoke(true)
        assertTrue(RemoteKaraokeClient.alwaysWaitForKaraoke.value)
        RemoteKaraokeClient.setAlwaysWaitForKaraoke(false)
        assertEquals(false, RemoteKaraokeClient.alwaysWaitForKaraoke.value)
    }
}
