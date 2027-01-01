// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.app

import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Measures how fast [songs] come from the NAS, with one or several downloaded at once. What comes is thrown away. Each step
 * lasts [stepMs], or less once it has [stepBytes], and goes on with other songs: the NAS may remember those it has just read.
 *
 * [url] gives the URL of a song, from any thread.
 */
class SpeedTest(
    http: OkHttpClient,
    private val songs: List<String>,
    private val log: (String) -> Unit = {},
    private val stepMs: Long = 6000,
    private val stepBytes: Long = 50_000_000,
    private val partBytes: Long = 1024 * 1024,
    private val url: (song: String) -> String,
) {
    /** So many songs [atOnce], each asked for in parts as [Preload] does, or [whole] with one request. */
    data class Step(val atOnce: Int, val whole: Boolean = false)

    /** [firstMs] is the average time between a request and the first byte of its answer. */
    data class Result(val step: Step, val bytes: Long, val ms: Long, val firstMs: Long, val failed: Int, val protocol: String) {
        val speed get() = if (ms > 0) bytes / 1000.0 / ms else 0.0

        override fun toString() = String.format(
            Locale.ROOT, "%d at once%s: %.1f MB/s (%.0f MB in %.1f s, first byte after %d ms, %d failed, %s)",
            step.atOnce, if (step.whole) ", whole songs" else "", speed, bytes / 1e6, ms / 1000.0, firstMs, failed, protocol,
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
    fun run(steps: List<Step> = STEPS): List<Result> {
        val results = mutableListOf<Result>()
        try {
            for (step in steps) {
                val result = Run(step).also { running = it }.result()
                if (stopped) break
                log("speed: $result")
                results += result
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
        private val waited = AtomicLong()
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
            waited.set(0)
            requests.set(0)
            val start = System.nanoTime()
            go.countDown()
            if (!stopped) done.await(stepMs, TimeUnit.MILLISECONDS)
            over = true
            val ms = (System.nanoTime() - start) / 1_000_000
            val received = bytes.get()
            http.dispatcher.cancelAll()
            pool.shutdown()
            pool.awaitTermination(20, TimeUnit.SECONDS)
            val first = waited.get() / maxOf(1, requests.get()) / 1_000_000
            return Result(step, received, ms, first, failed.get(), protocol)
        }

        private fun nextSong() = songs[next.getAndIncrement() % songs.size]

        private fun download(song: String) {
            try {
                var at = 0L
                var total = Long.MAX_VALUE
                while (at < total && !over) {
                    get(song, at, if (step.whole) null else at + partBytes - 1) { total = it }
                    at = if (step.whole) total else at + partBytes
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
            http.newCall(request).execute().use { response ->
                // An ended session answers 200 with a JSON error.
                if (response.code != 206) throw IOException("not a song")
                total(response.header("Content-Range")?.substringAfterLast('/')?.toLongOrNull() ?: throw IOException("no size"))
                protocol = response.protocol.toString()
                val body = response.body!!.byteStream()
                val buffer = ByteArray(64 * 1024)
                var begun = false
                while (!over) {
                    val count = body.read(buffer)
                    if (!begun) {
                        begun = true
                        waited.addAndGet(System.nanoTime() - asked)
                        requests.incrementAndGet()
                    }
                    if (count < 0) return
                    if (bytes.addAndGet(count.toLong()) >= stepBytes) done.countDown()
                }
            }
        }
    }

    companion object {
        private const val MAX_FAILED = 5

        /** One at a time again at the end: far from the first result, the network changed meanwhile and the others say little. */
        val STEPS = listOf(Step(1), Step(2), Step(4), Step(6), Step(1, whole = true), Step(1))
    }
}
