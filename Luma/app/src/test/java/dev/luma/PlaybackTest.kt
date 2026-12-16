package dev.luma

import android.content.Intent
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowAlertDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = Luma::class)
@LooperMode(LooperMode.Mode.PAUSED)
class PlaybackTest {
    private val app get() = RuntimeEnvironment.getApplication() as Luma
    private val hash = "abcdef0123".repeat(4)
    private val film = classics.first()
    private val file = VideoFile(8, "s02/Серия 3.mkv", 234)
    private val magnet = Selection.Magnet("magnet:?xt=urn:btih:$hash")

    @Test fun preferredPlayerIntents() {
        val url = app.server(app.serverUrl()).stream(hash, file)
        for (player in Player.entries.drop(1)) {
            val intent = videoIntent(url, file.name, player.pkg)
            assertEquals(Intent.ACTION_VIEW, intent.action)
            assertEquals("video/*", intent.type)
            assertEquals(player.pkg, intent.`package`)
            assertEquals("8", intent.data!!.getQueryParameter("index"))
            assertEquals("Серия 3.mkv", intent.data!!.lastPathSegment)
        }
    }

    @Test fun launchDoesNotToggleOrForgetLikes() {
        val db = app.library
        db.toggle(film, Shelf.LIKES)
        db.recordLaunch(film, file)
        db.recordLaunch(film, file.copy(path = "s02/Серия 4.mkv"))
        assertEquals(1, db.saved(Shelf.WATCHED).size)
        assertEquals(true to true, db.flags(film))
        db.toggle(film, Shelf.LIKES)
        assertEquals("s02/Серия 4.mkv", db.lastPlayed(film))
        db.toggle(film, Shelf.WATCHED)
        assertEquals("", db.lastPlayed(film))
    }

    @Test fun directSearchHistory() {
        val item = Release(Tracker.RUTOR, "11", "Demo", app.serverUrl(), null, null, null, null, magnet.link)
        val standalone = historyTitle(item, "Demo")
        assertEquals("release", standalone.kind)
        assertTrue(standalone.id < 0)
        assertFalse(standalone.encode().contains("magnet"))
        app.library.recordLaunch(standalone, file)
        assertEquals(standalone.key, app.library.saved(Shelf.WATCHED).single().key)
    }

    private fun waitUntil(check: () -> Boolean) {
        for (i in 0..200) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            if (check()) return
            Thread.sleep(15)
        }
        fail("Timed out")
    }

    @Test fun serverToPlayer() {
        MockWebServer().use { mock ->
            mock.start(java.net.InetAddress.getByName("127.0.0.1"), 0)
            mock.enqueue(MockResponse().setBody("""{"hash":"$hash","file_stats":[{"id":1,"path":"foo.srt"},{"id":8,"path":"Серия 3.mkv","length":5000}]}"""))
            app.prefs.edit().putString("server", mock.url("/").newBuilder().host("127.0.0.1").build().toString()).putString("player", Player.VLC.name).commit()
            val controller = Robolectric.buildActivity(SearchActivity::class.java).setup()
            val screen = controller.get()
            val playback = Playback(screen)
            playback.begin(magnet, "Demo", film)
            waitUntil { ShadowAlertDialog.getLatestAlertDialog()?.listView?.count == 1 }
            assertTrue(app.library.saved(Shelf.WATCHED).isEmpty())
            val list = ShadowAlertDialog.getLatestAlertDialog().listView
            list.performItemClick(list.adapter.getView(0, null, list), 0, 0)
            waitUntil { app.library.lastPlayed(film).isNotBlank() }
            val intent = Shadows.shadowOf(screen).nextStartedActivity
            assertEquals(Player.VLC.pkg, intent.`package`)
            assertEquals("video/*", intent.type)
            assertEquals("8", intent.data!!.getQueryParameter("index"))
            assertEquals(hash, intent.data!!.getQueryParameter("link"))
            assertEquals("Серия 3.mkv", app.library.lastPlayed(film))
            playback.reopen()
            val reopened = ShadowAlertDialog.getLatestAlertDialog().listView
            assertEquals(0, reopened.checkedItemPosition)
            assertEquals(1, mock.requestCount)
            playback.close()
            controller.pause().stop().destroy()
        }
    }

    private fun View.tree(): List<View> = listOf(this) + if (this is ViewGroup)
        (0 until childCount).flatMap { getChildAt(it).tree() } else emptyList()

    @Test @Config(sdk = [35]) fun settings() {
        val screen = Robolectric.buildActivity(PlaybackSettings::class.java).setup()
        val views = screen.get().window.decorView.tree().filterIsInstance<TextView>()
        assertTrue(views.any { it.text.toString() == DEFAULT_SERVER })
        screen.pause().stop().destroy()
    }
}

