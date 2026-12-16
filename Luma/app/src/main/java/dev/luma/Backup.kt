package dev.luma

import okhttp3.Cookie
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

internal data class SavedFilm(val film: Film, val liked: Long, val watched: Long)

internal class BackupData(
    val settings: JSONObject,
    val token: String,
    val cookies: List<Cookie>,
    val library: List<SavedFilm>
) {
    val api get() = requireNotNull(mirror(settings.optString("api", API_BASE)))
    fun encode(): JSONObject {
        val sessions = JSONArray()
        for (c in cookies) sessions.put(JSONArray(listOf(c.name, c.value, c.domain, c.path, c.expiresAt)))
        val entries = JSONArray()
        for (row in library) entries.put(JSONArray(listOf(row.film.encode(), row.liked, row.watched)))
        return JSONObject().put("settings", settings).put("tmdb", token).put("cookies", sessions).put("library", entries)
    }

    companion object {
        private val bools = Tracker.entries.map { it.key + "On" }.toSet() + "legacy"
        private val strings = setOf("api", "art", "server", "player", "host", "portText", "lostCdn", "login", "check") +
            Tracker.entries.flatMap { listOf(it.key + "Root", it.key + "login", it.key + "check") }

        fun validate(p: JSONObject) {
            for (key in p.keys()) {
                val value = p.get(key)
                when (key) {
                    in bools -> require(value is Boolean)
                    in strings -> require(value is String && value.length <= 2048 && value.none(Char::isISOControl))
                    "mode", "proxy", "dns" -> require(value is Int && value in 0..2)
                    "port" -> require(value is Int && value in 0..65535)
                    else -> throw IllegalArgumentException("Неизвестное поле")
                }
            }
            require(mirror(p.optString("api", API_BASE)) != null && mirror(p.optString("art", ART_BASE)) != null)
            require(serverAddress(p.optString("server", DEFAULT_SERVER)) != null)
            require(Player.entries.any { it.name == p.optString("player", Player.ASK.name) })
            val extra = p.optString("lostCdn")
            require(extra.isBlank() || mirror(extra) != null)
            if (p.optInt("proxy") != 0) {
                val host = p.optString("host")
                require(host.isNotBlank() && host.none { it.isWhitespace() || it in "/@" } &&
                    p.optInt("port") in 1..65535)
            }
            val seen = mutableSetOf<String>()
            for (t in Tracker.entries) {
                val base = requireNotNull(mirror(p.optString(t.key + "Root", t.base)))
                require(seen.add(base.host))
                for (key in listOf(t.key + "login", t.key + "check")) {
                    if (!p.has(key)) continue
                    val path = p.getString(key)
                    val url = requireNotNull(base.resolve(path))
                    require(path.startsWith("/") && url.isHttps && url.host == base.host && url.port == 443 &&
                        url.username.isEmpty() && url.password.isEmpty())
                }
            }
        }

        fun decode(data: JSONObject, now: Long = System.currentTimeMillis()): BackupData {
            val p = data.getJSONObject("settings")
            validate(p)
            val token = data.getString("tmdb")
            require(token.length <= 8192 && token.all { it.code in 33..126 })
            val rows = data.getJSONArray("cookies")
            require(rows.length() <= 300)
            val cookies = (0 until rows.length()).mapNotNull { i ->
                val r = rows.getJSONArray(i)
                val expiry = r.getLong(4)
                if (expiry <= now) return@mapNotNull null
                val name = r.getString(0)
                val value = r.getString(1)
                require(name.isNotEmpty() && name.none { it <= ' ' || it in ";=," })
                require(value.none { it.isISOControl() || it == ';' })
                Cookie.Builder().name(name).value(value).hostOnlyDomain(r.getString(2))
                    .path(r.getString(3)).secure().httpOnly().expiresAt(expiry).build()
            }
            val entries = data.getJSONArray("library")
            require(entries.length() <= 10000)
            val keys = mutableSetOf<String>()
            val library = List(entries.length()) { i ->
                val r = entries.getJSONArray(i)
                val film = Film.decode(r.getString(0))
                val liked = r.getLong(1)
                val watched = r.getLong(2)
                require(liked >= 0 && watched >= 0 && (liked > 0 || watched > 0))
                require(film.id != Long.MIN_VALUE && film.poster.length <= 300 && keys.add(film.key))
                SavedFilm(film, liked, watched)
            }
            return BackupData(p, token, cookies, library)
        }
    }
}

internal object PortableBackup {
    const val LIMIT = 8 * 1024 * 1024
    private const val ROUNDS = 600000
    private const val TYPE = "Luma/1/PBKDF2-SHA256/AES-256-GCM"
    private val random = SecureRandom()

    fun read(input: InputStream): ByteArray {
        val buffer = ByteArray(16384)
        val out = ByteArrayOutputStream()
        while (true) {
            val size = input.read(buffer)
            if (size < 0) break
            if (out.size() + size > LIMIT) throw TrackerError("Размер файла превышает 8 МиБ")
            out.write(buffer, 0, size)
        }
        return out.toByteArray()
    }

    private fun cipher(mode: Int, password: CharArray, salt: ByteArray, iv: ByteArray): Cipher {
        require(password.size in 12..256 && salt.size == 16 && iv.size == 12)
        val spec = PBEKeySpec(password, salt, ROUNDS, 256)
        val key = try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
        return try {
            Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
                updateAAD("$TYPE/$ROUNDS".toByteArray())
            }
        } finally {
            key.fill(0)
        }
    }

    fun seal(data: BackupData, password: CharArray): ByteArray {
        val salt = ByteArray(16).also(random::nextBytes)
        val iv = ByteArray(12).also(random::nextBytes)
        val plain = data.encode().toString().toByteArray()
        val encrypted = try {
            if (plain.size > 6 * 1024 * 1024) throw TrackerError("Слишком большой объём данных для копии")
            cipher(Cipher.ENCRYPT_MODE, password, salt, iv).doFinal(plain)
        } finally {
            plain.fill(0)
        }
        val b64 = Base64.getEncoder()
        val envelope = JSONObject().put("format", TYPE).put("rounds", ROUNDS)
            .put("salt", b64.encodeToString(salt)).put("iv", b64.encodeToString(iv))
            .put("data", b64.encodeToString(encrypted)).toString().toByteArray()
        if (envelope.size > LIMIT) throw TrackerError("Размер копии превышает 8 МиБ")
        return envelope
    }

    fun open(bytes: ByteArray, password: CharArray): BackupData {
        require(bytes.size in 1..LIMIT)
        val raw = String(bytes, Charsets.UTF_8)
        require(raw.count { it == '{' || it == '[' } == 1)
        val envelope = JSONObject(raw)
        require(envelope.length() == 5 && envelope.getString("format") == TYPE && envelope.getInt("rounds") == ROUNDS)
        val b64 = Base64.getDecoder()
        val salt = b64.decode(envelope.getString("salt"))
        val iv = b64.decode(envelope.getString("iv"))
        val data = b64.decode(envelope.getString("data"))
        val plain = cipher(Cipher.DECRYPT_MODE, password, salt, iv).doFinal(data)
        return try { BackupData.decode(JSONObject(String(plain, Charsets.UTF_8))) } finally { plain.fill(0) }
    }
}