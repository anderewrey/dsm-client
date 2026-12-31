// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.app

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.security.MessageDigest

/** A part of a song, from [at]. */
class Piece(val at: Long, val bytes: ByteArray)

/**
 * The parts of the songs that a player reads to scan them, kept on disk in [dir]: one file per song, and one for its end.
 * They stay after the scan: a player reads the start and the end again to show the cover, and the start to play. When
 * they take too much room, those of the songs played least recently leave, a tenth of the room at once.
 *
 * A song that changes on the NAS (size, name or tags) is another one here.
 */
class ScanStore(private val dir: File, private val now: () -> Long = System::currentTimeMillis) {
    /** [size] is what it takes on disk, 0 without parts. They are [gone] when they were here and left: not wanted back by themselves. */
    private data class Entry(val size: Long = 0, val scannedAt: Long = 0, val usedAt: Long = 0, val end: Boolean = false, val gone: Boolean = false)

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
                DATA -> put(name) { it.copy(size = it.size + file.length(), usedAt = maxOf(it.usedAt, file.lastModified())) }
                SCANNED -> put(name) { it.copy(scannedAt = file.lastModified(), usedAt = maxOf(it.usedAt, file.lastModified())) }
                END -> ends[name] = file
                GONE -> put(name) { it.copy(gone = true) }
                else -> file.delete() // Interrupted while writing.
            }
        }
        for ((name, file) in ends) {
            if (has(name)) put(name) { it.copy(size = it.size + file.length(), end = true) } else file.delete()
        }
    }

    /** Neither here, nor scanned already, nor gone. */
    @Synchronized
    fun wants(song: NasItem) = song.version !in entries

    @Synchronized
    fun wasScanned(song: NasItem) = (entries[song.version]?.scannedAt ?: 0) != 0L

    @Synchronized
    fun has(song: NasItem) = has(song.version)

    private fun has(name: String) = (entries[name]?.size ?: 0) > 0

    /** Not all here, scanned or not, and not gone. */
    @Synchronized
    fun lacks(song: NasItem): Boolean {
        val entry = entries[song.version] ?: return true
        return !entry.gone && !entry.end
    }

    /** [total] is the size of the whole song. */
    fun add(song: NasItem, total: Long, pieces: List<Piece>) {
        val file = write(song.version, DATA, total, pieces)
        synchronized(this) {
            // An end from before would be of another size.
            File(dir, "${song.version}.$END").delete()
            File(dir, "${song.version}.$GONE").delete()
            put(song.version) { it.copy(size = file.length(), usedAt = now(), end = false, gone = false) }
        }
    }

    /** The end of a song whose other parts are here. */
    fun addEnd(song: NasItem, total: Long, end: Piece) {
        val file = write(song.version, END, total, listOf(end))
        synchronized(this) {
            // Its other parts may have left meanwhile.
            if (has(song) && lacks(song)) put(song.version) { it.copy(size = it.size + file.length(), end = true) } else if (!has(song)) file.delete()
        }
    }

    /** Size of the whole song, from its parts. */
    fun total(song: NasItem): Long = File(dir, "${song.version}.$DATA").inputStream().use { DataInputStream(it).readLong() }

    private fun write(name: String, kind: String, total: Long, pieces: List<Piece>): File {
        val new = File(dir, "$name.$kind.new")
        DataOutputStream(new.outputStream().buffered()).use { out ->
            out.writeLong(total)
            out.writeInt(pieces.size)
            for (piece in pieces) {
                out.writeLong(piece.at)
                out.writeInt(piece.bytes.size)
            }
            for (piece in pieces) out.write(piece.bytes)
        }
        return File(dir, "$name.$kind").also {
            if (!new.renameTo(it)) throw IOException("not saved")
            it.setLastModified(now())
        }
    }

    /** The parts of a song, to read from; null if there are none. */
    fun open(song: NasItem): Kept? {
        val name = song.version
        val data = File(dir, "$name.$DATA")
        val end = synchronized(this) {
            if (!has(name)) return null
            entries.getValue(name).end
        }
        return try {
            Kept(data, if (end) File(dir, "$name.$END") else null)
        } catch (e: IOException) {
            null
        }
    }

    /** A player played it: it stays, or comes back at the next occasion. Not for a cover shown or a scan. */
    @Synchronized
    fun played(song: NasItem) {
        val name = song.version
        val entry = entries[name] ?: return
        if (entry.gone) back(name)
        if (name !in entries) return
        for (kind in listOf(DATA, SCANNED)) File(dir, "$name.$kind").setLastModified(now())
        put(name) { it.copy(usedAt = now()) }
    }

    @Synchronized
    fun scanned(song: NasItem) {
        val name = song.version
        if (entries[name]?.scannedAt?.let { it != 0L } == true) return // A second scan does not make it a song in use.
        val mark = File(dir, "$name.$SCANNED")
        mark.createNewFile()
        mark.setLastModified(now())
        put(name) { it.copy(scannedAt = now(), usedAt = maxOf(it.usedAt, now())) }
    }

    /** The song changed on the NAS under the same name. */
    @Synchronized
    fun drop(song: NasItem) = delete(song.version)

    /** What is gone is wanted again. */
    @Synchronized
    fun restore() {
        for ((name, entry) in entries.toMap()) if (entry.gone) back(name)
    }

    private fun back(name: String) {
        File(dir, "$name.$GONE").delete()
        if (entries.getValue(name).scannedAt == 0L) entries.remove(name) else put(name) { it.copy(gone = false) }
    }

    /** All the parts leave. What was scanned is still known. */
    @Synchronized
    fun empty() {
        for ((name, entry) in entries.toMap()) if (entry.size > 0) free(name)
    }

    /** Forgets the songs that are not on the NAS any more, and makes room when there is more than [limit]. */
    @Synchronized
    fun clean(songs: Collection<NasItem>, limit: Long = Long.MAX_VALUE) {
        val names = songs.mapTo(HashSet(), NasItem::version)
        for (name in entries.keys.toList()) if (name !in names) delete(name)
        room(0, limit) { true }
    }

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

    @Synchronized
    fun clear() {
        dir.deleteRecursively()
        entries.clear()
        used = 0
        dir.mkdirs()
    }

    private fun put(name: String, change: (Entry) -> Entry) {
        val old = entries[name] ?: Entry()
        val new = change(old)
        entries[name] = new
        used += new.size - old.size
    }

    private fun free(name: String) {
        File(dir, "$name.$DATA").delete()
        File(dir, "$name.$END").delete()
        File(dir, "$name.$GONE").createNewFile()
        put(name) { Entry(scannedAt = it.scannedAt, usedAt = it.usedAt, gone = true) }
    }

    private fun delete(name: String) {
        for (kind in listOf(DATA, END, SCANNED, GONE)) File(dir, "$name.$kind").delete()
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
        fun read(position: Long, count: Int, data: ByteArray): Boolean = files.any { it.read(position, count, data) }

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
                val head = DataInputStream(from.channel.let { java.nio.channels.Channels.newInputStream(it) }.buffered())
                total = head.readLong()
                val sizes = List(head.readInt()) { head.readLong() to head.readInt() }
                var place = 12L + sizes.size * 12
                parts = sizes.map { (at, size) -> Part(at, size, place).also { place += size } }
            } catch (e: IOException) {
                from.close()
                throw e
            }
        }

        fun read(position: Long, count: Int, data: ByteArray): Boolean {
            val part = parts.find { position >= it.at && position + count <= it.at + it.size } ?: return false
            from.seek(part.place + position - part.at)
            from.readFully(data, 0, count)
            return true
        }

        override fun close() = from.close()
    }

    companion object {
        private const val DATA = "part"
        private const val END = "end"
        private const val SCANNED = "scanned"
        private const val GONE = "gone"

        fun hash(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).take(8).joinToString("") { "%02x".format(it) }
    }
}
