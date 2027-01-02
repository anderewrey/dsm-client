// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.app

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.rules.TemporaryFolder
import java.io.IOException
import kotlin.random.Random

/** Songs that the user asks for in Explore, downloaded by [Preload]. */
class PreloadTest {
    @get:Rule val temp = TemporaryFolder()

    private val songs = (1..6).associate { "music_$it" to Random(it).nextBytes(400_500) }
    private val asked = mutableListOf<String>()
    private val requests = CopyOnWriteArrayList<String>()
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

    private fun preload(threads: Int = 1, gentle: () -> Boolean = { false }, busy: () -> Boolean = { false }, answers: () -> Boolean = { true }) = Preload(
        list, cache, { key -> key.takeIf(songs::containsKey)?.let { item(it.substringAfter('_').toInt()) } }, busy, gentle,
        threads = threads, blockSize = BLOCK, pauseMs = 1, patienceMs = 20, answers = answers,
    ) { song, from, to, each ->
        requests += "$song ${from / BLOCK}-${to / BLOCK}"
        val bytes = songs.getValue(song)
        for (at in from until minOf(to + 1, bytes.size.toLong()) step BLOCK.toLong()) {
            before(song, at)
            synchronized(asked) { asked += "$song ${at / BLOCK}" }
            val part = bytes.copyOfRange(at.toInt(), minOf(at + BLOCK, to + 1, bytes.size.toLong()).toInt())
            if (!each(at, Block(part, bytes.size.toLong()))) break
        }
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
        assertEquals(listOf("music_1 1-4", "music_1 6-37", "music_1 38-40"), requests)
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

    @Test fun `a preload that would pass the threshold is known before, with what to do`() {
        fun above(vararg n: Int, threshold: Long = 1_500_000, room: Long = 1_000_000_000_000) =
            Above.of(cache, n.map(::item), threshold, room, steps = listOf(2, 5))
        for (n in 1..3) {
            add(n)
            preload().run()
            time += 1000
        }
        assertNull("it fits", above(4, threshold = 2_000_000))
        assertNull("nothing to add", above(1, 2, 3, threshold = 1_000_000))
        val one = above(3, 4, 5)!!
        assertEquals(listOf(3 * 400_500L, 2 * 400_500L), listOf(one.used, one.adds))
        assertEquals(2, one.raise)
        assertEquals("the oldest, no more than it takes", listOf(item(1).version, item(2).version), one.unused!!.names)
        assertEquals(time - 2000, one.unused!!.usedAt)
        assertNull("all would not be enough", above(4, 5, 6, threshold = 1_000_000)!!.unused)
        assertNull("no room on the phone", above(4, 5, room = 500_000)!!.raise)

        limit = 1_500_000
        cache.clear(one.unused!!)
        add(3, 4, 5)
        assertEquals(Preload.End.DONE, preload().run())
        assertEquals(listOf(3, 4, 5), (1..6).filter { here(it) == SongCache.Here.WHOLE })
    }

    @Test fun `what to set for a large preload`() {
        fun raise(gb: Long) = Above.of(cache, listOf(NasItem("x", "x.mp3", "audio/mpeg", size = gb * Above.GB)), Above.GB, 1000 * Above.GB, listOf(2, 5, 10, 20, 50))!!.raise
        assertEquals(listOf(5, 20, 50, 60), listOf(3L, 11L, 50L, 51L).map(::raise))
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

    @Test fun `a song whose end met a full phone is whole after a restart too`() {
        add(1)
        val full = temp.root.resolve("media/${item(1).version}.map.new") // A folder there: the map cannot be written.
        before = { _, at -> if (at == 400_000L) full.mkdir() }
        val end = preload(answers = { full.delete(); before = { _, _ -> }; true }).run()
        assertEquals(Preload.End.DONE, end)
        assertEquals(0, list.left)
        open()
        assertEquals(SongCache.Here.WHOLE, here(1))
        assertArrayEquals(songs.getValue("music_1"), bytes(1))
    }

    @Test fun `a song that a player has open is not told whole while its end cannot be kept`() {
        add(1)
        val player = cache.media.keep(item(1), songs.getValue("music_1").size.toLong())!!
        val full = temp.root.resolve("media/${item(1).version}.map.new")
        before = { _, at -> if (at == 400_000L) full.mkdir() }
        val preload = preload()
        preload.run()
        assertEquals("one song failed", 1, preload.failed)
        full.delete()
        player.release()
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

    @Test fun `several songs at once, each whole`() {
        add(1, 2, 3, 4, 5, 6)
        // Each waits for three others to begin.
        val together = CountDownLatch(4)
        val alone = CopyOnWriteArrayList<String>()
        before = { song, from ->
            if (from == 0L) {
                together.countDown()
                if (!together.await(10, TimeUnit.SECONDS)) alone += song
            }
        }
        assertEquals(Preload.End.DONE, preload(threads = 4).run())
        assertEquals(emptyList<String>(), alone)
        for (n in 1..6) assertArrayEquals(songs.getValue("music_$n"), bytes(n))
        assertEquals("nothing twice", 6 * 41, asked.toSet().size)
        assertEquals(6 * 41, asked.size)
    }

    @Test fun `several songs at once stay within the room`() {
        limit = 1_000_000
        add(1, 2, 3, 4, 5, 6)
        assertEquals(Preload.End.FULL, preload(threads = 4).run())
        assertEquals(2, (1..6).count { here(it) == SongCache.Here.WHOLE })
        assertTrue("${cache.used}", cache.used <= limit)
        assertEquals(4, list.left)
    }

    @Test fun `a cut keeps what came`() {
        add(1)
        var cuts = 1
        before = { _, from -> if (from == 7L * BLOCK && cuts-- > 0) throw IOException() }
        assertEquals(Preload.End.DONE, preload().run())
        assertEquals(41, asked.size)
        assertEquals("music_1 7-38", requests[1])
        assertArrayEquals(songs.getValue("music_1"), bytes(1))
    }

    @Test fun `a song cut again and again goes on, as long as more of it comes`() {
        add(1)
        val cuts = mutableListOf(7L, 15L, 23L, 31L)
        before = { _, from -> if (cuts.remove(from / BLOCK)) throw IOException() }
        assertEquals(Preload.End.DONE, preload().run())
        assertEquals("nothing twice", 41, asked.size)
        assertEquals(SongCache.Here.WHOLE, here(1))
    }

    @Test fun `a NAS that answers but gives no song at all does not empty the list`() {
        val many = (1..50).map { "music_$it" }
        list.add(many)
        var requests = 0
        val preload = Preload(list, cache, { item(it.substringAfter('_').toInt()) }, threads = 1, blockSize = BLOCK, pauseMs = 1) { _, _, _, _ ->
            requests++
            throw IOException()
        }
        val end = preload.run()
        assertEquals("kept for the next time, after $requests requests", many.size, list.left)
        assertEquals(Preload.End.FAILED, end)
    }

    @Test fun `songs that fail between others that come are left out, however many`() {
        list.add((7..17).map { "music_$it" } + "music_1" + (18..28).map { "music_$it" })
        val preload = Preload(list, cache, { item(it.substringAfter('_').toInt()) }, threads = 1, blockSize = BLOCK, pauseMs = 1) { song, from, _, each ->
            val bytes = songs[song] ?: throw IOException()
            each(from, Block(bytes.copyOfRange(from.toInt(), minOf(from.toInt() + BLOCK, bytes.size)), bytes.size.toLong()))
        }
        assertEquals(Preload.End.DONE, preload.run())
        assertEquals(22, preload.failed)
        assertEquals(0, list.left)
        assertEquals(SongCache.Here.WHOLE, here(1))
    }

    @Test fun `a player that waits cuts the download`() {
        add(1)
        var waits = 0
        before = { _, from -> if (from == 3L * BLOCK && waits == 0) waits = 5 }
        assertEquals(Preload.End.DONE, preload(busy = { waits > 0 && waits-- > 1 }).run())
        assertEquals("the block under way is kept", "music_1 4-35", requests[1])
        assertEquals(41, asked.size)
    }

    @Test fun `one song at a time while a player plays, those begun included`() {
        add(1, 2, 3, 4)
        var playing = false
        val begun = CountDownLatch(4)
        val after = CopyOnWriteArrayList<String>()
        before = { song, from ->
            if (from == 0L && begun.count > 0) {
                begun.countDown()
                begun.await(10, TimeUnit.SECONDS)
                playing = true
            } else if (from > BLOCK) after += song
        }
        assertEquals(Preload.End.DONE, preload(threads = 4, gentle = { playing }).run())
        for (n in 1..4) assertArrayEquals(songs.getValue("music_$n"), bytes(n))
        // One song, then the next.
        assertEquals(4, after.zipWithNext().count { (a, b) -> a != b } + 1)
    }

    @Test fun `a login refused ends all of them`() {
        add(1, 2, 3, 4, 5, 6)
        before = { _, _ -> throw IOException() }
        assertEquals(Preload.End.LOGIN, preload(threads = 4) { throw IllegalStateException() }.run())
        assertEquals(6, list.left)
    }

    private companion object {
        const val BLOCK = 10_000
    }
}
