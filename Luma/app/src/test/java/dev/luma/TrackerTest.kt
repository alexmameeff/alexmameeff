package dev.luma

import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.MockResponse
import okio.Buffer
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.ResponseBody.Companion.toResponseBody
import org.jsoup.Jsoup
import org.junit.Assert.*
import org.junit.Test



class TrackerTest {
    private val root = "https://example.org/".toHttpUrl()
    private val client = OkHttpClient()
    private val rutor = RutorParser(client, root)
    private val rt = RuTrackerParser(client, root)
    private val magnet = "magnet:?xt=urn:btih:" + "ab".repeat(20)
    private val publicHtml = """
        <div id=index><a href="/search/1/0/000/0/test">2</a>
        <table><tr class=gai><td>10&nbsp;Мар&nbsp;24</td>
        <td colspan=2><a href="$magnet&amp;dn=test">M</a>
        <a href="/torrent/42/demo">Demo Linux</a></td>
        <td>1,5&nbsp;GB</td><td><span class=green>1 250</span><span class=red>0</span></td>
        </tr></table></div>
    """
    private val privateHtml = """
        <table id="tor-tbl"><tbody><tr>
        <td></td><td></td><td></td>
        <td class=t-title-col><div class=t-title><a class=tLink href="viewtopic.php?t=88">Линукс</a></div></td>
        <td></td><td class=tor-size data-ts_text="9876543210">9 GB</td>
        <td><b>42</b></td><td>13</td><td>25</td><td data-ts_text="1704110400">1 Янв</td>
        </tr></tbody></table>
        <a href="tracker.php?nm=test&amp;start=50">2</a>
    """

    @Test fun rutorRowsAndPaging() {
        val result = rutor.parse(Jsoup.parse(publicHtml), 0)
        assertEquals(1, result.next)
        val item = result.items.single()
        assertEquals("Demo Linux", item.title)
        assertEquals(1610612736L, item.bytes)
        assertEquals(1250, item.seeds)
        assertEquals(0, item.leeches)
        assertEquals("10 Мар 24", item.date)
        assertEquals("$magnet&dn=test", item.magnet)
        assertEquals("https://example.org/torrent/42/demo", item.details.toString())
    }

    @Test fun rutrackerRowsAndPaging() {
        val result = rt.parse(Jsoup.parse(privateHtml), 0)
        val item = result.items.single()
        assertEquals(50, result.next)
        assertEquals("88", item.id)
        assertEquals(9876543210L, item.bytes)
        assertEquals(42, item.seeds)
        assertEquals(13, item.leeches)
        assertEquals(55, item.peers)
        assertTrue(item.date!!.endsWith("2024"))
        assertNull(item.magnet)
    }

    @Test fun correctEmptyResults() {
        assertEquals(0, rutor.parse(Jsoup.parse("<div id=index>Результатов поиска 0 (max. 2000)</div>"), 0).items.size)
        assertEquals(0, rt.parse(Jsoup.parse("По вашему запросу ничего не найдено"), 0).items.size)
    }

    @Test fun brokenPageIsNotZeroMatches() {
        assertThrows(TrackerError::class.java) { rutor.parse(Jsoup.parse("<html>Oops</html>"), 0) }
        assertThrows(TrackerError::class.java) { rt.parse(Jsoup.parse("<html>Oops</html>"), 0) }
    }

    @Test fun signInPage() {
        val error = assertThrows(TrackerError::class.java) {
            rt.parse(Jsoup.parse("<input type=password name=login_password>"), 0)
        }
        assertTrue(error.message!!.contains("войдите"))
    }

    @Test fun mirrorAndDetailsStayLocal() {
        assertNull(mirror("http://example.org"))
        assertNull(mirror("https://foo:bar@example.org"))
        assertNull(mirror("https://example.org/path"))
        assertThrows(TrackerError::class.java) {
            rutor.parse(Jsoup.parse(publicHtml.replace("/torrent/", "//other.org/torrent/")), 0)
        }
        assertThrows(TrackerError::class.java) {
            rt.parse(Jsoup.parse(privateHtml.replace("viewtopic", "https://other.org/forum/viewtopic")), 0)
        }
    }

    @Test fun queryEscaping() {
        assertEquals("ёж & +", rt.searchUrl("ёж & +", 0).queryParameter("nm"))
        val legacy = RuTrackerParser(client, root, true).searchUrl("ёж", 50)
        assertEquals("nm=%B8%E6&start=50", legacy.encodedQuery)
        assertEquals("a/b ?#", rutor.searchUrl("a/b ?#", 0).pathSegments.last())
        assertNull(rutor.searchUrl("a/b ?#", 0).query)
    }

    @Test fun magnetValidation() {
        assertTrue(validMagnet(magnet))
        assertTrue(validMagnet("magnet:?xt=urn%3Abtih%3A" + "A".repeat(32)))
        assertFalse(validMagnet("magnet:?dn=bad"))
        assertFalse(validMagnet(magnet + "a"))
        assertFalse(validMagnet(magnet + "\n"))
    }

    @Test fun sizeUnits() {
        assertEquals(1024L, sizeBytes("1 КиБ"))
        assertEquals(2621440L, sizeBytes("2.5 MiB"))
        assertEquals(1099511627776L, sizeBytes("1 ТБ"))
        assertNull(sizeBytes("—"))
    }

    @Test fun twoSourcesRunTogetherAndFailIndependently() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val waiting = CompletableDeferred<Unit>()
        val a = object : TrackerParser by rutor {
            override suspend fun search(query: String, cursor: Int): Page {
                waiting.complete(Unit)
                started.await()
                val page = rutor.parse(Jsoup.parse(publicHtml), 0)
                return page.copy(items = page.items + page.items)
            }
        }
        val b = object : TrackerParser by rt {
            override suspend fun search(query: String, cursor: Int): Page {
                waiting.await()
                started.complete(Unit)
                throw HttpFailure(403, null)
            }
        }
        val results = withTimeout(5000) { SearchEngine(listOf(a, b)).search("linux") }
        assertEquals("42", results.first().page.items.single().id)
        assertTrue(results.last().error!!.contains("403"))
    }

    @Test fun fastSourceIsVisibleWhileOtherSourceWaits() = runBlocking {
        val shown = CompletableDeferred<Unit>()
        val a = object : TrackerParser by rutor {
            override suspend fun search(query: String, cursor: Int) = rutor.parse(Jsoup.parse(publicHtml), cursor)
        }
        val b = object : TrackerParser by rt {
            override suspend fun search(query: String, cursor: Int): Page {
                shown.await()
                return rt.parse(Jsoup.parse(privateHtml), cursor)
            }
        }
        val order = mutableListOf<Tracker>()
        withTimeout(5000) {
            SearchEngine(listOf(b, a)).search("linux") {
                order.add(it.tracker)
                if (it.tracker == Tracker.RUTOR) shown.complete(Unit)
            }
        }
        assertEquals(listOf(Tracker.RUTOR, Tracker.RUTRACKER), order)
    }

    @Test fun cancellationPropagates() {
        val a = object : TrackerParser by rutor {
            override suspend fun search(query: String, cursor: Int): Page = throw CancellationException()
        }
        assertThrows(CancellationException::class.java) {
            runBlocking { SearchEngine(listOf(a)).search("linux") }
        }
    }

    @Test fun redirectBlocked() {
        val intercept = client.newBuilder().addInterceptor {
            Response.Builder().request(it.request()).protocol(Protocol.HTTP_1_1).message("Found")
                .code(302).header("Location", "https://other.org/").body("".toResponseBody()).build()
        }.build()
        assertThrows(TrackerError::class.java) {
            runBlocking { RutorParser(intercept, root).search("test") }
        }
    }

    @Test fun noSessionStopsBeforeRequest() {
        assertThrows(TrackerError::class.java) { runBlocking { rt.search("test") } }
    }

    @Test fun cookieAndLazyMagnetRoundTrip() {
        val server = MockWebServer()
        fun queue(html: String) {
            server.enqueue(MockResponse().setHeader("Content-Type", "text/html; charset=windows-1251")
                .setBody(Buffer().write(html.toByteArray(charset("windows-1251")))))
        }
        queue(privateHtml)
        queue("""<table class=attach><tr><td><a class=magnet-link href="$magnet">M</a></td></tr></table>""")
        queue(publicHtml)
        server.start()
        try {
            val jar = object : CookieJar {
                override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) = Unit
                override fun loadForRequest(url: HttpUrl) = listOf(Cookie.Builder().name("demo")
                    .value("local").hostOnlyDomain(url.host).build())
            }
            val testClient = client.newBuilder().cookieJar(jar).addInterceptor {
                val request = it.request()
                val local = request.url.newBuilder().scheme("http").host("127.0.0.1")
                    .port(server.port).build()
                it.proceed(request.newBuilder().url(local).build())
            }.build()
            runBlocking {
                val ru = RuTrackerParser(testClient, root)
                val topic = ru.search("linux").items.single()
                assertEquals("Линукс", topic.title)
                assertEquals(1, server.requestCount)
                assertEquals(magnet, ru.resolve(topic))
                val pub = RutorParser(testClient, root)
                assertEquals("$magnet&dn=test", pub.resolve(pub.search("linux").items.single()))
            }
            assertEquals(3, server.requestCount)
            val calls = List(3) { server.takeRequest().let { it.requestUrl!!.encodedPath to it.getHeader("Cookie") } }
            assertEquals(listOf("/forum/tracker.php" to "demo=local", "/forum/viewtopic.php" to "demo=local",
                "/search/0/0/000/0/linux" to null), calls.toList())
        } finally {
            server.shutdown()
        }
    }
}

