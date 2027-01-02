// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.app

import android.graphics.Bitmap
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.io.ByteArrayOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch

/** MusicBrainz and the Cover Art Archive, in the test itself. [found] gives the albums for a query, [images] the color of the image of each. */
class FakeWeb(private val images: Map<String, Int> = emptyMap(), private val found: (query: String) -> List<Found> = { emptyList() }) {
    val asked = CopyOnWriteArrayList<Request>()
    val queries get() = asked.mapNotNull { it.url.queryParameter("query") }

    /** The statuses of the next answers, before the right ones. */
    val statuses = ArrayDeque<Int>()

    /** The large images come once it is open. */
    @Volatile var large: CountDownLatch? = null

    private val http = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request().also { asked += it }
        if (request.url.encodedPath.endsWith("-1200")) large?.await()
        val status = synchronized(statuses) { statuses.removeFirstOrNull() }
        val body: ByteArray? = when {
            status != null -> null
            request.url.host == "musicbrainz.org" -> found(request.url.queryParameter("query")!!).joinToString(",", """{"release-groups":[""", "]}") {
                """{"id":"${it.id}","title":"${it.title}","first-release-date":"${it.year}","artist-credit":[{"name":"${it.artist}"}]}"""
            }.toByteArray()
            request.url.host == "coverartarchive.org" -> request.url.pathSegments.let { (_, id, size) -> images[id]?.let { image(it, size.substringAfter('-').toInt()) } }
            else -> error("nothing else may be asked: ${request.url}")
        }
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("").code(status ?: if (body == null) 404 else 200)
            .body((body ?: ByteArray(0)).toResponseBody("x/y".toMediaType())).build()
    }.build()

    val log = CopyOnWriteArrayList<String>()
    val pauses = CopyOnWriteArrayList<Long>()
    private var time = 0L
    val covers = WebCovers(http, "Test/1 ( here )", { time }, { log += it }) { pauses += it; time += it }

    companion object {
        fun image(color: Int, side: Int): ByteArray = ByteArrayOutputStream().also {
            Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }.compress(Bitmap.CompressFormat.PNG, 100, it)
        }.toByteArray()
    }
}
