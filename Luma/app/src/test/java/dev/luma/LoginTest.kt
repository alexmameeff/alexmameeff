package dev.luma

import android.content.Intent
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebView
import android.widget.Button
import kotlinx.coroutines.CompletableDeferred
import okhttp3.Cookie
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowAlertDialog

class TestLogin : LoginActivity() {
    val allowSave = CompletableDeferred<Unit>()
    var stored = emptyList<Cookie>()
    var attempts = 0
    override suspend fun check(cookies: List<Cookie>) = cookies
    override suspend fun persist(cookies: List<Cookie>) {
        attempts++
        allowSave.await()
        stored = cookies
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = Luma::class)
@LooperMode(LooperMode.Mode.PAUSED)
class LoginTest {
    private fun View.tree(): List<View> = listOf(this) + if (this is ViewGroup)
        (0 until childCount).flatMap { getChildAt(it).tree() } else emptyList()
    private fun idle() = Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
    private fun screen(authenticated: Boolean = true): TestLogin {
        val app = RuntimeEnvironment.getApplication() as Luma
        app.prefs.edit().putString("rtRoot", "https://example.org/").apply()
        val screen = Robolectric.buildActivity(TestLogin::class.java,
            Intent(app,TestLogin::class.java).putExtra("tracker", "RUTRACKER")).setup().get()
        idle()
        val web = screen.window.decorView.tree().filterIsInstance<WebView>().single()
        web.loadUrl("https://example.org/forum/index.php")
        if (authenticated) CookieManager.getInstance().setCookie(web.url!!, "sid=testing; Path=/; Secure")
        return screen
    }

    @Suppress("DEPRECATION")
    @Test fun systemBackWaitsForSave() {
        val login = screen()
        login.onBackPressed()
        login.onBackPressed()
        idle()
        assertEquals(1, login.attempts)
        assertFalse(login.isFinishing)
        login.allowSave.complete(Unit)
        idle()
        assertEquals("testing", login.stored.single().value)
        assertTrue(login.isFinishing)
    }

    @Test @Config(sdk = [35]) fun catalogAfterSaving() {
        val login = screen()
        login.window.decorView.tree().filterIsInstance<Button>().first { it.text == "В каталог" }.performClick()
        assertNull(Shadows.shadowOf(login).nextStartedActivity)
        login.allowSave.complete(Unit)
        idle()
        assertTrue(login.isFinishing)
        assertEquals(1, login.stored.size)
        assertEquals(HomeActivity::class.java.name, Shadows.shadowOf(login).nextStartedActivity.component!!.className)
    }

    @Test @Config(sdk=[35]) fun backButtonSavesBeforeReturningToSettings() {
        val login = screen()
        val back = login.window.decorView.tree().filterIsInstance<Button>().first { it.text.contains("Назад") }
        back.performClick()
        idle()
        assertFalse(login.isFinishing)
        login.allowSave.complete(Unit)
        idle()
        assertTrue(login.isFinishing)
        assertEquals("testing",login.stored.single().value)
        assertNull(Shadows.shadowOf(login).nextStartedActivity)
    }

    @Test fun noSessionRequiresExplicitDiscard() {
        val login = screen(false)
        val back = login.window.decorView.tree().filterIsInstance<Button>().first { it.text.contains("Назад") }
        back.performClick()
        idle()
        val dialog = ShadowAlertDialog.getLatestAlertDialog()
        assertTrue(dialog.isShowing)
        dialog.cancel()
        idle()
        assertFalse(login.isFinishing)
        back.performClick()
        idle()
        ShadowAlertDialog.getLatestAlertDialog().getButton(-2).performClick()
        idle()
        assertTrue(login.isFinishing)
        assertEquals(0, login.attempts)
    }
}
