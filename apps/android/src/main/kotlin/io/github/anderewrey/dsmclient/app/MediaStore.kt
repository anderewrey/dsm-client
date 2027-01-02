// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.app

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.BitSet

/**
 * The songs that were played, kept whole in [dir] to be played again without the NAS. A song grows block by block, from
 * any place: its file has its final size from the start, with holes, and a map tells which blocks are there.
 *
 * [SongCache] tells when songs must leave. A song that changes on the NAS is another one here too.
 */
class MediaStore(
    private val dir: File,
    private val blockSize: Int = 128 * 1024,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private class Entry(var bytes: Long, var usedAt: Long, var whole: Boolean, var media: Media? = null)

    // By name of file. Guarded by this. This lock is taken before the one of a [Media], never after.
    private val entries = HashMap<String, Entry>()

    /** Bytes of the blocks here. Read without a lock: [ScanStore] reads it under its own, and is called under the one of this. */
    @Volatile
    var used = 0L
        private set

    /** Bytes of the songs in use, which cannot leave. */
    @get:Synchronized
    val busy get() = entries.values.sumOf { if (it.media != null) it.bytes else 0 }

    /** Told the name of a song that is now whole. */
    var whole: (name: String) -> Unit = {}

    /** Told the name of a song that made room for others, with its start and its end if it was whole. */
    var leaves: (name: String, ends: Ends?) -> Unit = { _, _ -> }

    @get:Synchronized
    val wholeSongs get() = entries.values.count { it.whole }

    init {
        dir.mkdirs()
        val files = dir.listFiles().orEmpty().associateByTo(HashMap()) { it.name }
        for (file in files.values.filter { it.extension == MAP }) {
            val name = file.nameWithoutExtension
            val map = try { Map.load(file) } catch (e: IOException) { null }
            val data = files["$name.$DATA"]
            if (map == null || map.blockSize != blockSize || data?.length() != map.total) continue
            files -= listOf(file.name, data.name)
            val bytes = map.bytes()
            entries[name] = Entry(bytes, file.lastModified(), bytes == map.total)
            used += bytes
        }
        // Interrupted before anything of it was sure.
        files.values.forEach(File::delete)
    }

    @Synchronized
    fun wholeNames(): Set<String> = entries.filterValues { it.whole }.keys

    @Synchronized
    fun hasWhole(song: NasItem) = entries[song.version]?.whole == true

    /** What is here of a song, to be released after use; null if there is nothing. */
    @Synchronized
    fun open(song: NasItem): Media? {
        val entry = entries[song.version] ?: return null
        entry.media?.let { it.users++; return it }
        return try {
            val map = Map.load(map(song.version))
            Media(song.version, map).also {
                entry.media = it
                // Less than before if the last map could not be saved.
                used += map.bytes() - entry.bytes
                entry.bytes = map.bytes()
                entry.whole = map.bytes() == map.total
            }
        } catch (e: IOException) {
            if (e.isDamage) delete(song.version)
            null
        }
    }

    /** How many bytes are here of a song. */
    @Synchronized
    fun bytesOf(song: NasItem) = entries[song.version]?.bytes ?: 0

    /** The size of a song that is here, even in part. */
    fun totalOf(song: NasItem): Long? = open(song)?.run { total.also { release() } }

    /** How much is missing of a song of [total] bytes. */
    @Synchronized
    fun lacks(song: NasItem, total: Long) = total - bytesOf(song)

    /** The song, of [total] bytes, to be completed: it is being played. */
    @Synchronized
    fun keep(song: NasItem, total: Long): Media? {
        val name = song.version
        if (total <= 0) return null
        if (name !in entries) {
            val map = Map(total, blockSize, BitSet())
            try {
                RandomAccessFile(data(name), "rw").use { it.setLength(total) }
                map.save(map(name), now())
            } catch (e: IOException) {
                data(name).delete()
                return null
            }
            entries[name] = Entry(0, now(), whole = false)
        }
        return open(song)?.also { played(song) }
    }

    @Synchronized
    fun played(song: NasItem) {
        val entry = entries[song.version] ?: return
        entry.usedAt = now()
        map(song.version).setLastModified(now())
    }

    /** The song changed on the NAS under the same name. */
    @Synchronized
    fun drop(song: NasItem) = delete(song.version)

    /** Songs that can leave, by name of file. They take [bytes], and none was used after [usedAt]. */
    class Unused(val names: List<String>, val bytes: Long, val usedAt: Long)

    /** The songs not in use, by name of file: the ones used least recently first. */
    private fun idle() = entries.filterValues { it.media == null }.toList().sortedBy { it.second.usedAt }

    /** The songs used least recently, [but] some, and but those in use: as few as give [bytes]. Null when all of them do not. */
    @Synchronized
    fun unused(bytes: Long, but: Set<String>): Unused? {
        var sum = 0L
        val names = mutableListOf<String>()
        for ((name, entry) in idle()) {
            if (entry.bytes == 0L || name in but) continue
            names += name
            sum += entry.bytes
            if (sum >= bytes) return Unused(names, sum, entry.usedAt)
        }
        return null
    }

    /** They leave, except those in use by now. */
    @Synchronized
    fun remove(unused: Unused) {
        for (name in unused.names) if (entries[name]?.media == null) remove(name)
    }

    /** The user does not want its sound on the phone any more: it leaves as if it made room. */
    fun remove(song: NasItem) = remove(song.version)

    @Synchronized
    private fun remove(name: String) {
        val entry = entries[name] ?: return
        val ends = if (entry.whole) ends(name) else null
        delete(name)
        leaves(name, ends)
    }

    /** Forgets the songs that are not on the NAS any more. */
    @Synchronized
    fun clean(songs: Collection<NasItem>) {
        val names = songs.mapTo(HashSet(), NasItem::version)
        for (name in entries.keys.toList()) if (name !in names) delete(name)
    }

    /** Everything leaves. A song in use can still be read by the player that has it open. */
    @Synchronized
    fun clear() = entries.keys.toList().forEach(::delete)

    /** Songs leave while [missing] tells so, the ones played least recently first, if [before] that time. Those in use stay, and [but]. */
    fun leave(but: NasItem?, before: Long, missing: () -> Boolean) {
        for ((name, entry) in synchronized(this) { idle() }) {
            if (name == but?.version || entry.usedAt >= before) continue
            if (!missing()) return
            // One at a time: a player may be opening another, or this one.
            synchronized(this) { if (entries[name]?.run { media == null && usedAt < before } == true) remove(name) }
        }
    }

    private fun ends(name: String): Ends? = try {
        RandomAccessFile(data(name), "r").use { file ->
            fun part(from: Long, to: Long) = Piece(from, ByteArray((to - from).toInt()).also { file.seek(from); file.readFully(it) })
            val total = file.length()
            val layout = Layout.of(total) { at, count -> if (at + count <= total) part(at, at + count).bytes else null }
            val (start, end) = ScanSync.ends(layout, total)
            Ends(total, part(0, start), part(end, total))
        }
    } catch (e: IOException) {
        null
    }

    private fun delete(name: String) {
        val entry = entries.remove(name) ?: return
        used -= entry.bytes
        entry.media?.dropped = true
        data(name).delete()
        map(name).delete()
    }

    private fun data(name: String) = File(dir, "$name.$DATA")
    private fun map(name: String) = File(dir, "$name.$MAP")

    /** What tags and covers are read from, in a song of [total] bytes. */
    class Ends(val total: Long, val start: Piece, val end: Piece)

    /** One song, shared by all that read it or complete it. Called from any thread. */
    inner class Media internal constructor(private val name: String, map: Map) {
        val total = map.total

        /** How many blocks make the whole song. */
        val blocks = map.blocks

        // Not a channel: an interrupted thread would close it for all.
        private val file = RandomAccessFile(data(name), "rw")
        private val here = map.here
        private val saving = Any()
        private var unsaved = 0
        private var closed = false
        internal var users = 1

        /** Left the store: nothing more is kept, what is here can be read until the end. */
        @Volatile var dropped = false
            internal set

        fun has(index: Long): Boolean = synchronized(file) { here[index.toInt()] }

        /** The first block that is not here, from [from] on, then before it; null if the song is whole. */
        fun missing(from: Long): Long? = synchronized(file) {
            here.nextClearBit(from.toInt().coerceIn(0, blocks)).takeIf { it < blocks } ?: here.nextClearBit(0).takeIf { it < blocks }
        }?.toLong()

        /** Fills [data] with [count] bytes from [position], or gives false if one of them is not here. */
        fun read(position: Long, count: Int, data: ByteArray): Boolean = synchronized(file) {
            if (closed || count <= 0 || position + count > total) return false
            val last = ((position + count - 1) / blockSize).toInt()
            if (here.nextClearBit((position / blockSize).toInt()) <= last) return false
            try {
                file.seek(position)
                file.readFully(data, 0, count)
                true
            } catch (e: IOException) {
                false
            }
        }

        fun block(index: Long): Block? {
            if (!has(index)) return null
            val bytes = ByteArray(sizeOf(index))
            return if (read(index * blockSize, bytes.size, bytes)) Block(bytes, total) else null
        }

        /** Keeps a block. A failure of the phone's storage is an [IOException]. */
        fun write(index: Long, block: Block) {
            if (block.total != total) throw ChangedException()
            val full = synchronized(file) {
                if (closed || dropped || here[index.toInt()]) return
                file.seek(index * blockSize)
                file.write(block.bytes)
                here.set(index.toInt())
                unsaved++
                here.cardinality() == blocks
            }
            synchronized(this@MediaStore) {
                val entry = entries[name]?.takeIf { it.media === this } ?: return
                entry.bytes += block.bytes.size
                used += block.bytes.size
            }
            if (full || synchronized(file) { unsaved >= SAVE_EVERY }) save()
            if (full) synchronized(this@MediaStore) { if (!dropped && entries[name]?.whole == true) whole(name) }
        }

        /** The map tells of a block only once its bytes are on disk, and the song is whole only once the map tells so. */
        private fun save() = synchronized(saving) {
            val blocks: Int
            val map = synchronized(file) {
                if (closed || unsaved == 0) return
                blocks = unsaved
                unsaved = 0
                Map(total, blockSize, here.clone() as BitSet)
            }
            file.fd.sync()
            synchronized(this@MediaStore) {
                val entry = entries[name]?.takeIf { it.media === this } ?: return
                try {
                    map.save(map(name), entry.usedAt)
                } catch (e: IOException) {
                    synchronized(file) { unsaved += blocks } // The phone may have room later.
                    throw e
                }
                if (map.bytes() == total) entry.whole = true
            }
        }

        fun release() {
            // What is not saved is downloaded again.
            runCatching { save() }
            synchronized(this@MediaStore) {
                if (--users > 0) return
                entries[name]?.let { if (it.media === this) it.media = null }
                synchronized(file) {
                    closed = true
                    file.close()
                }
            }
        }

        private fun sizeOf(index: Long) = minOf(blockSize.toLong(), total - index * blockSize).toInt()
    }

    /** What is [here] of a song of [total] bytes. */
    internal class Map(val total: Long, val blockSize: Int, val here: BitSet) {
        val blocks = ((total + blockSize - 1) / blockSize).toInt()

        fun bytes(): Long {
            val last = if (here[blocks - 1]) blocks.toLong() * blockSize - total else 0
            return here.cardinality().toLong() * blockSize - last
        }

        fun save(file: File, at: Long) {
            val new = File(file.path + ".new")
            DataOutputStream(new.outputStream().buffered()).use {
                it.writeLong(total)
                it.writeInt(blockSize)
                it.write(here.toByteArray())
            }
            if (!new.renameTo(file)) throw IOException("not saved")
            file.setLastModified(at)
        }

        companion object {
            fun load(file: File) = DataInputStream(file.inputStream().buffered()).use {
                val total = it.readLong()
                val blockSize = it.readInt()
                val map = Map(total, blockSize, BitSet.valueOf(it.readBytes()))
                if (total <= 0 || blockSize <= 0 || map.here.length() > map.blocks) throw DamagedException()
                map
            }
        }
    }

    private companion object {
        const val DATA = "song"
        const val MAP = "map"
        const val SAVE_EVERY = 8
    }
}
