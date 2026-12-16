package dev.luma

import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import org.jsoup.nodes.Document
import java.net.URLEncoder
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

class RuTrackerParser(
    client: OkHttpClient, root: HttpUrl, private val legacyQuery: Boolean = false
) : HtmlTracker(client, root) {
    override val tracker = Tracker.RUTRACKER
    private val jar = client.cookieJar
    private val forum = requireNotNull(root.resolve("forum/"))

    internal fun searchUrl(query: String, cursor: Int): HttpUrl {
        require(cursor >= 0 && query.isNotBlank())
        val encoding = if (legacyQuery) "windows-1251" else "UTF-8"
        if (legacyQuery && !charset(encoding).newEncoder().canEncode(query))
            throw TrackerError("для этого запроса выберите UTF-8")
        return forum.newBuilder().addPathSegment("tracker.php")
            .addEncodedQueryParameter("nm", URLEncoder.encode(query, encoding))
            .apply { if (cursor > 0) addQueryParameter("start", cursor.toString()) }.build()
    }

    override suspend fun search(query: String, cursor: Int): Page {
        val url = searchUrl(query, cursor)
        if (jar.loadForRequest(url).isEmpty()) throw TrackerError("войдите в настройках RuTracker")
        return parse(fetch(url), cursor)
    }

    internal suspend fun monthly(series: Boolean): List<RankedTopic> {
        val url = monthlyUrl(root, series)
        if (jar.loadForRequest(url).isEmpty()) throw TrackerError("Войдите в RuTracker")
        val doc = fetch(url)
        checkLogin(doc)
        val result = rankedTopics(doc, root, series)
        if (result.isEmpty() && !noHits.containsMatchIn(doc.text()))
            throw TrackerError("Не удалось прочитать рейтинг RuTracker")
        return result
    }

    private fun checkLogin(doc: Document) {
        if (doc.selectFirst("input[name=login_password], form[action*=login] input[type=password]") != null ||
            doc.text().contains("необходимо авторизоваться", true))
            throw TrackerError("войдите повторно в настройках RuTracker")
    }

    internal fun parse(doc: Document, cursor: Int): Page {
        val table = doc.getElementById("tor-tbl")
        if (table == null) checkLogin(doc)
        val rows = table?.select("tr").orEmpty()
        val items = rows.mapNotNull { row ->
            val link = row.selectFirst("td.t-title-col a[href*=viewtopic.php], a.tLink[href*=viewtopic.php]")
                ?: return@mapNotNull null
            val url = forum.resolve(link.attr("href"))?.takeIf(::local) ?: return@mapNotNull null
            if (url.encodedPath != "/forum/viewtopic.php") return@mapNotNull null
            val id = url.queryParameter("t")?.takeIf { it.matches(digits) } ?: return@mapNotNull null
            val details = requireNotNull(forum.resolve("viewtopic.php?t=$id"))
            val title = link.text().ifBlank { return@mapNotNull null }
            val size = row.selectFirst("td.tor-size")
            val bytes = size?.attr("data-ts_text")?.toLongOrNull()?.takeIf { it > 0 }
                ?: size?.text()?.let(::sizeBytes)
            val cells = row.children()
            val seeds = row.selectFirst("td.seedmed, td.seeders") ?: cells.getOrNull(6)
            val leeches = row.selectFirst("td.leechmed, td.leechers") ?: cells.getOrNull(7)
            val date = row.selectFirst("td.tor-added, td.tor-date") ?: cells.getOrNull(9)
            val timestamp = date?.attr("data-ts_text")?.toLongOrNull()?.takeIf { it in 1..4102444800L }
            val published = timestamp?.let { dateFormat.format(Instant.ofEpochSecond(it)) }
                ?: date?.text()?.ifBlank { null }
            val count = if (seeds?.text()?.contains("дн") == true) 0 else
                (seeds?.selectFirst("b") ?: seeds).countValue()
            Release(tracker, id, title, details, bytes, count, leeches.countValue(), published,
                row.magnet("a.magnet-link[href^=magnet:]"))
        }
        if (items.isEmpty()) {
            checkLogin(doc)
            if (!noHits.containsMatchIn(doc.text())) throw TrackerError("не удалось прочитать выдачу RuTracker")
            return Page(emptyList())
        }
        val next = doc.select("a[href*=start=]").asSequence()
            .mapNotNull { forum.resolve(it.attr("href"))?.takeIf(::local) }
            .filter { it.encodedPath == "/forum/tracker.php" }
            .mapNotNull { it.queryParameter("start")?.toIntOrNull() }
            .filter { it > cursor }.minOrNull()
        return Page(items, next)
    }

    override fun detailMagnet(doc: Document): String? {
        val magnet = doc.magnet("table.attach a.magnet-link, table.attach a[href^=magnet:], a.magnet-link")
        if (magnet == null) checkLogin(doc)
        return magnet
    }

    private companion object {
        val digits = Regex("""\d+""")
        val noHits = Regex("""ничего не найдено|не найдено (?:ни одной|ни одного|раздач)|нет (?:подходящих )?результатов|результатов поиска\s*:?\s*0\b""", RegexOption.IGNORE_CASE)
        val dateFormat: DateTimeFormatter = DateTimeFormatter.ofPattern("dd.MM.yyyy").withZone(ZoneId.systemDefault())
    }
}
