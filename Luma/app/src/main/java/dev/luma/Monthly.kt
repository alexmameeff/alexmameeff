package dev.luma

import okhttp3.HttpUrl
import org.jsoup.nodes.Document
import java.util.Locale

private val movies = listOf(
    22,941,1666,376,106,7,187,2090,2221,2091,2092,2093,2200,1950,252,2540,934,505,
    2459,1235,166,101,100,877,1576,2198,2199,313,312,1247,2201,2339,140,194,718,
    775,1457,1940,272,271,549,1213,4,84,2343,930,2365,208,539,2183,209,484,181
)
private val shows = listOf(
    921,815,816,1460,498,9,812,81,920,80,1535,188,91,990,1408,175,79,104,189,842,
    235,242,819,1531,721,1102,1120,1214,489,387,1359,184,1417,1449,504,372,110,121,
    507,536,1144,2366,1803,266,193,1690,1459,1463,825,1248,1288,265,2404,2405,
    2370,2396,2398,119,1171,1669,2393,625,1949,173,911,325,534,594,1301,607,1574,
    1539,694,781,704,2100,820,915,1242,717,1939,2412
)

internal fun monthlyUrl(root: HttpUrl, series: Boolean): HttpUrl =
    root.newBuilder().addPathSegments("forum/tracker.php")
        .addQueryParameter("f", (if (series) shows else movies).joinToString(","))
        .addQueryParameter("o", "4").addQueryParameter("s", "2")
        .addQueryParameter("tm", "32").addQueryParameter("df", "1").build()

private val yearMark = Regex("""[\[(]\s*((?:19|20)\d{2})\b""")
private val season = Regex("""[\s:,.–—-]+(?:сезон(?:ы)?|серии|season|s\d{1,2}(?:e\d+)?)(?=\s|$|:).*""", RegexOption.IGNORE_CASE)
private val validId = Regex("""[1-9]\d{0,11}""")
private val symbols = Regex("""[^\p{L}\p{N}]""")
private fun String.normal() = lowercase(Locale.ROOT).replace('ё','е').replace(symbols, "")

internal data class RankedTopic(val id: String, val full: String, val downloads: Long?, val series: Boolean) {
    val title = full.substringBefore(" / ").substringBefore(" [").substringBefore(" (")
        .let { if (series) it.replace(season, "") else it }.trim().ifBlank { full }.take(150)
    val year = yearMark.find(full)?.groupValues?.get(1).orEmpty()
    val key = title.normal() + if (series) "" else year
    val kind = if (series) "tv" else "movie"
    fun fallback() = Film(-id.toLong(), "release", title, "", year, full,
        facts = if (series) "RuTracker · сериал" else "RuTracker · фильм")
    fun matches(film: Film): Boolean =
        film.kind == kind && (series || year.isBlank() || film.year == year) &&
            (title.normal() == film.title.normal() || title.normal() == film.original.normal())
}

// The tracker sorts individual torrents. Keep the leading release of each title.
internal fun rankedTopics(doc: Document, root: HttpUrl, series: Boolean): List<RankedTopic> {
    val categories = if (series) shows else movies
    return doc.select("#tor-tbl tr").mapNotNull { row ->
        val ref = row.selectFirst("td.f-name-col a[href*=viewforum.php]")?.attr("href")
        val category = ref?.let(root::resolve)?.queryParameter("f")?.toIntOrNull()
        if (category != null && category !in categories) return@mapNotNull null
        val link = row.selectFirst("td.t-title-col a[href*=viewtopic.php], a.tLink[href*=viewtopic.php]")
            ?: return@mapNotNull null
        val url = requireNotNull(root.resolve("forum/")).resolve(link.attr("href")) ?: return@mapNotNull null
        if (!root.sameLoginSite(url) || url.encodedPath != "/forum/viewtopic.php") return@mapNotNull null
        val id = url.queryParameter("t")?.takeIf(validId::matches) ?: return@mapNotNull null
        val title = link.text().trim().take(500).ifEmpty { return@mapNotNull null }
        val cell = row.selectFirst("td.tor-completed, td.downloads, td.tor-dl")
            ?: row.children().let { cells ->
                val added = cells.indexOfFirst { it.hasClass("tor-added") }
                if (added > 0) cells[added - 1] else cells.getOrNull(8)
            }
        val count = cell?.text()?.filter(Char::isDigit)?.toLongOrNull()
        RankedTopic(id, title, count, series)
    }.sortedWith(compareByDescending { it.downloads })
        .distinctBy { it.id }.distinctBy { it.key }.take(14)
}
