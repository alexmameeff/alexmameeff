package dev.luma

import android.widget.GridView
import android.widget.TextView
import android.view.View
import android.view.ViewGroup
import android.content.Intent
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = Luma::class)
@LooperMode(LooperMode.Mode.PAUSED)
class LibraryTest {
    private val app get() = RuntimeEnvironment.getApplication() as Luma

    @Test fun backupSettingsAndLibrary() {
        val store = BackupStore(app)
        val pick = classics.first()
        app.prefs.edit().putInt("mode", 2).commit()
        app.library.toggle(pick, Shelf.LIKES)
        app.library.toggle(pick, Shelf.WATCHED)
        val saved = store.snapshot()
        app.library.toggle(pick, Shelf.LIKES)
        app.prefs.edit().putInt("mode", 1).commit()
        store.restore(saved)
        assertEquals(2, app.prefs.getInt("mode", 0))
        assertEquals(listOf(pick), app.library.saved(Shelf.LIKES))
        assertEquals(saved.library, store.snapshot().library)
    }

    @Test fun sqliteHistoryAndLikes() {
        val db = app.library
        val pick = classics.first()
        assertEquals(true to false, db.toggle(pick, Shelf.LIKES))
        assertEquals(true to true, db.toggle(pick, Shelf.WATCHED))
        db.put("page", "cached")
        db.storeImage("poster", byteArrayOf(1,2,3))
        assertEquals("cached", db.get("page")!!.text)
        assertEquals(3, db.image("poster")!!.size)
        db.clearCache()
        assertNull(db.get("page"))
        assertNull(db.image("poster"))
        assertEquals(pick, db.saved(Shelf.LIKES).single())
        assertEquals(false to true, db.toggle(pick, Shelf.LIKES))
        assertEquals(pick, db.saved(Shelf.WATCHED).single())
        assertEquals(false to false, db.toggle(pick, Shelf.WATCHED))
    }

    private fun View.tree(): List<View> = listOf(this) + if (this is ViewGroup)
        (0 until childCount).flatMap { getChildAt(it).tree() } else emptyList()

    @Test fun homeAndDetail() {
        val home = Robolectric.buildActivity(CatalogActivity::class.java).setup()
        val grid = home.get().window.decorView.tree().filterIsInstance<GridView>().single()
        for (i in 1..100) {
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            if (grid.count > 0) break
            Thread.sleep(15)
        }
        assertEquals(6, grid.count)
        grid.performItemClick(grid.adapter.getView(0, null, grid), 0, 0)
        val intent = Shadows.shadowOf(home.get()).nextStartedActivity
        assertEquals(DetailActivity::class.java.name, intent.component!!.className)
        val detail = Robolectric.buildActivity(DetailActivity::class.java, intent).setup()
        val find = detail.get().window.decorView.tree().filterIsInstance<TextView>().first { it.text == "Найти раздачи" }
        detail.get().window.decorView.tree().filterIsInstance<TextView>()
            .first { it.text.startsWith("Фильтры раздач") }.performClick()
        val d = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog()
        val controls = d.window!!.decorView.tree()
        val options = controls.filterIsInstance<android.widget.Spinner>()
        options[0].setSelection(Voice.DUB.ordinal)
        options[1].setSelection(4)
        options[2].setSelection(ReleaseOrder.SIZE_ASC.ordinal)
        controls.filterIsInstance<android.widget.EditText>().first().setText("10")
        d.getButton(android.app.AlertDialog.BUTTON_POSITIVE).performClick()
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        find.performClick()
        val next = Shadows.shadowOf(detail.get()).nextStartedActivity
        assertEquals("Метрополис", next.getStringExtra("term"))
        assertEquals(ReleaseFilter(1080, minSeeds = 10, voice = Voice.DUB, order = ReleaseOrder.SIZE_ASC),
            ReleaseFilter.read(next.getBundleExtra("filters")))
        detail.pause().stop().destroy()
        home.pause().stop().destroy()
    }

    @Test @Config(sdk = [35], qualifiers = "w390dp-h830dp-port-mdpi")
    fun searchAndFiltersOnPhone() {
        app.prefs.edit().putBoolean("rutorOn", false).putInt("mode", 2).commit()
        val intent = Intent(app, SearchActivity::class.java).putExtra("term", "Ubuntu")
        val screen = Robolectric.buildActivity(SearchActivity::class.java, intent).setup()
        val views = screen.get().window.decorView.tree().filterIsInstance<TextView>()
        assertTrue(views.any { it.text.toString() == "Ubuntu" })
        views.first { it.text.toString() == "Фильтры" }.performClick()
        val dialog = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog()
        assertTrue(dialog.isShowing)
        assertEquals(6, dialog.window!!.decorView.tree().filterIsInstance<android.widget.Spinner>().size)
        dialog.dismiss()
        screen.pause().stop().destroy()
    }

    @Test @Config(qualifiers = "w960dp-h540dp-land-mdpi")
    fun tvNavigation() {
        app.prefs.edit().putInt("mode", 1).commit()
        val screen = Robolectric.buildActivity(CatalogActivity::class.java).setup()
        val main = screen.get().window.decorView
        val grid = main.tree().filterIsInstance<GridView>().single()
        for (i in 1..100) {
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            if (grid.childCount == 6) break
            Thread.sleep(15)
        }
        assertTrue(screen.get().tv)
        assertEquals(6, grid.numColumns)
        grid.requestFocus()
        grid.setSelection(0)
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        val right = android.view.KeyEvent.KEYCODE_DPAD_RIGHT
        grid.dispatchKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, right))
        grid.dispatchKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, right))
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(1, grid.selectedItemPosition)
        screen.pause().stop().destroy()
    }

    @Test fun guideOffline() {
        val guide = Robolectric.buildActivity(GuideActivity::class.java).setup()
        val texts = guide.get().window.decorView.tree().filterIsInstance<TextView>()
        val filters = texts.first { it.text.contains("Сначала меньший размер") }
        assertEquals(View.GONE, filters.visibility)
        texts.first { it.text.contains("6. Фильтры") }.performClick()
        assertEquals(View.VISIBLE, filters.visibility)
        guide.pause().stop().destroy()
    }

    @Test fun settingsScreen() {
        val settings = Robolectric.buildActivity(CatalogSettings::class.java).setup()
        assertTrue(settings.get().window.decorView.tree().filterIsInstance<TextView>().any { it.text.toString() == API_BASE })
        settings.pause().stop().destroy()
    }
}