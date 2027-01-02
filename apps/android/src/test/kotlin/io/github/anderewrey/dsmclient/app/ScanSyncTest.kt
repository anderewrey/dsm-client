// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.app

import okhttp3.OkHttpClient
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.random.Random

class ScanSyncTest {
    @get:Rule val temp = TemporaryFolder()

    // A tag of 300 KB, and 4 MB in all.
    private val file = Random(1).nextBytes(4_000_000).also {
        byteArrayOf(0x49, 0x44, 0x33, 4, 0, 0, 0, 18, 39, 86).copyInto(it)
    }
    private val songs = List(12) { NasItem("music_$it", "$it.mp3", "audio/mpeg", size = 4_000_000, tags = mapOf("title" to "Song $it")) }
    private val asked = CopyOnWriteArrayList<String>()
    @Volatile private var time = 1_000_000_000_000L
    @Volatile private var busy = false
    @Volatile private var cut = false
    private lateinit var store: ScanStore

    @Before fun open() {
        store = ScanStore(temp.root.resolve("scan")) { time }
    }

    /** What the NAS gives. */
    private fun part(from: Long, to: Long) = Block(file.copyOfRange(from.toInt(), minOf(to + 1, file.size.toLong()).toInt()), file.size.toLong())

    private fun sync(limit: Long = 1_000_000_000) = ScanSync(store, { song, bytes -> store.room(song, bytes, limit) }, { busy }, threads = 2, pauseMs = 5) { song, from, to ->
        if (cut) throw IOException()
        asked += song
        part(from, to)
    }

    private fun reader(song: NasItem) = RangeReader(OkHttpClient(), kept = store.open(song), attempts = 1, url = { throw IOException("nothing is left to download") })

    @Test fun `what a scan reads is then on the phone`() {
        assertEquals(ScanSync.End.DONE, sync().run(songs))
        val tag = ScanAhead.tagSize(file)
        reader(songs[3]).use { reader ->
            assertEquals(4_000_000, reader.size)
            val reads = listOf(0L to 131072, 120_000L to 131072, tag to 20_000) + (1..4).map { (tag + (file.size - tag) * it / 5) / 4096 * 4096 to 36 * 1024 }
            for ((at, count) in reads) {
                val data = ByteArray(count)
                assertEquals(count, reader.read(at, count, data))
                assertArrayEquals(file.copyOfRange(at.toInt(), at.toInt() + count), data)
            }
            assertTrue(reader.runs().size >= 4)
            assertThrows(IOException::class.java) { reader.read(3_900_000, 10_000, ByteArray(10_000)) }
        }
    }

    @Test fun `goes on where it was, even after a restart`() {
        sync().run(songs.take(5))
        asked.clear()
        open()
        assertTrue(store.used > 0)
        sync().run(songs)
        assertEquals(songs.drop(5).map { it.key }.toSet(), asked.toSet())
    }

    @Test fun `parts damaged by a cut of power are forgotten, and prepared again`() {
        sync().run(songs.take(3))
        damage()
        open()
        val opened = songs.take(3).map { runCatching { store.open(it)?.run { close(); total } }.getOrElse { e -> e } }
        assertEquals(listOf(null, null, null), opened)
        assertEquals("nothing is left of them", 0, store.used)
        sync().run(songs.take(3))
        for (song in songs.take(3)) reader(song).use { reader ->
            val data = ByteArray(5000)
            assertEquals(5000, reader.read(0, 5000, data))
            assertArrayEquals(file.copyOf(5000), data)
        }
    }

    /** The name of a file may be on disk before its bytes: zeros for the first song, anything for the second, no end for the third. */
    private fun damage() {
        val files = temp.root.resolve("scan").listFiles()!!.filter { it.length() > 0 }
        files.filter { songs[0].version in it.name }.forEach { it.writeBytes(ByteArray(it.length().toInt())) }
        files.filter { songs[1].version in it.name }.forEach { it.writeBytes(ByteArray(it.length().toInt()) { -1 }) }
        files.single { songs[2].version in it.name && it.extension == "rest" }.writeBytes(ByteArray(0))
    }

    @Test fun `damaged parts do not stop the cleaning`() {
        sync().run(songs.take(4))
        songs.take(4).forEach(store::scanned)
        damage()
        open()
        store.trim(Long.MAX_VALUE)
        assertEquals(temp.root.resolve("scan").listFiles()!!.sumOf { it.length() }, store.used)
        store.open(songs[3])!!.use { assertTrue(it.read(0, 5000, ByteArray(5000))) }
    }

    @Test fun `a changed song is prepared again, and one that is gone leaves`() {
        sync().run(songs)
        val changed = songs[0].copy(tags = mapOf("title" to "Another"))
        assertTrue(store.wants(changed))
        store.clean(listOf(changed, songs[1]))
        assertFalse(store.wants(songs[1]))
        assertTrue(store.wants(songs[2]) && store.wants(songs[0]))
        assertEquals("its parts and its end", 2, temp.root.resolve("scan").list()!!.size)
    }

    @Test fun `songs already scanned make room, and are not prepared again`() {
        sync().run(songs.take(6))
        val used = store.used
        val limit = used + 3 * 1024 * 1024 - 1
        assertEquals(ScanSync.End.FULL, sync(limit).run(songs))
        assertEquals(used, store.used)
        songs.take(6).forEach(store::scanned)
        asked.clear()
        assertEquals(ScanSync.End.DONE, sync(used + 6 * 1024 * 1024).run(songs))
        assertFalse(songs[0].key in asked)
        open()
        assertTrue(songs.none(store::wants))
        time += 30L * 24 * 3_600_000
        songs.forEach(store::scanned)
        val before = store.used
        store.clean(songs)
        assertEquals("nothing leaves with time", before, store.used)
        store.clean(songs, limit = 0)
        assertEquals(0, store.used)
        assertTrue(songs.none(store::wants) && songs.all(store::wasScanned))
        assertTrue("not back by themselves", songs.none(store::lacks))
        open()
        assertTrue(songs.none(store::lacks))
        store.played(songs[0])
        assertTrue("used again", store.lacks(songs[0]) && !store.lacks(songs[1]))
        store.restore()
        assertTrue(songs.all(store::lacks) && songs.none(store::wants))
    }

    @Test fun `the songs played least recently leave first, a tenth of the room at once`() {
        sync().run(songs)
        songs.forEach(store::scanned)
        val used = store.used
        store.clean(songs, limit = used)
        assertEquals("nothing below the limit", used, store.used)
        for (song in listOf(0, 5)) { time += 60_000; store.played(songs[song]) }
        open()
        store.clean(songs, limit = used - 1)
        assertTrue(store.used in used * 7 / 10..used * 9 / 10)
        assertTrue(store.has(songs[0]) && store.has(songs[5]))
        store.clean(songs, limit = used / 7)
        assertEquals(listOf(songs[5]), songs.filter(store::has))
    }

    @Test fun `a song that left comes back once played, in the place of an older one`() {
        sync().run(songs.take(4))
        songs.take(4).forEach(store::scanned)
        val limit = store.used + 3 * 1024 * 1024 - 1
        time += 60_000
        for (song in 1..3) store.played(songs[song])
        store.clean(songs, limit = store.used - 1)
        assertFalse(store.has(songs[0]) || store.lacks(songs[0]))
        time += 60_000
        store.played(songs[0])
        assertTrue(store.lacks(songs[0]) && !store.wants(songs[0]))
        open()
        assertTrue(ScanSync.needed(songs.take(4), store, limit))
        assertEquals(ScanSync.End.DONE, sync(limit).run(songs.take(4)))
        assertTrue(store.has(songs[0]))
        assertFalse(ScanSync.needed(songs.take(4), store, limit))
    }

    @Test fun `once cleared, nothing comes back before the user asks`() {
        sync().run(songs.take(3))
        store.scanned(songs[0])
        store.empty()
        open()
        assertEquals(0, store.used)
        assertTrue(songs.take(3).none { store.wants(it) || store.lacks(it) })
        store.restore()
        assertEquals(listOf(false, true, true), songs.take(3).map(store::wants))
        assertTrue(store.wasScanned(songs[0]))
    }

    @Test fun `a cover is shown without the NAS, for a song prepared before its end was kept too`() {
        val tag = ScanAhead.tagSize(file).toInt()
        store.add(songs[0], file.size.toLong(), listOf(Piece(0, file.copyOf(tag + 24 * 1024))))
        // As older versions left it.
        val old = temp.root.resolve("scan").listFiles()!!.single()
        java.io.DataOutputStream(old.resolveSibling(old.nameWithoutExtension + ".end").outputStream()).use {
            it.writeLong(file.size.toLong()); it.writeInt(1); val end = ScanSync.endOf(file.size.toLong()).toInt()
            it.writeLong(end.toLong()); it.writeInt(file.size - end); it.write(file, end, file.size - end)
        }
        open()
        val bytes = store.used
        assertTrue(store.lacks(songs[0]) && !store.wants(songs[0]))
        asked.clear()
        assertEquals(ScanSync.End.DONE, sync().run(songs.take(1)))
        assertEquals("what follows the tag alone", 1, asked.size)
        assertTrue("${store.used - bytes}", !store.lacks(songs[0]) && store.used - bytes in 100_000L..260_000L)
        open()
        assertFalse(store.lacks(songs[0]))
        reader(songs[0]).use {
            val data = ByteArray(131072)
            // Android reads ahead in these steps: seen on the phone, two past the end of the tag.
            val ahead = listOf(0L to 16, 16L to 32, 48L to 64, 112L to 128, 240L to 128, 368L to 128).map { (at, count) -> at * 1024 to count * 1024 }
            for ((at, count) in ahead + listOf(file.size - 4155L to 4155, file.size - 128L to 128)) {
                assertEquals(count, it.read(at, count, data))
                assertArrayEquals(file.copyOfRange(at.toInt(), at.toInt() + count), data.copyOf(count))
            }
        }
    }

    @Test fun `a song with a small cover needs nothing more than its end`() {
        val small = file.copyOf().also { it[7] = 0; it[8] = 100 }
        store.add(songs[0], small.size.toLong(), listOf(Piece(0, small.copyOf(131072))))
        val (total, missing) = store.missing(songs[0])!!
        assertEquals(listOf(ScanSync.endOf(total) until total), missing)
    }

    @Test fun `what is kept after a tag covers what Android reads ahead, as seen on the phone`() {
        // End of the tag, end of what was read.
        for ((tag, read) in listOf(20_480L to 114_688L, 40_960L to 114_688L, 57_344L to 245_760L, 86_016L to 278_528L, 188_000L to 376_832L)) {
            assertTrue("$tag", ScanSync.startOf(tag) >= read)
        }
        assertEquals(131_072, ScanSync.startOf(0))
    }

    private fun mp4(vararg boxes: Pair<String, Int>): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val data = java.io.DataOutputStream(out)
        for ((name, size) in boxes) { data.writeInt(size); data.writeBytes(name); data.write(ByteArray(size - 8)) }
        return out.toByteArray()
    }

    private fun layout(bytes: ByteArray) = Layout.of(bytes.size.toLong()) { at, count ->
        if (at + count > bytes.size) null else bytes.copyOfRange(at.toInt(), at.toInt() + count)
    }.let { it.head to it.tail }

    @Test fun `finds the cover in the other kinds of files`() {
        assertEquals(200_024L to 700_024L, layout(mp4("ftyp" to 24, "moov" to 200_000, "mdat" to 500_000)))
        assertEquals(0L to 500_032L, layout(mp4("ftyp" to 24, "free" to 8, "mdat" to 500_000, "moov" to 200_000)))
        val flac = ByteArray(300_000)
        "fLaC".toByteArray().copyInto(flac)
        flac[4] = 0; flac[7] = 34 // 34 bytes of facts, then a picture of 0x020000 bytes, the last block.
        flac[42] = (0x80 or 6).toByte(); flac[43] = 2
        assertEquals(42L + 4 + 0x20000 to 300_000L, layout(flac))
        assertEquals(0L to 5L, layout(ByteArray(5)))
        assertEquals(0L to 50L, layout(ByteArray(50) { -1 }))
    }

    @Test fun `what a player had to download for a cover is there the next time`() {
        val odd = file.copyOf().also { it[0] = 0 } // No tag that this app knows.
        store.add(songs[0], odd.size.toLong(), listOf(Piece(0, odd.copyOf(131072))))
        store.complete(songs[0], odd.size.toLong(), listOf(Piece(odd.size - 8000L, odd.copyOfRange(odd.size - 8000, odd.size))))
        assertFalse(store.lacks(songs[0]))
        val block = 131072
        fun blockAt(n: Int) = Piece(n * block.toLong(), odd.copyOfRange(n * block, minOf(n * block + block, odd.size)))
        val last = odd.size / block
        assertFalse("a place of a scan", store.learn(songs[0], odd.size.toLong(), listOf(blockAt(9))))
        assertTrue(store.learn(songs[0], odd.size.toLong(), listOf(blockAt(0), blockAt(1), blockAt(last))))
        val used = store.used
        assertFalse(store.learn(songs[0], odd.size.toLong(), listOf(blockAt(0), blockAt(1), blockAt(last))))
        open()
        assertEquals(used, store.used)
        reader(songs[0]).use {
            val data = ByteArray(block)
            for (at in listOf(0, 114_688, 131_072, odd.size - 60_000)) {
                val count = minOf(block, odd.size - at)
                assertEquals(count, it.read(at.toLong(), count, data))
                assertArrayEquals(odd.copyOfRange(at, at + count), data.copyOf(count))
            }
        }
    }

    @Test fun `without a network a song ends after what is here, but its tags do not`() {
        store.add(songs[0], file.size.toLong(), listOf(Piece(0, file.copyOf(350_000))))
        store.add(songs[1], file.size.toLong(), listOf(Piece(0, file.copyOf(200_000))))
        fun cut(song: NasItem) = RangeReader(OkHttpClient(), kept = store.open(song), pauseMs = 60_000, cutOff = { true }, url = { throw IOException("cut") })
        val data = ByteArray(131072)
        cut(songs[0]).use {
            assertThrows(IOException::class.java) { it.read(262_144, 131072, data) } // At once, not after ten tries.
            assertEquals(350_000 - 262_144, it.readToEnd(262_144, 131072, data))
            assertArrayEquals(file.copyOfRange(262_144, 350_000), data.copyOf(350_000 - 262_144))
            assertEquals(0, it.readToEnd(350_000, 4096, data))
            assertNull("a place of a scan", it.readToEnd(900_000, 4096, data))
            assertEquals(4_000_000, it.size)
        }
        cut(songs[1]).use { assertNull("in its cover", it.readToEnd(131_072, 131072, data)) }
    }

    @Test fun `a song without its sound still has its tags and its end`() {
        store.add(songs[0], file.size.toLong(), listOf(Piece(0, file.copyOf(500_000))))
        store.complete(songs[0], file.size.toLong(), listOf(Piece(file.size - 8000L, file.copyOfRange(file.size - 8000, file.size))))
        val tag = ScanAhead.tagSize(file).toInt()
        store.open(songs[0])!!.use {
            val data = ByteArray(131072) { 7 }
            assertEquals(131072, it.silent(262_144, 131072, data))
            assertArrayEquals(file.copyOfRange(262_144, tag), data.copyOf(tag - 262_144))
            assertTrue((tag - 262_144 until 131072).all { at -> data[at] == 0.toByte() })
            assertEquals(4096, it.silent(1_000_000, 4096, data))
            assertTrue((0 until 4096).all { at -> data[at] == 0.toByte() })
            assertEquals(4000, it.silent(file.size - 4000L, 131072, data))
            assertArrayEquals(file.copyOfRange(file.size - 4000, file.size), data.copyOf(4000))
            assertEquals(0, it.silent(file.size.toLong(), 10, data))
        }
    }

    @Test fun `songs scanned without their parts get them, but only in free room`() {
        songs.take(2).forEach(store::scanned)
        assertEquals(ScanSync.End.DONE, sync(limit = 1000).run(songs.take(2)))
        assertTrue(asked.isEmpty())
        assertEquals(ScanSync.End.DONE, sync().run(songs.take(2)))
        assertTrue(songs.take(2).none(store::lacks) && songs.take(2).all(store::wasScanned))
    }

    @Test fun `waits while a player reads, and stops when asked`() {
        busy = true
        val sync = sync()
        var end: ScanSync.End? = null
        val runs = thread { end = sync.run(songs) }
        until { sync.waiting }
        assertTrue(asked.isEmpty())
        sync.stop()
        runs.join(5000)
        assertEquals(ScanSync.End.STOPPED, end)
        assertTrue(asked.isEmpty())
        busy = false
        assertEquals(ScanSync.End.DONE, sync().run(songs))
    }

    @Test fun `goes on one song at a time while a player plays`() {
        val now = AtomicInteger()
        val most = AtomicInteger()
        val sync = ScanSync(store, { _, _ -> true }, { false }, gentle = { true }, threads = 4, pauseMs = 5) { _, from, to ->
            most.accumulateAndGet(now.incrementAndGet(), ::maxOf)
            Thread.sleep(2)
            now.decrementAndGet()
            part(from, to)
        }
        assertEquals(ScanSync.End.DONE, sync.run(songs))
        assertEquals(1, most.get())
        assertEquals(0, songs.count(store::wants))
    }

    @Test fun `a short loss of the network leaves no song out`() {
        val failures = AtomicInteger()
        val sync = ScanSync(store, { _, _ -> true }, { false }, threads = 2, pauseMs = 1) { _, from, to ->
            if (failures.incrementAndGet() <= 5) throw IllegalStateException("lost")
            part(from, to)
        }
        assertEquals(ScanSync.End.DONE, sync.run(songs))
        assertEquals(0, songs.count(store::wants))
    }

    private fun during(patienceMs: Long = 60_000, pauseMs: Long = 5, answers: () -> Boolean) =
        ScanSync(store, { _, _ -> true }, { false }, threads = 2, pauseMs = pauseMs, patienceMs = patienceMs, answers = answers) { _, from, to ->
            if (cut) throw IOException()
            part(from, to)
        }

    private fun until(what: () -> Boolean) {
        val end = System.nanoTime() + 5_000_000_000
        while (!what() && System.nanoTime() < end) Thread.sleep(5)
        assertTrue(what())
    }

    @Test fun `waits for a network that is gone for long, then does every song`() {
        cut = true
        val tries = AtomicInteger()
        val sync = during { tries.incrementAndGet(); !cut }
        var end: ScanSync.End? = null
        val runs = thread { end = sync.run(songs) }
        until { sync.offline && tries.get() > 5 }
        cut = false
        runs.join(5000)
        assertEquals(ScanSync.End.DONE, end)
        assertFalse(sync.offline)
        assertEquals(0, songs.count(store::wants))
    }

    @Test fun `a new network ends the wait at once, and so does a stop`() {
        cut = true
        val sync = during(pauseMs = 60_000) { !cut }
        var end: ScanSync.End? = null
        val runs = thread { end = sync.run(songs) }
        until { sync.offline }
        cut = false
        sync.nudge()
        runs.join(5000)
        assertEquals(ScanSync.End.DONE, end)
        cut = true
        open()
        val other = during(pauseMs = 60_000) { false }
        val more = List(3) { songs[it].copy(tags = mapOf("title" to "New $it")) }
        val stops = thread { end = other.run(more) }
        until { other.offline }
        other.stop()
        stops.join(5000)
        assertEquals(ScanSync.End.STOPPED, end)
    }

    @Test fun `gives up when nothing answers for long, or when the NAS refuses the login`() {
        cut = true
        assertEquals(ScanSync.End.FAILED, during(patienceMs = 30) { false }.run(songs))
        val tries = AtomicInteger()
        assertEquals(ScanSync.End.LOGIN, during { tries.incrementAndGet(); throw IllegalStateException() }.run(songs))
        assertEquals(1, tries.get())
        assertEquals(ScanSync.End.FAILED, sync().run(songs)) // The NAS answers, the songs never come.
        assertNull(store.open(songs[0]))
    }

    @Test fun `does not mix a song with the one that replaced it`() {
        sync().run(songs.take(1))
        val server = okhttp3.mockwebserver.MockWebServer()
        server.enqueue(okhttp3.mockwebserver.MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 3932160-4063231/5000000").setBody("x".repeat(131072)))
        RangeReader(OkHttpClient(), kept = store.open(songs[0]), attempts = 1, url = { server.url("/").toString() }).use {
            assertThrows(ChangedException::class.java) { it.read(3_950_000, 1000, ByteArray(1000)) }
        }
        server.shutdown()
    }

    @Test fun `parts never lie over each other, and those that touch are one`() {
        fun start(total: Long) = Block(ByteArray(minOf(total, 131072).toInt()), total)
        for (total in listOf(1L, 100_000, 131_073, 200_000, 700_000, 9_000_000)) {
            var at = minOf(total, 131072)
            for (range in ScanSync.rest(start(total), 44 * 1024)) {
                assertTrue(range.first >= at && range.last < total && !range.isEmpty())
                at = range.last + 1
            }
        }
        val joined = ScanSync.join(listOf(Piece(0, byteArrayOf(1, 2)), Piece(2, byteArrayOf(3)), Piece(9, byteArrayOf(4))))
        assertEquals(listOf(0L to 3, 9L to 1), joined.map { it.at to it.bytes.size })
    }

    @Test fun `a song that fails last is tried again while a player plays`() {
        val plays = AtomicBoolean()
        val first = AtomicBoolean(true)
        val sync = ScanSync(store, { _, _ -> true }, { false }, gentle = { plays.get() }, threads = 2, pauseMs = 5) { song, from, to ->
            if (song == songs[1].key && first.getAndSet(false)) {
                until { store.has(songs[0]) && !store.lacks(songs[0]) }
                Thread.sleep(100) // The first worker finds nothing left, and ends.
                plays.set(true)
                throw IOException()
            }
            part(from, to)
        }
        var end: ScanSync.End? = null
        val runs = thread { end = sync.run(songs.take(2)) }
        until { plays.get() }
        runs.join(3000)
        val stuck = end == null
        plays.set(false)
        runs.join(3000)
        assertEquals("ends once the player stops", ScanSync.End.DONE, end)
        assertFalse("waits for the player to stop", stuck)
    }
}
