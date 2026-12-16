package dev.luma

import kotlinx.coroutines.*
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.net.URLDecoder
import javax.net.ssl.SSLException

enum class Tracker(val label: String, val key: String, val base: String, val login: String = "/forum/login.php",
                   val check: String = "/forum/index.php") {
    RUTOR("Rutor", "rutor", "https://rutor.info/"),
    RUTRACKER("RuTracker", "rt", "https://rutracker.org/"),
    NNM("NNM-Club", "nnm", "https://nnmclub.to/"),
    KINOZAL("Kinozal", "kino", "https://kinozal.me/", "/login.php", "/my.php"),
    LOSTFILM("LostFilm", "lost", "https://www.lostfilm.tv/", "/login", "/"),
    PORNOLAB("PornoLab · 18+", "pl", "https://pornolab.net/")
}

sealed interface Selection {
    data class Magnet(val link: String) : Selection
    class Torrent(val bytes: ByteArray) : Selection
    data class Choices(val prompt: String, val items: List<Release>) : Selection
}

data class Release(
    val tracker: Tracker,
    val id: String,
    val title: String,
    val details: HttpUrl,
    val bytes: Long?,
    val seeds: Int?,
    val leeches: Int?,
    val date: String?,
    val magnet: String? = null,
    val download: HttpUrl? = null
) {
    val key get() = tracker to id
    val voices by lazy { Voice.detect(title) }
    val quality by lazy { ReleaseFilter.resolution(title) }
    val peers get() = if (seeds != null && leeches != null) seeds + leeches else null
}

data class Page(val items: List<Release>, val next: Int? = null)
data class SourceResult(val tracker: Tracker, val page: Page, val error: String? = null)
interface TrackerParser {
    val tracker: Tracker
    suspend fun search(query: String, cursor: Int = 0): Page
    suspend fun select(item: Release): Selection
}

class TrackerError(message: String) : IOException(message)

fun Exception.readable(): String = when (this) {
    is TrackerError -> message.orEmpty()
    is HttpFailure -> when (code) {
        401 -> "требуется вход"
        403 -> "доступ запрещён (403), проверьте зеркало и вход"
        429 -> "слишком много запросов, повторите позже"
        else -> "HTTP $code"
    }
    is SocketTimeoutException -> "время ожидания истекло"
    is UnknownHostException -> "не удалось определить адрес"
    is SSLException -> "ошибка TLS"
    is IOException -> "ошибка соединения или чтения ответа"
    else -> "не удалось обработать ответ"
}

class SearchEngine(parsers: List<TrackerParser>) {
    private val sources = parsers.associateBy { it.tracker }
    val initial = sources.keys.associateWith { 0 }

    suspend fun search(
        query: String,
        cursors: Map<Tracker, Int> = initial,
        onResult: (SourceResult) -> Unit = {}
    ): List<SourceResult> = supervisorScope {
        require(query.isNotBlank() && query.length <= 180)
        cursors.map { (id, cursor) ->
            async {
                val result = withContext(Dispatchers.IO) {
                    try {
                        val page = sources.getValue(id).search(query.trim(), cursor)
                        page.items.forEach { it.voices; it.quality }
                        SourceResult(id, page.copy(items = page.items.distinctBy { it.key }))
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        currentCoroutineContext().ensureActive()
                        SourceResult(id, Page(emptyList()), e.readable())
                    }
                }
                onResult(result)
                result
            }
        }.awaitAll()
    }

    suspend fun select(item: Release) = withContext(Dispatchers.IO) {
        sources.getValue(item.tracker).select(item)
    }
}

fun mirror(raw: String): HttpUrl? = raw.trim().toHttpUrlOrNull()?.takeIf {
    it.isHttps && it.port == 443 && it.username.isEmpty() && it.password.isEmpty() &&
        it.encodedPath == "/" && it.query == null && it.fragment == null
}

abstract class HtmlTracker(client: OkHttpClient, protected val root: HttpUrl) : TrackerParser {
    init { require(mirror(root.toString()) != null) }
    protected val http = client.newBuilder().followRedirects(false).build()
    protected fun local(url: HttpUrl) = url.isHttps && url.host == root.host && url.port == root.port &&
        url.username.isEmpty() && url.password.isEmpty()

    protected suspend fun fetch(url: HttpUrl): Document {
        require(local(url))
        var current = url
        repeat(4) {
            try {
                val doc = http.html(Request.Builder().url(current)
                    .header("Accept", "text/html,application/xhtml+xml").build())
                if (doc.title().contains("Just a moment", true) ||
                    doc.selectFirst("#challenge-form, #challenge-running") != null)
                    throw TrackerError("сайт запрашивает проверку браузера")
                return doc
            } catch (e: HttpFailure) {
                if (e.code !in setOf(301, 302, 303, 307, 308)) throw e
                val next = e.location?.let(current::resolve)?.takeIf(::local)
                    ?: throw TrackerError("сайт перенаправляет на другое зеркало")
                if (next.encodedPath.endsWith("/login.php")) throw TrackerError("войдите в настройках")
                current = next
            }
        }
        throw TrackerError("слишком много перенаправлений")
    }

    override suspend fun select(item: Release): Selection {
        require(item.tracker == tracker && local(item.details))
        item.magnet?.takeIf(::validMagnet)?.let { return Selection.Magnet(it) }
        item.download?.let { return torrent(it, item.details) }
        return Selection.Magnet(resolve(item))
    }

    protected open fun external(url: HttpUrl): Boolean = false

    protected fun allowed(url: HttpUrl) = local(url) || (url.isHttps && url.port == 443 &&
        url.username.isEmpty() && url.password.isEmpty() && external(url))

    protected fun transport(url: HttpUrl): OkHttpClient {
        if (!allowed(url)) throw TrackerError("запрещён домен загрузки ${url.host}. Проверьте зеркало и HTTPS")
        return if (local(url)) http else http.newBuilder().cookieJar(okhttp3.CookieJar.NO_COOKIES).build()
    }

    protected fun requireLogin(url: HttpUrl) {
        if (http.cookieJar.loadForRequest(url).isEmpty()) throw TrackerError("войдите в настройках ${tracker.label}")
    }

    protected suspend fun torrent(url: HttpUrl, page: HttpUrl): Selection.Torrent {
        var current = url
        repeat(4) {
            val client = transport(current)
            val request = Request.Builder().url(current).apply {
                if (local(current) && local(page)) header("Referer", page.toString())
            }.build()
            try {
                return client.readBody(request) { bytes, _, _ ->
                    if (!TorrentCheck.valid(bytes)) throw TrackerError("вместо .torrent получен другой ответ. Проверьте вход и лимит скачиваний")
                    Selection.Torrent(bytes)
                }
            } catch (e: HttpFailure) {
                if (e.code !in setOf(301, 302, 303, 307, 308)) throw e
                current = e.location?.let(current::resolve) ?: throw TrackerError("нет адреса загрузки")
                if (current.encodedPath.endsWith("/login.php")) throw TrackerError("требуется вход")
            }
        }
        throw TrackerError("слишком много перенаправлений")
    }

    suspend fun resolve(item: Release): String {
        require(item.tracker == tracker && local(item.details))
        item.magnet?.takeIf(::validMagnet)?.let { return it }
        return detailMagnet(fetch(item.details))
            ?: throw TrackerError("magnet не найден на странице раздачи")
    }

    protected open fun detailMagnet(doc: Document): String? = doc.magnet()
}

private val btih = Regex("(?i)urn:btih:([a-f0-9]{40}|[a-z2-7]{32})")
internal fun validMagnet(value: String): Boolean {
    if (value.length !in 40..16384 || !value.startsWith("magnet:?", true) ||
        value.any { it.isISOControl() }) return false
    return value.substring(8).split('&').any {
        it.startsWith("xt=", true) && runCatching {
            btih.matches(URLDecoder.decode(it.substring(3), "UTF-8"))
        }.getOrDefault(false)
    }
}

internal fun Element.magnet(selector: String = "a[href^=magnet:]") =
    select(selector).asSequence().map { it.attr("href").trim() }.firstOrNull(::validMagnet)

private val number = Regex("""\d[\d\s\u00a0]*""")
internal fun Element?.countValue(): Int? = this?.text()?.let {
    number.find(it)?.value?.filter(Char::isDigit)?.toIntOrNull()
}

private val units = Regex("""(\d+(?:[.,]\d+)?)\s*([kmgtкмгт]?)(?:i?b|и?б|байт(?:а|ов)?)\b""", RegexOption.IGNORE_CASE)
internal fun sizeBytes(text: String): Long? {
    val match = units.find(text.replace('\u00a0', ' ')) ?: return null
    val power = when (match.groupValues[2].lowercase()) {
        "k", "к" -> 1
        "m", "м" -> 2
        "g", "г" -> 3
        "t", "т" -> 4
        else -> 0
    }
    val amount = match.groupValues[1].replace(',', '.').toDoubleOrNull() ?: return null
    return (amount * (1L shl (power * 10))).toLong()
}