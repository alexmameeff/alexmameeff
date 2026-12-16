package dev.luma

import android.app.AlertDialog
import android.os.Build
import android.os.Bundle
import android.view.*
import android.webkit.*
import android.widget.*
import kotlinx.coroutines.*
import okhttp3.Cookie
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

open class LoginActivity : Screen() {
    private var browser: WebView? = null
    private var verification: Job? = null
    private val manager get() = CookieManager.getInstance()
    private lateinit var tracker: Tracker
    private lateinit var probe: HttpUrl
    private lateinit var status: TextView
    private var dialog: AlertDialog? = null
    private var saving = false
    private var destination: ReturnTo? = null
    private enum class ReturnTo { SETTINGS, CATALOG }

    private fun allowed(value: String?) = value?.toHttpUrlOrNull()?.let(probe::sameLoginSite) == true

    @Suppress("SetJavaScriptEnabled")
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        tracker = Tracker.entries.firstOrNull { it.name == intent.getStringExtra("tracker") } ?: return finish()
        val start = app.address(tracker, "login").toString()
        probe = app.address(tracker, "check")
        val box = column(false)
        with(box) {
            val bar = LinearLayout(context)
            addView(bar, LinearLayout.LayoutParams(-1, -2))
            with(bar) {
                button("← Назад в Luma") { leave(ReturnTo.SETTINGS) }.apply {
                    primary()
                    layoutParams = LinearLayout.LayoutParams(0, -2, 1.35f).apply { marginEnd = dp(6) }
                }
                button("В каталог") { leave(ReturnTo.CATALOG) }.apply {
                    layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                }
            }
            status = label(getString(R.string.login_hint, probe.host), 14f)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT
            ) { leave(ReturnTo.SETTINGS) }
        }
        val web = runCatching { WebView(this) }.getOrNull()
        if (web == null) {
            message("Требуется Android System WebView")
            return finish()
        }
        browser = web
        box.addView(web, LinearLayout.LayoutParams(-1, 0, 1f))
        web.settings.apply {
            javaScriptEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            cacheMode = WebSettings.LOAD_NO_CACHE
        }
        manager.setAcceptCookie(true)
        manager.setAcceptThirdPartyCookies(web, false)
        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                if (request.url.scheme == "http")
                    return WebResourceResponse("text/plain", "UTF-8", java.io.ByteArrayInputStream(byteArrayOf()))
                return null
            }
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                request.isForMainFrame && !allowed(request.url.toString())

            override fun onPageStarted(view: WebView, url: String?, icon: android.graphics.Bitmap?) {
                if (!saving && destination == null) verification?.cancel()
                if (!allowed(url)) view.stopLoading()
            }
            override fun onPageFinished(view: WebView, url: String?) {
                if (allowed(url) && view.url == url && !isFinishing && !saving && destination == null) verify()
            }
        }
        manager.removeAllCookies {
            if (browser === web && !isFinishing) web.loadUrl(start)
        }
    }

    @Deprecated("Для Android 12 и более ранних версий")
    override fun onBackPressed() = leave(ReturnTo.SETTINGS)

    private fun leave(target: ReturnTo) {
        if (isFinishing || destination != null || dialog != null) return
        destination = target
        if (!saving) verify()
    }

    private fun complete() {
        if (destination == ReturnTo.CATALOG) openCatalog() else finish()
    }

    internal open suspend fun check(cookies: List<Cookie>) = app.client.checkSession(tracker, probe, cookies)

    internal open suspend fun persist(cookies: List<Cookie>) {
        withContext(Dispatchers.IO) { app.sessions.replace(probe, cookies) }
    }

    private fun verify() {
        verification?.cancel()
        val web = browser ?: return finish()
        val header = if (allowed(web.url)) manager.getCookie(probe.toString()).orEmpty() else ""
        val cookies = sessionCookies(probe, header)
        if (cookies.isEmpty()) {
            failed(getString(R.string.login_required, probe.host))
            return
        }
        verification = scope.launch {
            status.text = getString(R.string.login_check, probe.host)
            val result = try {
                withTimeoutOrNull(10_000) { check(cookies) }
                    ?: throw TrackerError("Истекло время проверки")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val error = getString(R.string.login_error, probe.host, e.readable())
                verifyInBrowser(web, error)
                return@launch
            }
            ensureActive()
            if (result.isEmpty()) {
                verifyInBrowser(web, getString(R.string.login_pending, probe.host))
            } else {
                save(result)
            }
        }
    }

    // The embedded browser and OkHttp may reach different pages. Read only a boolean.
    private suspend fun verifyInBrowser(web: WebView, error: String) {
        if (destination == null || tracker != Tracker.RUTRACKER || !allowed(web.url)) {
            failed(error)
            return
        }
        val page = web.url
        val verified = withTimeoutOrNull(1_500) {
            val result = CompletableDeferred<Boolean>()
            web.evaluateJavascript(
                "(function(){var e=document.getElementById('logged-in-username');return !!(e&&e.textContent.trim());})()"
            ) { result.complete(it == "true") }
            result.await()
        } == true
        if (browser !== web || isFinishing || saving || destination == null) return
        val fresh = sessionCookies(probe, manager.getCookie(probe.toString()).orEmpty())
        if (verified && page == web.url && fresh.isNotEmpty()) {
            save(fresh, browserOnly = true)
        } else {
            failed(error)
        }
    }

    private fun save(cookies: List<Cookie>, browserOnly: Boolean = false) {
        saving = true
        status.text = getString(R.string.login_save, probe.host)
        scope.launch {
            try {
                persist(cookies)
                message(if (browserOnly) "Вход сохранён по странице RuTracker. Проверьте поиск."
                    else "Вход в ${tracker.label} сохранён")
                complete()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                saving = false
                failed("Не удалось сохранить вход на устройстве. Повторите попытку.")
            }
        }
    }

    private fun failed(reason: String) {
        status.text = reason
        if (destination == null || isFinishing) return
        dialog = AlertDialog.Builder(this)
            .setTitle("Вход не сохранён")
            .setMessage("$reason\n\nВернитесь на сайт и повторите попытку. Если закрыть окно, прежняя сессия Luma останется без изменений.")
            .setPositiveButton("Продолжить вход", null)
            .setNegativeButton("Выйти без сохранения") { _, _ -> complete() }
            .setOnDismissListener { dialog = null; destination = null }
            .show()
    }

    override fun onDestroy() {
        dialog?.dismiss()
        browser?.let {
            it.stopLoading()
            it.webViewClient = WebViewClient()
            (it.parent as? ViewGroup)?.removeView(it)
            it.destroy()
            manager.removeAllCookies(null)
        }
        browser = null
        super.onDestroy()
    }
}
