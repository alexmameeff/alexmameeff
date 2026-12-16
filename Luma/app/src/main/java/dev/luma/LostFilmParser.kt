package dev.luma

import okhttp3.*
import org.json.JSONObject
import org.jsoup.nodes.Document

class LostFilmParser(
    client: OkHttpClient, root: HttpUrl, private val additionalHost: String? = null
) : HtmlTracker(client, root) {
    override val tracker = Tracker.LOSTFILM
    override fun external(url: HttpUrl) = url.host == additionalHost ||
        url.host in setOf("retre.org", "www.retre.org", "tracktor.in", "www.tracktor.in")

    override suspend fun search(query: String, cursor: Int): Page {
        val form = FormBody.Builder().add("act", "common").add("type", "search").add("val", query).build()
        val request = Request.Builder().url(requireNotNull(root.resolve("/ajaxik.php"))).post(form)
            .header("X-Requested-With", "XMLHttpRequest").header("Referer", root.toString()).build()
        return http.readBody(request) { bytes, _, _ -> titles(String(bytes, Charsets.UTF_8)) }
    }

    internal fun titles(raw: String): Page {
        val json = runCatching { JSONObject(raw) }.getOrNull()
            ?: throw TrackerError("LostFilm не вернул JSON")
        if (json.optString("result") != "ok") throw TrackerError("поиск LostFilm недоступен")
        val list = json.optJSONObject("data")?.optJSONArray("series") ?: return Page(emptyList())
        return Page((0 until list.length()).mapNotNull { i ->
            val entry = list.optJSONObject(i) ?: return@mapNotNull null
            val id = entry.optString("id").toLongOrNull() ?: return@mapNotNull null
            val path = root.resolve(entry.optString("link"))?.takeIf {
                local(it) && it.pathSegments.first() in setOf("series", "movies")
            } ?: return@mapNotNull null
            val series = path.pathSegments.first() == "series"
            val full = path.encodedPath.trimEnd('/') + if (series) "/seasons/" else "/"
            val name = listOf(entry.optString("title"), entry.optString("title_orig"))
                .filter { it.isNotBlank() }.distinct().joinToString(" / ")
            if (name.isBlank()) return@mapNotNull null
            Release(tracker, id.toString(), name, requireNotNull(root.resolve(full)), null, null, null, null)
        })
    }

    override suspend fun select(item: Release): Selection {
        require(item.tracker == tracker && local(item.details))
        if (item.download != null || item.magnet != null) return super.select(item)
        if (item.details.encodedPath != "/v_search.php") {
            val choices = episodes(item, fetch(item.details))
            if (choices.isEmpty()) throw TrackerError("нет доступных серий. Проверьте вход")
            if (choices.size == 1) return select(choices.first())
            return Selection.Choices("Сезон или серия", choices)
        }
        requireLogin(item.details)
        val variants = qualities(item, options(item.details))
        if (variants.isEmpty()) throw TrackerError("нет доступных вариантов. Проверьте сессию LostFilm")
        return Selection.Choices("Качество и размер", variants)
    }

    internal fun episodes(item: Release, doc: Document): List<Release> {
        return doc.select(".external-btn[onclick]").mapNotNull { button ->
            val match = action.find(button.attr("onclick")) ?: return@mapNotNull null
            val (show, season, episode) = match.destructured
            if (show != item.id) return@mapNotNull null
            val row = button.closest("tr")
            if (row?.hasClass("not-available") == true) return@mapNotNull null
            val isPack = episode == "999"
            val title = if (isPack) "Сезон ${season.toInt()} целиком" else
                "S${season.toInt().toString().padStart(2, '0')}E${episode.toInt().toString().padStart(2, '0')}  " +
                    (row?.selectFirst("td.gamma div")?.ownText()?.ifBlank { item.title } ?: item.title)
            val date = row?.selectFirst("td.delta [data-released]")?.attr("data-released")
            val url = root.resolve("/v_search.php?c=$show&s=${season.toInt()}&e=${episode.toInt()}")!!
            item.copy(id = "$show-$season-$episode", title = title, details = url, date = date)
        }.distinctBy { it.id }
    }

    private suspend fun options(start: HttpUrl): Document {
        var url = start
        repeat(5) {
            val request = Request.Builder().url(url).build()
            val doc = try {
                transport(url).html(request)
            } catch (e: HttpFailure) {
                if (e.code !in setOf(301, 302, 303, 307, 308)) throw e
                url = e.location?.let(url::resolve) ?: throw TrackerError("не указан адрес выбора качества")
                return@repeat
            }
            doc.guardPage()
            val target = doc.select("meta[content]").asSequence()
                .mapNotNull { refresh.find(it.attr("content"))?.groupValues?.get(1) }
                .firstOrNull() ?: return doc
            url = url.resolve(target) ?: throw TrackerError("неверная ссылка LostFilm")
        }
        throw TrackerError("слишком много переходов LostFilm")
    }

    internal fun qualities(item: Release, doc: Document): List<Release> {
        val base = item.details.resolve(doc.location()) ?: item.details
        return doc.select(".inner-box--item").mapIndexedNotNull { index, row ->
            val link = row.selectFirst(".inner-box--link a[href]") ?: return@mapIndexedNotNull null
            val raw = link.attr("href")
            val magnet = raw.takeIf(::validMagnet)
            val download = if (magnet == null) base.resolve(raw) ?: return@mapIndexedNotNull null else null
            val text = row.selectFirst(".inner-box--desc")?.text().orEmpty()
            val label = listOf(link.text(), text).filter { it.isNotEmpty() }.distinct().joinToString(" · ")
            item.copy(id = "${item.id}-$index", title = label.ifBlank { "Вариант ${index + 1}" },
                bytes = sizeBytes(text), download = download, magnet = magnet)
        }
    }

    private companion object {
        val action = Regex("""PlayEpisode\s*\(\s*['"](\d+)(\d{3})(\d{3})['"]""", RegexOption.IGNORE_CASE)
        val refresh = Regex("""\burl\s*=\s*['"]?([^'"\s]+)""", RegexOption.IGNORE_CASE)
    }
}