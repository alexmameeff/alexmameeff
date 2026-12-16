package dev.luma

import android.os.Bundle
import android.text.util.Linkify
import android.view.View
import android.widget.ScrollView

class GuideActivity : Screen() {
    private val expanded = mutableSetOf<Int>()
    private lateinit var scroll: ScrollView

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val sections = assets.open("Realme.md").bufferedReader().use { it.readText() }
            .replace("\r\n", "\n").trim().split("\n## ")
        expanded.addAll(state?.getIntArray("expanded")?.toList() ?: listOf(0))
        with(column(true)) {
            scroll = parent as ScrollView
            val intro = sections.first().removePrefix("# ")
            label(intro.substringBefore("\n"), 24f)
            label(intro.substringAfter("\n").trim(), 16f)
            sections.drop(1).forEachIndexed { i, section ->
                val title = section.substringBefore("\n")
                val header = button(title) {}
                val body = label(section.substringAfter("\n").trim(), 16f).apply {
                    setLineSpacing(dp(3).toFloat(), 1f)
                    setLinkTextColor(0xff6fffe1.toInt())
                    Linkify.addLinks(this, Linkify.WEB_URLS)
                }
                fun render() {
                    body.visibility = if (i in expanded) View.VISIBLE else View.GONE
                    header.text = getString(R.string.guide_section, if (i in expanded) "−" else "+", title)
                }
                header.setOnClickListener {
                    if (!expanded.add(i)) expanded.remove(i)
                    render()
                }
                render()
            }
            button("Вернуться к настройкам") { finish() }
        }
        if (state != null) scroll.post { scroll.scrollTo(0, state.getInt("scroll")) }
    }

    override fun onSaveInstanceState(out: Bundle) {
        out.putIntArray("expanded", expanded.toIntArray())
        out.putInt("scroll", scroll.scrollY)
        super.onSaveInstanceState(out)
    }
}