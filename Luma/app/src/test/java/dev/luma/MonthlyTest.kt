package dev.luma

import org.junit.Assert.*
import org.junit.Test
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.Jsoup

class MonthlyTest {
    private val site = "https://example.org/".toHttpUrl()
    @Test fun monthlyFilters() {
        val films = monthlyUrl(site, false)
        val shows = monthlyUrl(site, true)
        for (url in listOf(films, shows)) {
            assertEquals("/forum/tracker.php", url.encodedPath)
            assertEquals("4", url.queryParameter("o"))
            assertEquals("2", url.queryParameter("s"))
            assertEquals("32", url.queryParameter("tm"))
        }
        val cinema = films.queryParameter("f")!!.split(',')
        val tv = shows.queryParameter("f")!!.split(',')
        assertTrue("313" in cinema && "1803" in tv)
        assertTrue(cinema.intersect(tv.toSet()).isEmpty())
    }

    @Test fun monthlyRankIsNotSeeds() {
        fun row(id: Int, title: String, forum: Int, seeds: Int, grabs: String) = """
            <tr><td class=f-name-col><a href="viewforum.php?f=$forum">Форум</a></td>
            <td class=t-title-col><a href="viewtopic.php?t=$id">$title</a></td>
            <td class=seedmed>$seeds</td><td class=leechmed>3</td><td>$grabs</td><td class=tor-added></td></tr>"""
        val doc = Jsoup.parse("<table id=tor-tbl>" + row(1,"Кино [2024, драма]",313,200,"100") +
            row(2,"Демо / Demo (2025) 720p",22,1,"1 005") +
            row(3,"Демо / Demo (2025) 1080p",22,550,"950") +
            row(4,"Демо (2010)",22,10,"—") + row(5,"Сериал: Сезон 2 / Series",1803,0,"4 700") +
            "<tr><td><a class=tLink href='https://other.org/forum/viewtopic.php?t=66'>Other</a></td></tr></table>")
        val films = rankedTopics(doc, site, false)
        assertEquals(listOf("2","1","4"), films.map { it.id })
        assertEquals(1005L, films.first().downloads)
        assertEquals("Демо", films.first().title)
        assertEquals("2025", films.first().year)
        assertEquals("Сериал", rankedTopics(doc, site, true).single().title)
        assertTrue(films.first().matches(Film(1,"movie","Демо","","2025","")))
        assertFalse(films.first().matches(Film(1,"movie","Демо","","2010","")))
        assertEquals(films.first().fallback(), Film.decode(films.first().fallback().encode()))
    }
}
