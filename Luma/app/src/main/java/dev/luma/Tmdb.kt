package dev.luma

import kotlinx.coroutines.CancellationException
import okhttp3.*
import org.json.JSONObject
import java.io.IOException
import java.util.Locale

const val API_BASE = "https://api.themoviedb.org/"
const val ART_BASE = "https://image.tmdb.org/"

enum class Shelf(val label: String, val path: String = "", val kind: String = "") {
    WEEK("В тренде", "trending/all/week"),
    MOVIES("Фильмы", "movie/popular", "movie"),
    SERIES("Сериалы", "tv/popular", "tv"),
    TOP("Лучшие фильмы", "movie/top_rated", "movie"),
    PICKS("Классика"),
    LIKES("Избранное"),
    WATCHED("История")
}

data class Film(
    val id: Long, val kind: String, val title: String, val original: String, val year: String,
    val synopsis: String, val poster: String = "", val rating: Double = 0.0, val facts: String = "", val lastPlayed: String = ""
) {
    val key get() = "$kind/$id"
    val subtitle get() = listOf(when (kind) { "tv" -> "Сериал"; "release" -> "Раздача"; else -> "Фильм" }, year,
        if (rating > 0) String.format(Locale.ROOT, "★ %.1f", rating) else "")
        .filter { it.isNotBlank() }.joinToString("   ·   ")

    fun encode(): String = JSONObject().put("id", id).put("media_type", kind).put("title", title)
        .put("original_title", original).put("release_date", year).put("overview", synopsis)
        .put("poster_path", poster).put("vote_average", rating).put("facts", facts).put("lastPlayed", lastPlayed).toString()

    companion object {
        fun decode(value: String) = checkNotNull(parse(JSONObject(value)))
        fun parse(o: JSONObject, fallback: String = ""): Film? {
            fun str(k: String) = if (o.isNull(k)) "" else o.optString(k).trim()
            val type = str("media_type").ifBlank { fallback }
            val id = o.optLong("id")
            val name = str("title").ifBlank { str("name") }
            if (id == 0L || name.isBlank() || (type !in setOf("movie", "tv") && !(id < 0 && type == "release"))) return null
            val original = str("original_title").ifBlank { str("original_name") }
            val year = str("release_date").ifBlank { str("first_air_date") }.take(4)
            val tags = o.optJSONArray("genres")
            val info = buildList {
                if (tags != null) for (i in 0 until tags.length()) {
                    tags.optJSONObject(i)?.optString("name")?.takeIf { it.isNotBlank() }?.let(::add)
                }
                if (o.optInt("runtime") > 0) add("${o.optInt("runtime")} мин")
                if (o.optInt("number_of_seasons") > 0) add("Сезонов: ${o.optInt("number_of_seasons")}")
            }.joinToString("  ·  ")
            return Film(id, type, name.take(300), original.take(300), year, str("overview").take(5000),
                str("poster_path"), o.optDouble("vote_average", 0.0).coerceIn(0.0, 10.0),
                str("facts").ifBlank { info }.take(500), str("lastPlayed").take(512))
        }
    }
}

data class Titles(val items: List<Film>, val next: Int? = null, val stale: Boolean = false)
data class Cached(val text: String, val time: Long)
interface JsonCache {
    fun get(key: String): Cached?
    fun put(key: String, value: String)
}

class Tmdb(client: OkHttpClient, private val api: HttpUrl, private val token: String, private val cache: JsonCache) {
    init {
        require(mirror(api.toString()) != null)
        require(token.isNotBlank())
    }
    private val http = client.newBuilder().cookieJar(CookieJar.NO_COOKIES).followRedirects(false).build()

    private suspend fun <T> load(url: HttpUrl, ttl: Long, parse: (JSONObject, Boolean) -> T): T {
        val key = url.toString()
        val stored = cache.get(key)
        if (stored != null && System.currentTimeMillis() - stored.time in 0 until ttl)
            return parse(JSONObject(stored.text), false)
        val request = Request.Builder().url(url).header("Accept", "application/json").apply {
            if (token.matches(Regex("[a-fA-F0-9]{32}"))) url(url.newBuilder().addQueryParameter("api_key", token).build())
            else header("Authorization", "Bearer $token")
        }.build()
        val text = try {
            http.readBody(request) { data, _, _ -> String(data, Charsets.UTF_8) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            if (e is HttpFailure && e.code in setOf(401, 403)) throw TrackerError("TMDB отклонил ключ или доступ с этого адреса")
            if (stored != null) return parse(JSONObject(stored.text), true)
            throw e
        }
        val json = JSONObject(text)
        if (!json.optBoolean("success", true)) throw TrackerError("Ошибка ответа TMDB")
        val result = parse(json, false)
        cache.put(key, text)
        return result
    }

    suspend fun page(shelf: Shelf, query: String, number: Int): Titles {
        require(number in 1..500 && (shelf.path.isNotEmpty() || query.isNotBlank()))
        val search = query.isNotBlank()
        val path = if (search) "search/multi" else shelf.path
        val url = api.newBuilder().addPathSegments("3/$path").addQueryParameter("language", "ru-RU")
            .addQueryParameter("page", number.toString()).apply {
                if (search) addQueryParameter("query", query.trim())
            }.build()
        return load(url, 6 * 3600000L) { data, stale ->
            val results = data.getJSONArray("results")
            val items = (0 until results.length()).mapNotNull {
                results.optJSONObject(it)?.let { row -> Film.parse(row, if (search) "" else shelf.kind) }
            }.filter { it.id > 0 }.distinctBy { it.key }
            val next = (number + 1).takeIf { it <= minOf(500, data.optInt("total_pages", 1)) }
            Titles(items, next, stale)
        }
    }

    suspend fun premieres(kind: String, today: java.time.LocalDate): Titles {
        require(kind == "movie" || kind == "tv")
        val field = if (kind == "movie") "primary_release_date" else "first_air_date"
        val url = api.newBuilder().addPathSegments("3/discover/$kind")
            .addQueryParameter("language", "ru-RU")
            .addQueryParameter("$field.gte", today.minusMonths(1).toString())
            .addQueryParameter("$field.lte", today.toString())
            .addQueryParameter("sort_by", "popularity.desc").build()
        return load(url, 6 * 3600000L) { data, stale ->
            val results = data.getJSONArray("results")
            val films = (0 until results.length()).mapNotNull {
                results.optJSONObject(it)?.let { row -> Film.parse(row, kind) }
            }.filter { it.id > 0 && it.kind == kind }.distinctBy { it.key }
            Titles(films, stale = stale)
        }
    }

    suspend fun detail(film: Film): Film {
        require(film.id > 0 && film.kind in setOf("movie", "tv"))
        val url = api.newBuilder().addPathSegments("3/${film.key}").addQueryParameter("language", "ru-RU").build()
        return load(url, 24 * 3600000L) { data, _ ->
            requireNotNull(Film.parse(data, film.kind)?.takeIf { it.key == film.key })
        }
    }
}

val classics = listOf(
    Film(-1, "movie", "Метрополис", "Metropolis", "1927", "В городе будущего сын промышленника спускается в подземный мир рабочих и узнаёт, какой ценой живут верхние этажи города."),
    Film(-2, "movie", "Путешествие на Луну", "Le Voyage dans la Lune", "1902", "Группа астрономов отправляется на Луну в капсуле. Короткая фантастическая экспедиция Жоржа Мельеса."),
    Film(-3, "movie", "Генерал", "The General", "1926", "Машинист Джонни Грей отправляется в погоню за похитителями любимого паровоза. Заодно ему предстоит спасти свою невесту."),
    Film(-4, "movie", "Носферату", "Nosferatu", "1922", "Агент по недвижимости заключает сделку с загадочным графом. Вслед за гостем из Трансильвании на приморский город надвигается беда."),
    Film(-5, "movie", "Шерлок-младший", "Sherlock Jr.", "1924", "Киномеханик мечтает стать сыщиком. Однажды во сне он оказывается по ту сторону экрана и берётся за расследование."),
    Film(-6, "movie", "Золотая лихорадка", "The Gold Rush", "1925", "Одинокий искатель золота в горах Аляски борется с холодом, голодом и собственной застенчивостью.")
)
