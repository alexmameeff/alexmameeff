package dev.luma

import kotlinx.coroutines.runBlocking
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.jsoup.Jsoup
import org.junit.Assert.*
import org.junit.Test

class StageThreeTest {
    private val root = "https://example.org/".toHttpUrl()
    private val torrent = "d4:infod6:lengthi1e4:name1:x12:piece lengthi16384e6:pieces20:01234567890123456789ee"
    private val forum = """
        <table id=tor-tbl class=forumline><tr class=prow1>
        <td></td><td></td><td><a class=tLink href="viewtopic.php?t=42"><b>Пример</b></a></td>
        <td></td><td><a class=tr-dl href="download.php?id=12">DL</a></td>
        <td><u>1234567</u>1.2 MB</td><td class=seedmed><b>11</b></td>
        <td class=leechmed><b>2</b></td><td></td><td></td><td><u>1704110400</u></td>
        </tr></table><a href="tracker.php?start=50">2</a>
    """
    private val kino = """
        <table><tr><td class=bt></td><td class=nam><a href="/details.php?id=7">Демо</a></td>
        <td></td><td>1.5 ГБ</td><td>42</td><td>2</td><td>Сегодня</td></tr></table>
        <a href="/browse.php?page=1">2</a>
    """
    private val series = """{"result":"ok","data":{"series":[{"id":"77","title":"Демо","title_orig":"Demo","link":"/series/Demo"}]}}"""
    private val episodes = """
        <div class="external-btn" onclick="PlayEpisode('77001999')"></div>
        <table><tr><td class=gamma><div>Первая</div></td><td class=delta><span data-released="01.01.2025"></span></td>
        <td class=zeta><div class=external-btn onclick="PlayEpisode('77001001')"></div></td></tr>
        <tr class=not-available><td><div class=external-btn onclick="PlayEpisode('77001002')"></div></td></tr></table>
    """
    private val quality = """
        <div class=inner-box--item><div class=inner-box--desc>1080p 1.5 ГБ</div>
        <div class=inner-box--link><a href="https://cdn.example.org/get?id=42">HD</a></div></div>
    """

    private fun local(block: suspend (MockWebServer, OkHttpClient) -> Unit) {
        MockWebServer().use { server ->
            server.start()
            val jar = object : CookieJar {
                override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) = Unit
                override fun loadForRequest(url: HttpUrl) = listOf(Cookie.Builder()
                    .name("session").value("test").hostOnlyDomain(url.host).build())
            }
            val client = OkHttpClient.Builder().cookieJar(jar).addInterceptor { chain ->
                val request = chain.request()
                val target = request.url.newBuilder().scheme("http").host("127.0.0.1").port(server.port).build()
                chain.proceed(request.newBuilder().url(target).build())
            }.build()
            runBlocking { block(server, client) }
        }
    }
    private fun MockWebServer.page(html: String) = enqueue(MockResponse().setBody(html))

    @Test fun nnmClub() = local { server, client ->
        server.page(forum)
        server.page(torrent)
        val source = NnmClubParser(client, root)
        val page = source.search("ёж")
        assertEquals(50, page.next)
        val row = page.items.single()
        assertEquals(11, row.seeds)
        assertEquals(2, row.leeches)
        assertEquals(1234567L, row.bytes)
        assertEquals("Пример", row.title)
        assertEquals("/forum/tracker.php?nm=%B8%E6", server.takeRequest().path)
        assertArrayEquals(torrent.toByteArray(), (source.select(row) as Selection.Torrent).bytes)
        assertEquals("/forum/download.php?id=12", server.takeRequest().path)
    }

    @Test fun nnmBulkHostGetsNoCookies() = local { server, client ->
        server.page(forum)
        server.enqueue(MockResponse().setResponseCode(302)
            .setHeader("Location", "//bulk.example.org/download.php?id=12"))
        server.page(torrent)
        val source = NnmClubParser(client, root)
        assertTrue(source.select(source.search("demo").items.single()) is Selection.Torrent)
        server.takeRequest()
        assertEquals("session=test", server.takeRequest().getHeader("Cookie"))
        val bulk = server.takeRequest()
        assertEquals("/download.php?id=12", bulk.path)
        assertNull(bulk.getHeader("Cookie"))
        assertNull(bulk.getHeader("Referer"))
    }

    @Test fun rejectOversize() {
        val error = assertThrows(java.io.IOException::class.java) {
            local { server, client ->
                server.page(kino)
                server.page("x".repeat(4 * 1024 * 1024 + 1))
                val source = KinozalParser(client, root)
                source.select(source.search("demo").items.single())
            }
        }
        assertTrue(error.message!!.contains("4 МиБ"))
    }

    @Test fun forumDownloadWithCookie() = local { server, client ->
        server.page(forum.replace("download.php?id=12", "dl.php?t=42"))
        server.page(torrent)
        val source = PornoLabParser(client, root)
        val row = source.search("demo").items.single()
        assertTrue(row.date!!.endsWith("2024"))
        assertTrue(source.select(row) is Selection.Torrent)
        assertEquals("session=test", server.takeRequest().getHeader("Cookie"))
        val request = server.takeRequest()
        assertEquals("/forum/dl.php?t=42", request.path)
        assertEquals("session=test", request.getHeader("Cookie"))
    }

    @Test fun kinozal() = local { server, client ->
        server.page(kino)
        server.page(torrent)
        val source = KinozalParser(client, root)
        val page = source.search("demo")
        assertEquals(1, page.next)
        val item = page.items.single()
        assertEquals(1610612736L, item.bytes)
        assertEquals(42, item.seeds)
        assertEquals("Сегодня", item.date)
        assertTrue(source.select(item) is Selection.Torrent)
        server.takeRequest()
        val file = server.takeRequest()
        assertEquals("/download.php?id=7", file.path)
        assertEquals("session=test", file.getHeader("Cookie"))
        assertEquals("https://example.org/details.php?id=7", file.getHeader("Referer"))
    }

    @Test fun lostFilmStepsAndCookieIsolation() = local { server, client ->
        server.page(series)
        server.page(episodes)
        server.page("""<meta http-equiv="refresh" content="0; URL=/options">""")
        server.page(quality)
        server.page(torrent)
        val source = LostFilmParser(client, root, "cdn.example.org")
        val show = source.search("Demo").items.single()
        assertEquals("/series/Demo/seasons/", show.details.encodedPath)
        val parts = (source.select(show) as Selection.Choices).items
        assertEquals(2, parts.size)
        assertEquals("01.01.2025", parts.last().date)
        val option = (source.select(parts.last()) as Selection.Choices).items.single()
        assertEquals(1610612736L, option.bytes)
        assertTrue(source.select(option) is Selection.Torrent)
        val ajax = server.takeRequest()
        assertEquals("POST", ajax.method)
        assertEquals("act=common&type=search&val=Demo", ajax.body.readUtf8())
        server.takeRequest()
        val selected = server.takeRequest()
        assertEquals("/v_search.php?c=77&s=1&e=1", selected.path)
        assertEquals("session=test", selected.getHeader("Cookie"))
        assertEquals("/options", server.takeRequest().path)
        val download = server.takeRequest()
        assertNull(download.getHeader("Cookie"))
        assertNull(download.getHeader("Referer"))
    }

    @Test fun rejectExternalRedirect() {
        val error = assertThrows(TrackerError::class.java) {
            local { server, client ->
                server.page(kino)
                server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "https://other.org/file"))
                val source = KinozalParser(client, root)
                source.select(source.search("demo").items.single())
            }
        }
        assertTrue(error.message!!.contains("домен"))
    }

    @Test fun rejectLoginInsteadOfTorrent() {
        val error = assertThrows(TrackerError::class.java) {
            local { server, client ->
                server.page(kino)
                server.page("<html>Login</html>")
                val source = KinozalParser(client, root)
                source.select(source.search("demo").items.single())
            }
        }
        assertTrue(error.message!!.contains(".torrent"))
    }

    @Test fun rejectMissingSession() {
        for (parser in listOf(KinozalParser(OkHttpClient(), root), PornoLabParser(OkHttpClient(), root))) {
            assertThrows(TrackerError::class.java) { runBlocking { parser.search("test") } }
        }
    }

    @Test fun loginIndicators() {
        assertTrue(Jsoup.parse("<a onclick='logout()'>Выход</a>").signedIn())
        assertFalse(Jsoup.parse("<a href='/login'>Войти</a>").signedIn())
    }

    @Test fun torrentEnvelope() {
        assertTrue(TorrentCheck.valid(torrent.toByteArray()))
        for (text in listOf("", "de", "d4:infodee", "d3:key99:ae", torrent + "xx",
            torrent.dropLast(1), "l".repeat(90) + "e".repeat(90), "d4:infoi1ee")) {
            assertFalse(TorrentCheck.valid(text.toByteArray()))
        }
    }

    @Test fun lostFilmEmpty() {
        val parser = LostFilmParser(OkHttpClient(), root)
        assertTrue(parser.titles("""{"data":false,"result":"ok"}""").items.isEmpty())
        assertThrows(TrackerError::class.java) { parser.titles("<html>error</html>") }
    }
}
