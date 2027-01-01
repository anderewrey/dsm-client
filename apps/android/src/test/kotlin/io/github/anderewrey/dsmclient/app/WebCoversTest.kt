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

/** What is asked of MusicBrainz and of the Cover Art Archive, and how often. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class WebCoversTest {
    private val blue = Found("id-blue", "Kind of Blue", "Miles Davis", "1959")
    private val live = Found("id-live", "Kind of Blue Live", "Miles Davis", "1960")

    @Test fun `the exact name is enough, and only the names are sent`() {
        val web = FakeWeb { listOf(blue) }
        assertEquals(listOf(blue), web.covers.search(Sought("Kind of Blue (Remastered) [Disc 1]", "Miles Davis")))
        assertEquals(listOf("""releasegroup:"kind of blue" AND artist:(miles davis)"""), web.queries)
        assertEquals("Test/1 ( here )", web.asked.single().header("User-Agent"))
    }

    @Test fun `a wider search when the exact name finds nothing, then without the artist`() {
        val web = FakeWeb { if ("(blue, kind of or 2)" in it) listOf(blue) else emptyList() }
        assertEquals(listOf(blue), web.covers.search(Sought("Blue, Kind of: OR \"2\"", "Davis")))
        val none = FakeWeb()
        assertTrue(none.covers.search(Sought("Blue, Kind", "Davis")).isEmpty())
        assertEquals(
            listOf("releasegroup:\"blue, kind\" AND artist:(davis)", "releasegroup:(blue, kind) AND artist:(davis)", "releasegroup:\"blue, kind\""),
            none.queries,
        )
        assertTrue(none.covers.search(Sought(" ? ", "")).isEmpty())
        assertEquals(3, none.asked.size)
    }

    @Test fun `one search per second, and again when MusicBrainz is busy`() {
        val web = FakeWeb { listOf(blue) }
        repeat(3) { web.covers.search(Sought("Kind of Blue", "")) }
        assertEquals(listOf(1100L, 1100L), web.pauses)
        web.pauses.clear()
        web.statuses += listOf(503, 503)
        assertEquals(listOf(blue), web.covers.search(Sought("Kind of Blue", "")))
        assertEquals(listOf(1100L, 2000L, 4000L), web.pauses)
        web.statuses += List(4) { 503 }
        assertThrows(IOException::class.java) { web.covers.search(Sought("Kind of Blue", "")) }
        assertTrue(web.statuses.isEmpty())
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
