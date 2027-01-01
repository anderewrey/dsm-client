// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.app

import java.io.IOException
import kotlin.concurrent.thread

/**
 * Keeps in a [MediaStore] the songs that are really played, and downloads the rest of them ahead of the player: one block
 * at a time, never while [busy] tells that a player waits. The song played last comes first.
 *
 * A song counts as played once a player still reads on after [playingMs]. One that shows its cover, scans it, or opens it
 * ahead of its turn reads a few places at once, then nothing more.
 */
class MediaKeeper(
    private val busy: () -> Boolean,
    private val log: (String) -> Unit = {},
    private val now: () -> Long,
    private val playingMs: Long = 3000,
    private val retryMs: Long = 3000,
    private val yieldMs: Long = 50,
    /** A song is known as played, once for each opening. Must return at once: the player waits. */
    private val played: (NasItem) -> Unit = {},
) {
    /** A song to complete. [failed] is told to [fetch] when the last block failed. */
    private class Job(
        val name: String, val media: MediaStore.Media, val reader: RangeReader,
        val fetch: (index: Long, failed: Boolean) -> Block,
    ) {
        var bytes = 0L

        /** The player closed the song. */
        @Volatile var left = false

        /** But it had heard it to the end: only gaps are missing. */
        @Volatile var toTheEnd = false
    }

    private val lock = Object()
    private val jobs = mutableListOf<Job>()
    private var working = false

    /** One opening of [song] by a player, through [reader]. [fetch] downloads a block once. */
    inner class Listening(
        private val song: NasItem, private val reader: RangeReader, private val cache: SongCache,
        private val fetch: (index: Long, failed: Boolean) -> Block,
    ) {
        private val at = now()
        private var job: Job? = null
        private var decided = false

        /** The player has just read. */
        fun read() {
            if (!decided && now() - at > playingMs && reader.readsOn) begin()
        }

        /** The player closes the song. Before [reader] is closed. */
        fun close() {
            // A short one is read at once, then played.
            if (!decided && now() - at > playingMs && reader.readAll) begin()
            val job = job ?: return
            synchronized(lock) {
                job.toTheEnd = reader.atEnd
                job.left = true
                lock.notifyAll()
            }
        }

        private fun begin() {
            decided = true
            played(song)
            val total = reader.size
            // One for the job, one for the reader.
            val store = cache.media
            val media = if (cache.roomToPlay(song, store.lacks(song, total))) store.keep(song, total) else null
            if (media == null) {
                log("${song.key} is not kept: no room for ${total / 1_000_000} MB")
                return
            }
            if (reader.media == null) reader.media = store.open(song)
            // What came before is kept now: the network may be gone the next moment.
            runCatching { reader.inMemory(ahead = true).forEach { media.write(it.at / reader.blockSize, Block(it.bytes, total)) } }
            add(Job(song.key, media, reader, fetch).also { job = it })
        }
    }

    private fun add(job: Job) = synchronized(lock) {
        jobs += job
        lock.notifyAll()
        if (!working) {
            working = true
            thread(name = "nas-keep", isDaemon = true, block = ::work)
        }
    }

    private fun work() {
        var failures = 0
        while (true) {
            val job = synchronized(lock) {
                jobs.lastOrNull() ?: run {
                    working = false
                    return
                }
            }
            val index = if (job.media.dropped || job.left && !job.toTheEnd || job.left && failures >= ATTEMPTS) null else job.media.missing(job.reader.place)
            if (index == null) {
                end(job)
                failures = 0
                continue
            }
            // The player's own reading ahead comes first too.
            if (busy() || !job.left && job.reader.loading) {
                pause(yieldMs, job)
                continue
            }
            try {
                val block = job.fetch(index, failures > 0)
                try {
                    job.media.write(index, block)
                } catch (e: IOException) {
                    // Another song on the NAS now, or no room on the phone: it would be downloaded again and again.
                    log("${job.name}: not kept any more, ${e::class.simpleName}")
                    end(job)
                    continue
                }
                job.bytes += block.bytes.size
                if (failures > 0) log("${job.name}: back at block $index")
                failures = 0
            } catch (e: Exception) {
                failures++
                // Never the message: it can quote the URL, which carries the session.
                if (failures == 1) log("${job.name}: block $index not kept yet, ${e::class.simpleName}")
                pause(minOf(retryMs shl minOf(failures - 1, 4), MAX_RETRY_MS), job)
            }
        }
    }

    /** Less if the player leaves or another song comes. */
    private fun pause(ms: Long, job: Job) = synchronized(lock) {
        val left = job.left
        val until = System.nanoTime() + ms * 1_000_000
        while (job.left == left && jobs.lastOrNull() === job) {
            val rest = (until - System.nanoTime()) / 1_000_000
            if (rest <= 0) break
            lock.wait(rest)
        }
    }

    private fun end(job: Job) {
        synchronized(lock) { jobs -= job }
        val whole = job.media.missing(0) == null
        job.media.release()
        log("${job.name} is ${if (whole) "whole on the phone" else "on the phone in part"}, ${job.bytes / 100_000 / 10.0} MB kept now of ${job.media.total / 100_000 / 10.0}")
    }

    private companion object {
        const val ATTEMPTS = 10
        const val MAX_RETRY_MS = 30_000L
    }
}
