// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.app

import kotlinx.coroutines.CancellationException
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.util.TreeMap
import java.util.TreeSet
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.atomic.AtomicLong

/**
 * Reads a song at any position, in blocks asked for one by one: a block that fails is asked for again, at the address
 * and with the session found then, so a player never sees the change.
 *
 * Reads up to [ahead] blocks ahead, but only once a player reads on: one that scans the tags of a song reads a few
 * places of it, and the blocks between would be downloaded for nothing. Blocks are small for the same reason; several
 * are fetched at once, so that playing stays ahead on a slow network. A block the player waits for never queues behind
 * those read ahead.
 *
 * A block of [song] that [cache] holds is not downloaded again, nor what [kept] or [media] hold on disk. [media] can come
 * later, once the song is really played: every block goes there from then on.
 *
 * A player waits about as long as [attempts] take, 27 s, for all its tries of a read together, and a last one begun after that:
 * the network may be back since the one before was. Not at all when the network
 * is gone ([cutOff]) and the song is not playing yet: the player can then turn to another one.
 *
 * [url] gives the URL of the song; it is told when the last one failed. Called from any thread.
 */
class RangeReader(
    private val http: OkHttpClient,
    val blockSize: Int = 128 * 1024,
    private val ahead: Int = 12,
    private val attempts: Int = 10,
    private val pauseMs: Long = 3000,
    private val song: String = "",
    private val cache: BlockCache = BlockCache(0, 0) { 0 },
    private val kept: ScanStore.Kept? = null,
    private val log: (String) -> Unit = {},
    media: MediaStore.Media? = null,
    private val cutOff: () -> Boolean = { false },
    private val url: (failed: Boolean) -> String,
) : AutoCloseable {
    /** Released when this reader closes. */
    @Volatile var media: MediaStore.Media? = media

    private val pool = Executors.newFixedThreadPool(4) { Thread(it, "nas-read").apply { isDaemon = true } }
    private val blocks = TreeMap<Long, FutureTask<Block>>()
    @Volatile private var closed = false
    @Volatile private var known: Long = media?.total ?: kept?.total ?: -1
    private val received = AtomicLong()

    // The last block read, and how many were read in a row up to it. Guarded by [blocks].
    private var last = -1L
    private var row = 0
    @Volatile private var begun = false
    private val openedAt = System.nanoTime()

    /** Since when the player waits for what does not come. */
    @Volatile private var waitsSince: Long? = null

    private val cutShort get() = !begun && cutOff()
    private val waitedEnough get() = waitsSince?.let { System.nanoTime() - it > (attempts - 1) * pauseMs * 1_000_000 } == true
    private val givesUp get() = cutShort || waitedEnough
    private val asked = TreeSet<Long>()
    private val fetched = HashSet<Long>()

    /** Bytes downloaded so far by this reader, whether they were read or not. */
    val downloaded: Long get() = received.get()

    /** How many of the blocks that were read came from [cache]. */
    val remembered: Int get() = synchronized(blocks) { asked.count { it !in fetched } }

    /** The blocks that were read, for the log: `0-2, 17 of 18`. */
    val places: String get() =
        runs().joinToString { if (it.first == it.last) "${it.first}" else "${it.first}-${it.last}" } + " of ${(known + blockSize - 1) / blockSize}"

    /** The blocks that were read, those in a row together. */
    fun runs(): List<LongRange> = synchronized(blocks) {
        val runs = mutableListOf<LongRange>()
        for (index in asked) {
            if (runs.isNotEmpty() && runs.last().last == index - 1) runs[runs.lastIndex] = runs.last().first..index else runs += index..index
        }
        runs
    }

    /** The block read last. */
    val place: Long get() = synchronized(blocks) { last.coerceAtLeast(0) }

    /** Several blocks were read in a row, up to now. */
    val readsOn: Boolean get() = synchronized(blocks) { row >= ON }

    /** The last block of the file was read last. */
    val atEnd: Boolean get() = known > 0 && place == (known - 1) / blockSize

    val readAll: Boolean get() = known > 0 && runs().singleOrNull() == 0..(known - 1) / blockSize

    /** Some block is on its way. */
    val loading: Boolean get() = synchronized(blocks) { blocks.values.any { !it.isDone } }

    /** The blocks still in memory: of those read, or [ahead] too. */
    fun inMemory(ahead: Boolean = false): List<Piece> = synchronized(blocks) {
        blocks.filter { (index, block) -> (ahead || index in asked) && block.isDone && !block.isCancelled }.mapNotNull { (index, block) ->
            runCatching { Piece(index * blockSize, block.get().bytes) }.getOrNull()
        }
    }

    /** Size of the file. Asks for its first block if it is not known yet. */
    val size: Long get() = if (known >= 0) known else block(0).total

    /** Fills [data] from [position]. Less than [count] only at the end of the file. */
    fun read(position: Long, count: Int, data: ByteArray): Int {
        val end = minOf(position + count, size)
        var at = position
        if (at < end && (media?.read(at, (end - at).toInt(), data) == true || kept?.read(at, (end - at).toInt(), data) == true)) {
            for (index in at / blockSize..(end - 1) / blockSize) follow(index)
            // Where the song stops being on the phone, the next blocks are on their way already.
            if (media != null) readAhead((end - 1) / blockSize)
            return (end - at).toInt()
        }
        if (at < end) {
            follow(at / blockSize)
            // A read may lie over two blocks: both at once.
            for (index in at / blockSize + 1..(end - 1) / blockSize) start(index, ahead = true)
        }
        while (at < end) {
            val index = at / blockSize
            follow(index)
            val bytes = block(index).bytes
            val from = (at - index * blockSize).toInt()
            val length = minOf(bytes.size - from, (end - at).toInt())
            if (length <= 0) throw IOException("short block")
            bytes.copyInto(data, (at - position).toInt(), from, from + length)
            at += length
        }
        if (at > position) readAhead((at - 1) / blockSize)
        return (at - position).toInt().coerceAtLeast(0)
    }

    /**
     * After a failure: puts in [data] what is on the phone from [position] on, for the song to end there. Null where an end would
     * tell a lie about the song: in its tags, or at a place far ahead that a scan looks at.
     */
    fun readToEnd(position: Long, count: Int, data: ByteArray): Int? {
        val kept = kept
        if (!begun && (kept == null || position > kept.here(0) || kept.here(0) < minOf(kept.layout().head, kept.total))) return null
        var done = 0
        while (done < count) {
            val at = position + done
            val part = ByteArray(minOf(count - done, blockSize - (at % blockSize).toInt()))
            var size = part.size
            if (media?.read(at, size, part) != true) {
                size = minOf(size.toLong(), (kept?.here(at) ?: at) - at).toInt()
                if (size <= 0 || kept?.read(at, size, part) != true) break
            }
            part.copyInto(data, done, 0, size)
            done += size
        }
        return done
    }

    /** Notes that block [index] is read: on from the last one, or somewhere else. The system may swap two reads. */
    private fun follow(index: Long) = synchronized(blocks) {
        if (index !in last - 1..last + 1) {
            row = 0
            // What was read ahead for the place left is not needed any more.
            blocks.entries.removeAll { (at, block) -> at != index && block.cancel(true) }
        }
        asked += index
        if (row == 0 || index > last) {
            row++
            last = index
            if (row >= ON && System.nanoTime() - openedAt > PLAYING_NS) begun = true
        }
    }

    /** None ahead of the first three blocks in a row, then 2, 4, 8... up to [ahead]. */
    private fun readAhead(index: Long) {
        val count = synchronized(blocks) { if (row < ON) 0 else minOf(ahead, 1 shl minOf(row - ON + 1, 10)) }
        for (next in index + 1..index + count) if (next * blockSize < known && media?.has(next) != true) start(next, ahead = true)
    }

    private fun block(index: Long): Block {
        if (waitsSince == null) waitsSince = System.nanoTime()
        while (true) {
            val last = waitedEnough
            val block = start(index, ahead = false)
            // Here and now, unless a thread of the pool is already at it.
            block.run()
            try {
                return block.get().also { waitsSince = null }
            } catch (e: ExecutionException) {
                if (e.cause is ChangedException) throw e.cause!!
                // A block read ahead may have used up its attempts before the player came to it.
                if (closed || cutShort || last) throw IOException(e.cause?.message ?: "read failed")
            }
        }
    }

    private fun start(index: Long, ahead: Boolean): FutureTask<Block> = synchronized(blocks) {
        if (closed) throw IOException("closed")
        blocks[index]?.let { return it }
        val block = FutureTask { cache.get(song, index) { media?.block(index) ?: fetch(index) }.also {
            // Nothing of the two files must mix: the player opens the song again.
            if (known >= 0 && it.total != known) throw ChangedException()
            known = it.total
            // Not the player's trouble if the phone is full.
            runCatching { media?.write(index, it) }
        } }
        blocks[index] = block
        while (blocks.size > this.ahead + 4) {
            val far = if (index - blocks.firstKey() > blocks.lastKey() - index) blocks.firstKey() else blocks.lastKey()
            blocks.remove(far)?.cancel(true)
        }
        if (ahead) pool.execute(block)
        block
    }

    private fun fetch(index: Long): Block {
        var failed = false
        for (attempt in 1..attempts) {
            if (closed) break
            try {
                return fetchBlock(http, url(failed), index, blockSize).also {
                    received.addAndGet(it.bytes.size.toLong())
                    synchronized(blocks) { fetched += index }
                    if (failed) log("read: back at block $index, attempt $attempt")
                }
            } catch (e: IOException) {
                // Not wanted any more. A timeout is of the same kind, but is a failure.
                if (e is InterruptedIOException && e !is SocketTimeoutException && Thread.currentThread().isInterrupted) throw e
                // The kind only: a message can quote the URL, which carries the session.
                log("read: block $index, attempt $attempt: ${e::class.simpleName}")
                failed = true
                if (givesUp) break
                if (attempt < attempts && !closed) Thread.sleep(if (attempt == 1) 0 else pauseMs)
            }
        }
        // Asked for again when it is needed: this failure may be the one of a block read ahead.
        synchronized(blocks) { blocks.remove(index) }
        throw IOException("no answer")
    }

    override fun close() {
        closed = true
        pool.shutdownNow()
        synchronized(blocks) { blocks.clear() }
        kept?.close()
        media?.release()
    }

    private companion object {
        /** That many blocks in a row: the player reads on. */
        const val ON = 4

        /** Its cover is read sooner. */
        const val PLAYING_NS = 3_000_000_000L
    }
}

/** Asks once for block [index] of the song at [url]. */
fun fetchBlock(http: OkHttpClient, url: String, index: Long, blockSize: Int) =
    fetchRange(http, url, index * blockSize, (index + 1) * blockSize - 1)

/** Asks once for the bytes [first] to [last] of the song at [url]. Less only at its end. */
fun fetchRange(http: OkHttpClient, url: String, first: Long, last: Long): Block {
    val request = Request.Builder().url(url).header("Range", "bytes=$first-$last").build()
    http.newCall(request).execute().use { response ->
        val total = totalOf(response)
        val bytes = response.body!!.bytes()
        if (bytes.size.toLong() != minOf(last + 1, total) - first) throw NotAudioException()
        return Block(bytes, total)
    }
}

/** The same, each block of [blockSize] given to [each] as it comes, with its place. The rest is cancelled when [each] tells false. */
fun fetchBlocks(http: OkHttpClient, url: String, first: Long, last: Long, blockSize: Int, each: (at: Long, Block) -> Boolean) {
    val call = http.newCall(Request.Builder().url(url).header("Range", "bytes=$first-$last").build())
    call.execute().use { response ->
        val total = totalOf(response)
        val body = response.body!!.source()
        val end = minOf(last + 1, total)
        var at = first
        while (at < end) {
            val bytes = body.readByteArray(minOf(blockSize.toLong(), end - at))
            if (!each(at, Block(bytes, total))) return call.cancel()
            at += bytes.size
        }
    }
}

/** The size of the song, from the answer for a part of it. */
private fun totalOf(response: Response): Long {
    // An ended session answers 200 with a JSON error.
    if (response.code != 206) throw NotAudioException()
    return response.header("Content-Range")?.substringAfterLast('/')?.toLongOrNull() ?: throw NotAudioException()
}

/**
 * Does [work] again after a failure, once [check] found the address and the session of now. dsm-client gives no URL either
 * while the NAS is lost: only a call finds it again.
 */
inline fun <T> finding(check: () -> Unit, work: () -> T): T = try {
    work()
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    check()
    work()
}

private class NotAudioException : IOException()

/** The song is not the one whose parts are on disk any more. */
class ChangedException : IOException()
