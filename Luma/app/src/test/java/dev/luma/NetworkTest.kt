package dev.luma

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test

class NetworkTest {
    private val cp = charset("windows-1251")
    private val text = "Ёжик в тумане"
    @Test fun utf8() = assertEquals(text, decodeHtml(text.toByteArray()))
    @Test fun cpFallback() = assertEquals(text, decodeHtml(text.toByteArray(cp)))
    @Test fun meta() {
        val html = "<meta charset='windows-1251'>Привет"
        assertEquals(html, decodeHtml(html.toByteArray(cp)))
    }
    @Test fun headerOverridesMeta() {
        val html = "<meta charset='UTF-8'>Привет"
        assertEquals(html, decodeHtml(html.toByteArray(cp), "windows-1251"))
    }
    @Test fun bom() = assertEquals(text, decodeHtml(("\uFEFF" + text).toByteArray(), "windows-1251"))
    @Test fun cookieBoundary() {
        val u = "https://example.org/forum/".toHttpUrl()
        val cookies = sessionCookies(u, "sid=a=b==; invalid; lang=ru")
        assertEquals(2, cookies.size)
        assertEquals("a=b==", cookies.first().value)
        assertTrue(cookies.all { it.matches(u) && it.secure && it.httpOnly && it.hostOnly })
        assertFalse(cookies.first().matches("https://sub.example.org/".toHttpUrl()))
        assertFalse(cookies.first().matches("http://example.org/".toHttpUrl()))
    }
}