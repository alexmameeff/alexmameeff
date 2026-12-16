package dev.luma

import android.app.Application
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.dnsoverhttps.DnsOverHttps
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class Luma : Application() {
    val historyScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    fun server(url: HttpUrl) = TorrServer(base, url)
    val prefs by lazy { getSharedPreferences("network", MODE_PRIVATE) }
    val library by lazy { Library(this) }
    val posters by lazy { Posters(this) }
    val sessions by lazy { Sessions(this) }
    private val base by lazy {
        OkHttpClient.Builder().proxy(Proxy.NO_PROXY).connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS).callTimeout(25, TimeUnit.SECONDS).build()
    }
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= 20) posters.clear()
    }

    @Volatile private var active: OkHttpClient? = null
    val client: OkHttpClient get() = active ?: synchronized(this) {
        active ?: configure(prefs.getInt("dns", 0), prefs.getInt("proxy", 0),
            prefs.getString("host", "").orEmpty(), prefs.getInt("port", 1080))
    }

    @Synchronized fun configure(dns: Int, mode: Int, host: String, port: Int): OkHttpClient {
        val builder = base.newBuilder().cookieJar(sessions).followSslRedirects(false)
            .addInterceptor { chain ->
                if (!chain.request().url.isHttps) throw IOException("Требуется HTTPS")
                chain.proceed(chain.request())
            }
        if (mode != 0) {
            require(host.isNotBlank() && port in 1..65535)
            val type = if (mode == 1) Proxy.Type.SOCKS else Proxy.Type.HTTP
            builder.proxy(Proxy(type, InetSocketAddress.createUnresolved(host, port)))
        } else if (dns != 2) {
            val cloud = dns == 0
            val endpoint = if (cloud) "https://cloudflare-dns.com/dns-query" else "https://dns.google/dns-query"
            val ips = if (cloud) listOf("1.1.1.1", "1.0.0.1") else listOf("8.8.8.8", "8.8.4.4")
            builder.dns(DnsOverHttps.Builder().client(base).url(endpoint.toHttpUrl())
                .bootstrapDnsHosts(ips.map { InetAddress.getByName(it) }).build())
        }
        return builder.build().also { active = it }
    }
}

fun decodeHtml(bytes: ByteArray, declared: String? = null): String {
    val meta = Regex("""<meta\b[^>]*charset\s*=\s*["']?([\w-]+)""", RegexOption.IGNORE_CASE)
        .find(String(bytes, 0, minOf(bytes.size, 8192), Charsets.ISO_8859_1))?.groupValues?.get(1)
    val cp = Charset.forName("windows-1251")
    if (bytes.size >= 3 && bytes[0] == 0xef.toByte() && bytes[1] == 0xbb.toByte() && bytes[2] == 0xbf.toByte())
        return String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
    return when ((declared ?: meta)?.lowercase()) {
        "windows-1251", "cp1251", "win-1251" -> String(bytes, cp)
        "utf-8", "utf8" -> String(bytes, Charsets.UTF_8)
        else -> runCatching { Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString() }
            .getOrElse { String(bytes, cp) }
    }
}

class HttpFailure(val code: Int, val location: String?) : IOException("HTTP $code")

suspend fun OkHttpClient.html(request: Request): Document = readBody(request) { bytes, encoding, url ->
    Jsoup.parse(decodeHtml(bytes, encoding), url.toString())
}

internal suspend fun <T> OkHttpClient.readBody(
    request: Request, parse: (ByteArray, String?, HttpUrl) -> T
): T = suspendCancellableCoroutine { cont ->
    val call = newCall(request)
    cont.invokeOnCancellation { call.cancel() }
    call.enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) = cont.resumeWithException(e)
        override fun onResponse(call: Call, response: Response) {
            try {
                val doc = response.use {
                    if (!it.isSuccessful) throw HttpFailure(it.code, it.header("Location"))
                    val body = it.body ?: throw IOException("Нет данных")
                    val source = body.source()
                    if (source.request(4L * 1024 * 1024 + 1)) throw TrackerError("Ответ больше 4 МиБ")
                    parse(source.readByteArray(), body.contentType()?.charset()?.name(), it.request.url)
                }
                cont.resume(doc)
            } catch (e: Exception) {
                cont.resumeWithException(e)
            }
        }
    })
}
fun Document.signedIn(tracker: Tracker? = null): Boolean =
    (tracker == Tracker.RUTRACKER && !getElementById("logged-in-username")?.text().isNullOrBlank()) ||
    select("a[href*=logout], form[action*=logout], a[href*=signout], [onclick*=logout], a[href*=loginout], #logout, .logout").isNotEmpty()
