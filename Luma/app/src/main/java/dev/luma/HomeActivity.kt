package dev.luma

import android.content.Intent
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Bundle
import android.os.SystemClock
import android.text.TextUtils
import android.view.*
import android.widget.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.time.LocalDate
import java.util.Locale

class HomeActivity : Screen() {
    private val mint = 0xff7cf6da.toInt()
    private val muted = 0xffb0bccd.toInt()
    private val wide by lazy { tv && resources.configuration.screenWidthDp >= 780 }
    private val inset by lazy { dp(if (wide) 32 else 16) }
    private val posterWidth by lazy { dp(if (wide) 132 else 116) }
    private val requests = Semaphore(2)
    private val metadata by lazy { app.tmdb() }
    private var scheduled = false
    private val visible = Rect()
    private val pending = mutableListOf<Poster>()
    private lateinit var content: LinearLayout
    private lateinit var latest: Row
    private lateinit var movies: Row
    private lateinit var shows: Row
    private lateinit var recent: Row
    private var lastSync = 0L
    private var configuration = ""
    private var libraryJob: Job? = null
    private var syncJob: Job? = null
    private var failed = false
    private val loadVisible = Runnable {
        scheduled = false
        val it = pending.iterator()
        while (it.hasNext()) {
            val card = it.next()
            if (card.getLocalVisibleRect(visible)) {
                it.remove()
                card.load()
            }
        }
    }

    private fun config() = listOf("mode", "api", "art", "credential", "rtOn", "rtRoot", "dns", "proxy", "host", "port")
        .joinToString { app.prefs.all[it].toString() } + "/" + app.sessions.revision

    private fun shape(color: Int, radius: Int, border: Int = 0) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
        if (border != 0) setStroke(dp(2), border)
    }

    private fun feedback(color: Int, radius: Int) = StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_focused), shape(0x443caa98, radius, mint))
        addState(intArrayOf(android.R.attr.state_pressed), shape(0x444ec9aa, radius, mint))
        addState(intArrayOf(), shape(color, radius))
    }

    private fun textView(value: String, size: Float, color: Int = Color.WHITE, bold: Boolean = false) =
        TextView(this).apply {
            text = value
            textSize = size
            setTextColor(color)
            if (bold) setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER_VERTICAL
            includeFontPadding = false
        }

    private fun LinearLayout.action(value: String, weight: Float = 0f, accent: Boolean = false,
                                    click: () -> Unit): TextView {
        val button = textView(value, if (wide) 15f else 14f, if (accent) mint else Color.WHITE, true)
        button.gravity = Gravity.CENTER
        button.minimumWidth = dp(46)
        button.setPadding(dp(if (wide) 12 else 5), 0, dp(if (wide) 12 else 5), 0)
        button.isFocusable = true
        button.background = feedback(if (accent) 0x224de1c3 else Color.TRANSPARENT, 12)
        button.setOnClickListener { click() }
        addView(button, LinearLayout.LayoutParams(if (weight > 0) 0 else -2, dp(48), weight))
        return button
    }

    private fun browse(shelf: Shelf? = null, search: Boolean = false) {
        if (shelf != null && shelf.path.isNotEmpty() && !app.hasTmdb) {
            message("Для онлайн-каталога добавьте ключ TMDB")
            settings()
        } else startActivity(Intent(this, CatalogActivity::class.java)
            .putExtra("shelf", shelf?.name).putExtra("focusSearch", search))
    }

    private fun settings() = startActivity(Intent(this, CatalogSettings::class.java))
    private fun sources() = startActivity(Intent(this, MainActivity::class.java).putExtra("expand", Tracker.RUTRACKER.name))

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        configuration = config()
        val root = column(false)
        root.setPadding(0, 0, 0, 0)
        root.background = GradientDrawable(GradientDrawable.Orientation.TL_BR,
            intArrayOf(0xff18383e.toInt(), 0xff101927.toInt(), 0xff090c14.toInt()))
        fun bar() = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(inset, 0, inset, 0)
            root.addView(this, LinearLayout.LayoutParams(-1, -2))
        }
        val top = bar()
        top.setPadding(inset, dp(if (wide) 12 else 4), inset, dp(4))
        val brand = textView("LUMA", if (wide) 25f else 22f, mint, true).apply { letterSpacing = .16f }
        top.addView(brand, LinearLayout.LayoutParams(if (wide) dp(122) else 0, dp(48), if (wide) 0f else 1f))
        val nav = if (wide) top else bar()
        val weight = if (wide) 0f else 1f
        nav.action("Главная", weight, true) { sync() }.contentDescription = "Обновить главную"
        nav.action("Фильмы", weight) { browse(Shelf.MOVIES) }
        nav.action("Сериалы", weight) { browse(Shelf.SERIES) }
        nav.action("Раздачи", weight) { startActivity(Intent(this, SearchActivity::class.java)) }
        if (wide) top.addView(Space(this), LinearLayout.LayoutParams(0, 1, 1f))
        top.action("Поиск") { browse(search = true) }
        top.action(if (wide) "Избранное" else "☆") { browse(Shelf.LIKES) }.apply {
            contentDescription = "Избранное"
            if (!wide) textSize = 25f
        }
        top.action("⚙") { settings() }.apply { textSize = 23f; contentDescription = "Настройки" }
        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            isFillViewport = true
        }
        content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(2), 0, inset)
        }
        scroll.addView(content)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        latest = Row("Новинки среди фильмов и сериалов")
        movies = Row("Самые скачиваемые фильмы", "RuTracker   /   За последний месяц")
        shows = Row("Самые скачиваемые сериалы", "RuTracker   /   За последний месяц")
        recent = Row("Последнее просмотренное", link = "История") { browse(Shelf.WATCHED) }
        with(content) {
            val more = LinearLayout(context)
            more.setPadding(inset, dp(16), inset, 0)
            addView(more)
            more.action("Все подборки", 1f) { browse() }
            more.action("Избранное", 1f) { browse(Shelf.LIKES) }
        }
        fun schedule() {
            if (pending.isNotEmpty() && !scheduled) {
                scheduled = true
                content.postDelayed(loadVisible, 48)
            }
        }
        content.viewTreeObserver.addOnScrollChangedListener { schedule() }
        content.viewTreeObserver.addOnGlobalLayoutListener { schedule() }
    }

    override fun onResume() {
        super.onResume()
        if (config() != configuration) return recreate()
        val elapsed = SystemClock.elapsedRealtime() - lastSync
        if (syncJob == null || (syncJob?.isActive != true && (failed || elapsed > 900_000))) sync()
        libraryJob?.cancel()
        libraryJob = scope.launch {
            try {
                val history = withContext(Dispatchers.IO) { app.library.saved(Shelf.WATCHED, 14) }
                if (history.isEmpty()) recent.hint("Здесь появятся запущенные фильмы и серии")
                else recent.display(history)
            } catch (e: android.database.SQLException) {
                recent.hint("Не удалось прочитать историю")
            }
        }
    }

    override fun onDestroy() {
        content.removeCallbacks(loadVisible)
        super.onDestroy()
    }

    private fun sync() {
        syncJob?.cancel()
        lastSync = SystemClock.elapsedRealtime()
        failed = false
        syncJob = scope.launch {
            launch newTitles@{
                if (!app.hasTmdb) {
                    latest.hint("Добавить ключ TMDB для новинок  ›", ::settings)
                    latest.display(classics, note = "Из коллекции «Классика»")
                    return@newTitles
                }
                latest.hint("Загружаем новинки…")
                try {
                    val day = LocalDate.now()
                    val (films, series) = withContext(Dispatchers.IO) {
                        val tmdb = metadata
                        suspend fun page(kind: String) = try { tmdb.premieres(kind, day) }
                            catch (e: CancellationException) { throw e }
                            catch (_: Exception) { null }
                        val a = async { page("movie") }
                        val b = async { page("tv") }
                        a.await() to b.await()
                    }
                    val items = (0..13).flatMap { listOfNotNull(films?.items?.getOrNull(it), series?.items?.getOrNull(it)) }.take(14)
                    if (items.isEmpty()) throw TrackerError("Проверьте ключ и подключение TMDB")
                    latest.display(items)
                    if (films == null || series == null || films.stale || series.stale) {
                        failed = true
                        latest.hint("Часть данных недоступна или из кэша. Обновить  ›", ::sync)
                    }
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    failed = true
                    latest.hint(e.readable() + "  ›", ::settings)
                }
            }
            val tracker = Tracker.RUTRACKER
            val root = mirror(app.prefs.getString("rtRoot", tracker.base).orEmpty())
            val enabled = app.prefs.getBoolean("rtOn", false)
            if (!enabled || root == null) {
                for (row in listOf(movies, shows)) row.hint("Подключить RuTracker  ›", ::sources)
                return@launch
            }
            for (row in listOf(movies, shows)) launch {
                row.hint("Загружаем раздачи…")
                try {
                    val topics = withContext(Dispatchers.IO) { RuTrackerParser(app.client, root).monthly(row === shows) }
                    if (topics.isEmpty()) row.hint("Нет раздач за месяц. Обновить  ›", ::sync)
                    else row.display(topics.map { it.fallback() }, topics)
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    failed = true
                    row.hint(e.readable().replaceFirstChar(Char::uppercase) + "  ›", ::sources)
                }
            }
        }
    }

    private inner class Row(title: String, source: String = "", link: String = "", action: () -> Unit = {}) {
        private val box = LinearLayout(this@HomeActivity).apply { orientation = LinearLayout.VERTICAL }
        private val message = textView("", 14f, mint)
        private val strip = LinearLayout(this@HomeActivity)
        private val rail = HorizontalScrollView(this@HomeActivity)
        private val caption = textView("", 13f, muted)
        private var items = emptyList<Film>()
        private var topics = emptyList<RankedTopic>()
        init {
            content.addView(box, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(if (wide) 13 else 10) })
            val head = LinearLayout(this@HomeActivity).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(inset, 0, inset, 0)
            }
            head.addView(textView(title, if (wide) 22f else 19f, bold = true),
                LinearLayout.LayoutParams(0, -2, 1f))
            if (link.isNotEmpty()) head.action(link) { action() }.setTextColor(mint)
            box.addView(head)
            caption.setPadding(inset, dp(4), inset, 0)
            caption.text = source
            caption.visibility = if (source.isBlank()) View.GONE else View.VISIBLE
            box.addView(caption)
            message.setPadding(dp(14), dp(8), dp(14), dp(8))
            message.minimumHeight = dp(48)
            message.visibility = View.GONE
            box.addView(message, LinearLayout.LayoutParams(-1, -2).apply {
                marginStart = inset; marginEnd = inset; topMargin = dp(9); bottomMargin = dp(6)
            })
            strip.setPadding(inset - dp(4), 0, inset, 0)
            rail.isHorizontalScrollBarEnabled = false
            rail.addView(strip)
            rail.visibility = View.GONE
            box.addView(rail, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(7) })
        }

        fun hint(value: String, click: (() -> Unit)? = null) {
            message.text = value
            message.background = feedback(0x14ffffff, 12)
            message.setOnClickListener { click?.invoke() }
            message.isClickable = click != null
            message.isFocusable = click != null
            message.setTextColor(if (click == null) muted else mint)
            message.visibility = View.VISIBLE
            if (this === recent) clear()
        }

        private fun clear() {
            for (i in 0 until strip.childCount) {
                val card = strip.getChildAt(i) as Poster
                pending.remove(card)
                card.stop()
            }
            strip.removeAllViews()
            rail.visibility = View.GONE
            items = emptyList()
            topics = emptyList()
        }

        fun display(films: List<Film>, ranking: List<RankedTopic> = emptyList(), note: String = "") {
            if (note.isEmpty()) message.visibility = View.GONE
            if (films == items && ranking == topics) return
            clear()
            if (note.isNotEmpty()) {
                caption.text = note
                caption.visibility = View.VISIBLE
                box.removeView(caption)
                box.addView(caption, box.indexOfChild(rail))
            }
            items = films
            topics = ranking
            films.forEachIndexed { index, film ->
                val card = Poster(film, ranking.getOrNull(index), index + 1)
                strip.addView(card, LinearLayout.LayoutParams(posterWidth + dp(8), -2).apply { marginEnd = dp(5) })
                pending.add(card)
            }
            rail.visibility = View.VISIBLE
            rail.scrollTo(0, 0)
        }
    }

    private inner class Poster(private var film: Film, private val topic: RankedTopic?, rank: Int) :
        LinearLayout(this@HomeActivity) {
        private val picture = ImageView(context)
        private val artwork = FrameLayout(context)
        private var task: Job? = null
        init {
            orientation = VERTICAL
            setPadding(dp(4), dp(4), dp(4), dp(6))
            isFocusable = true
            background = feedback(Color.TRANSPARENT, 13)
            val colors = intArrayOf(0xff2c6877.toInt(), 0xff684965.toInt(), 0xff4d527f.toInt(), 0xff895340.toInt())
            artwork.background = GradientDrawable(GradientDrawable.Orientation.TL_BR,
                intArrayOf(colors[rank % colors.size], 0xff162233.toInt())).apply { cornerRadius = dp(10).toFloat() }
            artwork.clipToOutline = true
            addView(artwork, LayoutParams(-1, posterWidth * 3 / 2))
            if (topic != null || film.kind == "release") {
                artwork.addView(textView(film.title, 16f, bold = true).apply {
                    gravity = Gravity.CENTER
                    maxLines = 5
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(dp(6), dp(24), dp(6), dp(8))
                }, FrameLayout.LayoutParams(-1,-1))
            }
            picture.scaleType = ImageView.ScaleType.CENTER_CROP
            artwork.addView(picture, FrameLayout.LayoutParams(-1, -1))
            if (topic != null || film.rating > 0) {
                val badge = if (topic != null) "№ $rank" else String.format(Locale.ROOT, "★ %.1f", film.rating)
                artwork.addView(textView(badge, 12f, mint, true).apply {
                    background = shape(0xda0a101e.toInt(), 6)
                    setPadding(dp(7),dp(4),dp(7),dp(4))
                }, FrameLayout.LayoutParams(-2,-2).apply { marginStart = dp(7); topMargin = dp(7) })
            }
            addView(textView(film.title, 14f, bold = true).apply {
                setPadding(0, dp(6), 0, dp(2))
                setSingleLine()
                ellipsize = TextUtils.TruncateAt.END
            })
            val note = if (topic != null) {
                topic.downloads?.let { String.format(Locale.forLanguageTag("ru"), "%,d скач.", it) } ?: "RuTracker"
            } else film.subtitle.substringBefore("   ·   ★")
            addView(textView(note, 12f, muted).apply { setSingleLine(); ellipsize = TextUtils.TruncateAt.END })
            setOnClickListener {
                startActivity(Intent(context, DetailActivity::class.java).putExtra("film",film.encode())
                    .putExtra("topic", topic?.id).putExtra("releaseTitle", topic?.full))
            }
        }

        fun load() {
            if (topic == null) {
                if (film.kind != "release" || film.poster.isNotBlank()) app.posters.bind(scope, picture, film)
            } else if (app.hasTmdb) {
                task = scope.launch {
                    try {
                        val match = withContext(Dispatchers.IO) {
                            requests.withPermit { metadata.page(Shelf.WEEK, topic.title, 1).items.firstOrNull(topic::matches) }
                        } ?: return@launch
                        film = match
                        if (match.poster.isNotBlank()) app.posters.bind(scope, picture, match)
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { /* The original RuTracker card remains usable. */ }
                }
            }
        }

        fun stop() {
            task?.cancel()
            (picture.tag as? Job)?.cancel()
        }
    }
}
