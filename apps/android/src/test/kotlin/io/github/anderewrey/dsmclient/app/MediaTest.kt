// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.app

import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.random.Random

/** Songs played through [RangeReader], kept by [MediaKeeper] in a [MediaStore]. */
class MediaTest {
    @get:Rule val temp = TemporaryFolder()

    private val songs = (1..5).associate { "music_$it" to Random(it).nextBytes(40_500) }
    @Volatile private var cut = false
    @Volatile private var delayMs = 0L
    private val asked = CopyOnWriteArrayList<Int>()
    @Volatile private var time = 1_000_000_000_000L
    @Volatile private var waiting = false
    private val log = CopyOnWriteArrayList<String>()

    private val server = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (cut) return MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START)
                val song = songs.getValue(request.requestUrl!!.pathSegments[0])
                val (first, last) = request.getHeader("Range")!!.removePrefix("bytes=").split('-').map { it.toInt() }
                val end = minOf(last, song.size - 1)
                asked += first / 1000
                return MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes $first-$end/${song.size}")
                    .setBody(Buffer().write(song, first, end - first + 1)).setHeadersDelay(delayMs, TimeUnit.MILLISECONDS)
            }
        }
    }
    private val http = OkHttpClient()
    private val keeper = MediaKeeper({ waiting }, { log += it }, { time }, playingMs = PLAYING, retryMs = 20, yieldMs = 2)
    private var limit = 1_000_000_000L
    private lateinit var cache: SongCache
    private val store get() = cache.media

    @Before fun open() {
        cache = SongCache(ScanStore(temp.root.resolve("scan")) { time }, MediaStore(temp.root.resolve("media"), blockSize = 1000) { time }, { time }) { limit }
    }

    private fun files() = temp.root.resolve("media").listFiles()!!.toList()
    private fun item(n: Int) = NasItem("music_$n", "$n.mp3", "audio/mpeg", size = 40_500, id = "/$n.mp3")

    /** A player that has song [n] open. */
    private inner class Player(n: Int) : AutoCloseable {
        private val key = "music_$n"
        private val url = server.url("/$key").toString()
        private val cache = BlockCache(1_000_000, 60_000) { 0 }
        val reader = RangeReader(http, blockSize = 1000, ahead = 3, pauseMs = 20, song = key, cache = cache, media = store.open(item(n))) { url }
        private val listening = keeper.Listening(item(n), reader, this@MediaTest.cache) { index, _ ->
            cache.get(key, index, remember = false) { fetchBlock(http, url, index, 1000) }
        }

        fun read(from: Int, count: Int) {
            val data = ByteArray(count)
            assertEquals(count, reader.read(from.toLong(), count, data))
            assertArrayEquals(songs.getValue(key).copyOfRange(from, from + count), data)
            listening.read()
        }

        /** Reads the start, listens for a while, reads on. */
        fun play() {
            read(0, 5000)
            time += PLAYING + 100
            read(5000, 1000)
        }

        override fun close() {
            listening.close()
            reader.close()
        }
    }

    private fun until(what: String, test: () -> Boolean) {
        repeat(500) { if (test()) return else Thread.sleep(10) }
        fail("$what: $log")
    }

    private fun whole(n: Int) = store.hasWhole(item(n))
    private fun ended() = log.count { "on the phone" in it }

    @After fun stop() = server.shutdown()

    @Test fun `a song played is downloaded ahead, once, and plays without the NAS after a restart`() {
        Player(1).use { player ->
            player.play()
            until("whole") { whole(1) }
            assertEquals(41, asked.toSet().size)
            assertEquals(40_500, store.used)
        }
        assertEquals(41, asked.size)
        until("end") { ended() == 1 }
        cut = true
        open()
        assertTrue(whole(1))
        assertEquals(1, store.wholeSongs)
        Player(1).use {
            assertEquals(40_500, it.reader.size)
            it.read(0, 40_500)
            it.read(39_999, 501)
        }
    }

    @Test fun `a cover shown, a scan, a song opened ahead and one skipped are not kept`() {
        Player(1).use { // Opened ahead: a while, but only its start, tag included, and its end.
            it.read(0, 6000)
            it.read(40_000, 500)
            time += 5500
        }
        Player(2).use { for (at in listOf(0, 8000, 16_000, 24_000, 32_000, 40_000)) it.read(at, 500) }
        Player(3).use { it.read(0, 6000) } // Skipped at once.
        Thread.sleep(50)
        assertEquals(0, store.used)
        assertTrue(files().isEmpty())
    }

    @Test fun `a short song is kept, read at once then played`() {
        Player(1).use {
            it.read(0, 40_500)
            time += 60_000
        }
        until("whole") { whole(1) }
    }

    @Test fun `a song left is not completed, and goes on where it was, even after a restart`() {
        delayMs = 20
        Player(1).use {
            it.play()
            until("some") { store.used > 12_000 }
        }
        until("end") { ended() == 1 }
        val used = store.used
        Thread.sleep(100)
        assertEquals(used, store.used)
        assertFalse(whole(1))
        open()
        assertEquals(used, store.used)
        asked.clear()
        delayMs = 0
        Player(1).use {
            it.play()
            until("whole") { whole(1) }
        }
        assertEquals(40_500 - used, asked.size * 1000L - if (40 in asked) 500 else 0)
    }

    @Test fun `a song heard to its end is completed after that`() {
        delayMs = 20
        Player(1).use {
            it.play()
            it.read(38_000, 2500) // Nearly all of it was skipped.
        }
        assertFalse(whole(1))
        until("whole") { whole(1) }
    }

    @Test fun `the network leaves in the middle, then comes back`() {
        delayMs = 10
        Player(1).use {
            it.play()
            until("some") { store.used > 15_000 }
            cut = true
            until("failure") { log.any { line -> "not kept yet" in line } }
            it.read(6000, 6000) // What is here still plays.
            assertFalse(whole(1))
            cut = false
            until("whole") { whole(1) }
            it.read(12_000, 28_500)
        }
    }

    @Test fun `a seek beyond what is here is served first, and the rest follows from there`() {
        waiting = true
        Player(1).use {
            it.play()
            it.read(30_000, 1000)
            asked.clear()
            waiting = false
            until("whole") { whole(1) }
            assertTrue("$asked", asked.indexOf(39) < asked.indexOf(20))
        }
    }

    @Test fun `nothing is downloaded ahead while a player waits`() {
        waiting = true
        Player(1).use {
            it.play()
            Thread.sleep(100)
            assertFalse(asked.any { block -> block > 10 })
        }
    }

    @Test fun `the song played last comes first`() {
        delayMs = 10
        Player(1).use { one ->
            one.play()
            Player(2).use {
                it.play()
                until("second") { whole(2) }
                assertFalse(whole(1))
            }
            until("first") { whole(1) }
        }
    }

    @Test fun `the songs played least recently leave, those in use stay`() {
        fun hear(n: Int) {
            val before = ended()
            Player(n).use { it.play(); until("whole") { whole(n) } }
            until("end") { ended() == before + 1 }
            time += 60_000
        }
        store.leaves = { _, _ -> } // In so short a song, the start and the end are all of it.
        (1..3).forEach(::hear)
        hear(1)
        limit = 140_000
        hear(4)
        assertEquals(listOf(true, false, true, true), (1..4).map(::whole))
        Player(3).use {
            limit = 80_000
            cache.tidy((1..5).map(::item))
            assertEquals(listOf(false, false, true, false), (1..4).map(::whole))
        }
        limit = 30_000 // Too small for any: nothing leaves for nothing.
        Player(5).use { it.play() }
        assertTrue(whole(3))
        cache.tidy(listOf(item(1)))
        assertEquals(0, store.used)
    }

    @Test fun `a whole song holds its parts, and gives back its start and its end when it leaves`() {
        val big = Random(9).nextBytes(3_000_000)
        fun prepare(song: NasItem) = ScanSync(cache.scan, cache::roomToScan, { false }, threads = 1) { _, from, to ->
            Block(big.copyOfRange(from.toInt(), minOf(to + 1, big.size.toLong()).toInt()), big.size.toLong())
        }.run(listOf(song))
        prepare(item(1))
        prepare(item(2))
        val parts = cache.scan.used / 2
        time += 60_000
        val media = store.keep(item(1), big.size.toLong())!!
        for (index in 0L until 3000) media.write(index, Block(big.copyOfRange(index.toInt() * 1000, index.toInt() * 1000 + 1000), big.size.toLong()))
        assertEquals("the parts of the other alone", parts, cache.scan.used)
        assertNull(cache.scan.open(item(1)))
        assertTrue(cache.scan.has(item(1)) && !cache.scan.lacks(item(1)) && !cache.scan.wants(item(1)))
        media.release()
        open()
        assertEquals(parts, cache.scan.used)
        assertTrue(cache.scan.has(item(1)) && whole(1))
        limit = 1_000_000
        cache.tidy(listOf(item(1), item(2)))
        assertFalse(whole(1))
        assertTrue("nothing more to ask for the cover", cache.scan.missing(item(1))!!.second.isEmpty())
        fun covers(song: NasItem) = cache.scan.open(song)!!.use {
            val data = ByteArray(131_072)
            assertTrue(it.read(0, 131_072, data))
            assertArrayEquals(big.copyOf(131_072), data)
            assertTrue(it.read(big.size - 4000L, 4000, data))
            assertArrayEquals(big.copyOfRange(big.size - 4000, big.size), data.copyOf(4000))
        }
        covers(item(1))
        assertEquals("the one not scanned keeps its places", 143_000.0, (cache.scan.used - parts).toDouble(), 5000.0)
        // Scanned: an hour later its places leave.
        cache.scan.scanned(item(2))
        cache.tidy(listOf(item(1), item(2)))
        assertTrue(cache.scan.used > 2 * 143_000 + 100_000)
        time += 3_600_001
        repeat(2) {
            cache.tidy(listOf(item(1), item(2)))
            assertEquals(286_000.0, cache.scan.used.toDouble(), 10_000.0)
            assertFalse(cache.scan.lacks(item(2)))
            covers(item(2))
            open()
        }
        // The song lost without a word, by a crash: prepared again.
        store.keep(item(1), 1000)!!.run { write(0, Block(ByteArray(1000), 1000)); release() }
        temp.root.resolve("media").deleteRecursively()
        open()
        assertTrue(cache.scan.wants(item(1)))
    }

    @Test fun `songs played leave before covers, and the places of a scan before both`() {
        val part = ByteArray(400_000)
        fun parts(n: Int) = cache.scan.add(item(n), 1_000_000, listOf(Piece(0, part.copyOf(131_072)), Piece(300_000, part.copyOf(200_000))))
        (1..2).forEach(::parts)
        cache.scan.scanned(item(1))
        val media = store.keep(item(3), 100_000)!!
        for (index in 0L until 50) media.write(index, Block(ByteArray(1000), 100_000))
        media.release()
        limit = cache.used
        assertTrue(cache.roomToPlay(item(4), 1000))
        assertEquals("a scanned song gives its places", 50_000, store.used)
        limit = cache.used
        assertTrue(cache.roomToScan(item(4), 1000))
        assertEquals(0, store.used)
        assertTrue(cache.scan.has(item(1)) && cache.scan.has(item(2)))
        limit = cache.used
        assertTrue(cache.roomToPlay(item(4), 1000))
        assertTrue(cache.scan.has(item(1)) != cache.scan.has(item(2)))
    }

    @Test fun `a song becomes whole while another makes room, and nobody waits for the other`() {
        cache.scan.add(item(1), 1_000_000, listOf(Piece(0, ByteArray(131_072)), Piece(300_000, ByteArray(200_000))))
        cache.scan.scanned(item(1))
        val last = store.keep(item(2), 1000)!!
        val whole = CountDownLatch(1)
        store.whole = { name -> whole.countDown(); cache.scan.hold(name) }
        val writes = thread(start = false, isDaemon = true) { last.write(0, Block(ByteArray(1000), 1000)) }
        // As SongCache makes room: it looks at what both take, while the places of a scan leave.
        val makesRoom = thread(isDaemon = true) {
            cache.scan.trim(Long.MAX_VALUE) {
                writes.start()
                whole.await()
                cache.used > 0
            }
        }
        for (one in listOf(makesRoom, writes)) one.join(5000)
        assertFalse("they wait for each other", makesRoom.isAlive || writes.isAlive)
        assertTrue(whole(2))
    }

    @Test fun `cleared while it plays, the song goes on`() {
        delayMs = 5
        Player(1).use {
            it.play()
            until("some") { store.used > 10_000 }
            store.clear()
            assertEquals(0, store.used)
            it.read(6000, 34_500)
        }
        until("end") { ended() == 1 }
        assertEquals(0, store.used)
        assertTrue(files().isEmpty())
        assertNull(store.open(item(1)))
    }

    @Test fun `a damaged file is not used`() {
        Player(1).use { it.play(); until("whole") { whole(1) } }
        until("end") { ended() == 1 }
        files().single { it.extension == "song" }.writeBytes(ByteArray(10))
        open()
        assertEquals(0, store.used)
        assertTrue(files().isEmpty())
    }

    @Test fun `the cache opens when no mark can be written for a whole song`() {
        store.keep(item(1), 1000)!!.run { write(0, Block(ByteArray(1000), 1000)); release() }
        temp.root.resolve("scan").run { deleteRecursively(); writeText("") } // No file can be created there.
        open()
        assertTrue(whole(1))
    }

    @Test fun `parts leave when no mark can be written for them`() {
        cache.scan.add(item(1), 1_000_000, listOf(Piece(0, ByteArray(131_072))))
        temp.root.resolve("scan").run { deleteRecursively(); writeText("") }
        cache.scan.leave(0, 0)
        assertEquals(0, cache.scan.used)
    }

    @Test fun `a song that cannot be opened for a moment stays`() {
        store.keep(item(1), 1000)!!.run { write(0, Block(ByteArray(1000), 1000)); release() }
        val map = files().single { it.extension == "map" }
        val away = temp.root.resolve("away")
        map.renameTo(away)
        map.mkdir() // Cannot be opened.
        assertNull(store.open(item(1)))
        map.delete()
        away.renameTo(map)
        assertTrue(whole(1))
        store.open(item(1))!!.run { assertTrue(read(0, 1000, ByteArray(1000))); release() }
    }

    @Test fun `another size on the NAS is another song`() {
        val media = store.keep(item(1), 40_500)!!
        try {
            media.write(0, Block(ByteArray(1000), 40_501))
            fail()
        } catch (e: IOException) {
            assertTrue(e is ChangedException)
        }
        media.release()
    }

    private companion object {
        const val PLAYING = 500L
    }

    @Test fun `over the limit, the places of a scan just done leave before a song played`() {
        cache.scan.add(item(1), 1_000_000, listOf(Piece(0, ByteArray(131_072)), Piece(300_000, ByteArray(200_000))))
        cache.scan.scanned(item(1))
        val media = store.keep(item(3), 100_000)!!
        for (index in 0L until 50) media.write(index, Block(ByteArray(1000), 100_000))
        media.release()
        time += 60_000
        limit = 300_000
        cache.tidy(listOf(item(1), item(3)))
        assertEquals("the song played stays", 50_000, store.used)
        assertEquals("the places leave", 131_072.0, cache.scan.used.toDouble(), 100.0)
    }

    @Test fun `parts that came back just before a crash are counted once`() {
        fun add() = cache.scan.add(item(1), 1_000_000, listOf(Piece(0, ByteArray(131_072))))
        add()
        temp.root.resolve("scan/${item(1).version}.gone").createNewFile() // Killed in add(), between the parts and the mark.
        open()
        cache.scan.played(item(1))
        add()
        assertEquals(temp.root.resolve("scan").listFiles()!!.sumOf { it.length() }, cache.scan.used)
    }

    @Test fun `parts that could not be cut are counted as they are`() {
        cache.scan.add(item(1), 1_000_000, listOf(Piece(0, ByteArray(131_072)), Piece(300_000, ByteArray(200_000))))
        cache.scan.scanned(item(1))
        temp.root.resolve("scan/${item(1).version}.start/x").mkdirs()
        cache.scan.trim(Long.MAX_VALUE)
        assertEquals(temp.root.resolve("scan/${item(1).version}.part").length(), cache.scan.used)
    }

    /** How long a player waits at most to open song 9 while [work] goes over many songs. */
    private fun longestWait(work: () -> Unit): Long {
        val cleans = thread { work() }
        var longest = 0L
        while (cleans.isAlive) {
            val start = System.nanoTime()
            cache.media.open(item(9))?.release()
            cache.scan.open(item(9))?.close()
            longest = maxOf(longest, (System.nanoTime() - start) / 1_000_000)
            Thread.sleep(5)
        }
        return longest
    }

    @Test fun `a player opens a song while the places of a long scan leave`() {
        for (n in 10..29) {
            cache.scan.add(item(n), 1_000_000, listOf(Piece(0, ByteArray(131_072))))
            cache.scan.scanned(item(n))
        }
        val longest = longestWait { cache.scan.trim(Long.MAX_VALUE) { Thread.sleep(40); true } }
        assertTrue("waited $longest ms", longest < 400)
    }

    @Test fun `a player opens a song while many songs leave`() {
        for (n in 10..29) store.keep(item(n), 1000)!!.run { write(0, Block(ByteArray(1000), 1000)); release() }
        val longest = longestWait { store.leave(null, Long.MAX_VALUE) { Thread.sleep(40); true } }
        assertTrue("waited $longest ms", longest < 400)
    }

    @Test fun `a song whole only at a later try gives up its parts`() {
        cache.scan.add(item(1), 1000, listOf(Piece(0, ByteArray(500))))
        val media = store.keep(item(1), 1000)!!
        val full = temp.root.resolve("media/${item(1).version}.map.new").apply { mkdir() } // The map cannot be written.
        assertTrue(runCatching { media.write(0, Block(ByteArray(1000), 1000)) }.isFailure)
        full.delete()
        media.release()
        assertTrue(store.hasWhole(item(1)))
        assertEquals("nothing twice", 0, cache.scan.used)
    }
}
