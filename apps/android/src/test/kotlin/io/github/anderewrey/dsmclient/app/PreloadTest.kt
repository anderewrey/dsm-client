// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.app

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import kotlin.random.Random

/** Songs that the user asks for in Explore, downloaded by [Preload]. */
class PreloadTest {
    @get:Rule val temp = TemporaryFolder()

    private val songs = (1..6).associate { "music_$it" to Random(it).nextBytes(400_500) }
    private val asked = mutableListOf<String>()
    private var time = 1_000_000_000_000L
    private var limit = 1_000_000_000L
    private var before: (String, Long) -> Unit = { _, _ -> }
    private lateinit var cache: SongCache
    private lateinit var list: PreloadList

    @Before fun open() {
        cache = SongCache(ScanStore(temp.root.resolve("scan")) { time }, MediaStore(temp.root.resolve("media"), blockSize = BLOCK) { time }, { time }) { limit }
        list = PreloadList(temp.root.resolve("preload")) { time }
    }

    private fun item(n: Int) = NasItem("music_$n", "$n.mp3", "audio/mpeg", size = 400_500, id = "/$n.mp3")
    private fun here(n: Int) = cache.here(item(n))
    private fun add(vararg n: Int) = list.add(n.map { "music_$it" })

    private fun preload(answers: () -> Boolean = { true }) = Preload(
        list, cache, { key -> key.takeIf(songs::containsKey)?.let { item(it.substringAfter('_').toInt()) } },
        blockSize = BLOCK, pauseMs = 1, patienceMs = 20, answers = answers,
    ) { song, from, to ->
        before(song, from)
        asked += "$song ${from / BLOCK}"
        val bytes = songs.getValue(song)
        Block(bytes.copyOfRange(from.toInt(), minOf(to + 1, bytes.size.toLong()).toInt()), bytes.size.toLong())
    }

    private fun bytes(n: Int): ByteArray {
        val media = cache.media.open(item(n))!!
        return ByteArray(media.total.toInt()).also { assertTrue(media.read(0, it.size, it)); media.release() }
    }

    @Test fun `songs become whole, in the order asked`() {
        add(2, 1)
        assertEquals(Preload.End.DONE, preload().run())
        assertEquals(SongCache.Here.WHOLE, here(1))
        assertArrayEquals(songs.getValue("music_2"), bytes(2))
        assertEquals("music_2 0", asked.first())
        assertEquals(SongCache.Here.NOT, here(3))
        assertEquals(0, list.left)
        assertFalse(temp.root.resolve("preload").exists())
    }

    @Test fun `what is here is not asked again`() {
        val media = cache.media.keep(item(1), 400_500)!!
        media.write(0, Block(songs.getValue("music_1").copyOf(BLOCK), 400_500))
        media.write(5, Block(songs.getValue("music_1").copyOfRange(5 * BLOCK, 6 * BLOCK), 400_500))
        media.release()
        assertEquals(SongCache.Here.PART, here(1))
        add(1)
        preload().run()
        assertEquals("music_1 1", asked[0])
        assertEquals("music_1 6", asked[1])
        assertArrayEquals(songs.getValue("music_1"), bytes(1))
        asked.clear()
        add(1)
        preload().run()
        assertEquals(emptyList<String>(), asked)
    }

    @Test fun `stopped, it goes on from there after a restart`() {
        add(1, 2)
        lateinit var first: Preload
        before = { song, from -> if (song == "music_2" && from > 0) first.stop() }
        first = preload()
        assertEquals(Preload.End.STOPPED, first.run())
        before = { _, _ -> }
        open()
        assertEquals(1, list.left)
        assertEquals(SongCache.Here.PART, here(2))
        asked.clear()
        assertEquals(Preload.End.DONE, preload().run())
        assertTrue(asked.none { it == "music_2 0" })
        assertArrayEquals(songs.getValue("music_2"), bytes(2))
    }

    @Test fun `old songs make room, those asked for do not`() {
        limit = 1_500_000
        add(1, 2)
        preload().run()
        time += 1000
        add(3, 4, 5, 6)
        cache.media.played(item(2))
        assertEquals(Preload.End.FULL, preload().run())
        assertEquals(SongCache.Here.NOT, here(1))
        assertEquals(SongCache.Here.WHOLE, here(2))
        assertEquals(SongCache.Here.WHOLE, here(3))
        assertEquals(SongCache.Here.WHOLE, here(4))
        assertEquals(SongCache.Here.NOT, here(5))
        assertEquals(2, list.left)
    }

    @Test fun `a lost NAS is waited for, a song it refuses is left out`() {
        add(1, 2, 3)
        var lost = 3
        before = { song, from ->
            if (song == "music_1" && from > 0 && lost > 0 || song == "music_2") throw IOException()
        }
        val preload = preload { lost-- <= 1 }
        assertEquals(Preload.End.DONE, preload.run())
        assertEquals(1, preload.failed)
        assertEquals(listOf(SongCache.Here.WHOLE, SongCache.Here.NOT, SongCache.Here.WHOLE), listOf(1, 2, 3).map(::here))

        add(4)
        before = { _, _ -> throw IOException() }
        assertEquals(Preload.End.FAILED, preload { false }.run())
        assertEquals("kept for the next time", 1, list.left)
        assertEquals(Preload.End.LOGIN, preload { throw IllegalStateException() }.run())
    }

    @Test fun `a song cleared keeps its tags and its cover, and does not come back`() {
        add(1)
        preload().run()
        cache.clear(item(1))
        assertEquals(SongCache.Here.NOT, here(1))
        assertEquals(0, cache.media.used)
        cache.scan.open(item(1))!!.use { kept ->
            val start = ByteArray(1000)
            assertTrue(kept.read(0, 1000, start))
            assertArrayEquals(songs.getValue("music_1").copyOf(1000), start)
        }

        // While it is being downloaded.
        add(2, 3)
        before = { song, from ->
            if (song == "music_2" && from > 0) {
                list.remove(listOf("music_2"))
                cache.clear(item(2))
            }
        }
        assertEquals(Preload.End.DONE, preload().run())
        assertEquals(SongCache.Here.NOT, here(2))
        assertEquals(SongCache.Here.WHOLE, here(3))
        assertTrue(temp.root.resolve("media").list()!!.none { "music_2" in it })
    }

    @Test fun `a song gone from the NAS is left out`() {
        list.add(listOf("music_99", "music_1"))
        assertEquals(Preload.End.DONE, preload().run())
        assertEquals(SongCache.Here.WHOLE, here(1))
    }

    private companion object {
        const val BLOCK = 10_000
    }
}
