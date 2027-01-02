// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.app

import android.app.Application
import android.database.Cursor
import android.provider.DocumentsContract.Document
import android.system.ErrnoException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.FileNotFoundException
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * What players get from [NasDocuments], with the reads of Musicolet seen in the logs of a phone: sizes and places are real, the
 * sound is not. Nothing here goes through Android's own reading ahead, nor a real player: the tests in an emulator do.
 */
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [36], application = Application::class, shadows = [ProxyFiles::class],
    instrumentedPackages = ["io.github.anderewrey.dsmclient.app"],
)
class NasDocumentsTest {
    private val cover = byteArrayOf(0xff.toByte(), 0xd8.toByte()) + ByteArray(5000) { it.toByte() }

    // The sizes are those of the songs in the logs, and their tags end where Musicolet looked for the sound.
    private val bigCover = FakeNas.File("music_1", "Rock/Album", "1.mp3", 5_087_905, 186_000)
    private val long = FakeNas.File("music_2", "Rock/Album", "2.mp3", 8_086_070, 20_900)
    private val short = FakeNas.File("music_3", "Rock/Album", "3.mp3", 1_786_569, 17_000)
    private val shorter = FakeNas.File("music_4", "Rock/Album", "4.mp3", 1_528_312, 5_000)
    private val last = FakeNas.File("music_5", "Rock/Album", "5.mp3", 6_272_128, 11_000)
    private val other = FakeNas.File("music_6", "Jazz", "6.mp3", 2_816_916, 5_000)
    private val nas = FakeNas(listOf(bigCover, long, short, shorter, last, other), mapOf("dir_Rock/Album" to cover))

    @get:Rule val phone = PhoneRule { nas }

    private val media get() = NasLibrary.media(phone.app)!!

    @Test fun `songs removed from the NAS during the update hide no other`() {
        val many = List(1000) { FakeNas.File("many_$it", "Jazz", "$it.mp3", 100, 10) }
        nas.listed = many + nas.files
        runBlocking { NasLibrary.update(phone.app) }
        playWhole(short)
        val kept = item(short)
        nas.pageTold = { nas.listed = many.drop(3) + nas.files }
        runCatching { runBlocking { NasLibrary.update(phone.app) } }
        assertTrue("on the phone", media.hasWhole(kept))
        assertEquals("in the list", listOf(kept), NasLibrary.catalog(phone.app)!!.files.filter { it.key == short.id })
    }

    // -- What a player does.

    /** Reads [places], each an offset and a size, and checks every byte. */
    private fun PhoneRule.Reading.check(file: FakeNas.File, vararg places: Pair<Int, Int>) {
        for ((from, size) in places) for (at in from until from + size step CHUNK) {
            val end = minOf(at + CHUNK, from + size, file.bytes.size)
            assertArrayEquals("${file.id} at $at", file.bytes.copyOfRange(at, end), read(at.toLong(), minOf(CHUNK, from + size - at)))
        }
    }

    private fun look(file: FakeNas.File, vararg places: Pair<Int, Int>) = phone.open(file.document).use { it.check(file, *places) }

    /** Plays a part of a song, a second of the phone's clock for each chunk. */
    private fun PhoneRule.Reading.play(file: FakeNas.File, from: Int = 0, to: Int = file.bytes.size) {
        for (at in from until to step CHUNK) {
            check(file, at to minOf(CHUNK, to - at))
            phone.pass(1)
        }
    }

    private fun playWhole(file: FakeNas.File) {
        phone.open(file.document).use { it.play(file) }
        await("${file.id} is kept") { media.hasWhole(item(file)) }
    }

    private fun item(file: FakeNas.File) = NasLibrary.catalog(phone.app)!!.files.first { it.key == file.id }

    private fun await(what: String, done: () -> Boolean) {
        val until = System.nanoTime() + 10_000_000_000
        while (!done()) {
            assertTrue("in time: $what", System.nanoTime() < until)
            Thread.sleep(10)
        }
    }

    private fun choose(unread: NasLibrary.Unread) {
        NasLibrary.Sync(phone.app).unread = unread
    }

    /** What Musicolet's scan reads of each song. */
    private val scan = mapOf(
        bigCover to arrayOf(0 to 16384, 184320 to 8192, 5087232 to 673, 16384 to 167936, 192512 to 184320),
        long to arrayOf(
            0 to 16384, 20480 to 20480, 16384 to 4096, 40960 to 249856, 1630208 to 36864, 3244032 to 36864, 4857856 to 36864, 6471680 to 32768,
        ),
        short to arrayOf(0 to 245760, 368640 to 36864, 720896 to 36864, 1077248 to 32768, 1429504 to 36864),
        shorter to arrayOf(0 to 114688, 307200 to 32768, 610304 to 36864, 917504 to 32768, 1220608 to 36864),
        last to arrayOf(0 to 114688, 1261568 to 32768, 2514944 to 32768, 3764224 to 36864, 5017600 to 36864),
    )

    @Test fun `a song that plays has a cover looked for, not one that is scanned, and the next one asks nothing more`() {
        val web = FakeWeb(mapOf("one" to 0xff0000ff.toInt())) { listOf(Found("one", "Album", "Artist", "")) }
        NasCovers.web = web.covers
        for ((song, places) in scan) look(song, *places)
        look(other, 0 to 16384, 2_000_000 to 8192)
        Thread.sleep(300)
        assertTrue(web.asked.isEmpty())
        playWhole(long) // Its folder has a cover.
        playWhole(other)
        fun cover() = try {
            phone.documents.openDocument("/Jazz/folder.jpg", "r", null).use { it.statSize }
        } catch (e: FileNotFoundException) {
            null
        }
        await("the cover is used, without a word of the user") { cover() != null && !NasLibrary.chosen(phone.app)!!.isSmall("/Jazz") }
        assertEquals("it waits for a yes", listOf("/Jazz"), NasLibrary.bare(phone.app)!!.all.map { it.folder })
        assertFalse(NasLibrary.chosen(phone.app)!!.isApproved("/Jazz"))
        assertEquals("a search, a small image, a large one", 3, web.asked.size)
        playWhole(other)
        NasLibrary.chosen(phone.app)!!.remove("/Jazz")
        playWhole(other)
        Thread.sleep(300)
        assertEquals("removed for good", null, cover())
        assertEquals(3, web.asked.size)
    }

    // -- The folders.

    private fun Cursor.column(name: String) = use { generateSequence { if (moveToNext()) getString(getColumnIndexOrThrow(name)) else null }.toList() }

    private fun list(folder: String) = phone.documents.queryChildDocuments(folder, null as Array<String>?, null as String?).column(Document.COLUMN_DOCUMENT_ID)

    @Test fun `folders and songs are named by their path`() {
        assertEquals(listOf("/Jazz", "/Rock"), list("/"))
        assertEquals(listOf("/Rock/Album"), list("/Rock"))
        assertEquals((1..5).map { "/Rock/Album/$it.mp3" }, list("/Rock/Album"))
        phone.documents.queryDocument(long.document, null).use {
            it.moveToFirst()
            assertEquals("2.mp3", it.getString(it.getColumnIndexOrThrow(Document.COLUMN_DISPLAY_NAME)))
            assertEquals("audio/mpeg", it.getString(it.getColumnIndexOrThrow(Document.COLUMN_MIME_TYPE)))
            assertEquals(long.bytes.size, it.getInt(it.getColumnIndexOrThrow(Document.COLUMN_SIZE)))
        }
        assertThrows(FileNotFoundException::class.java) { phone.documents.queryDocument("/Rock/Album/9.mp3", null) }
        assertThrows(FileNotFoundException::class.java) { phone.open("/Rock/Album") }
    }

    @Test fun `folders are listed without the NAS after a restart`() {
        phone.loseNetwork()
        phone.restart()
        assertEquals((1..5).map { "/Rock/Album/$it.mp3" }, list("/Rock/Album"))
    }

    // -- A scan.

    @Test fun `a scan reads the right bytes and downloads no block twice`() {
        list("/Rock/Album")
        for ((file, places) in scan) look(file, *places)
        assertEquals("each block once", nas.asked.toSet().size, nas.asked.size)
        val store = NasLibrary.store(phone.app)!!
        assertEquals(listOf(long, short, shorter, last), scan.keys.filter { store.wasScanned(item(it)) })
        assertEquals("a scan is not listening", 0L, media.used)
    }

    // -- Covers.

    @Test fun `the cover of a folder comes from the NAS once, then from the phone`() {
        val id = "/Rock/Album/folder.jpg"
        assertEquals("image/jpeg", phone.documents.getDocumentType(id))
        fun bytes() = android.os.ParcelFileDescriptor.AutoCloseInputStream(phone.documents.openDocument(id, "r", null)).use { it.readBytes() }
        assertArrayEquals(cover, bytes())
        phone.loseNetwork()
        phone.restart()
        assertArrayEquals(cover, bytes())
        assertEquals(listOf("dir_Rock/Album"), nas.coversAsked)
        assertFalse(id in list("/Rock/Album"))
    }

    @Test fun `a folder without a cover has no such file`() {
        repeat(2) {
            // There, so that a player tries again later, but not yet.
            phone.documents.queryDocument("/Jazz/folder.jpg", null).use { assertEquals(1, it.count) }
            assertThrows(FileNotFoundException::class.java) { phone.documents.openDocument("/Jazz/folder.jpg", "r", null) }
        }
        assertThrows(FileNotFoundException::class.java) { phone.documents.queryDocument("/Nowhere/folder.jpg", null) }
        assertThrows(FileNotFoundException::class.java) { phone.documents.queryDocument("/Rock/Album/cover.jpg", null) }
        assertEquals("asked once", listOf("dir_Jazz"), nas.coversAsked)
    }

    private fun hasCover(folder: String) = try {
        phone.documents.openDocument("$folder/folder.jpg", "r", null).close()
        true
    } catch (e: FileNotFoundException) {
        false
    }

    @Test fun `a cover stays when the NAS answers an error the next day`() {
        assertTrue(hasCover("/Rock/Album"))
        NasLibrary.covers(phone.app)!!.listFiles()!!.forEach { it.setLastModified(System.currentTimeMillis() - 25 * 3_600_000L) }
        phone.restart()
        NasCovers.forgetSeen()
        nas.coversStatus = 503
        hasCover("/Rock/Album")
        await("asked again") { nas.coversAsked.size >= 2 }
        Thread.sleep(200)
        NasCovers.forgetSeen()
        assertTrue("still there", hasCover("/Rock/Album"))
    }

    @Test fun `a NAS that answers an error does not get a cover of the web for a folder that has one`() {
        val web = FakeWeb(mapOf("one" to 0xff0000ff.toInt())) { listOf(Found("one", "Album", "Artist", "")) }
        NasCovers.web = web.covers
        nas.coversStatus = 503
        phone.open(long.document).use { it.play(long, to = 6 * CHUNK) }
        await("looked at") { nas.coversAsked.isNotEmpty() }
        Thread.sleep(500)
        nas.coversStatus = 0
        assertEquals("nothing is sent", emptyList<String>(), web.queries)
        assertEquals("nothing of the web is used", null, NasLibrary.chosen(phone.app)!!.of("/Rock/Album"))
    }

    @Test fun `covers shown by several openings at once share what is downloaded`() {
        val pool = Executors.newFixedThreadPool(4)
        try {
            pool.invokeAll(List(8) { Callable { look(other, 0 to 49152, 2813952 to 2964) } }).forEach { it.get(20, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
        assertEquals(setOf(0L, 21L * CHUNK), nas.asked.map { it.first }.toSet())
        assertEquals(2, nas.asked.size)
        assertEquals("a cover is not listening", 0L, media.used)
    }

    // -- Playing.

    @Test fun `a song played is kept whole, and plays again without the NAS`() {
        playWhole(long)
        assertEquals("each block once", nas.asked.toSet().size, nas.asked.size)
        phone.loseNetwork()
        phone.pass(60)
        phone.restart()
        nas.asked.clear()
        phone.open(long.document).use { it.play(long) }
        assertEquals(emptyList<FakeNas.Asked>(), nas.asked)
    }

    @Test fun `the next song is opened before its turn, and three more times when it comes`() {
        val ending = phone.open(short.document)
        ending.play(short, to = 13 * CHUNK)
        val next = phone.open(shorter.document)
        next.check(shorter, 0 to 114688)
        phone.pass(5)
        assertEquals("not downloaded before its turn", listOf(0L), nas.asked.filter { it.song == shorter.id }.map { it.first })
        ending.play(short, from = 13 * CHUNK)
        ending.close()
        repeat(3) { look(shorter, 0 to 16384, 1523712 to 4600) }
        next.play(shorter, from = 114688)
        next.close()
        await("both are kept") { media.wholeSongs == 2 }
        assertEquals("each block once", nas.asked.toSet().size, nas.asked.size)
    }

    @Test fun `a session that ends while a song plays is not heard`() {
        phone.open(long.document).use {
            it.play(long, to = 5 * CHUNK)
            nas.session = "2"
            it.play(long, from = 5 * CHUNK)
        }
    }

    // -- The network is cut before a song, for each choice of "When a song cannot be read".

    private fun cutFor(seconds: Int) {
        phone.loseNetwork()
        phone.pass(seconds)
    }

    /** What a player reads to show the song: its start and its end are then on the phone. */
    private fun prepare(file: FakeNas.File) {
        val total = file.bytes.size
        val store = NasLibrary.store(phone.app)!!
        val start = file.bytes.copyOf(CHUNK)
        store.add(item(file), total.toLong(), listOf(Piece(0, start)))
        store.complete(item(file), total.toLong(), listOf(Piece(total - 8192L, file.bytes.copyOfRange(total - 8192, total))))
    }

    @Test fun `a song plays though its parts were damaged by a cut of power`() {
        prepare(long)
        phone.app.noBackupFilesDir.walk().filter { it.name.startsWith(item(long).version) }.forEach { it.writeBytes(ByteArray(it.length().toInt())) }
        phone.restart()
        phone.open(long.document).use {
            assertEquals(long.bytes.size.toLong(), it.size)
            it.check(long, 0 to 16384)
        }
    }

    @Test fun `refused, a song that is not whole does not open`() {
        prepare(long)
        playWhole(short)
        cutFor(60)
        choose(NasLibrary.Unread.REFUSE)
        assertThrows(FileNotFoundException::class.java) { phone.open(long.document) }
        phone.open(short.document).use { it.play(short) }
        phone.findNetwork()
        look(long, 0 to 16384, 3244032 to 36864)
    }

    @Test fun `without its sound, a song has its tags and silence`() {
        prepare(long)
        NasLibrary.store(phone.app)!!.scanned(item(long))
        cutFor(60)
        choose(NasLibrary.Unread.SILENT)
        phone.open(long.document).use {
            assertEquals(long.bytes.size.toLong(), it.size)
            it.check(long, 0 to 20_900)
            assertArrayEquals(ByteArray(CHUNK), it.read(3_244_032, CHUNK))
        }
        // A scan would take it for a damaged song.
        prepare(last)
        assertThrows(FileNotFoundException::class.java) { phone.open(last.document) }
    }

    @Test fun `with an end of file, a song ends where the phone has no more`() {
        prepare(long)
        cutFor(60)
        choose(NasLibrary.Unread.END)
        phone.open(long.document).use {
            it.check(long, 0 to CHUNK)
            assertEquals(0, it.read(CHUNK.toLong(), CHUNK).size)
        }
        // Never in its tags: a player would take the song for another one.
        phone.open(last.document).use { assertThrows(ErrnoException::class.java) { it.read(0, 16384) } }
    }

    @Test fun `with a read error, a song fails where the phone has no more`() {
        prepare(long)
        cutFor(60)
        choose(NasLibrary.Unread.ERROR)
        phone.open(long.document).use {
            it.check(long, 0 to CHUNK)
            assertThrows(ErrnoException::class.java) { it.read(CHUNK.toLong(), CHUNK) }
        }
    }

    @Test fun `a network lost a moment ago is waited for`() {
        cutFor(5)
        val opened = phone.open(long.document)
        phone.findNetwork()
        opened.use { it.check(long, 0 to 16384) }
    }

    @Test fun `a NAS that does not answer is waited for, then the song ends where the phone has no more`() {
        prepare(long)
        nas.down = true
        phone.open(long.document).use {
            it.check(long, 0 to CHUNK)
            assertEquals(0, it.waitFor(CHUNK).getOrThrow().size)
        }
    }

    // -- The network is cut during a song.

    /** Asks for what is not there, and lets the time that a player waits go by. */
    private fun PhoneRule.Reading.waitFor(offset: Int): Result<ByteArray> {
        val pool = Executors.newSingleThreadExecutor()
        try {
            val read = pool.submit(Callable { runCatching { read(offset.toLong(), CHUNK) } })
            Thread.sleep(200)
            assertFalse("the player waits", read.isDone)
            phone.pass(30)
            return read.get(20, TimeUnit.SECONDS)
        } finally {
            pool.shutdownNow()
        }
    }

    /** Plays until the player has what it had received before the cut. Gives the place where nothing more is there. */
    private fun PhoneRule.Reading.playCut(file: FakeNas.File): Int {
        play(file, to = 5 * CHUNK)
        cutFor(1)
        Thread.sleep(300) // What was on its way.
        var at = 5
        val here = media.open(item(file))!!
        while (here.has(at.toLong())) at++
        here.release()
        play(file, from = 5 * CHUNK, to = at * CHUNK)
        return at * CHUNK
    }

    @Test fun `a song cut while it plays waits, then ends, and is whole the next time`() {
        phone.open(long.document).use {
            val at = it.playCut(long)
            assertEquals(0, it.waitFor(at).getOrThrow().size)
            assertEquals("ended for good", 0, it.read(at + 1L * CHUNK, CHUNK).size)
        }
        assertFalse("not taken for the whole song", media.hasWhole(item(long)))
        phone.findNetwork()
        playWhole(long)
    }

    @Test fun `a song cut while it plays waits, then fails if the user chose an error`() {
        choose(NasLibrary.Unread.ERROR)
        phone.open(long.document).use {
            val at = it.playCut(long)
            assertTrue(it.waitFor(at).exceptionOrNull() is ErrnoException)
        }
    }

    @Test fun `a song goes on when the network is back in time`() {
        phone.open(long.document).use {
            val at = it.playCut(long)
            val pool = Executors.newSingleThreadExecutor()
            val read = pool.submit { it.check(long, at to CHUNK) }
            Thread.sleep(200)
            phone.pass(15)
            phone.findNetwork()
            read.get(20, TimeUnit.SECONDS)
            pool.shutdown()
            it.play(long, from = at + CHUNK)
        }
    }

    /** As a new list of songs does. */
    private fun NasCovers.forgetSeen() = NasCovers::class.java.getDeclaredField("of").apply { isAccessible = true }.set(this, -1)

    private companion object {
        /** The most that Android asks for at once. */
        const val CHUNK = 128 * 1024
    }
}
