package dev.luma

import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.InputFilter
import android.text.TextUtils
import android.view.*
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.*
import kotlinx.coroutines.*

class CatalogActivity : Screen() {
    private var shelf = Shelf.PICKS
    private var query = ""
    private val movies = mutableListOf<Film>()
    private val cards = Cards()
    private lateinit var grid: GridView
    private lateinit var input: EditText
    private lateinit var category: Button
    private lateinit var status: TextView
    private lateinit var more: Button
    private var job: Job? = null
    private var next: Int? = null
    private var initial = true
    private var settings = ""
    private var restoreIndex = 0

    private fun config() = listOf("mode", "api", "art", "credential").joinToString { app.prefs.all[it].toString() }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        settings = config()
        shelf = (state?.getString("shelf") ?: intent.getStringExtra("shelf"))?.let(Shelf::valueOf) ?: if (app.hasTmdb) Shelf.WEEK else Shelf.PICKS
        query = state?.getString("query").orEmpty()
        restoreIndex = state?.getInt("position") ?: 0
        val root = column(false)
        fun row() = LinearLayout(this).also { root.addView(it, LinearLayout.LayoutParams(-1, -2)) }
        fun LinearLayout.chip(title: String, weight: Float = 0f, action: () -> Unit): Button {
            val v = button(title, action)
            v.textSize = if (tv) 16f else 14f
            v.setSingleLine()
            v.minWidth = 0
            v.minimumWidth = dp(48)
            v.layoutParams = LinearLayout.LayoutParams(if (weight == 0f) -2 else 0, dp(48), weight)
                .apply { marginStart = dp(5); bottomMargin = dp(5) }
            return v
        }
        val top = row()
        (top.layoutParams as LinearLayout.LayoutParams).bottomMargin = dp(6)
        with(top) {
            label("LUMA", if (tv) 26f else 21f).apply {
                setTypeface(null, Typeface.BOLD)
                setTextColor(0xff6fffe1.toInt())
                letterSpacing = .12f
                layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f)
                gravity = Gravity.CENTER_VERTICAL
            }
            if (tv && resources.configuration.screenWidthDp >= 650) {
                chip("Избранное") { switchShelf(Shelf.LIKES) }
                chip("История") { switchShelf(Shelf.WATCHED) }
            }
            chip("Раздачи") {
                startActivity(Intent(context, SearchActivity::class.java).apply {
                    input.text.toString().trim().takeIf { it.isNotBlank() }?.let { putExtra("term", it) }
                })
            }
            chip("⚙") { startActivity(Intent(context, CatalogSettings::class.java)) }.contentDescription = "Настройки"
        }
        with(row()) {
            category = chip(shelf.label) { chooseShelf() }
            input = control(EditText(context).apply {
                setSingleLine()
                textSize = 15f
                hint = "Фильм или сериал"
                filters = arrayOf(InputFilter.LengthFilter(140))
                imeOptions = EditorInfo.IME_ACTION_SEARCH
                setText(state?.getString("input") ?: query)
                setOnEditorActionListener { _, action, event ->
                    if (action == EditorInfo.IME_ACTION_SEARCH ||
                        (event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_UP)) {
                        submit()
                        true
                    } else false
                }
            })
            input.layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginStart = dp(5) }
            chip("Поиск") { submit() }.primary()
            if (state == null && intent.getBooleanExtra("focusSearch", false)) {
                input.requestFocus()
                input.post { getSystemService(InputMethodManager::class.java).showSoftInput(input, 0) }
            }
        }
        with(root) {
            status = label("", 14f).apply { setTextColor(0xffaad9d9.toInt()) }
            grid = GridView(context).apply {
                isVerticalScrollBarEnabled = false
                numColumns = GridView.AUTO_FIT
                columnWidth = dp(if (tv) 136 else 126)
                stretchMode = GridView.STRETCH_COLUMN_WIDTH
                verticalSpacing = dp(10)
                horizontalSpacing = dp(8)
                selector = GradientDrawable().apply {
                    cornerRadius = dp(12).toFloat()
                    setColor(Color.TRANSPARENT)
                    setStroke(dp(3), 0xff63ffe2.toInt())
                }
                setDrawSelectorOnTop(true)
                adapter = cards
                setOnItemClickListener { _, _, index, _ ->
                    startActivity(Intent(context, DetailActivity::class.java).putExtra("film", movies[index].encode()))
                }
                setRecyclerListener { v -> ((v as Card).image.tag as? Job)?.cancel() }
            }
            addView(grid, LinearLayout.LayoutParams(-1, 0, 1f))
            more = button("Показать ещё") { next?.let { load(it) } }.apply { visibility = View.GONE }
        }
    }

    override fun onResume() {
        super.onResume()
        if (config() != settings) {
            if (app.hasTmdb && shelf == Shelf.PICKS) shelf = Shelf.WEEK
            if (!app.hasTmdb && shelf.path.isNotEmpty()) shelf = Shelf.PICKS
            query = ""
            input.setText("")
            recreate()
            return
        }
        if (initial || shelf == Shelf.LIKES || shelf == Shelf.WATCHED) {
            initial = false
            load(1)
        }
    }

    override fun onSaveInstanceState(out: Bundle) {
        out.putString("shelf", shelf.name)
        out.putString("query", query)
        out.putString("input", input.text.toString())
        out.putInt("position", grid.firstVisiblePosition)
        super.onSaveInstanceState(out)
    }

    private fun chooseShelf() {
        android.app.AlertDialog.Builder(this).setTitle("Подборки")
            .setItems(Shelf.entries.map { it.label }.toTypedArray()) { _, i ->
                val choice = Shelf.entries[i]
                if (choice.path.isNotBlank() && !app.hasTmdb) {
                    message("Добавьте ключ TMDB для онлайн-подборок")
                    startActivity(Intent(this, CatalogSettings::class.java))
                } else {
                    switchShelf(choice)
                }
            }.show()
    }

    private fun switchShelf(choice: Shelf) {
        shelf = choice
        query = ""
        input.setText("")
        load(1)
    }

    private fun submit() {
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(input.windowToken, 0)
        query = input.text.toString().trim()
        load(1)
    }

    private fun load(page: Int) {
        job?.cancel()
        if (page == 1) {
            movies.clear()
            cards.notifyDataSetChanged()
        }
        next = null
        more.visibility = View.GONE
        category.text = getString(R.string.shelf_switch, shelf.label)
        status.text = "Загрузка…"
        val online = if (query.isNotBlank()) app.hasTmdb else shelf.path.isNotBlank()
        job = scope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    when {
                        online -> app.tmdb().page(shelf, query, page)
                        query.isNotBlank() -> Titles((classics + app.library.saved(Shelf.LIKES) +
                            app.library.saved(Shelf.WATCHED)).distinctBy { it.key }.filter {
                            it.title.contains(query, true) || it.original.contains(query, true)
                        })
                        shelf == Shelf.PICKS -> Titles(classics)
                        else -> Titles(app.library.saved(shelf))
                    }
                }
                val before = movies.size
                val ids = movies.mapTo(hashSetOf()) { it.key }
                movies.addAll(result.items.filter { ids.add(it.key) })
                next = result.next
                cards.notifyDataSetChanged()
                status.text = when {
                    result.stale -> "Нет связи с TMDB · показаны сохранённые данные"
                    !app.hasTmdb && query.isNotEmpty() -> "Локальный поиск · для поиска в TMDB добавьте ключ в ⚙"
                    !app.hasTmdb && shelf == Shelf.PICKS -> "Для онлайн-подборок добавьте ключ TMDB в ⚙"
                    movies.isEmpty() && query.isNotBlank() -> "Ничего не найдено · попробуйте другое название"
                    movies.isEmpty() && shelf == Shelf.WATCHED -> "В карточке нажмите «Отметить просмотр»"
                    movies.isEmpty() && shelf == Shelf.LIKES -> "Добавьте фильм в избранное из карточки"
                    movies.isEmpty() -> "Нет результатов"
                    online && query.isNotBlank() -> "Поиск TMDB   /   $query"
                    online -> "TMDB   /   ${shelf.label}"
                    else -> "Моя библиотека   /   ${shelf.label}"
                }
                if (movies.isNotEmpty()) {
                    val index = if (page == 1) restoreIndex else before
                    grid.setSelection(index.coerceIn(0, movies.lastIndex))
                    restoreIndex = 0
                    if (tv) grid.requestFocus()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                status.text = e.readable()
                next = page
            }
            more.text = if (next == page) "Повторить" else "Показать ещё"
            more.visibility = if (next == null) View.GONE else View.VISIBLE
        }
    }

    private inner class Card : LinearLayout(this@CatalogActivity) {
        val image = ImageView(context)
        val title = TextView(context)
        val meta = TextView(context)
        init {
            orientation = VERTICAL
            setPadding(dp(7), dp(7), dp(7), dp(7))
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(0xff172338.toInt())
            }
            image.scaleType = ImageView.ScaleType.CENTER_CROP
            addView(image, LayoutParams(-1, dp(185)))
            title.setTextColor(Color.WHITE)
            title.textSize = 15f
            title.setTypeface(null, Typeface.BOLD)
            title.setLines(2)
            title.ellipsize = TextUtils.TruncateAt.END
            title.setPadding(0, dp(6), 0, dp(3))
            addView(title)
            meta.setTextColor(0xff92dcca.toInt())
            meta.textSize = 12f
            meta.setSingleLine()
            meta.ellipsize = TextUtils.TruncateAt.END
            addView(meta)
        }
        override fun onMeasure(widthSpec: Int, heightSpec: Int) {
            val w = View.MeasureSpec.getSize(widthSpec) - paddingLeft - paddingRight
            if (w > 0) image.layoutParams.height = w * 3 / 2
            super.onMeasure(widthSpec, heightSpec)
        }
    }

    private inner class Cards : BaseAdapter() {
        override fun getCount() = movies.size
        override fun getItem(position: Int) = movies[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, recycled: View?, parent: ViewGroup): View {
            val card = recycled as? Card ?: Card()
            val film = getItem(position)
            card.title.text = film.title
            card.meta.text = film.subtitle
            app.posters.bind(scope, card.image, film)
            return card
        }
    }
}
