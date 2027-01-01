// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.app

import io.github.anderewrey.dsmclient.Song
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

/** What the Explore screen compares. */
class ExploreTest {
    private fun told(n: Int) = Told(Told.Kind.SONG, "$n", "music_$n", "/music/A/$n.mp3")

    @Test fun `reads every page`() = runBlocking {
        val asked = mutableListOf<UInt>()
        val answer = NasReport.all { from -> asked += from; (from.toInt() until minOf(from.toInt() + 2, 5)).map(::told) to 5u }
        assertEquals(listOf(0u, 2u, 4u), asked)
        assertEquals(listOf("0.mp3", "1.mp3", "2.mp3", "3.mp3", "4.mp3"), answer.items.map { it.name })
    }

    @Test fun `stops when the NAS gives less than it announces`() = runBlocking {
        val answer = NasReport.all { from -> (if (from == 0u) listOf(told(1)) else emptyList()) to 9u }
        assertEquals(1 to 9, answer.items.size to answer.total)
    }

    @Test fun `a name that begins with brackets comes first, and accents change nothing`() {
        fun order(of: Told.Kind, items: List<Told>) = NasReport.ordered(Told(of, ""), items).map { it.title }
        // As the NAS sorts them: the brackets left out.
        val names = listOf("Elbow", "Étoile", "()Mix", "mono", "Zappa", "(a)", "1994", "_old")
        for ((of, kind) in listOf(Told.Kind.FOLDER to Told.Kind.FOLDER, Told.Kind.ALBUMS to Told.Kind.ALBUM, Told.Kind.ARTISTS to Told.Kind.ARTIST, Told.Kind.PLAYLISTS to Told.Kind.PLAYLIST))
            assertEquals(listOf("()Mix", "(a)", "1994", "_old", "Elbow", "Étoile", "mono", "Zappa"), order(of, names.map { Told(kind, it) }))
        val songs = listOf(Told(Told.Kind.SONG, "A", "1", "/m/2.mp3"), Told(Told.Kind.SONG, "B", "2", "/m/1.mp3"))
        assertEquals(listOf("z", "B", "A"), order(Told.Kind.FOLDER, songs + Told(Told.Kind.FOLDER, "z")))
        assertEquals(listOf("A", "B"), order(Told.Kind.ALBUM, songs))
        assertEquals(listOf("A", "B"), order(Told.Kind.PLAYLIST, songs))
    }

    @Test fun `tells what one side lacks`() {
        assertEquals(listOf("b", "a") to listOf("c"), NasReport.differences(listOf("a", "b", "a"), listOf("a", "c")))
    }

    @Test fun `shows the list on the phone without the NAS`() {
        fun song(id: Int, path: String, artist: String, album: String, albumArtist: String) = Song("music_$id", "T$id", artist, album, albumArtist, null, null, 200u, "", path, 5000u)
        val catalog = Catalog(
            mapOf("/music/b" to "b", "/music/A" to "A"),
            listOf(
                song(1, "/music/b/2.mp3", "x", "One", "x"), song(2, "/music/b/Live/1.mp3", "y", "Mix", ""), song(3, "/music/b/1.mp3", "x", "One", "x"),
                song(4, "/music/top.mp3", "z", "", ""), song(5, "/music/A/bb/c.mp3", "x", "Mix", ""),
            ),
            at = 7,
        )
        fun names(of: Told) = NasReport.local(catalog, of)!!.items.map { it.name }
        assertEquals(listOf("A", "b", "top.mp3"), names(Told(Told.Kind.FOLDER, "Folders")))
        val b = NasReport.local(catalog, Told(Told.Kind.FOLDER, "Folders"))!!.items[1]
        assertEquals(listOf("Live", "1.mp3", "2.mp3"), names(b))
        assertEquals("/music/b/Live", NasReport.local(catalog, b)!!.items[0].path)
        assertEquals(listOf("", "Mix", "One"), names(Told(Told.Kind.ALBUMS, "")))
        assertEquals(listOf("", "x"), names(Told(Told.Kind.ARTISTS, "")))
        assertEquals(listOf("Mix", "One"), names(Told(Told.Kind.ARTIST, "x")))
        assertEquals(listOf("1.mp3", "2.mp3"), names(Told(Told.Kind.ALBUM, "One", albumArtist = "x")))
        assertEquals(null, NasReport.local(catalog, Told(Told.Kind.PLAYLISTS, "")))
        assertEquals(listOf("music_1", "music_3"), catalog.album("One", "x").map { it.key }.sorted())
        assertEquals(listOf("music_1", "music_3", "music_5"), catalog.artist("x").map { it.key }.sorted())
    }

    @Test fun `what the players asked of a folder and of what is in it`() {
        for (id in listOf("/", "/A", "/A/1.mp3", "/A/B", "/A/B/2.mp3", "/A/1.mp3")) PlayerCalls.add("player", id, "open", "ok")
        assertEquals(listOf("/A/1.mp3", "/A/B", "/A"), PlayerCalls.about("/A").map { it.id })
        assertEquals(listOf("/A", "/"), PlayerCalls.about("/").map { it.id })
    }
}
