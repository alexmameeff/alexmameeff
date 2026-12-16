package dev.luma

import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import org.jsoup.nodes.Document

class RutorParser(client: OkHttpClient, root: HttpUrl) :
    HtmlTracker(client.newBuilder().cookieJar(CookieJar.NO_COOKIES).build(), root) {
    override val tracker = Tracker.RUTOR

    internal fun searchUrl(query: String, cursor: Int): HttpUrl {
        require(cursor >= 0 && query.isNotBlank() && query !in setOf(".", ".."))
        return root.newBuilder().addPathSegments("search/$cursor/0/000/0").addPathSegment(query).build()
    }

    override suspend fun search(query: String, cursor: Int) =
        parse(fetch(searchUrl(query, cursor)), cursor)

    internal fun parse(doc: Document, cursor: Int): Page {
        val index = doc.getElementById("index") ?: throw TrackerError("таблица Rutor не найдена")
        val items = index.select("tr").mapNotNull { row ->
            val link = row.selectFirst("a[href*=/torrent/]") ?: return@mapNotNull null
            val url = root.resolve(link.attr("href"))?.takeIf(::local) ?: return@mapNotNull null
            val id = topic.matchEntire(url.encodedPath)?.groupValues?.get(1) ?: return@mapNotNull null
            val title = link.text().trim().ifBlank { return@mapNotNull null }
            val cells = row.children().filter { it.tagName() == "td" }
            val size = cells.asSequence().filter { it.selectFirst("a") == null }
                .mapNotNull { sizeBytes(it.text()) }.firstOrNull()
            Release(tracker, id, title, url, size, row.selectFirst("span.green").countValue(),
                row.selectFirst("span.red").countValue(), cells.firstOrNull()?.text()?.ifBlank { null },
                row.magnet())
        }
        if (items.isEmpty() && !noHits.containsMatchIn(index.text()))
            throw TrackerError("не удалось прочитать строки Rutor")
        val next = index.select("a[href*=/search/]").asSequence()
            .mapNotNull { root.resolve(it.attr("href"))?.takeIf(::local) }
            .filter { it.pathSegments.firstOrNull() == "search" }
            .mapNotNull { it.pathSegments.getOrNull(1)?.toIntOrNull() }
            .filter { it > cursor }.minOrNull()
        return Page(items, next)
    }

    override fun detailMagnet(doc: Document) = doc.magnet()

    private companion object {
        val topic = Regex("""/torrent/(\d+)(?:/.*)?""")
        val noHits = Regex("""результатов поиска\s*:?\s*0\b|ничего не найдено""", RegexOption.IGNORE_CASE)
    }
}
