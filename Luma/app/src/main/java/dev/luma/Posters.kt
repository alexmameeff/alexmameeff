package dev.luma

import android.graphics.*
import android.util.LruCache
import android.widget.ImageView
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.Request

internal fun posterUrl(base: String, path: String, large: Boolean): HttpUrl? {
    if (!path.matches(Regex("""/[a-zA-Z0-9_-]+\.(jpg|png|webp)"""))) return null
    val size = if (large) "w342" else "w185"
    return mirror(base)?.resolve("t/p/$size$path")
}

class Posters(private val app: Luma) {
    private val slots = Semaphore(3)
    private val memory = object : LruCache<String, Bitmap>(8 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }

    fun clear() = memory.evictAll()
    fun bind(scope: CoroutineScope, view: ImageView, film: Film, large: Boolean = false) {
        (view.tag as? Job)?.cancel()
        view.tag = null
        val url = posterUrl(app.prefs.getString("art", ART_BASE).orEmpty(), film.poster, large)
        if (url == null && film.kind == "release") {
            view.setImageDrawable(null)
            view.setBackgroundColor(0xff173a45.toInt())
            view.setImageResource(R.drawable.icon)
            return
        }
        val key = url?.toString() ?: "art/${film.key}"
        memory.get(key)?.let { view.setImageBitmap(it); return }
        view.setImageDrawable(null)
        view.setBackgroundColor(0xff1b293e.toInt())
        view.tag = scope.launch {
            val bitmap = withContext(Dispatchers.IO) {
                slots.withPermit {
                    memory.get(key) ?: try {
                        if (url == null) illustration(film.id) else load(url, key)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        null
                    }
                }
            }
            ensureActive()
            if (bitmap != null) {
                memory.put(key, bitmap)
                view.setImageBitmap(bitmap)
            }
        }
    }

    private suspend fun load(url: HttpUrl, key: String): Bitmap? {
        val stored = app.library.image(key)
        val data = stored ?: app.client.newBuilder().cookieJar(CookieJar.NO_COOKIES).followRedirects(false)
            .build().readBody(Request.Builder().url(url).build()) { bytes, _, _ -> bytes }
        val info = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(data, 0, data.size, info)
        if (info.outWidth !in 1..1024 || info.outHeight !in 1..1600) return null
        val bitmap = BitmapFactory.decodeByteArray(data, 0, data.size, BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.RGB_565
            inSampleSize = if (info.outWidth > 600) 2 else 1
        }) ?: return null
        if (stored == null) app.library.storeImage(key, data)
        return bitmap
    }
}

private fun illustration(id: Long): Bitmap {
    val index = (id % 6).toInt().let { if (it < 0) -it else it }
    val sky = intArrayOf(0xff62a9bd.toInt(), 0xffffa451.toInt(), 0xff397eac.toInt(),
        0xffd85c42.toInt(), 0xff913442.toInt(), 0xff44af9e.toInt())[index]
    val ink = 0xff101c30.toInt()
    val paper = 0xffffe6b4.toInt()
    val bitmap = Bitmap.createBitmap(300, 450, Bitmap.Config.RGB_565)
    val canvas = Canvas(bitmap)
    val p = Paint(Paint.ANTI_ALIAS_FLAG)
    fun rect(x: Int, y: Int, w: Int, h: Int, color: Int = ink) {
        p.color = color
        canvas.drawRect(x.toFloat(), y.toFloat(), (x+w).toFloat(), (y+h).toFloat(), p)
    }
    fun dot(x: Int, y: Int, r: Int, color: Int = ink) {
        p.color = color
        canvas.drawCircle(x.toFloat(), y.toFloat(), r.toFloat(), p)
    }
    fun triangle(x: Int, y: Int, width: Int, height: Int, color: Int) {
        p.color = color
        canvas.drawPath(Path().apply {
            moveTo(x.toFloat(), y.toFloat()); rLineTo(width.toFloat(), height.toFloat())
            rLineTo(-2f * width, 0f); close()
        }, p)
    }
    canvas.drawColor(sky)
    dot(150, 174, 111, paper)
    when (index) {
        1 -> {
            for (i in 0..8) {
                val h = listOf(146, 92, 185, 220, 265, 206, 136, 184, 101)[i]
                rect(i*35, 370-h, 28, h)
                for (j in 1 until h/19) rect(i*35+5, 370-h+19*j, 17, 3, sky)
            }
            triangle(154, 27, 13, 81, ink)
        }
        2 -> {
            dot(114, 133, 24, 0xffebc988.toInt()); dot(190, 201, 38, 0xffebc988.toInt())
            for (i in 1..22) dot((i*97)%300, (i*i*13)%320, 2, paper)
            canvas.rotate(33f, 145f, 219f)
            triangle(145, 187, 45, 106, ink); rect(125, 132, 40, 135)
            triangle(145, 83, 20, 50, ink); dot(145, 170, 11, sky)
            triangle(145, 360, 15, -87, paper); canvas.rotate(-33f, 145f, 219f)
        }
        3 -> {
            rect(0, 318, 300, 11); rect(21, 167, 96, 119); rect(110, 214, 156, 72)
            rect(39, 183, 56, 42, sky); rect(10, 156, 117, 12)
            rect(207, 161, 23, 68); rect(195, 151, 47, 14)
            for (i in 0..4) dot(220-i*39, 120-i*20, 12+i*5)
            for (i in 0..2) { dot(61+i*84, 284, 35); dot(61+i*84, 284, 22, sky); dot(61+i*84, 284, 7) }
        }
        4 -> {
            for (i in 0..2) {
                val y = if (i == 1) 55 else 126
                val x = 74 + 76*i
                triangle(x, y, 39, 105, ink); rect(x-29, y+100, 58, 245)
                rect(x-5, y+122, 10, 43, sky)
            }
            triangle(127, 255, 220, 125, ink)
        }
        5 -> {
            canvas.rotate(-40f, 160f, 190f); rect(146, 225, 28, 158)
            canvas.rotate(40f, 160f, 190f)
            dot(129, 159, 98); dot(129, 159, 81, sky)
            dot(129, 159, 62, paper); dot(129, 159, 36); dot(142, 148, 10, paper)
        }
        else -> {
            triangle(205, 114, 159, 230, ink); triangle(205, 114, 48, 69, Color.WHITE)
            triangle(70, 159, 161, 204, 0xff21445a.toInt()); triangle(70, 159, 42, 54, paper)
            for (i in 0..9) triangle(i*34, 273+i%3*17, 26, 104, ink)
        }
    }
    rect(0, 365, 300, 85)
    for (i in 0..11) rect(10+i*24, 421, 13, 13, sky)
    p.color = paper
    p.textSize = 18f
    p.isFakeBoldText = true
    canvas.drawText(if (id < 0) "L U M A    /    0${-id}" else "L U M A", 18f, 398f, p)
    return bitmap
}
