package dev.luma

import okhttp3.HttpUrl
import okhttp3.OkHttpClient

class NnmClubParser(client: OkHttpClient, root: HttpUrl) : ForumParser(client, root) {
    override fun external(url: HttpUrl) = url.host == "bulk.${root.host}" && url.encodedPath == "/download.php"
    override val tracker = Tracker.NNM
    override val rowSelector = "table.forumline tr, tr.prow1, tr.prow2"
    override val downloadSelector = "a[href*=download.php?id=]"
    override val downloadPaths = setOf("/forum/download.php")
    override fun url(query: String, cursor: Int) = endpoint.newBuilder()
        .addEncodedQueryParameter("nm", cpQuery(query))
        .apply { if (cursor > 0) addQueryParameter("start", cursor.toString()) }.build()
}