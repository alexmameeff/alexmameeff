package dev.luma

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import okhttp3.HttpUrl
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class Library(context: Context) : SQLiteOpenHelper(context, "library.db", null, 1), JsonCache {
    init { setWriteAheadLoggingEnabled(true) }
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE cache (k TEXT PRIMARY KEY, body TEXT NOT NULL, ts INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE art (k TEXT PRIMARY KEY, body BLOB NOT NULL, ts INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE library (k TEXT PRIMARY KEY, body TEXT NOT NULL, liked INTEGER DEFAULT 0, watched INTEGER DEFAULT 0)")
    }
    override fun onUpgrade(db: SQLiteDatabase, from: Int, to: Int) = Unit

    override fun get(key: String) = readableDatabase.rawQuery("SELECT body,ts FROM cache WHERE k=?", arrayOf(key)).use {
        if (it.moveToFirst()) Cached(it.getString(0), it.getLong(1)) else null
    }
    override fun put(key: String, value: String) {
        if (value.toByteArray().size > 512 * 1024) return
        writableDatabase.execSQL("INSERT OR REPLACE INTO cache VALUES(?,?,?)", arrayOf(key, value, System.currentTimeMillis()))
        writableDatabase.execSQL("DELETE FROM cache WHERE k IN (SELECT k FROM cache ORDER BY ts DESC LIMIT -1 OFFSET 180)")
    }

    fun image(key: String): ByteArray? = readableDatabase.rawQuery(
        "SELECT body FROM art WHERE k=? AND ts>?", arrayOf(key, (System.currentTimeMillis() - 7L * 86400000).toString())
    ).use { if (it.moveToFirst()) it.getBlob(0) else null }

    fun storeImage(key: String, bytes: ByteArray) {
        if (bytes.size > 512 * 1024) return
        val db = writableDatabase
        db.insertWithOnConflict("art", null, ContentValues().apply {
            put("k", key); put("body", bytes); put("ts", System.currentTimeMillis())
        }, SQLiteDatabase.CONFLICT_REPLACE)
        db.execSQL("DELETE FROM art WHERE k IN (SELECT k FROM art ORDER BY ts DESC LIMIT -1 OFFSET 140)")
    }

    fun clearCache() {
        writableDatabase.delete("art", null, null)
        writableDatabase.delete("cache", null, null)
    }

    internal fun snapshot(): List<SavedFilm> =
        readableDatabase.rawQuery("SELECT body,liked,watched FROM library", null).use {
            buildList {
                while (it.moveToNext()) add(SavedFilm(Film.decode(it.getString(0)), it.getLong(1), it.getLong(2)))
            }
        }

    internal fun restore(entries: List<SavedFilm>, replaceSettings: () -> Unit) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("library", null, null)
            for (row in entries) db.execSQL("INSERT INTO library VALUES(?,?,?,?)",
                arrayOf(row.film.key, row.film.encode(), row.liked, row.watched))
            db.delete("cache", null, null)
            db.delete("art", null, null)
            replaceSettings()
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun field(shelf: Shelf) = when (shelf) {
        Shelf.LIKES -> "liked"
        Shelf.WATCHED -> "watched"
        else -> error("Неверная полка")
    }
    fun flags(film: Film): Pair<Boolean, Boolean> =
        readableDatabase.rawQuery("SELECT liked,watched FROM library WHERE k=?", arrayOf(film.key)).use {
            if (it.moveToFirst()) (it.getLong(0) > 0) to (it.getLong(1) > 0) else false to false
        }

    fun recordLaunch(film: Film, file: VideoFile) {
        val db = writableDatabase
        val body = film.copy(lastPlayed = file.path.takeLast(512)).encode()
        db.beginTransaction()
        try {
            db.execSQL("INSERT OR IGNORE INTO library(k,body) VALUES(?,?)", arrayOf(film.key, body))
            db.execSQL("UPDATE library SET watched=?,body=? WHERE k=?",
                arrayOf(System.currentTimeMillis(), body, film.key))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun lastPlayed(film: Film): String =
        readableDatabase.rawQuery("SELECT body FROM library WHERE k=? AND watched>0", arrayOf(film.key)).use {
            if (it.moveToFirst()) Film.decode(it.getString(0)).lastPlayed else ""
        }

    fun toggle(film: Film, shelf: Shelf): Pair<Boolean, Boolean> {
        val col = field(shelf)
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.execSQL("INSERT OR IGNORE INTO library(k,body) VALUES(?,?)", arrayOf(film.key, film.encode()))
            val snapshot = film.copy(lastPlayed = if (shelf == Shelf.LIKES) lastPlayed(film) else "")
            db.execSQL("UPDATE library SET body=?, $col=CASE WHEN $col>0 THEN 0 ELSE ? END WHERE k=?",
                arrayOf(snapshot.encode(), System.currentTimeMillis(), film.key))
            db.delete("library", "liked=0 AND watched=0", null)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return flags(film)
    }

    fun saved(shelf: Shelf, limit: Int = -1): List<Film> {
        val col = field(shelf)
        return readableDatabase.rawQuery("SELECT body FROM library WHERE $col>0 ORDER BY $col DESC LIMIT ?", arrayOf(limit.toString())).use {
            buildList { while (it.moveToNext()) add(Film.decode(it.getString(0))) }
        }
    }
}

object Credential {
    private val key by lazy {
        val alias = "luma.tmdb.v1"
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        store.getKey(alias, null) as? SecretKey ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes("GCM").setEncryptionPaddings("NoPadding").setKeySize(256).build())
            generateKey()
        }
    }
    fun encrypt(value: String, api: HttpUrl): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        cipher.updateAAD(api.toString().toByteArray())
        return Base64.encodeToString(cipher.iv + cipher.doFinal(value.toByteArray()), Base64.NO_WRAP)
    }
    fun decrypt(blob: String, api: HttpUrl): String {
        val bytes = Base64.decode(blob, Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes, 0, 12))
        cipher.updateAAD(api.toString().toByteArray())
        return String(cipher.doFinal(bytes, 12, bytes.size - 12), Charsets.UTF_8)
    }
}

val Luma.hasTmdb get() = !prefs.getString("credential", null).isNullOrBlank()
fun Luma.tmdb(): Tmdb {
    val api = requireNotNull(mirror(prefs.getString("api", API_BASE).orEmpty()))
    val blob = prefs.getString("credential", null) ?: throw TrackerError("Добавьте ключ TMDB в настройках")
    val token = runCatching { Credential.decrypt(blob, api) }.getOrElse {
        throw TrackerError("Не удалось открыть ключ TMDB. Введите его повторно")
    }
    return Tmdb(client, api, token, library)
}
