// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.app

import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** An album to look for. [artist] is empty for a compilation, or when nothing tells. */
data class Sought(val name: String, val artist: String) {
    /** The name without what a shop or a copy adds to it: `(Remastered)`, `[Disc 1]`, `CD 2`. */
    val plain: String
        get() = name.replace(ADDED, " ").replace(DISC, " ").replace(SPACES, " ").trim().ifEmpty { name.trim() }

    companion object {
        private val ADDED = Regex("""\([^()]*\)|\[[^\[\]]*]""")
        private val DISC = Regex("""[\s,:-]*\b(cd|disc|disk)\s*\d+\s*$""", RegexOption.IGNORE_CASE)
        private val SPACES = Regex("""\s+""")

        /** What the songs of a folder say, or its name: only an artist or an album that most of them share. */
        fun of(folder: String, songs: List<NasItem>): Sought {
            fun most(value: (NasItem) -> Any?): String? = songs.mapNotNull { value(it) as? String }.filter { it.isNotBlank() }
                .groupingBy { it }.eachCount().maxByOrNull { it.value }?.takeIf { it.value * 2 > songs.size }?.key
            val album = most { it.tags["album"] } ?: folder
            return Sought(album, most { it.tags["album_artist"] } ?: most { it.tags["artist"] } ?: "")
        }
    }
}

/** An album of MusicBrainz. [id] is the one of its release group: every edition of the album. */
data class Found(val id: String, val title: String, val artist: String, val year: String) {
    /** The same name and the same artist, whatever the case, the accents and the signs. */
    fun isSurely(album: Sought) = album.artist.isNotEmpty() && words(title) == words(album.plain) && words(artist) == words(album.artist)

    /** How near it is: this name by this artist, else another name by them, else this name by somebody. Null for none of the three. */
    fun rank(album: Sought): Int? {
        val named = " ${words(album.plain).joinToString(" ")} " in " ${words(title).joinToString(" ")} "
        val by = (words(album.artist) - "the").any { it in words(artist) }
        return if (named && (by || album.artist.isEmpty())) 0 else if (by || album.artist.isEmpty()) 1 else if (named) 2 else null
    }
}

private fun words(text: String) = java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFD).replace(Regex("\\p{M}"), "")
    .lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() }

/**
 * Looks for the covers of albums in MusicBrainz and the Cover Art Archive, which receive the names asked for. Nothing else is sent, and
 * nothing without the user.
 *
 * MusicBrainz wants one request per second at most, and an app that says what it is and where to write:
 * https://musicbrainz.org/doc/MusicBrainz_API/Rate_Limiting
 */
class WebCovers(
    http: OkHttpClient,
    private val agent: String,
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
    /** How long each answer takes, without the names. */
    private val log: (String) -> Unit = {},
    private val pause: (Long) -> Unit = Thread::sleep,
) {
    private val http = http.newBuilder().callTimeout(30, TimeUnit.SECONDS).build()
    private val turn = ReentrantLock()
    private val noneFirst = turn.newCondition()
    /** How many cannot wait. */
    private var firsts = 0
    private var askedAt: Long? = null

    /**
     * The albums that may be this one, the most likely first. One request for all: its words must be in the name, the exact name and the
     * artist only put an album higher. What is the nearest is chosen here, and the rest left out. One that is [first] goes before the others that wait.
     */
    fun search(album: Sought, first: Boolean = false): List<Found> {
        if (query(album.name).isEmpty()) return emptyList()
        val plain = query(album.plain)
        val by = query(album.artist).let { if (it.isEmpty()) "" else " artist:($it)^4" }
        val found = ask("+releasegroup:(${query(album.name)} $plain) releasegroup:\"$plain\"^4$by", first).groupBy { it.rank(album) }
        return (0..2).firstNotNullOfOrNull { found[it] }.orEmpty().take(MOST)
    }

    /** Without the signs that mean something in a query, and in small letters: AND, OR and NOT do too. */
    private fun query(text: String) = text.lowercase().replace(Regex("""[-+&|!(){}\[\]^"~*?:\\/]+"""), " ").replace(Regex("\\s+"), " ").trim()

    /** The likeliest album that has an image, and this image. Few are tried. */
    fun propose(album: Sought, first: Boolean = false): Proposal? {
        val found = search(album, first)
        for (one in found.sortedByDescending { it.isSurely(album) }.take(3)) image(one, 250)?.let { return Proposal(one, it, one.isSurely(album)) }
        return null
    }

    class Proposal(val of: Found, val image: ByteArray, val sure: Boolean)

    /** The image to keep. Not every album has the largest. */
    fun large(of: Found): ByteArray = image(of, 1200) ?: image(of, 500) ?: throw IOException("Cover Art Archive: no image any more")

    private fun ask(query: String, first: Boolean): List<Found> {
        if (!first) return ask(query) { while (firsts > 0) noneFirst.await() }
        turn.withLock { firsts++ }
        try {
            return ask(query) {}
        } finally {
            turn.withLock { if (--firsts == 0) noneFirst.signalAll() }
        }
    }

    private fun ask(query: String, others: () -> Unit): List<Found> {
        val url = "https://musicbrainz.org/ws/2/release-group".toHttpUrl().newBuilder()
            .addQueryParameter("query", query).addQueryParameter("fmt", "json").addQueryParameter("limit", "$ASKED").build()
        repeat(TRIES) { time ->
            takeTurn(others)
            val (status, body) = get(url.toString(), "search" + if (time > 0) ", try ${time + 1}" else "")
            if (status == 200) return read(String(body))
            // Too many requests, mostly of everybody together: it then says to come back after one second, which is the next turn.
            if (status != 503 && status != 429) throw IOException("MusicBrainz: HTTP $status")
        }
        throw IOException("MusicBrainz is busy")
    }

    private fun takeTurn(others: () -> Unit) = turn.withLock {
        others()
        askedAt?.let { last -> (last + EVERY_MS - now()).let { if (it > 0) pause(it) } }
        askedAt = now()
    }

    private fun read(answer: String): List<Found> = try {
        val groups = JSONObject(answer).getJSONArray("release-groups")
        List(groups.length()) { n ->
            val group = groups.getJSONObject(n)
            val credit = group.optJSONArray("artist-credit")
            val artist = (0 until (credit?.length() ?: 0)).joinToString("") { credit!!.getJSONObject(it).run { optString("name") + optString("joinphrase") } }
            Found(group.getString("id"), group.getString("title"), artist, group.optString("first-release-date").take(4))
        }
    } catch (e: org.json.JSONException) {
        throw IOException("MusicBrainz: an answer that cannot be read")
    }

    /** The front of an album, [side] pixels wide: 250, 500 or 1200. Null if there is none. */
    fun image(of: Found, side: Int): ByteArray? {
        val (status, body) = get("https://coverartarchive.org/release-group/${of.id}/front-$side", "image of $side")
        return if (status == 200) body else if (status == 404) null else throw IOException("Cover Art Archive: HTTP $status")
    }

    private fun get(url: String, what: String): Pair<Int, ByteArray> {
        val start = now()
        try {
            return http.newCall(Request.Builder().url(url).header("User-Agent", agent).build()).execute().use { it.code to it.body!!.bytes() }
                .also { log("$what: ${it.first}, ${it.second.size / 1000} KB in ${now() - start} ms") }
        } catch (e: IOException) {
            log("$what: ${e::class.simpleName} in ${now() - start} ms")
            throw e
        }
    }

    companion object {
        const val MOST = 8
        private const val ASKED = 25
        private const val TRIES = 20
        private const val EVERY_MS = 1100L
    }
}
