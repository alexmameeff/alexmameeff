package dev.luma

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ReleaseTest {
    private val url = "https://example.org/".toHttpUrl()
    private val film = Release(Tracker.RUTOR, "a", "Демо 1080p WEB-DL D, MVO LostFilm", url,
        2147483648L, 10, 4, null)
    private fun data(): BackupData = BackupData(JSONObject().put("rtOn",true).put("mode",2),
        "TMDB_TEST_VALUE", sessionCookies(url,"sid=PRIVATE_TEST_VALUE"),
        listOf(SavedFilm(classics.first(), 123, 456)))

    @Test fun translation() {
        assertEquals(setOf(Voice.DUB, Voice.MULTI), film.voices)
        assertTrue(Voice.DUB in Voice.detect("Дублированный"))
        assertTrue(Voice.ONE in Voice.detect("Авторский перевод"))
        assertTrue(Voice.TWO in Voice.detect("Двухголосый"))
        assertTrue(Voice.SUBS in Voice.detect("SUBS"))
        assertEquals(setOf(Voice.UNKNOWN), Voice.detect("1080p 3D BDRip"))
        assertTrue(Voice.ORIGINAL in Voice.detect("Original audio"))
    }

    @Test fun simultaneousFilters() {
        val filter = ReleaseFilter(1080, 2, 10, "RUTOR", Voice.DUB, Picture.WEB, "lostfilm")
        assertTrue(filter.accepts(film))
        assertFalse(filter.accepts(film.copy(seeds = 9)))
        assertFalse(filter.accepts(film.copy(seeds = null)))
        assertFalse(filter.accepts(film.copy(title = "Демо 720p WEB-DL D LostFilm")))
        assertFalse(filter.copy(voice = Voice.TWO).accepts(film))
    }

    @Test fun globalOrderingWithMissingValues() {
        val rows = listOf(film.copy(id="z", bytes=null, seeds=null),
            film.copy(tracker=Tracker.NNM, id="b",bytes=8589934592L,seeds=1),
            film.copy(id="c",bytes=512,seeds=100), film, film.copy(id="x",bytes=128,seeds=5))
        fun order(o: ReleaseOrder) = rows.sortedWith(o.ordering).joinToString("") { it.id }
        assertEquals("caxbz",order(ReleaseOrder.SEEDS_DESC))
        assertEquals("bxacz",order(ReleaseOrder.SEEDS_ASC))
        assertEquals("xcabz",order(ReleaseOrder.SIZE_ASC))
        assertEquals("bacxz",order(ReleaseOrder.SIZE_DESC))
    }

    @Test fun encryptedRoundTrip() {
        val pass = "тестовый пароль 🔐".toCharArray()
        val encrypted = PortableBackup.seal(data(), pass)
        assertFalse(String(encrypted).contains("PRIVATE_TEST_VALUE"))
        assertFalse(String(encrypted).contains("TMDB_TEST_VALUE"))
        val result = PortableBackup.open(encrypted, pass)
        assertEquals("TMDB_TEST_VALUE", result.token)
        assertEquals(2, result.settings.getInt("mode"))
        assertEquals(data().library, result.library)
        assertEquals("PRIVATE_TEST_VALUE", result.cookies.single().value)
        assertTrue(result.cookies.single().secure && result.cookies.single().hostOnly)
        assertThrows(java.security.GeneralSecurityException::class.java) {
            PortableBackup.open(encrypted, "wrong_passphrase".toCharArray())
        }
        val modified = JSONObject(String(encrypted))
        val value = modified.getString("data")
        modified.put("data", (if (value.first() == 'A') "B" else "A") + value.drop(1))
        assertThrows(java.security.GeneralSecurityException::class.java) {
            PortableBackup.open(modified.toString().toByteArray(), pass)
        }
    }

    @Test fun validationAndExpiry() {
        assertTrue(BackupData.decode(data().encode(), Long.MAX_VALUE).cookies.isEmpty())
        for ((key, value) in listOf("unknown" to true, "api" to "http://example.org/",
            "proxy" to 5, "rtlogin" to "//evil.com/", "server" to "file:///secret", "mode" to "0")) {
            assertThrows(IllegalArgumentException::class.java) {
                BackupData.validate(JSONObject().put(key, value))
            }
        }
        assertThrows(TrackerError::class.java) {
            PortableBackup.read(ByteArray(PortableBackup.LIMIT + 1).inputStream())
        }
    }
}