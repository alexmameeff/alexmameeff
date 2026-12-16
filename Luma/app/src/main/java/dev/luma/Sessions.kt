package dev.luma

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import okhttp3.*
import org.json.JSONArray
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class Sessions(context: Context) : CookieJar {
    @Volatile internal var revision: Long = 0
        private set
    private val file = AtomicFile(File(context.noBackupFilesDir, "sessions.bin"))
    private val key by lazy {
        val alias = "luma.sessions.v1"
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        store.getKey(alias, null) as? SecretKey ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes("GCM").setEncryptionPaddings("NoPadding").setKeySize(256).build())
            generateKey()
        }
    }
    private var cache: List<Cookie>? = null

    private fun read(): List<Cookie> = try {
        decrypt()
    } catch (e: Exception) {
        throw java.io.IOException("Невозможно прочитать сессии", e)
    }

    private fun decrypt(): List<Cookie> {
        cache?.let { return it }
        if (!file.baseFile.exists()) return emptyList()
        val bytes = file.readFully()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes, 0, 12))
        val rows = JSONArray(String(cipher.doFinal(bytes, 12, bytes.size - 12), Charsets.UTF_8))
        return List(rows.length()) { i ->
            val r = rows.getJSONArray(i)
            Cookie.Builder().name(r.getString(0)).value(r.getString(1))
                .hostOnlyDomain(r.getString(2)).path(r.getString(3))
                .expiresAt(r.getLong(4)).secure().httpOnly().build()
        }.also { cache = it }
    }

    private fun commit(items: List<Cookie>) {
        val live = items.filter { it.expiresAt > System.currentTimeMillis() }.takeLast(300)
        val rows = JSONArray()
        live.forEach {
            rows.put(JSONArray(listOf(it.name, it.value, it.domain, it.path, it.expiresAt)))
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val data = cipher.iv + cipher.doFinal(rows.toString().toByteArray())
        val stream = file.startWrite()
        try {
            stream.write(data)
            file.finishWrite(stream)
            cache = live
        } catch (e: Exception) {
            file.failWrite(stream)
            throw e
        }
    }

    @Synchronized override fun loadForRequest(url: HttpUrl): List<Cookie> =
        read().filter { it.matches(url) && it.expiresAt > System.currentTimeMillis() }
            .sortedByDescending { it.path.length }

    @Synchronized override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        if (!url.isHttps) return
        val next = mergeCookies(read(), url, cookies)
        try {
            commit(next)
        } catch (e: Exception) {
            throw java.io.IOException("Невозможно сохранить сессию", e)
        }
    }

    @Synchronized fun replace(url: HttpUrl, cookies: List<Cookie>) {
        require(url.isHttps && cookies.isNotEmpty() && cookies.all { it.matches(url) })
        commit(read().filterNot { it.domain == url.host } + cookies)
        revision++
    }

    @Synchronized internal fun exportCookies(): List<Cookie> =
        read().filter { it.expiresAt > System.currentTimeMillis() }

    @Synchronized internal fun importCookies(values: List<Cookie>) {
        if (values.isEmpty()) clear() else { commit(values); revision++ }
    }

    @Synchronized fun clear() {
        revision++
        file.delete()
        cache = emptyList()
    }
}

internal fun mergeCookies(current: List<Cookie>, url: HttpUrl, cookies: List<Cookie>): List<Cookie> {
    val next = current.toMutableList()
    for (c in cookies) {
        next.removeAll { it.domain == url.host && it.name == c.name && it.path == c.path }
        next.add(Cookie.Builder().name(c.name).value(c.value).path(c.path)
            .hostOnlyDomain(url.host).secure().httpOnly().expiresAt(
                if (c.persistent) c.expiresAt else deadline()).build())
    }
    val now = System.currentTimeMillis()
    return next.filter { it.expiresAt > now }
}

private fun deadline() = System.currentTimeMillis() + 7L * 86400000

fun sessionCookies(url: HttpUrl, header: String): List<Cookie> =
    header.split(';').mapNotNull { pair ->
        if ('=' !in pair) return@mapNotNull null
        runCatching {
            Cookie.Builder().name(pair.substringBefore('=').trim()).value(pair.substringAfter('=').trim())
                .hostOnlyDomain(url.host).path("/").secure().httpOnly().expiresAt(deadline()).build()
        }.getOrNull()
    }.distinctBy { it.name }
