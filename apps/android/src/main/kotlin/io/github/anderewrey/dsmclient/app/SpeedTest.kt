// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.app

import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Measures how fast [songs] come from the NAS, with one or several downloaded at once. What comes is thrown away. Each step
 * lasts [stepMs], or less once it has [stepBytes], and goes on with other songs: the NAS may remember those it has just read.
 * A request that fails is counted, not made again.
 *
 * [url] gives the URL of a song, from any thread. [find] looks for the NAS again after a step where a request failed.
 */
class SpeedTest(
    http: OkHttpClient,
    private val songs: List<String>,
    private val log: (String) -> Unit = {},
    private val blockBytes: Long = 128 * 1024,
    private val stepMs: Long,
    private val stepBytes: Long,
    private val find: () -> Unit = {},
    private val url: (song: String) -> String,
) {
    /** So many songs [atOnce], each asked for in requests of [part] bytes, or 0 for the whole song in one. */
    data class Step(val atOnce: Int, val part: Long)

    /**
     * Times in ms from a request: [first] to the first byte of its answer, [block] to the 128 KB that a player gets at once.
     * Null when none got there.
     */
    data class Result(
        val step: Step, val bytes: Long, val ms: Long, val first: Long?, val firstMax: Long?,
        val block: Long?, val blockMax: Long?, val requests: Int, val failed: Int, val protocol: String,
    ) {
        val speed get() = if (ms > 0) bytes / 1000.0 / ms else 0.0

        /** Under [HEADER], narrow enough for a phone. */
        val row get() = String.format(
            Locale.ROOT, "%2d %6s %5.1f %5s %5s %5s %5s %4d %3d", step.atOnce,
            when {
                step.part == 0L -> "whole"
                step.part % MB == 0L -> "${step.part / MB} MB"
                else -> "${step.part / 1024} KB"
            },
            speed, first ?: "-", firstMax ?: "-", block ?: "-", blockMax ?: "-", requests, failed,
        )
    }

    // Its own connections and calls: to cancel them touches nobody else. By default only five connections stay open.
    private val http = http.newBuilder().dispatcher(Dispatcher()).connectionPool(ConnectionPool(8, 1, TimeUnit.MINUTES)).build()
    private val next = AtomicInteger()
    @Volatile private var stopped = false
    @Volatile private var running: Run? = null

    fun stop() {
        stopped = true
        running?.done?.countDown()
        http.dispatcher.cancelAll()
    }

    /** The results so far when it is stopped. */
    fun run(steps: List<Step>, each: (Result) -> Unit = {}): List<Result> {
        val results = mutableListOf<Result>()
        try {
            for (step in steps) {
                val result = Run(step).also { running = it }.result()
                if (stopped) break
                // The table tells the rest.
                log("speed: %.1f MB in %.1f s, %s".format(Locale.ROOT, result.bytes / 1e6, result.ms / 1000.0, result.protocol))
                results += result
                each(result)
                if (result.failed > 0) find()
            }
        } finally {
            http.connectionPool.evictAll()
        }
        return results
    }

    private inner class Run(val step: Step) {
        val done = CountDownLatch(1)
        private val bytes = AtomicLong()
        private val failed = AtomicInteger()
        private val requests = AtomicInteger()
        private val firsts = ConcurrentLinkedQueue<Long>()
        private val blocks = ConcurrentLinkedQueue<Long>()
        @Volatile private var over = false
        @Volatile private var protocol = "no answer"

        fun result(): Result {
            val pool = Executors.newFixedThreadPool(step.atOnce) { Thread(it, "nas-speed").apply { isDaemon = true } }
            // The connections are open before the clock starts.
            val ready = CountDownLatch(step.atOnce)
            val go = CountDownLatch(1)
            repeat(step.atOnce) {
                pool.execute {
                    try {
                        get(nextSong(), 0, 0) { }
                    } catch (e: Exception) {
                        failure(e)
                    }
                    ready.countDown()
                    go.await()
                    while (!over) download(nextSong())
                }
            }
            ready.await()
            bytes.set(0)
            requests.set(0)
            firsts.clear()
            blocks.clear()
            val start = System.nanoTime()
            go.countDown()
            if (!stopped) done.await(stepMs, TimeUnit.MILLISECONDS)
            over = true
            val ms = (System.nanoTime() - start) / 1_000_000
            val received = bytes.get()
            http.dispatcher.cancelAll()
            pool.shutdown()
            pool.awaitTermination(20, TimeUnit.SECONDS)
            return Result(step, received, ms, median(firsts), firsts.maxOrNull(), median(blocks), blocks.maxOrNull(), requests.get(), failed.get(), protocol)
        }

        private fun median(times: Collection<Long>) = times.sorted().let { it.getOrNull(it.size / 2) }

        private fun nextSong() = songs[next.getAndIncrement() % songs.size]

        private fun download(song: String) {
            try {
                var at = 0L
                var total = Long.MAX_VALUE
                while (at < total && !over) {
                    get(song, at, if (step.part == 0L) null else at + step.part - 1) { total = it }
                    at = if (step.part == 0L) total else at + step.part
                }
            } catch (e: Exception) {
                // Cancelled at the end of the step: not a failure.
                if (!over) failure(e)
            }
        }

        private fun failure(e: Exception) {
            // The kind only: a message can quote the URL, which carries the session.
            if (!stopped) log("speed: a request failed, ${e::class.simpleName}")
            if (failed.incrementAndGet() >= MAX_FAILED) {
                over = true
                done.countDown()
            }
        }

        /** Reads the bytes [first] to [last], or to the end, and gives the size of the song to [total]. */
        private fun get(song: String, first: Long, last: Long?, total: (Long) -> Unit) {
            val request = Request.Builder().url(url(song)).header("Range", "bytes=$first-${last ?: ""}").build()
            val asked = System.nanoTime()
            requests.incrementAndGet()
            http.newCall(request).execute().use { response ->
                // An ended session answers 200 with a JSON error.
                if (response.code != 206) throw IOException("not a song")
                total(response.header("Content-Range")?.substringAfterLast('/')?.toLongOrNull() ?: throw IOException("no size"))
                protocol = response.protocol.toString()
                val body = response.body!!.byteStream()
                val buffer = ByteArray(64 * 1024)
                var received = 0L
                while (!over) {
                    val count = body.read(buffer)
                    if (count < 0) return
                    val ms = (System.nanoTime() - asked) / 1_000_000
                    if (received == 0L) firsts += ms
                    if (received < blockBytes && received + count >= blockBytes) blocks += ms
                    received += count
                    if (bytes.addAndGet(count.toLong()) >= stepBytes) done.countDown()
                }
            }
        }
    }

    companion object {
        private const val MAX_FAILED = 5
        private const val MB = 1024 * 1024L

        /** Of [Result.row]. */
        const val HEADER = "                 first byte  first 128K\n n   size  MB/s   med   max   med   max  req err"

        /**
         * Each count with each size. Then the first one again: far from its first result, the network changed meanwhile and the
         * others say little.
         */
        fun steps(atOnce: List<Int>, parts: List<Long>): List<Step> =
            parts.flatMap { part -> atOnce.map { Step(it, part) } }.let { it + it.take(1) }
    }
}
