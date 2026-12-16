package dev.luma

import android.app.AlertDialog
import android.os.Bundle
import android.text.InputFilter
import android.text.InputType
import android.widget.*

enum class Voice(val label: String, pattern: String = "") {
    ANY("Любой перевод"),
    DUB("Дубляж", """дубляж|дублиров|(?<![\p{L}\d])(?:\d+x)?(?:dub(?:bed)?|дубл?|дб|d)(?![\p{L}\d])"""),
    MULTI("Многоголосый", """многоголос|(?<![\p{L}\d])(?:\d+x)?(?:mvo|пм|пмво|p)(?![\p{L}\d])"""),
    TWO("Двухголосый", """двухголос|(?<![\p{L}\d])(?:\d+x)?(?:dvo|пд|пдво|p2|l2)(?![\p{L}\d])"""),
    ONE("Одноголосый / авторский", """одноголос|авторск\p{L}*\s+перевод|(?<![\p{L}\d])(?:\d+x)?(?:avo|vo|p1|l1)(?![\p{L}\d])"""),
    ORIGINAL("Оригинал", """оригинал|(?<![\p{L}\d])(?:orig(?:inal)?|eng|original audio)(?![\p{L}\d])"""),
    SUBS("Субтитры", """субтитр|(?<![\p{L}\d])(?:subs?|суб)(?![\p{L}\d])"""),
    UNKNOWN("Перевод не указан");

    private val rule = if (pattern.isBlank()) null else Regex(pattern, RegexOption.IGNORE_CASE)
    companion object {
        fun detect(text: String): Set<Voice> = entries.filterTo(linkedSetOf()) {
            it.rule?.containsMatchIn(text) == true
        }.ifEmpty { setOf(UNKNOWN) }
    }
}

enum class Picture(val label: String, pattern: String) {
    ANY("Любой источник видео", ""),
    WEB("WEB-DL / WEBRip", """\bweb[ ._-]?(?:dl|rip)"""),
    BLURAY("Blu-ray / BDRip", """blu[ ._-]?ray|\bb[dr][ ._-]?rip|\bbd(?:25|50|66|100)\b"""),
    REMUX("Remux", """remux"""),
    DVD("DVD / DVDRip", """dvd""");
    private val regex = Regex(pattern, RegexOption.IGNORE_CASE)
    fun accepts(title: String) = this == ANY || regex.containsMatchIn(title)
}

enum class ReleaseOrder(val title: String) {
    SEEDS_DESC("Сначала больше сидов"),
    SEEDS_ASC("Сначала меньше сидов"),
    SIZE_ASC("Сначала меньший размер"),
    SIZE_DESC("Сначала больший размер");

    val ordering: Comparator<Release> get() = when (this) {
        SEEDS_DESC -> compareBy(nullsLast(reverseOrder<Int>())) { r: Release -> r.seeds }
        SEEDS_ASC -> compareBy(nullsLast(naturalOrder<Int>())) { r: Release -> r.seeds }
        SIZE_ASC -> compareBy(nullsLast(naturalOrder<Long>())) { r: Release -> r.bytes }
        SIZE_DESC -> compareBy(nullsLast(reverseOrder<Long>())) { r: Release -> r.bytes }
    }
}

data class ReleaseFilter(
    val quality: Int = 0, val maxGiB: Int = 0, val minSeeds: Int = 0, val source: String = "",
    val voice: Voice = Voice.ANY, val picture: Picture = Picture.ANY, val studio: String = "",
    val order: ReleaseOrder = ReleaseOrder.SEEDS_DESC
) {
    fun accepts(r: Release): Boolean {
        if (source.isNotBlank() && source != r.tracker.name) return false
        if (minSeeds > 0 && (r.seeds ?: -1) < minSeeds) return false
        if (maxGiB > 0 && (r.bytes ?: Long.MAX_VALUE) > maxGiB * 1073741824L) return false
        if (quality != 0 && r.quality != quality) return false
        if (voice != Voice.ANY && voice !in r.voices) return false
        if (!picture.accepts(r.title)) return false
        return studio.isEmpty() || r.title.contains(studio, ignoreCase = true) ||
            r.tracker.label.contains(studio, ignoreCase = true)
    }

    fun brief() = listOfNotNull(
        voice.label.takeUnless { voice == Voice.ANY }, studio.takeIf { it.isNotBlank() },
        if (quality > 0) "${quality}p" else null, picture.label.takeUnless { picture == Picture.ANY },
        if (minSeeds > 0) "↑ $minSeeds+" else null,
        if (maxGiB > 0) "≤ $maxGiB ГиБ" else null,
        Tracker.entries.find { it.name == source }?.label, order.title.takeIf { order != ReleaseOrder.SEEDS_DESC }
    ).joinToString(" · ")

    fun save() = Bundle().apply {
        putInt("q", quality)
        putInt("size", maxGiB)
        putInt("seeds", minSeeds)
        putString("tracker", source)
        putString("voice", voice.name)
        putString("picture", picture.name)
        putString("studio", studio)
        putString("order", order.name)
    }

    companion object {
        fun read(b: Bundle?) = if (b == null) ReleaseFilter() else ReleaseFilter(
            b.getInt("q"), b.getInt("size"), b.getInt("seeds"), b.getString("tracker").orEmpty(),
            Voice.entries.find { it.name == b.getString("voice") } ?: Voice.ANY,
            Picture.entries.find { it.name == b.getString("picture") } ?: Picture.ANY,
            b.getString("studio").orEmpty(),
            ReleaseOrder.entries.find { it.name == b.getString("order") } ?: ReleaseOrder.SEEDS_DESC
        )
        private val sizes = Regex("""(?<!\d)(2160|1440|1080|720|576|480)(?!\d)""")
        private val uhd = Regex("""(?i)\b(?:4k|uhd)\b""")
        private val full = Regex("""(?i)\b(?:full\s*hd|fhd)\b""")
        fun resolution(name: String): Int = sizes.find(name)?.value?.toInt() ?: when {
            uhd.containsMatchIn(name) -> 2160
            full.containsMatchIn(name) -> 1080
            else -> 0
        }
    }
}

internal fun Screen.filterDialog(current: ReleaseFilter, onApply: (ReleaseFilter) -> Unit): AlertDialog {
    val box = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(18), 0, dp(18), dp(12))
    }
    val scroll = ScrollView(this).apply { addView(box) }
    val sizes = listOf(0, 1, 2, 4, 8, 16, 32, 64, 100)
    val levels = listOf(0, 480, 576, 720, 1080, 1440, 2160)
    val sources = Tracker.entries.filter { app.prefs.getBoolean(it.key + "On", it == Tracker.RUTOR) }
    fun option(title: String, labels: List<String>, active: Int): Spinner = with(box) {
        label(title, 14f)
        control(Spinner(context).apply {
            adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, labels)
            setSelection(active.coerceAtLeast(0))
        })
    }
    val voice = option("Перевод", Voice.entries.map { it.label }, current.voice.ordinal)
    val quality = option("Качество", levels.map { when (it) {
        0 -> "Любое разрешение"
        2160 -> "2160p / 4K"
        else -> "${it}p"
    } }, levels.indexOf(current.quality))
    val seeds = with(box) {
        label("Минимум сидов", 14f)
        control(EditText(context).apply {
            setSingleLine()
            inputType = InputType.TYPE_CLASS_NUMBER
            filters = arrayOf(InputFilter.LengthFilter(7))
            hint = "0 · без ограничений"
            if (current.minSeeds > 0) setText(String.format(java.util.Locale.ROOT, "%d", current.minSeeds))
            setSelectAllOnFocus(true)
        })
    }
    val order = option("Сортировка", ReleaseOrder.entries.map { it.title }, current.order.ordinal)
    val studio = with(box) {
        label("Студия или переводчик", 14f)
        control(EditText(context).apply {
            setSingleLine()
            filters = arrayOf(InputFilter.LengthFilter(60))
            hint = "Например, LostFilm или Кубик в Кубе"
            setText(current.studio)
        })
    }
    val picture = option("Источник видео", Picture.entries.map { it.label }, current.picture.ordinal)
    val size = option("Размер", sizes.map { if (it == 0) "Любой" else "До $it ГиБ" }, sizes.indexOf(current.maxGiB))
    val source = option("Трекер", listOf("Все включённые") + sources.map { it.label },
        sources.indexOfFirst { it.name == current.source } + 1)
    with(box) { label("Перевод и качество определяются по названию раздачи. Если данных нет, активное ограничение скроет строку.", 13f) }
    return AlertDialog.Builder(this).setTitle("Фильтры раздач").setView(scroll)
        .setNegativeButton("Отмена", null).setNeutralButton("Сбросить") { _, _ -> onApply(ReleaseFilter()) }
        .setPositiveButton("Применить") { _, _ ->
            onApply(ReleaseFilter(levels[quality.selectedItemPosition], sizes[size.selectedItemPosition],
                seeds.text.toString().toIntOrNull() ?: 0, sources.getOrNull(source.selectedItemPosition - 1)?.name.orEmpty(),
                Voice.entries[voice.selectedItemPosition], Picture.entries[picture.selectedItemPosition],
                studio.text.toString().trim(), ReleaseOrder.entries[order.selectedItemPosition]))
        }.show()
}