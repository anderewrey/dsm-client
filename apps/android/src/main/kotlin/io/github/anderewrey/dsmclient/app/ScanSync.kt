// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.app

import java.io.IOException
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Downloads ahead, for every song that a player has not scanned yet, the parts that a scan reads: the start with the tags
 * and the cover, and four places of the sound (Musicolet, 1605 songs watched). What is done stays done: it can be stopped
 * at any time.
 *
 * [fetch] gives a part of a song. [busy] tells that a player waits for the NAS: it goes
 * first. [gentle] tells that one is only listening: one song at a time is then prepared. [answers] looks for the
 * NAS after a failure, and throws when only the user can help. Without an answer the downloads wait, up to [patienceMs].
 */
class ScanSync(
    private val store: ScanStore,
    /** Makes room for a song and that many bytes. */
    private val room: (NasItem, Long) -> Boolean,
    private val busy: () -> Boolean,
    private val gentle: () -> Boolean = { false },
    private val log: (String) -> Unit = {},
    private val threads: Int = 4,
    private val pauseMs: Long = 1000,
    private val patienceMs: Long = 10 * 60_000L,
    private val answers: () -> Boolean = { true },
    private val fetch: (song: String, from: Long, to: Long) -> Block,
) {
    enum class End { DONE, FULL, STOPPED, FAILED, LOGIN }

    @Volatile private var stopped = false

    /** A player waits for the NAS, so nothing is downloaded for now. */
    @Volatile var waiting = false
        private set

    /** The network or the NAS is gone: looked for again from time to time. */
    @Volatile var offline = false
        private set

    private val gate = Any()
    private val wake = Semaphore(0)
    @Volatile private var over: End? = null

    /** A player is listening: one song at a time. */
    @Volatile var slow = false
        private set

    fun stop() {
        stopped = true
        wake.release()
    }

    /** There is a network again: no need to wait for the next try. */
    fun nudge() = wake.release()

    /** One thread looks for the NAS, the others wait for it here. False when there is no going on. */
    private fun find(): Boolean = synchronized(gate) {
        val start = System.nanoTime()
        var pause = pauseMs
        while (!stopped && over == null) {
            wake.drainPermits()
            val found = try {
                answers()
            } catch (e: Exception) {
                log("sync: cannot go on, ${e::class.simpleName}")
                over = End.LOGIN
                break
            }
            val waited = (System.nanoTime() - start) / 1_000_000
            if (found) {
                if (offline) log("sync: the NAS answers again, after ${waited / 1000} s")
                offline = false
                return true
            }
            if (!offline) log("sync: no answer from the NAS, waits")
            offline = true
            if (waited >= patienceMs) over = End.FAILED
            else if (!stopped) wake.tryAcquire(pause, TimeUnit.MILLISECONDS)
            pause = minOf(pause * 2, MAX_PAUSE)
        }
        false
    }

    /** Returns once every song of [songs] was tried, or when it cannot go on: no room, or no answer any more. */
    fun run(songs: List<NasItem>): End {
        // Those never prepared, then what is missing of the others.
        val todo = songs.filter(store::lacks).partition(store::wants).let { (new, others) -> new + others }
        val next = AtomicInteger()
        val again = ConcurrentLinkedQueue<NasItem>() // Those that failed, tried again at the end.
        val lost = AtomicInteger() // In a row.
        val full = AtomicBoolean()
        val pool = Executors.newFixedThreadPool(threads) { Thread(it, "nas-sync").apply { isDaemon = true } }
        val one = Semaphore(1) // Whoever has it goes on while it is slow.
        repeat(threads) {
            pool.execute {
                while (!stopped && !full.get() && over == null && lost.get() < MAX_LOST) {
                    if (busy()) {
                        waiting = true
                        Thread.sleep(pauseMs)
                        continue
                    }
                    waiting = false
                    val gentle = gentle()
                    slow = gentle
                    val alone = gentle && one.tryAcquire()
                    if (gentle && !alone) {
                        if (next.get() >= todo.size && again.isEmpty()) break
                        Thread.sleep(pauseMs)
                        continue
                    }
                    try {
                        val at = next.getAndIncrement()
                        val song = todo.getOrNull(at) ?: again.poll() ?: break
                        if (!store.lacks(song)) continue
                        val wants = store.wants(song)
                        if (!room(song, MARGIN)) {
                            if (!wants) continue // Played longer ago than all that is here.
                            full.set(true)
                            break
                        }
                        try {
                            prepare(song)
                            lost.set(0)
                        } catch (e: Exception) {
                            // The kind only: a message can quote the URL, which carries the session.
                            log("sync: ${song.key} failed, ${e::class.simpleName}")
                            if (at < todo.size) again += song
                            lost.incrementAndGet()
                            if (!find()) break
                        }
                    } finally {
                        if (alone) one.release()
                    }
                }
            }
        }
        pool.shutdown()
        pool.awaitTermination(Long.MAX_VALUE, TimeUnit.DAYS)
        waiting = false
        slow = false
        offline = false
        return when {
            stopped -> End.STOPPED
            over != null -> over!!
            full.get() -> End.FULL
            lost.get() >= MAX_LOST -> End.FAILED
            else -> End.DONE
        }
    }

    /** A player reads the last bytes too, tags of another kind, each time it shows the cover. And more after the tag, for older parts. */
    private fun complete(song: NasItem) {
        val (total, ranges) = store.missing(song) ?: return
        val pieces = ranges.map {
            val block = fetch(song.key, it.first, it.last)
            if (block.total != total) {
                store.drop(song)
                throw IOException("changed")
            }
            Piece(it.first, block.bytes)
        }
        store.complete(song, total, pieces)
    }

    /** Without the places of the sound if the song was scanned: they serve only that. */
    private fun prepare(song: NasItem) {
        if (store.has(song)) return complete(song)
        val start = fetch(song.key, 0, FIRST - 1L)
        val pieces = mutableListOf(Piece(0, start.bytes))
        for (range in rest(start, if (store.wasScanned(song)) 0 else SOUND)) {
            if (stopped) return
            val block = fetch(song.key, range.first, range.last)
            if (block.total != start.total) throw IOException("changed")
            pieces += Piece(range.first, block.bytes)
        }
        store.add(song, start.total, join(pieces))
        if (!stopped) complete(song)
    }

    companion object {
        private const val FIRST = 128 * 1024
        private const val PAGE = 4096L
        private const val END = 8192L
        private const val WINDOW = 128 * 1024L
        private const val FIRST_WINDOWS = 112 * 1024L // 16, 32 and 64 KB.
        private const val SMALL_TAG = 32 * 1024L
        private const val ASTRAY = 32 * 1024L
        private const val MAX_TAG = 2 * 1024 * 1024L
        private const val SOUND = 44 * 1024
        private const val SONG = 400 * 1024L
        private const val MARGIN = 3 * 1024 * 1024L // One song with a big cover.
        private const val MAX_LOST = 12 // Though the NAS answers.
        private const val MAX_PAUSE = 60_000L

        /** Whether there is something to do for [songs]. */
        fun needed(songs: List<NasItem>, store: ScanStore, limit: Long) =
            songs.any { store.wants(it) || store.lacks(it) && store.mayEnter(it, MARGIN, limit) }

        /** About what [songs] more take on disk: measured on 1605 songs. */
        fun estimate(songs: Int) = songs * SONG

        /**
         * Where the start of a song ends, if its tag has that many bytes: cover included, and what Android reads ahead when a player reads
         * the tag. It asks for 16, 32, 64, then 128 KB each time, always one such window after the one being read; a seek before it may
         * shift them (143 songs watched).
         */
        fun startOf(tag: Long): Long {
            if (tag < SMALL_TAG) return FIRST.toLong()
            val windows = Math.floorDiv(minOf(tag, MAX_TAG) - FIRST_WINDOWS, WINDOW) + 1
            return FIRST_WINDOWS + maxOf(0, windows) * WINDOW + WINDOW + ASTRAY
        }

        /** Where the end of a song of [total] bytes begins. */
        fun endOf(total: Long) = maxOf(0, total - END) / PAGE * PAGE

        /** What a cover needs of a song of [total] bytes: up to the first, and from the second on. */
        fun ends(layout: Layout, total: Long) = minOf(startOf(layout.head), total) to minOf(endOf(total), layout.tail)

        /** The parts to fetch once the [start] is there, without going over it. [sound] is the length of each one after the tag, 0 for none. */
        fun rest(start: Block, sound: Int): List<LongRange> {
            val total = start.total
            val tag = ScanAhead.tagSize(start.bytes).takeIf { it < total } ?: 0
            var from = start.bytes.size.toLong()
            val ranges = mutableListOf<LongRange>()
            fun add(first: Long, end: Long) {
                val range = maxOf(first, from)..minOf(end, total) - 1
                if (range.isEmpty()) return
                ranges += range
                from = range.last + 1
            }
            val head = Layout.of(total) { at, count -> if (at + count <= start.bytes.size) start.bytes.copyOfRange(at.toInt(), at.toInt() + count) else null }.head
            if (head > 0) add(0, startOf(head))
            if (sound > 0) for (at in ScanAhead.sounds(tag, total)) add(at - PAGE, at + sound)
            return ranges
        }

        /** Those that touch as one: a read may lie over two. */
        fun join(pieces: List<Piece>): List<Piece> {
            val joined = mutableListOf<MutableList<Piece>>()
            for (piece in pieces) {
                val last = joined.lastOrNull()?.last()
                if (last != null && last.at + last.bytes.size == piece.at) joined.last() += piece else joined += mutableListOf(piece)
            }
            return joined.map { parts ->
                val bytes = ByteArray(parts.sumOf { it.bytes.size })
                var at = 0
                for (part in parts) { part.bytes.copyInto(bytes, at); at += part.bytes.size }
                Piece(parts[0].at, bytes)
            }
        }
    }
}
