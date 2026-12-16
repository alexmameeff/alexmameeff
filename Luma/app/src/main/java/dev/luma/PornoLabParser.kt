package dev.luma

import okhttp3.HttpUrl
import okhttp3.OkHttpClient

class PornoLabParser(client: OkHttpClient, root: HttpUrl) : ForumParser(client, root) {
    override val tracker = Tracker.PORNOLAB
    override val rowSelector = "table#tor-tbl tr"
    override val downloadSelector = "a.tr-dl[href], a[href*=dl.php?t=]"
    override val downloadPaths = setOf("/forum/dl.php", "/forum/download.php")
    override fun url(query: String, cursor: Int) = endpoint.newBuilder()
        .addQueryParameter("f[]", "-1").addQueryParameter("o", "1").addQueryParameter("s", "2")
        .addEncodedQueryParameter("nm", cpQuery(query))
        .apply { if (cursor > 0) addQueryParameter("start", cursor.toString()) }.build()
}