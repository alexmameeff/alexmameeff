package dev.luma

import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.widget.*
import kotlinx.coroutines.*

class DetailActivity : Screen() {
    private var filters = ReleaseFilter()
    private var dialog: android.app.AlertDialog? = null
    private lateinit var film: Film
    private lateinit var favorite: Button
    private lateinit var watched: Button
    private lateinit var lastFile: TextView

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        filters = ReleaseFilter.read(state?.getBundle("filters"))
        film = Film.decode(intent.getStringExtra("film") ?: return finish())
        val wide = tv && resources.configuration.screenWidthDp >= 540
        val root = column(true)
        val head = LinearLayout(this)
        root.addView(head)
        val info = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val poster = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        val width = dp(if (wide) 196 else 106)
        head.addView(poster, LinearLayout.LayoutParams(width, width * 3 / 2))
        head.addView(info, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(16) })
        app.posters.bind(scope, poster, film, true)
        val title = with(info) { label(film.title, if (wide) 28f else 22f) }
        title.setTypeface(null, Typeface.BOLD)
        val original = with(info) { label("", 15f) }
        val meta = with(info) { label(film.subtitle, 15f) }
        meta.setTextColor(0xff63ffe2.toInt())
        val content = if (wide) info else root
        val facts = with(content) { label("", 14f) }
        val config = with(content) { button("Фильтры раздач") {} }
        fun updateFilter() {
            config.text = filters.brief().let { if (it.isEmpty()) "Фильтры раздач · перевод, качество, сиды, сортировка" else "Фильтры · $it" }
        }
        updateFilter()
        config.setOnClickListener {
            dialog = filterDialog(filters) {
                filters = it
                updateFilter()
            }
        }
        val topic = intent.getStringExtra("topic")
        if (topic != null) with(content) {
            button("Открыть раздачу RuTracker") {
                startActivity(Intent(context, SearchActivity::class.java)
                    .putExtra("term", film.title.take(180)).putExtra("film", film.encode())
                    .putExtra("topic", topic).putExtra("releaseTitle", intent.getStringExtra("releaseTitle")))
            }.primary()
        }
        val actions = with(content) {
            val find = button("Найти раздачи") { search(film.title) }
            if (topic == null) find.primary()
            if (tv) find.requestFocus()
            button("Искать по оригинальному названию") { search(film.original) }
        }
        val bio = with(content) { label("", 17f) }.apply { setLineSpacing(dp(3).toFloat(), 1f) }
        val notice = with(content) { label("", 14f) }
        with(content) {
            favorite = button("В избранное") { toggle(Shelf.LIKES) }
            lastFile = label("", 14f).apply { visibility = TextView.GONE }
            watched = button("Отметить просмотр") { toggle(Shelf.WATCHED) }
            button("Вернуться в каталог") { finish() }
        }
        fun render() {
            title.text = film.title
            val second = film.original.isNotBlank() && !film.original.equals(film.title, true)
            original.text = if (second) film.original else ""
            original.visibility = if (second) TextView.VISIBLE else TextView.GONE
            actions.visibility = original.visibility
            meta.text = film.subtitle
            facts.text = film.facts
            facts.visibility = if (film.facts.isEmpty()) TextView.GONE else TextView.VISIBLE
            bio.text = film.synopsis.ifBlank { "Описание пока недоступно" }
            notice.text = if (film.id > 0) "Источник данных · TMDB" else if (topic != null) "RuTracker · за последний месяц" else if (film.kind == "release") "История запусков" else "Коллекция Luma · Классика"
        }
        render()
        if (film.id > 0 && app.hasTmdb) scope.launch {
            try {
                val detail = withContext(Dispatchers.IO) { app.tmdb().detail(film) }
                if (detail.poster != film.poster && detail.poster.isNotBlank()) app.posters.bind(scope, poster, detail, true)
                film = detail.copy(poster = detail.poster.ifBlank { film.poster },
                    synopsis = detail.synopsis.ifBlank { film.synopsis })
                render()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                notice.setText(R.string.detail_failure)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        toggle(null)
    }

    override fun onDestroy() {
        dialog?.dismiss()
        super.onDestroy()
    }

    override fun onSaveInstanceState(out: Bundle) {
        out.putBundle("filters", filters.save())
        super.onSaveInstanceState(out)
    }

    private fun search(term: String) {
        startActivity(Intent(this, SearchActivity::class.java).putExtra("term", term.take(180)).putExtra("film", film.encode()).putExtra("filters", filters.save()))
    }

    private fun toggle(which: Shelf?) {
        favorite.isEnabled = false
        watched.isEnabled = false
        val current = film
        scope.launch {
            try {
                val (flags, file) = withContext(Dispatchers.IO) {
                    val state = if (which == null) app.library.flags(current) else app.library.toggle(current, which)
                    state to app.library.lastPlayed(current)
                }
                lastFile.text = getString(R.string.last_played, file)
                lastFile.visibility = if (file.isBlank()) TextView.GONE else TextView.VISIBLE
                favorite.text = if (flags.first) "★ Убрать из избранного" else "☆ В избранное"
                watched.text = if (flags.second) "Убрать из истории" else "Отметить просмотр"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                message("Не удалось обновить библиотеку")
            } finally {
                favorite.isEnabled = true
                watched.isEnabled = true
            }
        }
    }
}
