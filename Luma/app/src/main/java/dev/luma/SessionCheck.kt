package dev.luma

import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

internal fun HttpUrl.sameLoginSite(other: HttpUrl): Boolean =
    isHttps && port == 443 && other.isHttps && other.host == host && other.port == port &&
        other.username.isEmpty() && other.password.isEmpty()

// Keep tentative responses separate from the account already stored on the device.
internal suspend fun OkHttpClient.checkSession(
    tracker: Tracker, probe: HttpUrl, candidate: List<Cookie>
): List<Cookie> {
    require(probe.sameLoginSite(probe))
    var cookies = candidate.filter { it.matches(probe) && it.expiresAt > System.currentTimeMillis() }
    if (cookies.isEmpty()) return emptyList()
    val isolated = object : CookieJar {
        override fun loadForRequest(url: HttpUrl) =
            if (probe.sameLoginSite(url)) cookies.filter { it.matches(url) } else emptyList()

        override fun saveFromResponse(url: HttpUrl, received: List<Cookie>) {
            if (probe.sameLoginSite(url)) cookies = mergeCookies(cookies, url, received)
        }
    }
    val http = newBuilder().cookieJar(isolated).followRedirects(false)
        .callTimeout(8, TimeUnit.SECONDS).build()
    var current = probe
    repeat(4) {
        try {
            val doc = http.html(Request.Builder().url(current).header("Cache-Control", "no-cache").build())
            return if (doc.signedIn(tracker)) isolated.loadForRequest(probe) else emptyList()
        } catch (e: HttpFailure) {
            if (e.code !in setOf(301, 302, 303, 307, 308)) throw e
            val next = e.location?.let(current::resolve)?.takeIf(probe::sameLoginSite)
                ?: throw TrackerError("Сайт перенаправляет на другой адрес")
            if (next.encodedPath.endsWith("/login.php")) return emptyList()
            current = next
        }
    }
    throw TrackerError("Слишком много перенаправлений")
}
