// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.app

import io.github.anderewrey.dsmclient.Song
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CatalogTest {
    @get:Rule val temp = TemporaryFolder()

    private fun song(id: Int, path: String) = Song("music_$id", "Title $id", "Artist", "", "", null, null, 200u, "", path, 5000u)

    private val catalog = Catalog(
        mapOf("/music/B" to "B", "/music/a" to "a", "/music/empty" to "empty"),
        listOf(
            song(1, "/music/B/2.mp3"), song(2, "/music/B/live/x.flac"), song(3, "/music/B/1.mp3"),
            song(4, "/music/top.mp3"), song(5, "/music/a/deep/er/y.ogg"), song(6, "/other/z.mp3"),
        ),
        at = 7,
    )

    private fun names(folder: String) = catalog.children(folder)?.map { if (it.folder) it.name + "/" else it.name }

    @Test fun `builds the folders from the paths`() {
        assertEquals(listOf("a/", "B/", "top.mp3"), names(""))
        assertEquals(listOf("live/", "1.mp3", "2.mp3"), names("/B"))
        assertEquals(listOf("er/"), names("/a/deep"))
        assertEquals("music_5" to "audio/ogg", catalog.children("/a/deep/er")!!.single().run { key to mime })
        assertNull(names("/empty"))
        assertEquals(1, catalog.astray)
    }

    @Test fun `gives the songs of a folder, with those within it`() {
        assertEquals(listOf("x.flac", "1.mp3", "2.mp3"), catalog.within("/B").map { it.name })
        assertEquals(catalog.files, catalog.within(""))
        assertEquals(emptyList<NasItem>(), catalog.within("/empty"))
        assertEquals("1.mp3", catalog.song("music_3")?.name)
    }

    @Test fun `tells the folders that hold songs themselves`() {
        assertEquals(listOf("/a/deep/er", "/B", "/B/live"), catalog.holders)
        assertEquals(listOf("1.mp3", "2.mp3"), catalog.songsIn("/B").map { it.name })
    }

    @Test fun `gives the songs in the order of the folders`() =
        assertEquals(listOf("y.ogg", "x.flac", "1.mp3", "2.mp3", "top.mp3"), catalog.files.map { it.name })

    @Test fun `a new list is doubted when it is empty, or lost more than a hundred songs`() {
        fun of(count: Int) = Catalog(mapOf("/music/B" to "B"), List(count) { song(it, "/music/B/$it.mp3") }, at = 7)
        assertEquals(listOf(true, true, false, false), listOf(0, 99, 100, 300).map { of(200).doubts(of(it)) })
        assertEquals(listOf(true, false), listOf(0, 1).map { of(5).doubts(of(it)) })
        assertFalse(of(0).doubts(of(0)))
    }

    @Test fun `comes back the same from the disk`() {
        val file = temp.root.resolve("songs")
        assertNull(Catalog.load(file))
        catalog.save(file)
        val again = Catalog.load(file)!!
        assertTrue(again.sameAs(catalog))
        assertEquals(7, again.at)
        file.writeBytes(file.readBytes().copyOf(100))
        assertNull(Catalog.load(file))
    }

    @Test fun `ids are those of the listings of the NAS`() {
        val tree = NasTree(NasItem("/", "", "dir", folder = true, id = "/"), 1000, { 0 }) {
            catalog.children(it.id.removePrefix("/").let { path -> if (path.isEmpty()) "" else "/$path" })!!
        }
        assertEquals("music_2", tree.find("/B/live/x.flac").key)
        assertEquals("music_4", tree.find("/top.mp3").key)
    }
}
