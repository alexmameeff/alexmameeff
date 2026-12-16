package dev.luma

import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import org.jsoup.nodes.Document

class KinozalParser(client: OkHttpClient, root: HttpUrl) : HtmlTracker(client, root) {
    override val tracker = Tracker.KINOZAL
    private val browse = requireNotNull(root.resolve("/browse.php"))

    override suspend fun search(query: String, cursor: Int): Page {
        requireLogin(browse)
        val url = browse.newBuilder().addEncodedQueryParameter("s", cpQuery(query))
            .addQueryParameter("page", cursor.toString()).build()
        return parse(fetch(url), cursor)
    }

    internal fun parse(doc: Document, cursor: Int): Page {
        val items = doc.select("tr:has(td.nam)").mapNotNull { row ->
            val link = row.selectFirst("td.nam a[href*=details.php]") ?: return@mapNotNull null
            val details = root.resolve(link.attr("href"))?.takeIf {
                local(it) && it.encodedPath == "/details.php"
            } ?: return@mapNotNull null
            val id = details.queryParameter("id")?.toLongOrNull() ?: return@mapNotNull null
            val cells = row.children()
            val direct = row.selectFirst("a[href*=download.php]")?.attr("href")?.let(root::resolve)
                ?.takeIf { local(it) && it.encodedPath == "/download.php" }
                ?: root.resolve("/download.php?id=$id")
            Release(tracker, id.toString(), link.text().ifBlank { return@mapNotNull null }, details,
                cells.getOrNull(3)?.text()?.let(::sizeBytes), cells.getOrNull(4).countValue(),
                cells.getOrNull(5).countValue(), cells.getOrNull(6)?.text(), row.magnet(), direct)
        }
        doc.ensureResults(items)
        return Page(items, doc.nextPage(browse, "page", cursor))
    }
}