package dev.luma

import kotlinx.coroutines.runBlocking
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.ResponseBody.Companion.toResponseBody
import org.jsoup.Jsoup
import org.junit.Assert.*
import org.junit.Test

class SessionCheckTest {
    private val probe = "https://example.org/forum/index.php".toHttpUrl()
    private val signed = "<a id=logged-in-username>Test</a>"

    @Test fun trackerSpecificMarker() {
        assertTrue(Jsoup.parse(signed).signedIn(Tracker.RUTRACKER))
        assertFalse(Jsoup.parse(signed).signedIn(Tracker.KINOZAL))
        assertFalse(Jsoup.parse("<a id=logged-in-username></a>").signedIn(Tracker.RUTRACKER))
    }

    private fun client(block: (Request, Response.Builder) -> Unit) = OkHttpClient.Builder()
        .addInterceptor { chain ->
            val req = chain.request()
            val builder = Response.Builder().request(req).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(signed.toResponseBody())
            block(req, builder)
            builder.build()
        }.build()

    @Test fun rejectionAndEmptyCookies() = runBlocking {
        var calls = 0
        val http = client { _, b -> calls++; b.body("<form>Войти</form>".toResponseBody()) }
        assertTrue(http.checkSession(Tracker.RUTRACKER,probe,emptyList()).isEmpty())
        assertTrue(http.checkSession(Tracker.RUTRACKER,probe,sessionCookies(probe,"sid=a")).isEmpty())
        assertEquals(1,calls)
    }

    @Test fun redirectsStayOnMirror() {
        var calls = 0
        val http = client { _, b -> calls++; b.code(302).header("Location","https://other.org/") }
        assertThrows(TrackerError::class.java) {
            runBlocking { http.checkSession(Tracker.RUTRACKER,probe,sessionCookies(probe,"sid=a")) }
        }
        assertEquals(1,calls)
    }

    @Test fun localRedirectAndConfirmedLogin() = runBlocking {
        val http = client { req, b -> if (req.url == probe) b.code(302).header("Location","/forum/") }
        val session = http.checkSession(Tracker.RUTRACKER,probe,sessionCookies(probe,"sid=a"))
        assertEquals("a",session.single().value)
        assertTrue(session.single().hostOnly)
    }
}
