package dev.luma

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.InputFilter
import android.text.TextUtils
import android.view.*
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.*
import kotlinx.coroutines.*
import java.util.Locale

class SearchActivity : Screen() {
    private lateinit var input: EditText
    private lateinit var status: TextView
    private lateinit var list: ListView
    private lateinit var more: Button
    private val all = mutableListOf<Release>()
    private var filters = ReleaseFilter()
    private lateinit var filterButton: Button
    private val rows = mutableListOf<Release>()
    private val adapter = Results()
    private var engine: SearchEngine? = null
    private var cursors = emptyMap<Tracker, Int>()
    private var direct = false
    private var query = ""
    private var searchJob: Job? = null
    private var detailJob: Job? = null
    private var dialog: AlertDialog? = null
    private var summary = ""
    private lateinit var filesButton: Button
    private val playback by lazy {
        Playback(this) { visible -> filesButton.visibility = if (visible) View.VISIBLE else View.GONE }
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        pendingFile = lastNonConfigurationInstance as? ByteArray
        filters = ReleaseFilter.read(state?.getBundle("filters") ?: intent.getBundleExtra("filters"))
        val term = intent.getStringExtra("term").orEmpty().take(180)
        with(column(false)) {
            val bar = LinearLayout(context)
            addView(bar, LinearLayout.LayoutParams(-1, -2))
            with(bar) {
                input = control(EditText(context).apply {
                    hint = "Название"
                    setSingleLine()
                    filters = arrayOf(InputFilter.LengthFilter(180))
                    imeOptions = EditorInfo.IME_ACTION_SEARCH
                    setText(state?.getString("input") ?: term)
                    setOnEditorActionListener { _, action, event ->
                        if (action == EditorInfo.IME_ACTION_SEARCH ||
                            (event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_UP)) {
                            begin()
                            true
                        } else false
                    }
                })
                input.layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                fun compact(button: Button) {
                    button.minimumWidth = 0
                    button.minWidth = 0
                    button.textSize = 15f
                    button.layoutParams = LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(6) }
                }
                compact(button("Найти") { begin() })
                compact(button("⚙") {
                    reset()
                    startActivity(Intent(context, MainActivity::class.java))
                }.apply { contentDescription = "Настройки сети и источников" })
            }
            val toolbar = LinearLayout(context)
            addView(toolbar, LinearLayout.LayoutParams(-1, -2))
            with(toolbar) {
                filterButton = button("Фильтры") { editFilters() }
                filterButton.layoutParams = LinearLayout.LayoutParams(-2, dp(48)).apply { marginEnd = dp(8) }
                filesButton = button("Файлы") { playback.reopen() }
                filesButton.layoutParams = LinearLayout.LayoutParams(-2, dp(48)).apply { marginEnd = dp(8) }
                filesButton.visibility = View.GONE
                status = label("", 14f).apply {
                    setTextColor(0xff9be5dd.toInt())
                    maxLines = 3
                    ellipsize = TextUtils.TruncateAt.END
                    setOnClickListener {
                        AlertDialog.Builder(context).setMessage(text).setPositiveButton("Закрыть", null).show()
                    }
                }
            }
            list = ListView(context).apply {
                adapter = this@SearchActivity.adapter
                dividerHeight = dp(3)
                selector = GradientDrawable().apply {
                    setColor(0xff20495a.toInt())
                    cornerRadius = dp(9).toFloat()
                    setStroke(dp(3), 0xff63ffe2.toInt())
                }
                setOnItemClickListener { _, _, index, _ -> choose(rows[index]) }
            }
            addView(list, LinearLayout.LayoutParams(-1, 0, 1f))
            more = button("Показать ещё") { load(false) }.apply { visibility = View.GONE }
        }
        val topic = intent.getStringExtra("topic")?.takeIf { it.matches(Regex("[1-9]\\d{0,11}")) }
        if (topic != null && (state == null || state.getBoolean("direct"))) {
            val root = mirror(app.prefs.getString("rtRoot", Tracker.RUTRACKER.base).orEmpty()) ?: return
            val item = Release(Tracker.RUTRACKER, topic, intent.getStringExtra("releaseTitle") ?: term,
                requireNotNull(root.resolve("forum/viewtopic.php?t=$topic")), null, null, null, null)
            query = term
            direct = true
            engine = SearchEngine(listOf(RuTrackerParser(app.client, root)))
            summary = "RuTracker · выбранная раздача"
            status.text = summary
            all.add(item)
            refreshRows()
            if (state == null) choose(item)
        } else {
            (state?.getString("query") ?: term).takeIf { it.isNotBlank() }?.let { begin(it) }
        }
    }

    override fun onSaveInstanceState(out: Bundle) {
        out.putBoolean("direct", direct)
        out.putBundle("filters", filters.save())
        out.putString("input", input.text.toString())
        out.putString("query", query)
        super.onSaveInstanceState(out)
    }

    override fun onResume() {
        super.onResume()
        if (engine == null) {
            val names = enabled().map { it.label }
            status.text = if (names.isEmpty()) "Включите источники в настройках ⚙"
                else "Luma   /   " + names.joinToString("  ·  ")
        }
    }

    private fun enabled() = Tracker.entries.filter {
        app.prefs.getBoolean(it.key + "On", it == Tracker.RUTOR)
    }

    private fun reset() {
        playback.close()
        searchJob?.cancel()
        detailJob?.cancel()
        dialog?.dismiss()
        engine = null
        direct = false
        query = ""
        all.clear()
        refreshRows()
        more.visibility = View.GONE
    }

    private fun begin(value: String = input.text.toString()) {
        val term = value.trim()
        if (term.isEmpty() || term == "." || term == "..") return message("Введите название")
        reset()
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(input.windowToken, 0)
        val p = app.prefs
        val sources = enabled().mapNotNull { t ->
            val root = mirror(p.getString(t.key + "Root", t.base).orEmpty()) ?: return@mapNotNull null
            when (t) {
                Tracker.RUTOR -> RutorParser(app.client, root)
                Tracker.RUTRACKER -> RuTrackerParser(app.client, root, p.getBoolean("legacy", false))
                Tracker.NNM -> NnmClubParser(app.client, root)
                Tracker.PORNOLAB -> PornoLabParser(app.client, root)
                Tracker.KINOZAL -> KinozalParser(app.client, root)
                Tracker.LOSTFILM -> LostFilmParser(app.client, root, mirror(p.getString("lostCdn", "").orEmpty())?.host)
            }
        }
        if (sources.isEmpty()) {
            status.text = "Включите источники в настройках ⚙"
            return
        }
        query = term
        val selected = SearchEngine(sources)
        engine = selected
        cursors = selected.initial
        load(true)
    }

    private fun load(first: Boolean) {
        val selected = engine ?: return
        if (cursors.isEmpty() || searchJob?.isActive == true) return
        detailJob?.cancel()
        more.isEnabled = false
        status.text = getString(R.string.search_progress, cursors.keys.joinToString("  +  ") { it.label })
        searchJob = scope.launch {
            val keys = all.mapTo(hashSetOf()) { it.key }
            val pending = cursors.keys.toMutableSet()
            val reports = mutableListOf<String>()
            var focusFirst = true
            val results = selected.search(query, cursors) { result ->
                pending.remove(result.tracker)
                val previous = rows.size
                val anchor = rows.getOrNull(list.selectedItemPosition)?.key
                val added = result.page.items.filter { keys.add(it.key) }
                all.addAll(added)
                refreshRows()
                reports.add(result.tracker.label + " " + (result.error ?: "+${added.size}"))
                summary = "Всего ${all.size}  ·  " + reports.joinToString("  ·  ")
                if (pending.isNotEmpty()) summary += "  ·  Ожидание " + pending.joinToString { it.label }
                if (detailJob?.isActive != true) status.text = summary
                if (rows.size > previous) {
                    if (focusFirst) {
                        val target = if (first) 0 else rows.indexOfFirst { it in added }.coerceAtLeast(0)
                        list.setSelection(target)
                        if (tv || !list.isInTouchMode) list.requestFocus()
                        focusFirst = false
                    } else if (anchor != null && list.hasFocus()) {
                        val position = rows.indexOfFirst { it.key == anchor }
                        if (position >= 0) list.setSelection(position)
                    }
                }
            }
            cursors = results.mapNotNull { r -> r.page.next?.let { r.tracker to it } }.toMap()
            if (all.isNotEmpty() && rows.isEmpty() && filters != ReleaseFilter()) message("Нет совпадений. Откройте фильтры для сброса.")
            more.isEnabled = true
            more.visibility = if (cursors.isEmpty()) View.GONE else View.VISIBLE
        }
    }

    private fun refreshRows() {
        rows.clear()
        all.filterTo(rows, filters::accepts)
        rows.sortWith(filters.order.ordering)
        filterButton.text = if (filters == ReleaseFilter()) "Фильтры" else "Фильтры ${rows.size}/${all.size}"
        adapter.notifyDataSetChanged()
    }

    private fun editFilters() {
        dialog = filterDialog(filters) { selected ->
            filters = selected
            refreshRows()
            if (rows.isEmpty() && all.isNotEmpty()) message("Нет совпадений. Измените фильтры или загрузите ещё.")
            if (rows.isNotEmpty()) list.setSelection(0)
        }
    }

    private fun choose(item: Release) {
        if (item.download == null || item.magnet != null) return open(item)
        dialog = AlertDialog.Builder(this).setTitle(item.title)
            .setMessage("Запросить .torrent с ${item.download.host}? Трекер может учитывать скачивание в лимите аккаунта.")
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Получить") { _, _ -> open(item) }.show()
    }

    private fun open(item: Release) {
        val selected = engine ?: return
        dialog?.dismiss()
        detailJob?.cancel()
        status.text = getString(R.string.magnet_progress, item.tracker.label)
        detailJob = scope.launch {
            try {
                val selection = selected.select(item)
                ensureActive()
                status.text = summary
                val builder = AlertDialog.Builder(this@SearchActivity).setNegativeButton("Закрыть", null)
                if (selection !is Selection.Choices) {
                    builder.setPositiveButton("Смотреть") { _, _ ->
                        val film = if (query == intent.getStringExtra("term"))
                            intent.getStringExtra("film")?.let(Film::decode) else null
                        playback.begin(selection, item.title, film ?: historyTitle(item, query))
                    }
                }
                dialog = when (selection) {
                    is Selection.Magnet -> builder.setTitle(item.title)
                        .setMessage("${item.tracker.label}  ·  ${item.stats()}\n\nСмотреть через ${app.serverUrl().host}:${app.serverUrl().port}. Ссылка может содержать ключ аккаунта.")
                        .setNeutralButton("Копировать magnet") { _, _ ->
                            val clip = ClipData.newPlainText("Magnet", selection.link)
                            clip.description.extras = android.os.PersistableBundle().apply {
                                putBoolean("android.content.extra.IS_SENSITIVE", true)
                            }
                            getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
                            if (android.os.Build.VERSION.SDK_INT < 33) message("Magnet скопирован")
                        }.show()
                    is Selection.Choices -> builder.setTitle(selection.prompt)
                        .setItems(selection.items.map { it.title }.toTypedArray()) { _, index ->
                            choose(selection.items[index])
                        }.show()
                    is Selection.Torrent -> builder.setTitle(item.title)
                        .setMessage("Получен .torrent · ${selection.bytes.size} Б. Смотреть через ${app.serverUrl().host}:${app.serverUrl().port}. Файл может содержать ключ аккаунта.")
                        .setNeutralButton("Сохранить") { _, _ ->
                            saveTorrent("Luma-${item.tracker.key}-${item.id}.torrent", selection.bytes)
                        }.show()
                }
                dialog?.setOnDismissListener { if (dialog === it) dialog = null }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                status.text = getString(R.string.source_info, item.tracker.label, e.readable())
            }
        }
    }

    private var pendingFile: ByteArray? = null

    private fun saveTorrent(name: String, data: ByteArray) {
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            scope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        val values = android.content.ContentValues().apply {
                            put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, name)
                            put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "application/x-bittorrent")
                            put(android.provider.MediaStore.MediaColumns.IS_PENDING, 1)
                        }
                        val uri = checkNotNull(contentResolver.insert(
                            android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values))
                        try {
                            writeFile(uri, data)
                            values.clear()
                            values.put(android.provider.MediaStore.MediaColumns.IS_PENDING, 0)
                            check(contentResolver.update(uri, values, null, null) == 1)
                        } catch (e: Exception) {
                            contentResolver.delete(uri, null, null)
                            throw e
                        }
                    }
                    message("Файл сохранён в «Загрузки»")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    pickFile(name, data)
                }
            }
        } else pickFile(name, data)
    }

    private fun writeFile(uri: android.net.Uri, data: ByteArray) {
        checkNotNull(contentResolver.openOutputStream(uri, "w")).use { it.write(data) }
    }

    private fun pickFile(name: String, data: ByteArray) {
        pendingFile = data
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
            .setType("application/x-bittorrent").putExtra(Intent.EXTRA_TITLE, name)
        try {
            startActivityForResult(intent, 31)
        } catch (e: android.content.ActivityNotFoundException) {
            pendingFile = null
            message("На устройстве нет системного диалога сохранения")
        }
    }

    override fun onRetainNonConfigurationInstance(): Any? = pendingFile

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != 31) return
        val bytes = pendingFile
        pendingFile = null
        if (resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        if (bytes == null) return message("Повторите получение файла")
        scope.launch {
            try {
                withContext(Dispatchers.IO) { writeFile(uri, bytes) }
                message("Файл сохранён")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                message("Ошибка записи файла")
            }
        }
    }

    override fun onDestroy() {
        playback.close()
        dialog?.dismiss()
        super.onDestroy()
    }

    private inner class Results : BaseAdapter() {
        override fun getCount() = rows.size
        override fun getItem(position: Int) = rows[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, recycled: View?, parent: ViewGroup): View {
            val box = recycled as? LinearLayout ?: LinearLayout(parent.context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(10), dp(14), dp(10))
                addView(TextView(context).apply {
                    setTextColor(Color.WHITE)
                    textSize = 16f
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                })
                addView(TextView(context).apply {
                    setTextColor(0xff9be5dd.toInt())
                    textSize = 13f
                })
            }
            val item = getItem(position)
            (box.getChildAt(0) as TextView).text = item.title
            (box.getChildAt(1) as TextView).text = getString(R.string.source_info, item.tracker.label, item.stats())
            return box
        }
    }
}

private fun Release.stats(): String {
    val size = bytes?.let {
        val units = listOf("Б", "КиБ", "МиБ", "ГиБ", "ТиБ")
        var value = it.toDouble()
        var unit = 0
        while (value >= 1024 && unit < units.lastIndex) {
            value /= 1024
            unit++
        }
        String.format(Locale.getDefault(), "%.2f %s", value, units[unit])
    } ?: "—"
    val audio = voices.joinToString(" / ") { it.label }
    return "$audio   ·   $size   ·   ↑ ${seeds ?: "—"}   ↓ ${leeches ?: "—"}   ·   ${date ?: "—"}"
}
