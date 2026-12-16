package dev.luma

import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.Proxy
import java.util.concurrent.TimeUnit

const val DEFAULT_SERVER = "http://127.0.0.1:8090/"

fun serverAddress(value: String): HttpUrl? {
    val url = value.trim().toHttpUrlOrNull() ?: return null
    if (url.username.isNotEmpty() || url.password.isNotEmpty() || url.query != null || url.fragment != null)
        return null
    if (!url.isHttps && url.host !in setOf("localhost", "::1", "127.0.0.1")) {
        val ip = url.host.split('.').map { it.toIntOrNull() ?: return null }
        if (ip.size != 4 || ip.any { it !in 0..255 } || ip.joinToString(".") != url.host) return null
        if (!(ip[0] == 10 || ip[0] == 192 && ip[1] == 168 || ip[0] == 172 && ip[1] in 16..31)) return null
    }
    return if (url.encodedPath.endsWith('/')) url else url.newBuilder().addPathSegment("").build()
}

data class VideoFile(val id: Int, val path: String, val size: Long) {
    val name get() = path.substringAfterLast('/').substringAfterLast('\\')
}

data class VideoList(val hash: String, val videos: List<VideoFile>)

class TorrServer(client: OkHttpClient, val base: HttpUrl, private val waitMs: Long = 60000L) {
    init { require(serverAddress(base.toString()) == base) }
    private val http = client.newBuilder().cookieJar(CookieJar.NO_COOKIES)
        .proxy(Proxy.NO_PROXY).dns(Dns.SYSTEM).followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(16, TimeUnit.SECONDS).callTimeout(20, TimeUnit.SECONDS).build()

    private fun endpoint(path: String) = requireNotNull(base.resolve(path))

    private suspend fun request(path: String, body: RequestBody? = null): String {
        val req = Request.Builder().url(endpoint(path)).apply { if (body != null) post(body) }.build()
        try {
            return http.readBody(req) { bytes, _, _ -> String(bytes, Charsets.UTF_8).trim() }
        } catch (e: IOException) {
            currentCoroutineContext().ensureActive()
            val msg = when (e) {
                is HttpFailure -> when (e.code) {
                    401, 403 -> "TorrServer требует авторизацию или отклонил доступ"
                    in 300..399 -> "Укажите конечный адрес TorrServer без перенаправления"
                    else -> "TorrServer вернул HTTP ${e.code}"
                }
                is java.net.SocketTimeoutException -> "TorrServer не ответил вовремя"
                is javax.net.ssl.SSLException -> "Не удалось проверить сертификат TorrServer"
                is TrackerError -> e.message.orEmpty()
                else -> "Нет связи с TorrServer. Проверьте запуск сервера и адрес ${base.host}:${base.port}"
            }
            throw TrackerError(msg)
        }
    }

    suspend fun echo(): String {
        val version = request("echo")
        if (!version.matches(Regex("""(?i)(TorrServer\s+)?(MatriX|TorrServer)[\w. +()-]{0,80}""")))
            throw TrackerError("По этому адресу не найден TorrServer MatriX")
        return version
    }

    private suspend fun action(data: JSONObject): JSONObject {
        val bytes = data.toString().toRequestBody("application/json; charset=utf-8".toMediaType())
        return status(request("torrents", bytes))
    }

    private fun status(text: String): JSONObject {
        val result = runCatching {
            if (text.startsWith("[")) JSONArray(text).getJSONObject(0) else JSONObject(text)
        }.getOrNull() ?: throw TrackerError("TorrServer не вернул сведения о раздаче")
        if (result.optString("error").isNotBlank() && !result.isNull("error"))
            throw TrackerError("TorrServer отклонил раздачу")
        return result
    }

    suspend fun prepare(selection: Selection, title: String, progress: (String) -> Unit = {}): VideoList {
        val safeTitle = title.take(250)
        progress("Передача раздачи в TorrServer")
        var state = when (selection) {
            is Selection.Magnet -> {
                if (!validMagnet(selection.link)) throw TrackerError("Некорректная magnet-ссылка")
                action(JSONObject().put("action", "add").put("link", selection.link)
                    .put("title", safeTitle).put("save_to_db", false))
            }
            is Selection.Torrent -> {
                if (!TorrentCheck.valid(selection.bytes)) throw TrackerError("Неверный формат .torrent")
                val form = MultipartBody.Builder().setType(MultipartBody.FORM)
                    .addFormDataPart("title", safeTitle)
                    .addFormDataPart("file", "luma.torrent",
                        selection.bytes.toRequestBody("application/x-bittorrent".toMediaType())).build()
                status(request("torrent/upload", form))
            }
            is Selection.Choices -> throw TrackerError("Сначала выберите качество")
        }
        val hash = state.optString("hash").lowercase()
        if (!hash.matches(hashFormat)) throw TrackerError("TorrServer не вернул хеш раздачи")
        return withTimeoutOrNull(waitMs) {
            var pause = 450L
            while (state.optJSONArray("file_stats").let { it == null || it.length() == 0 }) {
                progress("Ожидание списка файлов · пиров ${state.optInt("active_peers")}")
                delay(pause)
                pause = (pause + 300L).coerceAtMost(2000L)
                state = action(JSONObject().put("action", "get").put("hash", hash))
                if (!state.optString("hash", hash).equals(hash, true))
                    throw TrackerError("TorrServer вернул другую раздачу")
            }
            val files = state.getJSONArray("file_stats")
            val videos = (0 until files.length()).mapNotNull { i ->
                val row = files.optJSONObject(i) ?: return@mapNotNull null
                val id = row.optInt("id", -1)
                val path = row.optString("path").trim()
                val length = row.optLong("length", -1)
                if (id <= 0 || length == 0L || path.substringAfterLast('.', "").lowercase() !in formats)
                    return@mapNotNull null
                VideoFile(id, path, length)
            }.distinctBy { it.id }.sortedBy { file ->
                digits.replace(file.path.lowercase()) { it.value.padStart(12, '0') }
            }
            if (videos.isEmpty()) throw TrackerError("В раздаче нет поддерживаемых видеофайлов")
            VideoList(hash, videos)
        } ?: throw TrackerError("Список файлов не получен вовремя. Проверьте доступность пиров")
    }

    fun stream(hash: String, video: VideoFile): HttpUrl {
        require(hash.matches(hashFormat) && video.id > 0)
        return base.newBuilder().addPathSegment("stream").addPathSegment(video.name)
            .addQueryParameter("link", hash).addQueryParameter("index", video.id.toString())
            .addQueryParameter("play", null).build()
    }

    private companion object {
        val hashFormat = Regex("(?i)[a-f0-9]{40}")
        val formats = setOf("mp4", "mkv", "avi", "mov", "webm", "m4v", "ts", "mts", "m2ts", "mpg", "mpeg",
            "wmv", "flv", "vob", "ogm", "ogv", "3gp", "asf", "divx", "f4v", "m2v", "mxf")
        val digits = Regex("""\d+""")
    }
}