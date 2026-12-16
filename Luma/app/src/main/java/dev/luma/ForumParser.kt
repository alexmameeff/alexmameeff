package dev.luma

import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal fun cpQuery(value: String): String {
    if (!charset("windows-1251").newEncoder().canEncode(value))
        throw TrackerError("запрос содержит символы вне Windows-1251")
    return URLEncoder.encode(value, "windows-1251")
}

internal fun Document.guardPage() {
    if (selectFirst("#challenge-form, #challenge-running") != null || title().contains("Just a moment", true))
        throw TrackerError("требуется проверка браузера")
    if (selectFirst("form input[type=password]") != null && selectFirst("a[href*=logout]") == null)
        throw TrackerError("проверьте вход в настройках")
}

internal fun Document.ensureResults(items: List<Release>) {
    if (items.isNotEmpty()) return
    guardPage()
    if (!Regex("ничего не найдено|поиск не дал|раздач не найдено|нет результатов|не найдено (ни одной|сообщений|тем)|не найдено раздач|не найдено совпадений",
            RegexOption.IGNORE_CASE).containsMatchIn(text()))
        throw TrackerError("не удалось прочитать таблицу выдачи")
}

internal fun Document.nextPage(base: HttpUrl, name: String, cursor: Int): Int? =
    select("a[href*=$name=]").asSequence().mapNotNull { base.resolve(it.attr("href")) }
        .filter { it.host == base.host && it.encodedPath == base.encodedPath }
        .mapNotNull { it.queryParameter(name)?.toIntOrNull() }.filter { it > cursor }.minOrNull()

private val dateFormat = DateTimeFormatter.ofPattern("dd.MM.yyyy").withZone(ZoneId.systemDefault())
private fun Element?.numeric() = this?.selectFirst("u")?.text()?.trim()?.toLongOrNull()
private fun Element?.published(): String? {
    val timestamp = numeric()?.takeIf { it in 1..4102444800L }
    return timestamp?.let { dateFormat.format(Instant.ofEpochSecond(it)) }
        ?: this?.text()?.ifBlank { null }
}

abstract class ForumParser(client: OkHttpClient, root: HttpUrl) : HtmlTracker(client, root) {
    protected val endpoint = requireNotNull(root.resolve("forum/tracker.php"))
    protected abstract val rowSelector: String
    protected abstract val downloadSelector: String
    protected abstract val downloadPaths: Set<String>
    protected abstract fun url(query: String, cursor: Int): HttpUrl

    override suspend fun search(query: String, cursor: Int): Page {
        if (tracker == Tracker.PORNOLAB) requireLogin(endpoint)
        return parse(fetch(url(query, cursor)), cursor)
    }

    private fun downloadLink(row: Element): HttpUrl? =
        row.select(downloadSelector).asSequence().mapNotNull { endpoint.resolve(it.attr("href")) }
            .firstOrNull { local(it) && it.encodedPath in downloadPaths }

    internal fun parse(doc: Document, cursor: Int): Page {
        val items = doc.select(rowSelector).mapNotNull { row ->
            val link = row.selectFirst("a.topictitle, a.tLink, a[href*=viewtopic.php?t=]")
                ?: return@mapNotNull null
            val topic = endpoint.resolve(link.attr("href"))?.takeIf {
                local(it) && it.encodedPath == "/forum/viewtopic.php"
            } ?: return@mapNotNull null
            val id = topic.queryParameter("t")?.toLongOrNull() ?: return@mapNotNull null
            val title = link.text().ifBlank { return@mapNotNull null }
            val cells = row.children()
            val size = row.selectFirst("td.tor-size") ?: cells.getOrNull(5)
            val bytes = size.numeric() ?: size?.attr("data-ts_text")?.toLongOrNull()
                ?: size?.ownText()?.let(::sizeBytes)
            val date = if (tracker == Tracker.PORNOLAB) cells.getOrNull(10) else cells.lastOrNull()
            Release(tracker, id.toString(), title, topic, bytes, row.selectFirst("td.seedmed").countValue(),
                row.selectFirst("td.leechmed").countValue(), date.published(), row.magnet(), downloadLink(row))
        }
        doc.ensureResults(items)
        return Page(items, doc.nextPage(endpoint, "start", cursor))
    }

    override suspend fun select(item: Release): Selection {
        require(item.tracker == tracker && local(item.details))
        if (item.magnet != null || item.download != null) return super.select(item)
        val page = fetch(item.details)
        page.magnet()?.let { return Selection.Magnet(it) }
        val download = downloadLink(page) ?: throw TrackerError("нет ссылки загрузки. Проверьте вход")
        return Selection.Choices("Доступные файлы", listOf(item.copy(download = download)))
    }
}
