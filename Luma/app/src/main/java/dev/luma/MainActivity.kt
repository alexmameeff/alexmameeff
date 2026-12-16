package dev.luma

import android.app.Activity
import android.app.UiModeManager
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.*
import android.os.Bundle
import android.view.*
import android.widget.*
import kotlinx.coroutines.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

open class Screen : Activity() {
    val app get() = application as Luma
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val tv get() = when (app.prefs.getInt("mode", 0)) {
        1 -> true
        2 -> false
        else -> getSystemService(UiModeManager::class.java).currentModeType == Configuration.UI_MODE_TYPE_TELEVISION
    }
    fun dp(n: Int) = (resources.displayMetrics.density * n).toInt()
    fun column(scroll: Boolean): LinearLayout {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val gap = dp(if (tv) 28 else 16)
            setPadding(gap, gap, gap, gap)
            setBackgroundColor(Color.rgb(12, 19, 32))
        }
        val root = if (scroll) ScrollView(this).apply { addView(box); isFillViewport = true } else box
        root.fitsSystemWindows = true
        setContentView(root)
        return box
    }
    fun LinearLayout.label(value: String, size: Float = 16f) = TextView(context).also {
        it.text = value
        it.textSize = size
        it.setTextColor(Color.WHITE)
        it.setPadding(0, dp(8), 0, dp(6))
        addView(it)
    }
    fun <T : View> LinearLayout.control(v: T): T {
        fun shape(on: Boolean) = GradientDrawable().apply {
            cornerRadius = dp(9).toFloat()
            setColor(if (on) 0xff20495a.toInt() else 0xff1b293e.toInt())
            setStroke(dp(if (on) 3 else 1), if (on) 0xff63ffe2.toInt() else 0xff394964.toInt())
        }
        v.background = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), shape(true))
            addState(intArrayOf(android.R.attr.state_pressed), shape(true))
            addState(intArrayOf(), shape(false))
        }
        v.minimumHeight = dp(48)
        v.setPadding(dp(12), dp(6), dp(12), dp(6))
        addView(v, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(6) })
        return v
    }
    fun LinearLayout.button(title: String, action: () -> Unit) = control(Button(context).apply {
        text = title
        isAllCaps = false
        setOnClickListener { action() }
    })
    fun Button.primary() {
        val focus = intArrayOf(android.R.attr.state_focused)
        val press = intArrayOf(android.R.attr.state_pressed)
        val rest = intArrayOf()
        fun fill(active: Boolean) = GradientDrawable().apply {
            cornerRadius = dp(9).toFloat()
            setColor(if (active) 0xff194c59.toInt() else 0xff6fffe1.toInt())
            if (active) setStroke(dp(3), Color.WHITE)
        }
        background = StateListDrawable().apply {
            addState(focus, fill(true))
            addState(press, fill(true))
            addState(rest, fill(false))
        }
        setTextColor(android.content.res.ColorStateList(arrayOf(focus, press, rest),
            intArrayOf(Color.WHITE, Color.WHITE, 0xff0c1320.toInt())))
    }
    fun openCatalog() {
        startActivity(Intent(this, HomeActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        finish()
    }
    fun message(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()
    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}

class MainActivity : Screen() {
    private val accountStatus = mutableMapOf<Tracker, TextView>()
    private val loginButtons = mutableMapOf<Tracker, Button>()
    private var update: Job? = null

    override fun onResume() {
        super.onResume()
        refreshAccounts()
    }

    private fun refreshAccounts() {
        update?.cancel()
        update = scope.launch {
            val hosts = try {
                withContext(Dispatchers.IO) { app.sessions.exportCookies().mapTo(hashSetOf()) { it.domain } }
            } catch (e: java.io.IOException) {
                message("Ошибка чтения сохранённых сессий")
                return@launch
            }
            for ((t, status) in accountStatus) {
                val saved = app.address(t, "check").host in hosts
                status.visibility = if (saved) View.VISIBLE else View.GONE
                status.text = getString(R.string.account_saved, t.label)
                loginButtons.getValue(t).text = getString(
                    if (saved) R.string.account_change else R.string.account_login, t.label)
            }
        }
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val p = app.prefs
        with(column(true)) {
            button("В каталог") { openCatalog() }
            fun field(title: String, key: String, default: String): EditText {
                label(title)
                return control(EditText(context).apply {
                    setSingleLine()
                    setText(p.getString(key, default))
                })
            }
            fun choice(key: String, vararg options: String) = control(Spinner(context).apply {
                adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, options)
                setSelection(p.getInt(key, 0))
            })
            label("Источники", 26f)
            fun toggle(title: String, key: String, default: Boolean) = control(CheckBox(context).apply {
                text = title
                isChecked = p.getBoolean(key, default)
            })
            val enabled = mutableMapOf<Tracker, CheckBox>()
            val mirrors = mutableMapOf<Tracker, EditText>()
            val paths = mutableMapOf<Tracker, Pair<EditText, EditText>>()
            val checkButtons = mutableMapOf<Tracker, Button>()
            val previous = p.getString("login", "")?.toHttpUrlOrNull()?.resolve("/")?.toString()
            for (t in Tracker.entries) {
                enabled[t] = toggle(t.label, t.key + "On", t == Tracker.RUTOR)
                mirrors[t] = field("Зеркало ${t.label}", t.key + "Root",
                    if (t == Tracker.RUTRACKER) previous ?: t.base else t.base)
                if (t == Tracker.RUTOR) continue
                val panel = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
                if (t.name == intent.getStringExtra("expand")) panel.visibility = View.VISIBLE
                button("Вход и сессия · ${t.label}") {
                    panel.visibility = if (panel.visibility == View.GONE) View.VISIBLE else View.GONE
                }
                addView(panel, LinearLayout.LayoutParams(-1, -2))
                with(panel) {
                    fun path(key: String, fallback: String): EditText {
                        val old = if (t == Tracker.RUTRACKER) p.getString(key, "")?.toHttpUrlOrNull() else null
                        val saved = p.getString(t.key + key, null)
                        return control(EditText(context).apply {
                            setSingleLine()
                            setText(saved ?: old?.let { it.encodedPath + (it.encodedQuery?.let { q -> "?$q" } ?: "") } ?: fallback)
                        })
                    }
                    label("Путь к форме входа")
                    val a = path("login", t.login)
                    label("Путь для проверки входа")
                    paths[t] = a to path("check", t.check)
                    accountStatus[t] = label("", 14f).apply {
                        setTextColor(0xff7cf6da.toInt())
                        visibility = View.GONE
                    }
                    loginButtons[t] = button(getString(R.string.account_login, t.label)) {}
                    checkButtons[t] = button("Проверить сессию") {}
                    button("В каталог") { openCatalog() }
                }
            }
            val extra = field("Дополнительный HTTPS-домен загрузки LostFilm (необязательно)", "lostCdn", "")
            val legacy = toggle("Запросы RuTracker в Windows-1251", "legacy", false)
            label("Сеть", 22f)
            label("DNS при прямом подключении")
            val dns = choice("dns", "Cloudflare · DoH", "Google · DoH", "Системный DNS")
            val mode = choice("proxy", "Без прокси", "SOCKS5", "HTTP CONNECT")
            val host = field("Адрес прокси без схемы", "host", "")
            val port = field("Порт", "portText", "1080")
            label("WebView использует системную сеть. Вводите пароль только на доверенном сайте. Сессия сохраняется до 7 дней.")
            fun save(): Boolean {
                val n = mode.selectedItemPosition
                val h = host.text.toString().trim()
                val number = port.text.toString().toIntOrNull() ?: 0
                if (n != 0 && (number !in 1..65535 || h.isBlank() || h.any { it.isWhitespace() || it in "/@" })) {
                    message("Проверьте адрес и порт прокси")
                    return false
                }
                val cdn = extra.text.toString().trim()
                if (cdn.isNotEmpty() && mirror(cdn) == null) {
                    message("Укажите полный адрес вида https://example.org/ или оставьте поле пустым")
                    return false
                }
                val editor = p.edit().putString("lostCdn", cdn)
                val hosts = mutableSetOf<String>()
                for (t in Tracker.entries) {
                    val base = mirror(mirrors.getValue(t).text.toString())
                    if (base == null || !hosts.add(base.host)) {
                        message("${t.label} • укажите отдельный HTTPS-адрес без пути")
                        return false
                    }
                    editor.putBoolean(t.key + "On", enabled.getValue(t).isChecked)
                        .putString(t.key + "Root", base.toString())
                    val pair = paths[t] ?: continue
                    for ((key, field) in listOf("login" to pair.first, "check" to pair.second)) {
                        val path = field.text.toString().trim()
                        val url = base.resolve(path)
                        if (!path.startsWith("/") || url == null || url.host != base.host || !url.isHttps ||
                            url.port != 443 || url.username.isNotEmpty() || url.password.isNotEmpty()) {
                            message("${t.label} • проверьте пути для входа и проверки сессии")
                            return false
                        }
                        editor.putString(t.key + key, path)
                    }
                }
                app.configure(dns.selectedItemPosition, n, h, number)
                editor.putBoolean("legacy", legacy.isChecked).putInt("dns", dns.selectedItemPosition)
                    .putInt("proxy", n).putString("host", h).putInt("port", number)
                    .putString("portText", number.toString()).apply()
                return true
            }
            button("Сохранить и вернуться") { if (save()) finish() }
            for ((t, login) in loginButtons) {
                login.setOnClickListener {
                    enabled.getValue(t).isChecked = true
                    if (save()) startActivity(Intent(context, LoginActivity::class.java).putExtra("tracker", t.name))
                }
                checkButtons.getValue(t).setOnClickListener {
                    if (save()) scope.launch {
                        try {
                            val probe = app.address(t, "check")
                            val cookies = withContext(Dispatchers.IO) { app.sessions.loadForRequest(probe) }
                            val verified = app.client.checkSession(t, probe, cookies)
                            val result = when {
                                cookies.isEmpty() -> "Сначала войдите в ${t.label}"
                                verified.isEmpty() -> "Вход не подтверждён. Сохранённая сессия не изменена."
                                else -> "Вход в ${t.label} подтверждён"
                            }
                            accountStatus.getValue(t).apply { text = result; visibility = View.VISIBLE }
                            message(result)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            message(e.readable())
                        }
                    }
                }
            }
            button("Удалить все сессии") {
                android.app.AlertDialog.Builder(context).setMessage("Удалить сессии всех сайтов?")
                    .setNegativeButton("Отмена", null).setPositiveButton("Удалить") { _, _ ->
                        scope.launch {
                            withContext(Dispatchers.IO) { app.sessions.clear() }
                            android.webkit.CookieManager.getInstance().removeAllCookies(null)
                            refreshAccounts()
                            message("Сессии удалены")
                        }
                    }.show()
            }
        }
    }
}

internal fun Luma.address(t: Tracker, action: String): okhttp3.HttpUrl {
    val base = requireNotNull(mirror(prefs.getString(t.key + "Root", t.base).orEmpty()))
    val path = prefs.getString(t.key + action, if (action == "login") t.login else t.check).orEmpty()
    return requireNotNull(base.resolve(path)?.takeIf { it.host == base.host && it.isHttps && it.port == 443 })
}
