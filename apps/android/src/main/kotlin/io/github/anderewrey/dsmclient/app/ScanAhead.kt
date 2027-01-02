// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.app

import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Recognises a player that scans the tags of a folder, and fetches what it is about to read from the next songs into
 * [cache]. Seen with both scanners of Musicolet: songs are opened in the order of the listing, and read at their
 * start, at 20, 40, 60 and 80 % of the audio, and for one of them at their end. Nearly all of a scan is waiting for
 * these blocks, one after the other.
 *
 * A player also opens songs in a row to show their covers, but reads only their start and end: a scan is one only once
 * a song of the row was read at [MIN_PLACES] places.
 *
 * Prepares [songs] songs at most, with [threads] requests at a time, as long as songs are being opened, none is
 * playing, and [allowed] says yes. A block that fails is left to the player's own reading.
 */
class ScanAhead(
    private val cache: BlockCache,
    private val listed: (folder: String) -> List<NasItem>?,
    private val allowed: () -> Boolean,
    private val ready: (NasItem) -> Boolean = { false },
    private val fetch: (song: String, index: Long) -> Block,
    private val log: (String) -> Unit = {},
    private val now: () -> Long,
    private val blockSize: Int = 128 * 1024,
    private val songs: Int = 4,
    threads: Int = 4,
    private val idleMs: Long = 5000,
    private val playingMs: Long = 3000,
) {
    /** One opening of a song by a player. */
    inner class Opening internal constructor(val song: String, private val at: Long) {
        internal val playing get() = now() - at > playingMs

        internal val inRow get() = at >= firstAt

        /** [downloaded] by the player's own reading, which went to this many separate [places] of the song. */
        fun close(downloaded: Long, places: Int, sampled: Boolean = false) = closed(this, downloaded, wasScan(places, sampled))

        /**
         * Whether that many [places] read tell a scan from a cover shown, or a song played from its start. In a short song
         * they touch each other: then what counts is that [Samples] saw them all, sooner than the song could be played.
         */
        fun wasScan(places: Int, sampled: Boolean = false) = places >= MIN_PLACES || sampled && !playing
    }

    /** Which of the four places of the sound that a scan reads were read. Used by one thread. */
    class Samples {
        private val seen = BooleanArray(4)
        private var tag = 0L

        val all get() = seen.all { it }

        /** [count] bytes of [data] were read from [offset] of a song of [total] bytes. */
        fun read(offset: Long, count: Int, data: ByteArray, total: Long) {
            if (count <= 0) return
            if (offset == 0L) tag = tagSize(data).takeIf { it < total } ?: 0
            sounds(tag, total).forEachIndexed { place, at -> if (offset < at + READ && offset + count > at - PAGE) seen[place] = true }
        }
    }

    private val pool = Executors.newFixedThreadPool(threads) { Thread(it, "nas-scan").apply { isDaemon = true } }
    private val timer = Executors.newSingleThreadScheduledExecutor { Thread(it, "nas-scan-end").apply { isDaemon = true } }

    // All guarded by this.
    private val open = mutableSetOf<Opening>()
    private val prepared = HashSet<String>()
    private var next = emptySet<String>()
    private var folder = ""
    private var place = -1
    private var scanned = false
    private var started = false
    private var firstAt = 0L
    private var lastAt = 0L
    private var opened = 0
    private var remembered = 0
    private var bytes = 0L

    @Synchronized
    fun opened(item: NasItem): Opening {
        val opening = Opening(item.key, now())
        open += opening
        val parent = item.id.substringBeforeLast('/').ifEmpty { "/" }
        val files = listed(parent)?.filter { !it.folder }.orEmpty()
        val at = files.indexOfFirst { it.id == item.id }
        val follows = now() - lastAt < idleMs && if (parent == folder) at in place - 1..place + 2 && at != place else at in 0..1
        if (!follows) reset()
        if (parent != folder || at > place) place = at
        folder = parent
        lastAt = now()
        opened++
        if (!started && scanned && opened >= MIN_ROW) {
            started = true
            log("scan: starts")
        }
        if (started) {
            timer.schedule({ endIfIdle() }, idleMs, TimeUnit.MILLISECONDS)
            val coming = files.drop(place + 1).take(songs).filterNot(ready).map { it.key }
            next = coming.toSet()
            if (mayPrepare()) (listOfNotNull(item.key.takeUnless { ready(item) }) + coming).filter { prepared.add(it) }.forEach { song -> pool.execute { prepare(song) } }
        }
        return opening
    }

    @Synchronized
    private fun closed(opening: Opening, downloaded: Long, scan: Boolean) {
        open -= opening
        bytes += downloaded
        if (scan && opening.inRow) scanned = true
        if (downloaded == 0L && opening.song !in prepared) remembered++
    }

    private fun reset() {
        end()
        started = false
        scanned = false
        opened = 0
        remembered = 0
        bytes = 0
        place = -1
        firstAt = now()
        prepared.clear()
        next = emptySet()
    }

    @Synchronized
    private fun endIfIdle() {
        if (started && now() - lastAt >= idleMs) reset()
    }

    private fun end() {
        if (!started) return
        log("scan: ends, $opened songs in ${(lastAt - firstAt) / 100 / 10.0} s, ${bytes / 100_000 / 10.0} MB downloaded, $remembered songs were in memory already")
    }

    private fun mayPrepare() = open.none { it.playing } && allowed()

    @Synchronized
    private fun wanted(song: String) = started && (song in next || open.any { it.song == song }) && now() - lastAt < idleMs && mayPrepare()

    private fun prepare(song: String) {
        val start = load(song, 0) ?: return
        for (index in places(start, blockSize)) if (index != 0L) pool.execute { load(song, index) }
    }

    private fun load(song: String, index: Long): Block? {
        if (!wanted(song)) return null
        return try {
            cache.get(song, index) { fetch(song, index).also { synchronized(this) { bytes += it.bytes.size } } }
        } catch (e: Exception) {
            null
        }
    }

    companion object {
        private const val MIN_ROW = 3
        private const val MIN_PLACES = 4
        private const val PAGE = 4096L
        private const val READ = 32 * 1024L
        private const val MAX_TAG = 1024 * 1024L

        /** The four places of the sound that a scan reads, in a song of [total] bytes after a tag of [tag]. */
        fun sounds(tag: Long, total: Long) = (1..4).map { (tag + (total - tag) * it / 5) / PAGE * PAGE }

        /** The blocks a scan reads in a file that begins with [start]. */
        fun places(start: Block, blockSize: Int): Set<Long> {
            val total = start.total
            val tag = tagSize(start.bytes).takeIf { it < total } ?: 0
            val places = sortedSetOf<Long>()
            fun add(from: Long, to: Long) {
                for (index in from.coerceIn(0, total - 1) / blockSize..to.coerceIn(0, total - 1) / blockSize) places += index
            }
            // The tag, cover included, and the first sounds after it.
            add(0, if (tag > 0) minOf(tag, MAX_TAG) + blockSize else 0)
            for (at in sounds(tag, total)) add(at, at + READ - 1)
            add(total - 1, total - 1)
            return places
        }

        /** Size of the ID3v2 tag at the start of an MP3, or 0. */
        fun tagSize(bytes: ByteArray): Long {
            if (bytes.size < 10 || bytes[0] != 'I'.code.toByte() || bytes[1] != 'D'.code.toByte() || bytes[2] != '3'.code.toByte()) return 0
            return 10 + (6..9).fold(0L) { size, i -> (size shl 7) or (bytes[i].toLong() and 0x7f) }
        }
    }
}
