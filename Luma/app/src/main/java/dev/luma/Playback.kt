package dev.luma

import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.widget.*
import kotlinx.coroutines.*
import okhttp3.HttpUrl
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Locale

enum class Player(val label: String, val pkg: String) {
    ASK("Выбирать при запуске", ""),
    VIMU("ViMu", "net.gtvbox.videoplayer"),
    VLC("VLC", "org.videolan.vlc"),
    MX("MX Player", "com.mxtech.videoplayer.ad"),
    MX_PRO("MX Player Pro", "com.mxtech.videoplayer.pro"),
    KODI("Kodi", "org.xbmc.kodi")
}

internal fun Luma.preferred() = Player.entries.firstOrNull { it.name == prefs.getString("player", "") } ?: Player.ASK
internal fun Luma.serverUrl() = serverAddress(prefs.getString("server", DEFAULT_SERVER).orEmpty())
    ?: requireNotNull(serverAddress(DEFAULT_SERVER))

class PlaybackSettings : Screen() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        with(column(true)) {
            label("Воспроизведение", 24f)
            label("Адрес TorrServer MatriX")
            val address = control(EditText(context).apply {
                setSingleLine()
                setText(app.serverUrl().toString())
                selectAll()
            })
            label("127.0.0.1 — сервер на этом устройстве. В домашней сети укажите IP и порт сервера. Используйте только доверенный сервер: ему передаются данные раздачи.", 14f)
            val result = label("", 15f).apply { visibility = TextView.GONE; setTextColor(0xff8ee8d8.toInt()) }
            address.addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    result.visibility = TextView.GONE
                }
                override fun afterTextChanged(s: android.text.Editable?) = Unit
            })
            val check = button("Проверить подключение") {}
            check.setOnClickListener {
                val url = serverAddress(address.text.toString())
                if (url == null) {
                    message("Проверьте адрес. HTTP доступен только для локального IP")
                    return@setOnClickListener
                }
                check.isEnabled = false
                address.isEnabled = false
                result.visibility = TextView.VISIBLE
                result.text = "Подключение…"
                scope.launch {
                    try {
                        val version = withContext(Dispatchers.IO) { app.server(url).echo() }
                        result.text = getString(R.string.server_status, version)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        result.text = e.readable()
                    } finally {
                        address.isEnabled = true
                        check.isEnabled = true
                    }
                }
            }
            label("Внешний плеер")
            val player = control(Spinner(context).apply {
                adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, Player.entries.map { it.label })
                setSelection(app.preferred().ordinal)
            })
            label("Для запуска установите плеер с поддержкой HTTP-видео. Аппаратное декодирование включается в самом плеере.", 14f)
            button("Сохранить и вернуться") {
                val url = serverAddress(address.text.toString())
                if (url == null) {
                    message("Укажите HTTP с локальным IP или HTTPS без логина и пароля")
                } else {
                    app.prefs.edit().putString("server", url.toString())
                        .putString("player", Player.entries[player.selectedItemPosition].name).apply()
                    finish()
                }
            }.primary()
            button("Вернуть локальный адрес") {
                address.setText(DEFAULT_SERVER)
                result.visibility = TextView.GONE
            }
        }
    }
}

internal fun videoIntent(url: HttpUrl, name: String, pkg: String): Intent = Intent(Intent.ACTION_VIEW).apply {
    setDataAndType(Uri.parse(url.toString()), "video/*")
    putExtra(Intent.EXTRA_TITLE, name)
    putExtra("title", name)
    if (pkg.isNotBlank()) setPackage(pkg)
}

internal fun historyTitle(item: Release, query: String): Film {
    val hash = MessageDigest.getInstance("SHA-256").digest("${item.tracker.name}/${item.id}".toByteArray())
    val id = ByteBuffer.wrap(hash).long or Long.MIN_VALUE
    return Film(id, "release", query.ifBlank { item.title }.take(180), "", "", item.title.take(500),
        facts = item.tracker.label)
}

internal fun VideoFile.caption(): String {
    val sizeText = when {
        size < 0 -> ""
        size < 1073741824L -> String.format(Locale.getDefault(), "   ·   %.1f МиБ", size / 1048576.0)
        else -> String.format(Locale.getDefault(), "   ·   %.2f ГиБ", size / 1073741824.0)
    }
    val folder = path.removeSuffix(name).trimEnd('/', '\\')
    return name + sizeText + if (folder.isEmpty()) "" else "\n$folder"
}

class Playback(private val screen: Screen, private val listChanged: (Boolean) -> Unit = {}) {
    private data class Loaded(val api: TorrServer, val list: VideoList, val film: Film, var index: Int = -1)
    private var current: Loaded? = null
    fun reopen() {
        val loaded = current ?: return
        if (loaded.api.base != app.serverUrl()) {
            close()
            screen.message("Адрес сервера изменился. Выберите раздачу заново.")
            return
        }
        dialog?.dismiss()
        files(loaded)
    }

    private val app get() = screen.app
    private var job: Job? = null
    private var dialog: AlertDialog? = null

    fun close() {
        job?.cancel()
        current = null
        listChanged(false)
        dialog?.dismiss()
        dialog = null
    }

    fun begin(selection: Selection, title: String, film: Film) {
        close()
        val api = app.server(app.serverUrl())
        val progress = AlertDialog.Builder(screen).setTitle("TorrServer")
            .setMessage("Подключение…").setNegativeButton("Отмена") { _, _ -> job?.cancel() }
            .setOnCancelListener { job?.cancel() }.show()
        dialog = progress
        job = screen.scope.launch {
            try {
                val list = withContext(Dispatchers.IO) {
                    api.prepare(selection, title) { text ->
                        screen.runOnUiThread { if (progress.isShowing) progress.setMessage(text) }
                    }
                }
                ensureActive()
                progress.dismiss()
                val loaded = Loaded(api, list, film)
                current = loaded
                listChanged(true)
                files(loaded)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                progress.dismiss()
                dialog = AlertDialog.Builder(screen).setTitle("Не удалось открыть раздачу")
                    .setMessage(e.readable()).setNegativeButton("Закрыть", null)
                    .setNeutralButton("Настройки") { _, _ ->
                        screen.startActivity(Intent(screen, PlaybackSettings::class.java))
                    }.setPositiveButton("Повторить") { _, _ -> begin(selection, title, film) }.show()
            } finally {
                if (dialog === progress) progress.dismiss()
            }
        }
    }

    private fun files(loaded: Loaded) {
        val (api, list, film) = loaded
        val rows = list.videos.map { it.caption() }.toTypedArray()
        dialog = AlertDialog.Builder(screen).setTitle("Видеофайлы · ${rows.size}")
            .setSingleChoiceItems(rows, loaded.index) { popup, i ->
                popup.dismiss()
                loaded.index = i
                val file = list.videos[i]
                val url = api.stream(list.hash, file)
                val preferred = app.preferred()
                if (preferred == Player.ASK) picker(url, file, film)
                else launch(url, file, film, preferred.pkg, true)
            }.setNegativeButton("Закрыть", null).show()
        if (loaded.index >= 0) dialog?.listView?.setSelection(loaded.index)
    }

    private fun picker(url: HttpUrl, file: VideoFile, film: Film) {
        val manager = screen.packageManager
        val options = manager.queryIntentActivities(videoIntent(url, file.name, ""), PackageManager.MATCH_DEFAULT_ONLY)
            .filter { it.activityInfo.exported && it.activityInfo.packageName != screen.packageName }
            .distinctBy { it.activityInfo.packageName }
            .map { it.loadLabel(manager).toString() to it.activityInfo.packageName }.sortedBy { it.first }
        if (options.isEmpty()) {
            dialog = AlertDialog.Builder(screen).setTitle("Плеер не найден")
                .setMessage("Установите ViMu, VLC, MX Player, Kodi или другой плеер с поддержкой HTTP-видео.")
                .setPositiveButton("Закрыть", null).show()
            return
        }
        dialog = AlertDialog.Builder(screen).setTitle("Открыть в плеере")
            .setItems(options.map { it.first }.toTypedArray()) { _, i ->
                launch(url, file, film, options[i].second, false)
            }.setNegativeButton("Отмена", null).show()
    }

    internal fun launch(url: HttpUrl, file: VideoFile, film: Film, pkg: String, fallback: Boolean) {
        try {
            screen.startActivity(videoIntent(url, file.name, pkg))
        } catch (e: RuntimeException) {
            if (e !is ActivityNotFoundException && e !is SecurityException) throw e
            screen.message("Выбранный плеер не может открыть ссылку")
            if (fallback) picker(url, file, film)
            return
        }
        val application = app
        application.historyScope.launch {
            try {
                application.library.recordLaunch(film, file)
            } catch (e: android.database.SQLException) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(application, "Не удалось сохранить историю", Toast.LENGTH_LONG).show()
                }
            }
        }
    }
}