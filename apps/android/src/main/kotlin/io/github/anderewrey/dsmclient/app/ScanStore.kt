// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.app

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.channels.Channels
import java.security.MessageDigest

/** What a file tells cannot be. */
class DamagedException : IOException("damaged")

/** The file is worth nothing. After another failure it may be read again. */
val IOException.isDamage get() = this is DamagedException || this is EOFException

/** A part of a song, from [at]. */
class Piece(val at: Long, val bytes: ByteArray)

/**
 * The parts of the songs that a player reads to scan them, kept on disk in [dir]: one file per song, and one for its end.
 * The start and the end stay after the scan: a player reads them again to show the cover, and the start to play. The places
 * between serve only a scan. [SongCache] tells what leaves, and when.
 *
 * A song that changes on the NAS (size, name or tags) is another one here.
 */
class ScanStore(private val dir: File, private val now: () -> Long = System::currentTimeMillis) {
    /** What else than the start is here: nothing, what older versions thought enough, or all that a cover needs. */
    private enum class End(val kind: String?) { NONE(null), ALONE("end"), SHORT("tail"), ALL("rest") }

    /**
     * [size] is what it takes on disk, 0 without parts. They are [gone] when they were here and left: not wanted back by themselves.
     * They are [held] by [MediaStore] when it has the whole song. [full] with the places that only a scan reads.
     */
    private data class Entry(
        val size: Long = 0, val scannedAt: Long = 0, val usedAt: Long = 0, val end: End = End.NONE, val full: Boolean = false,
        val gone: Boolean = false, val held: Boolean = false,
    ) {
        val data get() = if (full) FULL else START
    }

    // By name of file. Guarded by this.
    private val entries = HashMap<String, Entry>()

    /** Bytes on disk. */
    @get:Synchronized
    var used = 0L
        private set

    init {
        dir.mkdirs()
        val ends = HashMap<String, File>()
        for (file in dir.listFiles().orEmpty()) {
            val name = file.name.substringBeforeLast('.')
            when (file.extension) {
                FULL, START -> put(name) { it.copy(size = it.size + file.length(), usedAt = maxOf(it.usedAt, file.lastModified()), full = file.extension == FULL) }
                SCANNED -> put(name) { it.copy(scannedAt = file.lastModified(), usedAt = maxOf(it.usedAt, file.lastModified())) }
                in ENDS -> {
                    // Two only after a crash: the later kind is the good one.
                    val (old, new) = listOfNotNull(ends[name], file).sortedBy { ENDS.indexOf(it.extension) }.let { it.first() to it.last() }
                    if (old != new) old.delete()
                    ends[name] = new
                }
                GONE -> put(name) { it.copy(gone = true) }
                HELD -> put(name) { it.copy(held = true, usedAt = maxOf(it.usedAt, file.lastModified())) }
                else -> file.delete() // Interrupted while writing.
            }
        }
        // Parts that came back just before a crash.
        for ((name, entry) in entries.toMap()) if (entry.gone && entry.size > 0) {
            file(name, GONE).delete()
            put(name) { it.copy(gone = false) }
        }
        for ((name, file) in ends) {
            if (has(name)) put(name) { it.copy(size = it.size + file.length(), end = End.entries.first { it.kind == file.extension }) } else file.delete()
        }
    }

    /** When it was last played, or here. */
    @Synchronized
    fun usedAt(song: NasItem) = entries[song.version]?.usedAt

    /** Neither here, nor scanned already, nor gone. */
    @Synchronized
    fun wants(song: NasItem) = song.version !in entries

    @Synchronized
    fun wasScanned(song: NasItem) = (entries[song.version]?.scannedAt ?: 0) != 0L

    /** Here, or in the whole song. */
    @Synchronized
    fun has(song: NasItem) = has(song.version) || entries[song.version]?.held == true

    private fun has(name: String) = (entries[name]?.size ?: 0) > 0

    /** Not all here, scanned or not, and not gone. */
    @Synchronized
    fun lacks(song: NasItem): Boolean {
        val entry = entries[song.version] ?: return true
        return !entry.gone && !entry.held && entry.end != End.ALL
    }

    /** [total] is the size of the whole song. */
    fun add(song: NasItem, total: Long, pieces: List<Piece>) {
        val file = write(song.version, FULL, total, pieces)
        synchronized(this) {
            // Played to its end meanwhile.
            if (entries[song.version]?.held == true) {
                file.delete()
                return
            }
            // An end from before would be of another size.
            erase(song.version, START, GONE)
            put(song.version) { it.copy(size = file.length(), usedAt = now(), end = End.NONE, full = true, gone = false) }
        }
    }

    /** The size of a song whose parts are here, and what is still to download for its cover. Null if they are not here. */
    fun missing(song: NasItem): Pair<Long, List<LongRange>>? = open(song)?.use {
        val (start, end) = ScanSync.ends(it.layout(), it.total)
        it.total to listOf(0L to start, end to it.total).map { (from, to) -> it.here(from) until to }.filter { range -> !range.isEmpty() }
    }

    /** Adds the [pieces] that were [missing]. */
    @Synchronized
    fun complete(song: NasItem, total: Long, pieces: List<Piece>) {
        val name = song.version
        // Its other parts may have left meanwhile.
        if (!has(name) || !lacks(song)) return
        val old = entries.getValue(name).end.kind
        if (pieces.isEmpty() && old != null) {
            if (!file(name, old).renameTo(file(name, TAIL))) throw IOException("not saved")
            put(name) { it.copy(end = End.ALL) }
        } else {
            addRest(name, total, pieces, End.ALL)
        }
    }

    /**
     * Keeps what a player had to ask the NAS for all the same: [blocks] read from the start on, or up to the end. Whatever the
     * reason, the next time it is here.
     */
    @Synchronized
    fun learn(song: NasItem, total: Long, blocks: List<Piece>): Boolean {
        val name = song.version
        val kept = open(song) ?: return false
        val new = mutableListOf<Piece>()
        kept.use {
            if (it.total != total) return false
            var from = it.here(0)
            for (block in blocks.sortedBy(Piece::at)) {
                val to = block.at + block.bytes.size
                if (block.at <= from && to > from) {
                    new += Piece(from, block.bytes.copyOfRange((from - block.at).toInt(), block.bytes.size))
                    from = maxOf(to, it.here(to))
                } else if (to == total && it.here(block.at) < total && block.at > from) {
                    new += block
                }
            }
        }
        if (new.isEmpty()) return false
        addRest(name, total, new, entries.getValue(name).end.let { if (it == End.NONE) End.ALONE else it })
        return true
    }

    private fun addRest(name: String, total: Long, pieces: List<Piece>, end: End) {
        val entry = entries.getValue(name)
        val old = entry.end.kind?.let { file(name, it) }
        val before = old?.length() ?: 0
        val rest = old?.let { Parts(it).use(Parts::pieces) }.orEmpty()
        val file = write(name, end.kind!!, total, ScanSync.join((pieces + rest).sortedBy(Piece::at)))
        if (old != null && old != file) old.delete()
        put(name) { it.copy(size = it.size - before + file.length(), end = end) }
    }

    private fun write(name: String, kind: String, total: Long, pieces: List<Piece>): File {
        val new = file(name, "$kind.new")
        DataOutputStream(new.outputStream().buffered()).use { out ->
            out.writeLong(total)
            out.writeInt(pieces.size)
            for (piece in pieces) {
                out.writeLong(piece.at)
                out.writeInt(piece.bytes.size)
            }
            for (piece in pieces) out.write(piece.bytes)
        }
        return file(name, kind).also {
            if (!new.renameTo(it)) throw IOException("not saved")
            it.setLastModified(now())
        }
    }

    /** The parts of a song, to read from; null if there are none. */
    @Synchronized
    fun open(song: NasItem): Kept? {
        val name = song.version
        val entry = entries[name]?.takeIf { it.size > 0 } ?: return null
        return try {
            Kept(file(name, entry.data), entry.end.kind?.let { file(name, it) })
        } catch (e: IOException) {
            if (e.isDamage) delete(name) // To be prepared again.
            null
        }
    }

    /** A player played it: it stays, or comes back at the next occasion. Not for a cover shown or a scan. */
    @Synchronized
    fun played(song: NasItem) {
        val name = song.version
        val entry = entries[name] ?: return
        if (entry.gone) wantAgain(name)
        if (name !in entries) return
        for (kind in listOf(FULL, START, SCANNED, HELD)) file(name, kind).setLastModified(now())
        put(name) { it.copy(usedAt = now()) }
    }

    @Synchronized
    fun scanned(song: NasItem) {
        if (wasScanned(song)) return // A second scan does not make it a song in use.
        mark(song.version, SCANNED)
        put(song.version) { it.copy(scannedAt = now(), usedAt = maxOf(it.usedAt, now())) }
    }

    /** The song changed on the NAS under the same name. */
    @Synchronized
    fun drop(song: NasItem) = delete(song.version)

    /** The whole song is kept elsewhere: its parts leave. */
    @Synchronized
    fun hold(name: String) {
        erase(name, FULL, START, GONE)
        mark(name, HELD)
        put(name) { Entry(scannedAt = it.scannedAt, usedAt = now(), held = true) }
    }

    /** The whole song is not kept elsewhere any more: here are its [ends]. */
    @Synchronized
    fun back(name: String, ends: MediaStore.Ends?) {
        val entry = entries[name] ?: return
        if (!entry.held) return
        release(name)
        if (ends == null) return
        try {
            val start = write(name, START, ends.total, listOf(ends.start))
            val end = write(name, TAIL, ends.total, listOf(ends.end))
            start.setLastModified(entry.usedAt)
            put(name) { Entry(start.length() + end.length(), entry.scannedAt, entry.usedAt, end = End.ALL) }
        } catch (e: IOException) {
            erase(name, START)
        }
    }

    /** After a start: only the songs of these [names] are kept elsewhere. */
    @Synchronized
    fun holdOnly(names: Set<String>) {
        for ((name, entry) in entries.toMap()) if (entry.held && name !in names) release(name)
        for (name in names) if (entries[name]?.held != true) hold(name)
    }

    private fun release(name: String) {
        file(name, HELD).delete()
        if (entries.getValue(name).scannedAt == 0L) entries.remove(name) else put(name) { it.copy(held = false) }
    }

    /**
     * The places that only a scan reads leave, for the songs scanned before a time, while [missing] tells so. They come
     * after the start in the file: it is cut there.
     */
    fun trim(scannedBefore: Long, missing: () -> Boolean = { true }) {
        val names = synchronized(this) { entries.filterValues { it.full && it.scannedAt != 0L && it.scannedAt <= scannedBefore }.keys }
        for (name in names) {
            if (!missing()) return
            cut(name) // One at a time: a player may be opening another.
        }
    }

    @Synchronized
    private fun cut(name: String) {
        val entry = entries[name]?.takeIf { it.full } ?: return
        try {
            val file = file(name, FULL)
            val before = file.length()
            RandomAccessFile(file, "rw").use { it.setLength(minOf(before, startEnd(it))) }
            val start = file(name, START)
            val renamed = file.renameTo(start)
            val left = if (renamed) start else file
            left.setLastModified(entry.usedAt)
            put(name) { it.copy(size = it.size - before + left.length(), full = !renamed) }
        } catch (e: IOException) {
            delete(name)
        }
    }

    /** Where the start of the song ends in its [file] of parts. */
    private fun startEnd(file: RandomAccessFile): Long {
        file.seek(8)
        val place = 12L + file.readInt() * 12L
        file.seek(20)
        val first = file.readInt()
        if (place !in 24..file.length() || first < 0) throw DamagedException()
        file.seek(0)
        val head = Layout.of(file.readLong()) { at, count ->
            if (at + count > first) null else ByteArray(count).also { file.seek(place + at); file.readFully(it) }
        }.head
        return place + minOf(first.toLong(), ScanSync.startOf(head))
    }

    /** What is gone is wanted again. */
    @Synchronized
    fun restore() {
        for ((name, entry) in entries.toMap()) if (entry.gone) wantAgain(name)
    }

    private fun wantAgain(name: String) {
        file(name, GONE).delete()
        if (entries.getValue(name).scannedAt == 0L) entries.remove(name) else put(name) { it.copy(gone = false) }
    }

    /** All the parts leave. What was scanned is still known. */
    @Synchronized
    fun empty() {
        for ((name, entry) in entries.toMap()) if (entry.size > 0 || entry.held) free(name)
    }

    /** Forgets the songs that are not on the NAS any more, and makes room when there is more than [limit]. */
    @Synchronized
    fun clean(songs: Collection<NasItem>, limit: Long = Long.MAX_VALUE) {
        val names = songs.mapTo(HashSet(), NasItem::version)
        for (name in entries.keys.toList()) if (name !in names) delete(name)
        leave(0, limit)
    }

    /** Songs leave, whichever they are, to have room for [bytes] more within [limit]. */
    @Synchronized
    fun leave(bytes: Long, limit: Long) = room(bytes, limit) { true }

    /**
     * Whether [bytes] more for [song] stay within [limit], once others have left: those already scanned for a song that was
     * not, those played longer ago for another.
     */
    @Synchronized
    fun room(song: NasItem, bytes: Long, limit: Long): Boolean {
        val own = entries[song.version] ?: return room(bytes, limit) { it.scannedAt != 0L }
        return room(bytes, limit) { it.usedAt < own.usedAt }
    }

    /** Whether [room] could say yes. Removes nothing. */
    @Synchronized
    fun mayEnter(song: NasItem, bytes: Long, limit: Long): Boolean {
        if (used + bytes <= limit) return true
        val own = entries[song.version] ?: return true
        return oldest() < own.usedAt
    }

    private fun oldest() = entries.values.filter { it.size > 0 }.minOfOrNull { it.usedAt } ?: Long.MAX_VALUE

    private fun room(bytes: Long, limit: Long, mayLeave: (Entry) -> Boolean): Boolean {
        if (used + bytes <= limit) return true
        // More than needed, or every new song would clean up again.
        for ((name, _) in entries.filter { it.value.size > 0 && mayLeave(it.value) }.toList().sortedBy { it.second.usedAt }) {
            free(name)
            if (used + bytes <= limit - limit / 10) return true
        }
        return used + bytes <= limit
    }

    private fun file(name: String, kind: String) = File(dir, "$name.$kind")

    /** Deletes the files of these [kinds], and the end, whatever its kind. */
    private fun erase(name: String, vararg kinds: String) {
        for (kind in kinds.asList() + ENDS) file(name, kind).delete()
    }

    /** Without room for it, only a restart forgets it. */
    private fun mark(name: String, kind: String) = file(name, kind).run {
        runCatching { createNewFile() }
        setLastModified(now())
    }

    private fun put(name: String, change: (Entry) -> Entry) {
        val old = entries[name] ?: Entry()
        val new = change(old)
        entries[name] = new
        used += new.size - old.size
    }

    private fun free(name: String) {
        erase(name, FULL, START, HELD)
        runCatching { file(name, GONE).createNewFile() }
        put(name) { Entry(scannedAt = it.scannedAt, usedAt = it.usedAt, gone = true) }
    }

    private fun delete(name: String) {
        erase(name, FULL, START, SCANNED, GONE, HELD)
        used -= entries.remove(name)?.size ?: 0
    }

    /** The parts of one song. Read by one thread at a time. */
    class Kept(file: File, end: File? = null) : AutoCloseable {
        private val files = mutableListOf<Parts>()

        /** Size of the whole song. */
        val total: Long

        init {
            try {
                files += Parts(file)
                if (end != null) files += Parts(end)
            } catch (e: IOException) {
                close()
                throw e
            }
            total = files[0].total
        }

        /** Fills [data] with [count] bytes from [position], or gives false if one of them is not here. */
        fun read(position: Long, count: Int, data: ByteArray): Boolean {
            var done = 0
            while (done < count) {
                val more = files.maxOf { it.read(position + done, count - done, data, done) }
                if (more == 0) return false
                done += more
            }
            return true
        }

        /** Where what is here in a row from [position] ends. */
        internal fun here(position: Long): Long {
            var at = position
            while (true) at = files.maxOf { it.here(at) }.takeIf { it > at } ?: return at
        }

        /**
         * The song without its sound: its tags as they are, zeros for the rest. A player shows the cover, but cannot start it.
         * Nothing at all of an MP4 file, which would still look right. Never asks the NAS.
         */
        fun silent(position: Long, count: Int, data: ByteArray): Int {
            val size = minOf(count.toLong(), total - position).coerceAtLeast(0).toInt()
            data.fill(0, 0, size)
            val kind = ByteArray(8)
            if (read(0, minOf(8, total).toInt(), kind) && String(kind, 4, 4, Charsets.ISO_8859_1) == "ftyp") return size
            val layout = layout()
            for ((from, to) in listOf(0L to layout.head, ScanSync.ends(layout, total).second to total)) {
                val first = maxOf(from, position)
                val part = ByteArray((minOf(to, position + size) - first).coerceAtLeast(0).toInt())
                if (part.isNotEmpty() && read(first, part.size, part)) part.copyInto(data, (first - position).toInt())
            }
            return size
        }

        internal fun layout() = Layout.of(total) { at, count -> ByteArray(count).takeIf { read(at, count, it) } }

        override fun close() = files.forEach(Parts::close)
    }

    /** One file of parts. */
    private class Parts(file: File) : AutoCloseable {
        private class Part(val at: Long, val size: Int, val place: Long)

        private val from = RandomAccessFile(file, "r")
        private val parts: List<Part>
        val total: Long

        init {
            try {
                val head = DataInputStream(Channels.newInputStream(from.channel).buffered())
                total = head.readLong()
                val length = from.length()
                val count = head.readInt()
                // A cut of power may leave a file without its bytes.
                if (total <= 0 || count !in 0..(length - 12) / 12) throw DamagedException()
                val sizes = List(count) { head.readLong() to head.readInt() }
                if (sizes.any { (at, size) -> at !in 0..total || size !in 0..total - at }) throw DamagedException()
                var place = 12L + sizes.size * 12
                // The file may be cut after the start of the song.
                parts = sizes.map { (at, size) -> Part(at, minOf(size.toLong(), length - place).toInt(), place).also { place += size } }.filter { it.size > 0 }
            } catch (e: IOException) {
                from.close()
                throw e
            }
        }

        fun here(position: Long) = part(position)?.let { it.at + it.size } ?: position

        private fun part(position: Long) = parts.find { position >= it.at && position < it.at + it.size }

        fun pieces() = parts.map { part -> Piece(part.at, ByteArray(part.size).also { read(part.at, part.size, it, 0) }) }

        /** Puts up to [count] bytes in [data], and tells how many are here in a row. */
        fun read(position: Long, count: Int, data: ByteArray, to: Int): Int {
            val part = part(position) ?: return 0
            val here = minOf(count.toLong(), part.at + part.size - position).toInt()
            from.seek(part.place + position - part.at)
            return try {
                from.readFully(data, to, here)
                here
            } catch (e: IOException) {
                0 // Cut since it was opened.
            }
        }

        override fun close() = from.close()
    }

    companion object {
        private const val FULL = "part"
        private const val START = "start"
        private const val HELD = "held"
        private val TAIL = End.ALL.kind!!
        private val ENDS = End.entries.mapNotNull { it.kind } // Oldest first.
        private const val SCANNED = "scanned"
        private const val GONE = "gone"

        fun hash(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).take(8).joinToString("") { "%02x".format(it) }
    }
}
