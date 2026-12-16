package dev.luma

import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit

class TorrServerTest {
    private val hash = "abcde12345".repeat(4)
    private val link = Selection.Magnet("magnet:?xt=urn:btih:$hash&dn=demo&tr=https://tracker.example/private")
    private val ready = """{"hash":"$hash","file_stats":[
        {"id":1,"path":"demo/info.txt","length":16},
        {"id":3,"path":"demo/S01E10.MKV","length":4900000000},
        {"id":9,"path":"demo/S01E2 тест & #1.mp4","length":5600000000},
        {"id":10,"path":"demo/S01E02.srt","length":1000},
        {"id":11,"path":"demo/empty.avi","length":0}]}"""
    private val waiting = """{"hash":"$hash","file_stats":null,"active_peers":1}"""
    private val raw = "d4:infod6:lengthi1e4:name1:x12:piece lengthi16384e6:pieces20:01234567890123456789ee"

    private fun local(wait: Long = 5000L, block: suspend (TorrServer, MockWebServer) -> Unit) {
        MockWebServer().use { mock ->
            mock.start(java.net.InetAddress.getByName("127.0.0.1"), 0)
            val client = OkHttpClient.Builder().cookieJar(object : CookieJar {
                override fun loadForRequest(url: HttpUrl): List<Cookie> = error("Cookies must be isolated")
                override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) = Unit
            }).dns(object : Dns {
                override fun lookup(hostname: String): List<java.net.InetAddress> = error("Tracker DNS must not be used")
            })
                .proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved("offline.invalid", 9999))).build()
            runBlocking { block(TorrServer(client, mock.url("/ts/").newBuilder().host("127.0.0.1").build(), wait), mock) }
        }
    }

    @Test fun addresses() {
        assertEquals(DEFAULT_SERVER, serverAddress("http://127.0.0.1:8090").toString())
        assertEquals("http://192.168.1.4:8090/ts/", serverAddress("http://192.168.1.4:8090/ts").toString())
        assertNotNull(serverAddress("http://[::1]:8090"))
        assertNotNull(serverAddress("https://my.example/ts/"))
        assertNotNull(serverAddress("http://172.16.1.250"))
        listOf("http://public.example", "http://172.32.1.4", "http://192.168.1.999",
            "https://bob:pw@example.org", "http://10.1.1.1?key=1", "file:///tmp",
            "http://127.0.0.1.example.org", "http://192.168.01.1").forEach { assertNull(it, serverAddress(it)) }
    }

    @Test fun health() = local { api, mock ->
        mock.enqueue(MockResponse().setBody("MatriX.152\n"))
        assertEquals("MatriX.152", api.echo())
        assertEquals("/ts/echo", mock.takeRequest().path)
    }

    @Test fun magnetThenMetadata() = local { api, mock ->
        mock.enqueue(MockResponse().setBody(waiting))
        mock.enqueue(MockResponse().setBody(ready))
        val progress = mutableListOf<String>()
        val list = api.prepare(link, "Демо") { progress.add(it) }
        assertEquals(2, progress.size)
        assertEquals(listOf(9,3), list.videos.map { it.id })
        assertEquals(5600000000L, list.videos.first().size)
        val add = mock.takeRequest()
        assertNull(add.getHeader("Cookie"))
        assertEquals("/ts/torrents", add.path)
        val json = JSONObject(add.body.readUtf8())
        assertEquals("add", json.getString("action"))
        assertEquals(link.link, json.getString("link"))
        assertFalse(json.getBoolean("save_to_db"))
        val get = JSONObject(mock.takeRequest().body.readUtf8())
        assertEquals("get", get.getString("action"))
        assertEquals(hash, get.getString("hash"))
        val url = api.stream(list.hash, list.videos.first())
        assertEquals("S01E2 тест & #1.mp4", url.pathSegments.last())
        assertEquals("9", url.queryParameter("index"))
        assertTrue("play" in url.queryParameterNames)
        assertEquals(hash, url.queryParameter("link"))
        assertFalse(url.toString().contains("private"))
        assertNull(url.fragment)
    }

    @Test fun multipartBothReplyShapes() = local { api, mock ->
        for (reply in listOf(ready, "[$ready]")) {
            mock.enqueue(MockResponse().setBody(reply))
            val result = api.prepare(Selection.Torrent(raw.toByteArray()), "Demo")
            assertEquals(2, result.videos.size)
            val req = mock.takeRequest()
            assertEquals("/ts/torrent/upload", req.path)
            assertTrue(req.getHeader("Content-Type")!!.contains("multipart/form-data"))
            val text = req.body.readUtf8()
            assertTrue(text.contains("name=\"file\""))
            assertTrue(text.contains("application/x-bittorrent"))
            assertTrue(text.contains(raw))
            assertFalse(text.contains("name=\"save\""))
        }
    }

    @Test fun rejectNoVideos() {
        val e = assertThrows(TrackerError::class.java) {
            local { api, mock ->
                mock.enqueue(MockResponse().setBody("""{"hash":"$hash","file_stats":[{"id":2,"path":"info.pdf"}]}"""))
                api.prepare(link, "Demo")
            }
        }
        assertTrue(e.message!!.contains("видеофайлов"))
    }

    @Test fun rejectBrokenResponses() {
        for (reply in listOf("[]", "{}", "not json", """{"error":"bad"}""", """{"hash":"?"}""")) {
            assertThrows(TrackerError::class.java) {
                local { api, mock ->
                    mock.enqueue(MockResponse().setBody(reply))
                    api.prepare(link, "Demo")
                }
            }
        }
    }

    @Test fun boundedPolling() {
        val error = assertThrows(TrackerError::class.java) {
            local(40) { api, mock ->
                mock.enqueue(MockResponse().setBody(waiting))
                api.prepare(link, "Demo")
            }
        }
        assertTrue(error.message!!.contains("вовремя"))
    }

    @Test fun cancellationStopsPolling() = local { api, mock ->
        mock.enqueue(MockResponse().setBody(waiting))
        coroutineScope {
            val polling = CompletableDeferred<Unit>()
            val task = launch {
                api.prepare(link, "Demo") { if (it.contains("Ожидание")) polling.complete(Unit) }
            }
            withTimeout(3000) { polling.await() }
            task.cancelAndJoin()
            assertTrue(task.isCancelled)
            assertEquals(1, mock.requestCount)
        }
    }

    @Test fun redirectRefused() {
        val e = assertThrows(TrackerError::class.java) {
            local { api, mock ->
                mock.enqueue(MockResponse().setResponseCode(307).setHeader("Location","https://other.example/"))
                api.prepare(link, "Demo")
            }
        }
        assertTrue(e.message!!.contains("перенаправления"))
    }

    @Test fun invalidFileNotSent() {
        local { api, mock ->
            try {
                api.prepare(Selection.Torrent("html".toByteArray()), "Demo")
                fail()
            } catch (e: TrackerError) {
                assertNull(mock.takeRequest(30, TimeUnit.MILLISECONDS))
            }
        }
    }
}

