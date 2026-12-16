package dev.luma

import kotlinx.coroutines.runBlocking
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class CatalogTest {
    private val body = """{"page":1,"total_pages":4,"results":[
        {"media_type":"movie","id":11,"title":"Пример","original_title":"Example","poster_path":"/one.jpg","release_date":"2001-01-02","vote_average":7.8},
        {"media_type":"tv","id":11,"name":"Демо","first_air_date":"2022-06-01","poster_path":null},
        {"media_type":"person","id":9,"name":"Person"}]}"""

    private class TestCache : JsonCache {
        val values = mutableMapOf<String, Cached>()
        override fun get(key: String) = values[key]
        override fun put(key: String, value: String) { values[key] = Cached(value, System.currentTimeMillis()) }
    }

    private fun local(token: String = "test-token", block: suspend (Tmdb, MockWebServer, TestCache) -> Unit) {
        MockWebServer().use { server ->
            server.start()
            val cache = TestCache()
            val client = OkHttpClient.Builder().cookieJar(object : CookieJar {
                override fun loadForRequest(url: HttpUrl): List<Cookie> = error("Не запрашивать сессии трекеров")
                override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) = Unit
            }).addInterceptor {
                val req = it.request()
                val local = req.url.newBuilder().scheme("http").host("127.0.0.1").port(server.port).build()
                it.proceed(req.newBuilder().url(local).build())
            }.build()
            val source = Tmdb(client, "https://proxy.example.org/".toHttpUrl(), token, cache)
            runBlocking { block(source, server, cache) }
        }
    }

    @Test fun premieresUseReleaseDates() = local { api, server, _ ->
        val today = java.time.LocalDate.of(2024, 3, 31)
        listOf("tv" to "first_air_date", "movie" to "primary_release_date").forEach { (kind, field) ->
            server.enqueue(MockResponse().setBody(body))
            val page = api.premieres(kind, today)
            assertEquals(kind, page.items.single().kind)
            val req = server.takeRequest().requestUrl!!
            assertEquals("/3/discover/$kind", req.encodedPath)
            assertEquals("2024-02-29", req.queryParameter("$field.gte"))
            assertEquals("2024-03-31", req.queryParameter("$field.lte"))
        }
    }

    @Test fun mixedSearchCacheAndAuth() = local { api, server, _ ->
        server.enqueue(MockResponse().setBody(body))
        val query = "Ёж & туман"
        val page = api.page(Shelf.WEEK, query, 1)
        assertEquals(2, page.next)
        assertEquals(listOf("movie/11", "tv/11"), page.items.map { it.key })
        assertEquals("2001", page.items.first().year)
        assertEquals("", page.items.last().poster)
        assertEquals("Демо", page.items.last().title)
        assertEquals(page, api.page(Shelf.WEEK, query, 1))
        assertEquals(1, server.requestCount)
        val req = server.takeRequest()
        assertEquals("/3/search/multi", req.requestUrl!!.encodedPath)
        assertEquals(query, req.requestUrl!!.queryParameter("query"))
        assertEquals("ru-RU", req.requestUrl!!.queryParameter("language"))
        assertEquals("Bearer test-token", req.getHeader("Authorization"))
        assertNull(req.getHeader("Cookie"))
    }

    @Test fun expiredCacheWhenServerDown() = local { api, server, cache ->
        server.enqueue(MockResponse().setBody(body))
        api.page(Shelf.WEEK, "", 1)
        val key = cache.values.keys.single()
        cache.values[key] = Cached(body, 0)
        server.enqueue(MockResponse().setResponseCode(503))
        val result = api.page(Shelf.WEEK, "", 1)
        assertTrue(result.stale)
        assertEquals(2, result.items.size)
    }

    @Test fun v3NotInCache() = local("a".repeat(32)) { api, server, cache ->
        server.enqueue(MockResponse().setBody("""{"results":[{"id":1,"name":"Один"}]}"""))
        val film = api.page(Shelf.SERIES, "", 1).items.single()
        assertEquals("tv", film.kind)
        assertEquals("a".repeat(32), server.takeRequest().requestUrl!!.queryParameter("api_key"))
        assertFalse(cache.values.keys.single().contains("api_key"))
        server.enqueue(MockResponse().setBody("""{"id":1,"name":"Один","genres":[{"name":"Драма"}],"number_of_seasons":2}"""))
        assertTrue(api.detail(film).facts.contains("Драма"))
        assertEquals("/3/tv/1", server.takeRequest().requestUrl!!.encodedPath)
    }

    @Test fun redirectDoesNotForwardToken() {
        assertThrows(HttpFailure::class.java) {
            local { api, server, _ ->
                server.enqueue(MockResponse().setResponseCode(302).setHeader("Location","https://other.example/"))
                api.page(Shelf.TOP, "", 1)
            }
        }
    }

    @Test fun authError() {
        assertThrows(TrackerError::class.java) {
            local { api, server, _ ->
                server.enqueue(MockResponse().setResponseCode(401))
                api.page(Shelf.WEEK, "", 1)
            }
        }
    }

    @Test fun posterHosts() {
        assertEquals("https://my.example/t/p/w185/one.jpg", posterUrl("https://my.example/", "/one.jpg", false).toString())
        assertNull(posterUrl(ART_BASE, "//external.org/image.jpg", true))
        assertNull(posterUrl("http://example.org", "/one.jpg", false))
        assertNull(posterUrl(ART_BASE, "/../one.jpg", false))
    }

    @Test fun movieAndTvDoNotCollide() {
        val movie = classics.first().copy(id = 1)
        val series = movie.copy(kind = "tv")
        assertNotEquals(movie.key, series.key)
        assertEquals(series, Film.decode(series.encode()))
    }

    @Test fun filters() {
        val item = Release(Tracker.RUTOR, "42", "Демо [2160p]", "https://example.org/".toHttpUrl(),
            4294967296, 10, 2, null)
        assertTrue(ReleaseFilter(2160, 4, 10, "RUTOR").accepts(item))
        assertFalse(ReleaseFilter(1080).accepts(item))
        assertFalse(ReleaseFilter(0, 2).accepts(item))
        assertFalse(ReleaseFilter(minSeeds = 11).accepts(item))
        assertFalse(ReleaseFilter(source = "NNM").accepts(item))
        assertTrue(ReleaseFilter().accepts(item.copy(seeds = null, bytes = null)))
        assertFalse(ReleaseFilter(minSeeds = 1).accepts(item.copy(seeds = null)))
        assertEquals(1080, ReleaseFilter.resolution("1920x1080i"))
        assertEquals(2160, ReleaseFilter.resolution("4K HDR"))
        assertEquals(720, ReleaseFilter.resolution("HD 720p"))
    }
}
