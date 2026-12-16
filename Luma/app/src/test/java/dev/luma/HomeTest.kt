package dev.luma

import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.TextView
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[30], application=Luma::class)
@LooperMode(LooperMode.Mode.PAUSED)
class HomeTest {
    private fun View.tree(): List<View> = listOf(this) + if (this is ViewGroup)
        (0 until childCount).flatMap { getChildAt(it).tree() } else emptyList()
    private val app get() = RuntimeEnvironment.getApplication() as Luma

    @Test fun selectedTopicOpensExactRelease() {
        val topic = RankedTopic("123", "Демо / Demo [2026] 1080p", 105, false)
        val detail = Robolectric.buildActivity(DetailActivity::class.java,
            android.content.Intent(app, DetailActivity::class.java)
                .putExtra("film",topic.fallback().encode()).putExtra("topic",topic.id)
                .putExtra("releaseTitle",topic.full)).setup()
        detail.get().window.decorView.tree().filterIsInstance<TextView>()
            .first { it.text == "Открыть раздачу RuTracker" }.performClick()
        val next = Shadows.shadowOf(detail.get()).nextStartedActivity
        assertEquals(SearchActivity::class.java.name, next.component!!.className)
        assertEquals("123",next.getStringExtra("topic"))
        assertEquals("Демо",next.getStringExtra("term"))
        assertEquals(topic.full,next.getStringExtra("releaseTitle"))
        detail.pause().stop().destroy()
    }

    @Test fun historyAndOfflineActions() {
        app.library.toggle(classics[2], Shelf.WATCHED)
        val home = Robolectric.buildActivity(HomeActivity::class.java).setup()
        val root = home.get().window.decorView
        val rails = root.tree().filterIsInstance<HorizontalScrollView>()
        assertEquals(4, rails.size)
        for (i in 1..50) {
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            if (rails.last().visibility == View.VISIBLE) break
            Thread.sleep(10)
        }
        assertTrue(rails.last().tree().filterIsInstance<TextView>().any { it.text == classics[2].title })
        val labels = root.tree().filterIsInstance<TextView>()
        labels.first { it.text.contains("Подключить RuTracker") }.performClick()
        val sources = Shadows.shadowOf(home.get()).nextStartedActivity
        assertEquals(MainActivity::class.java.name,sources.component!!.className)
        assertEquals("RUTRACKER",sources.getStringExtra("expand"))
        labels.first { it.text == "История" }.performClick()
        assertEquals("WATCHED",Shadows.shadowOf(home.get()).nextStartedActivity.getStringExtra("shelf"))
        home.pause().stop().destroy()
    }

    @Test @Config(qualifiers="w960dp-h540dp-land-mdpi") fun remoteNavigation() {
        app.prefs.edit().putInt("mode",1).apply()
        val home = Robolectric.buildActivity(HomeActivity::class.java).setup()
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        val rail = home.get().window.decorView.tree().filterIsInstance<HorizontalScrollView>().first()
        val cards = rail.getChildAt(0) as ViewGroup
        assertEquals(6, cards.childCount)
        val first = cards.getChildAt(0)
        first.requestFocus()
        assertTrue(first.isFocused)
        assertSame(cards.getChildAt(1), first.focusSearch(View.FOCUS_RIGHT))
        first.performClick()
        val target = Shadows.shadowOf(home.get()).nextStartedActivity
        assertEquals(classics[0],Film.decode(target.getStringExtra("film")!!))
        home.pause().stop().destroy()
    }
}
