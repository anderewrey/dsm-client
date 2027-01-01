// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.app

import android.app.Application
import android.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread

/** What is asked of MusicBrainz and of the Cover Art Archive, and how often. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class WebCoversTest {
    private val blue = Found("id-blue", "Kind of Blue", "Miles Davis", "1959")
    private val live = Found("id-live", "Kind of Blue Live", "Miles Davis", "1960")

    @Test fun `the exact name is enough, and only the names are sent`() {
        val web = FakeWeb { listOf(blue) }
        assertEquals(listOf(blue), web.covers.search(Sought("Kind of Blue (Remastered) [Disc 1]", "Miles Davis")))
        assertEquals(listOf("""+releasegroup:(kind of blue remastered disc 1 kind of blue) releasegroup:"kind of blue"^4 artist:(miles davis)^4"""), web.queries)
        assertEquals(listOf("search: 200, 0 KB in 0 ms"), web.log)
        assertEquals("Test/1 ( here )", web.asked.single().header("User-Agent"))
    }

    @Test fun `the nearest are kept, all from one answer`() {
        val other = Found("id-other", "Blue Train", "Miles Davis Quintet", "")
        val cover = Found("id-cover", "Kind of Blue", "Somebody", "")
        val far = Found("id-far", "Blue", "Joni Mitchell", "")
        fun search(name: String, artist: String, vararg found: Found) = FakeWeb { found.toList() }.run { covers.search(Sought(name, artist)).also { assertEquals(1, asked.size) } }
        assertEquals(listOf(live, blue), search("Kind of Blue", "The Miles Davis", far, other, cover, live, blue))
        assertEquals("another name by them", listOf(other), search("Kind of Blue", "Davis", far, cover, other))
        assertEquals("the same name by somebody", listOf(cover), search("Kind of Blue", "Davis", far, cover))
        assertEquals(emptyList<Found>(), search("Kind of Blue", "The Davis", far, Found("", "Blue", "The Who", "")))
        assertEquals("no artist known", listOf(cover), search("Kind of Blue", "", far, cover))
        val none = FakeWeb()
        none.covers.search(Sought("Blue, Kind of: OR \"2\"", "Davis"))
        assertEquals(listOf("+releasegroup:(blue, kind of or 2 blue, kind of or 2) releasegroup:\"blue, kind of or 2\"^4 artist:(davis)^4"), none.queries)
        assertTrue(none.covers.search(Sought(" ? ", "")).isEmpty())
        assertEquals(1, none.asked.size)
    }

    @Test fun `one search per second, and again when MusicBrainz is busy`() {
        val web = FakeWeb { listOf(blue) }
        repeat(3) { web.covers.search(Sought("Kind of Blue", "")) }
        assertEquals(listOf(1100L, 1100L), web.pauses)
        web.pauses.clear()
        web.statuses += listOf(503, 503)
        assertEquals(listOf(blue), web.covers.search(Sought("Kind of Blue", "")))
        assertEquals(listOf(1100L, 1100L, 1100L), web.pauses)
        web.statuses += List(20) { 503 }
        assertThrows(IOException::class.java) { web.covers.search(Sought("Kind of Blue", "")) }
        assertTrue(web.statuses.isEmpty())
    }

    @Test fun `the one that plays goes before those that wait`() {
        val busy = CountDownLatch(1)
        val web = FakeWeb { query -> if ("zero" in query) busy.await(); listOf(Found(query, query, "x", "")) }
        fun search(name: String, first: Boolean = false) = thread { web.covers.search(Sought(name, ""), first) }
        fun waits(size: Int) { while (web.queries.size < size) Thread.sleep(5) }
        val zero = search("zero", first = true)
        waits(1)
        val others = List(3) { search("other") }
        Thread.sleep(100)
        assertEquals(1, web.queries.size)
        search("played", first = true).join()
        assertTrue("played" in web.queries[1])
        busy.countDown()
        (others + zero).forEach { it.join() }
        assertEquals(5, web.queries.size)
    }

    @Test fun `proposes an album that has an image, and is sure of the same names only`() {
        val web = FakeWeb(mapOf("id-live" to Color.RED, "id-blue" to Color.BLUE)) { listOf(live, blue) }
        web.covers.propose(Sought("Kind Of Blue", "miles davis"))!!.run { assertEquals(blue, of); assertTrue(sure) }
        // By the album alone, it may be one of somebody else.
        assertFalse(web.covers.propose(Sought("Kind Of Blue", ""))!!.sure)
        val other = FakeWeb(mapOf("id-live" to Color.RED)) { listOf(blue, live) }
        other.covers.propose(Sought("Kind Of Blue", "Miles Davis"))!!.run { assertEquals(live, of); assertFalse(sure) }
        assertNull(FakeWeb { listOf(blue) }.covers.propose(Sought("Kind Of Blue", "Miles Davis")))
    }

    @Test fun `what to look for comes from most of the songs, else from the folder`() {
        fun song(album: String?, artist: String?, by: String? = null) = NasItem("", "", "", tags = mapOf("album" to album, "artist" to artist, "album_artist" to by))
        assertEquals(Sought("A", "x"), Sought.of("F", listOf(song("A", "x"), song("A", "x"), song("B", "y"))))
        assertEquals(Sought("A", ""), Sought.of("F", listOf(song("A", "x"), song("A", "y"))))
        assertEquals(Sought("A", "z"), Sought.of("F", listOf(song("A", "x", "z"), song("A", "y", "z"))))
        assertEquals(Sought("F", "x"), Sought.of("F", listOf(song(null, "x"), song("", "x"))))
        for ((name, plain) in listOf("A (Deluxe) [CD 1]" to "A", "A - CD2" to "A", "(What's the Story) Morning Glory?" to "Morning Glory?", "(A)" to "(A)", "Disco" to "Disco")) {
            assertEquals(plain, Sought(name, "").plain)
        }
    }
}
