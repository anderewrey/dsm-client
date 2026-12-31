// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.FileNotFoundException

class NasTreeTest {
    private val nas = mutableMapOf(
        "root" to listOf(dir("dir_1", "()Mix"), dir("dir_2", "AC/DC")),
        "dir_1" to listOf(song("music_1", "a.mp3"), song("music_2", "a.mp3"), song("music_3", "50% [live].flac")),
        "dir_2" to emptyList(),
    )
    private val asked = mutableListOf<String>()
    private var time = 0L

    private fun dir(key: String, name: String) = NasItem(key, name, "dir", folder = true)
    private fun song(key: String, name: String) = NasItem(key, name, "audio/mpeg")
    private fun tree() = NasTree(dir("root", "NAS").copy(id = "/"), 1000, { time }) { asked += it.key; nas.getValue(it.key) }

    @Test fun `ids are the path, with the extension`() {
        val tree = tree()
        val folders = tree.children(tree.find("/"))
        assertEquals(listOf("/()Mix", "/AC-DC"), folders.map { it.id })
        assertEquals(
            listOf("/()Mix/a.mp3", "/()Mix/a (2).mp3", "/()Mix/50% [live].flac"),
            tree.children(folders[0]).map { it.id },
        )
    }

    @Test fun `finds an id again after a restart`() {
        assertEquals("music_2", tree().find("/()Mix/a (2).mp3").key)
        assertEquals(listOf("root", "dir_1"), asked)
    }

    @Test fun `opening a known song asks for no listing, and an old one is listed again`() {
        val tree = tree()
        tree.find("/()Mix/a.mp3")
        asked.clear()
        time = 5000
        assertEquals("music_1", tree.find("/()Mix/a.mp3").key)
        assertEquals(emptyList<String>(), asked)
        nas["dir_1"] = listOf(song("music_9", "a.mp3"))
        tree.children(tree.find("/()Mix"))
        assertEquals("music_9", tree.find("/()Mix/a.mp3").key)
    }

    @Test fun `a folder contains what is under it, not its neighbours`() {
        val tree = tree()
        val mix = "/()Mix"
        for (inside in listOf(mix, "$mix/a.mp3", "$mix/Live (2004)/b.mp3")) assertTrue(inside, tree.contains(mix, inside))
        for (outside in listOf("/Chemical Brothers", "/()Mix 2", "/()Mix 2/a.mp3", "/()Mi", "/", "playlists:/()Mix")) {
            assertFalse(outside, tree.contains(mix, outside))
        }
        assertFalse(tree.contains("/Chemical Brothers", mix))
        assertTrue(tree.contains("/", mix))
        assertTrue(tree.contains("/", "/"))
        assertFalse("another root", tree.contains("/", "playlists:/Rock"))
    }

    @Test fun `a playlist has its order, and ids that do not depend on it`() {
        var songs = listOf(song("music_2", "b.mp3"), song("music_1", "a.mp3"), song("music_2", "b.mp3"))
        val tree = NasTree(dir("root", "").copy(id = "playlists:"), 1000, { time }) {
            if (it.key == "root") listOf(dir("playlist_1", "Rock")) else ranked(songs)
        }
        assertEquals("playlist_1", tree.find("playlists:/Rock").key)
        val listed = tree.children(tree.find("playlists:/Rock"))
        assertEquals(listOf("001 b.mp3", "002 a.mp3", "003 b (2).mp3"), listed.map { it.rank + it.name })
        assertEquals("playlists:/Rock/a.mp3", listed[1].id)
        assertEquals("music_2", tree.find("playlists:/Rock/b (2).mp3").key)
        songs = songs.drop(1)
        time = 5000
        assertEquals("playlists:/Rock/a.mp3", tree.children(tree.find("playlists:/Rock"))[0].id)
        assertEquals("0001 ", ranked(List(1000) { songs[0] })[0].rank)
        assertTrue("playlists:/Rock" in tree)
        assertFalse("/Rock" in tree)
    }

    @Test fun `says so when a song is gone`() {
        assertThrows(FileNotFoundException::class.java) { tree().find("/()Mix/b.mp3") }
        assertThrows(FileNotFoundException::class.java) { tree().find("dir_378") }
    }
}
