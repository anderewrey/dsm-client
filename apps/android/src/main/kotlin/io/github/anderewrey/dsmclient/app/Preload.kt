// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.app

import java.io.File
import java.io.IOException
import kotlin.concurrent.thread

/** The songs that the user asked to have on the phone, still to download: by their ids, in order. Kept in [file] over a restart. */
class PreloadList(private val file: File, private val now: () -> Long = System::currentTimeMillis) {
    private val waiting = LinkedHashSet<String>()

    /** When the list was begun: what was used since then does not leave the cache for it. */
    @get:Synchronized
    var since = 0L
        private set

    /** How many songs were asked for since then. */
    @get:Synchronized
    var asked = 0
        private set

    @get:Synchronized
    val left get() = waiting.size

    init {
        runCatching {
            val lines = file.readLines()
            since = lines[0].toLong()
            waiting += lines.drop(1).filter(String::isNotEmpty)
            asked = waiting.size
        }
    }

    @Synchronized
    fun add(songs: Collection<String>) {
        if (waiting.isEmpty()) {
            since = now()
            asked = 0
        }
        val before = waiting.size
        waiting += songs
        asked += waiting.size - before
        save()
    }

    /** Done, or not wanted any more. */
    @Synchronized
    fun remove(songs: Collection<String>) {
        if (waiting.removeAll(songs.toSet())) save()
    }

    @Synchronized
    fun clear() {
        waiting.clear()
        save()
    }

    @Synchronized
    fun songs(): List<String> = waiting.toList()

    /** The first one that is not in [but]. */
    @Synchronized
    fun next(but: Set<String>): String? = waiting.firstOrNull { it !in but }

    @Synchronized
    operator fun contains(song: String) = song in waiting

    /** Without it only a restart forgets the list. */
    private fun save() {
        runCatching {
            if (waiting.isEmpty()) return@runCatching file.delete()
            val new = File(file.path + ".new")
            new.writeText((listOf("$since") + waiting).joinToString("\n"))
            new.renameTo(file)
        }
    }
}

/**
 * Downloads the songs of [list] whole into the [cache], up to [threads] at once, in the order of the list. What is there already
 * is not asked again, so it can be stopped at any time. Nothing that was used since the list was begun leaves to make room: it
 * stops there instead.
 *
 * [fetch] asks for a part of a song, and gives its blocks as they come until it is told to stop: what came is kept, whatever
 * happens to the rest. [busy] tells that a player waits for the NAS: it goes first, and what is under way is cut. [gentle] tells
 * that one is only listening: one song at a time then. [answers] looks for the NAS after a failure, and throws when only the
 * user can help.
 */
class Preload(
    private val list: PreloadList,
    private val cache: SongCache,
    private val find: (String) -> NasItem?,
    private val busy: () -> Boolean = { false },
    private val gentle: () -> Boolean = { false },
    private val log: (String) -> Unit = {},
    private val threads: Int = 4,
    private val blockSize: Int = 128 * 1024,
    private val pauseMs: Long = 1000,
    private val patienceMs: Long = 10 * 60_000L,
    private val answers: () -> Boolean = { true },
    private val fetch: (song: String, from: Long, to: Long, each: (at: Long, Block) -> Boolean) -> Unit,
) {
    enum class End { DONE, FULL, STOPPED, FAILED, LOGIN }

    /** LATER: another thread goes on with the song. */
    private enum class Got { WHOLE, LATER, NO_ROOM, STOPPED }

    /** A song that a thread has taken, and its size once known: room is kept for all of it. */
    private class Taken(val song: NasItem, var total: Long = 0)

    @Volatile private var stopped = false

    /** What ends it for all. */
    @Volatile private var over: End? = null

    /** The next song does not fit. Those under way do. */
    @Volatile private var full = false

    private val lock = Object()
    private val taken = LinkedHashMap<String, Taken>() // By key. Guarded by lock, as what follows.
    private val lost = HashSet<String>() // Songs given up since the last one that came whole: still in the list, not taken again.
    private var nudges = 0
    private val gate = Any()

    /** The network or the NAS is gone: looked for again from time to time. */
    @Volatile var offline = false
        private set

    /** The songs that are being downloaded. */
    val current: Set<String> get() = synchronized(lock) { taken.keys.toSet() }

    /** Songs given up: the NAS answers, but not for them. */
    @Volatile var failed = 0
        private set

    private val ends get() = stopped || over != null

    fun stop() {
        stopped = true
        nudge()
    }

    /** There is a network again. */
    fun nudge() = synchronized(lock) {
        nudges++
        lock.notifyAll()
    }

    /** Less if something happened [since]. */
    private fun pause(ms: Long, since: Int = synchronized(lock) { nudges }) = synchronized(lock) {
        if (nudges == since && !stopped) lock.wait(ms)
    }

    fun run(): End {
        val others = List(threads - 1) { thread(name = "nas-preload-${it + 2}") { guarded { work(first = false) } } }
        guarded { work(first = true) }
        others.forEach(Thread::join)
        offline = false
        if (!ends) list.remove(lost)
        return if (stopped) End.STOPPED else over ?: if (full) End.FULL else End.DONE
    }

    /** Whatever happens to one thread, the others end, and the job with them. */
    private fun guarded(work: () -> Unit) = try {
        work()
    } catch (e: Exception) {
        log("preload: ${e::class.simpleName}")
        over = End.FAILED
        nudge()
    }

    private fun work(first: Boolean) {
        while (!ends) {
            // What a player listens to is not worth four songs at once.
            val take = if (first || !gentle()) take() else null
            if (take == null) {
                val nothing = synchronized(lock) { if (full) taken.isEmpty() else list.next(lost) == null }
                if (nothing || full && !first) return
                pause(pauseMs)
                continue
            }
            try {
                complete(take, first)
            } finally {
                synchronized(lock) { taken -= take.song.key }
                nudge()
            }
        }
    }

    /** The next song that no other thread has. */
    private fun take(): Taken? {
        synchronized(lock) {
            while (!full) {
                val key = list.next(taken.keys + lost) ?: return null
                val song = find(key)
                if (song != null) return Taken(song).also { taken[key] = it }
                list.remove(listOf(key)) // Not on the NAS any more.
            }
            return null
        }
    }

    private fun complete(take: Taken, first: Boolean) {
        val song = take.song
        var tries = 0
        var here = cache.media.bytesOf(song)
        while (!ends) {
            try {
                when (download(take, first)) {
                    Got.WHOLE -> synchronized(lock) {
                        // The NAS gives songs: those lost were the trouble, not the NAS.
                        list.remove(lost + song.key)
                        lost.clear()
                    }
                    Got.NO_ROOM -> full = true
                    Got.LATER, Got.STOPPED -> Unit
                }
                return
            } catch (e: Exception) {
                // The kind only: a message can quote the URL, which carries the session.
                log("preload: ${song.key} failed, ${e::class.simpleName}")
                if (e is ChangedException) cache.media.drop(song)
                // Cut again and again, but each time there is more of it.
                val now = cache.media.bytesOf(song)
                if (now > here) tries = 0
                here = now
                if (!reach()) return
                if (++tries >= TRIES) {
                    synchronized(lock) {
                        failed++
                        lost += song.key
                        if (lost.size >= MOST_LOST) over = End.FAILED
                    }
                    return
                }
            }
        }
    }

    /** Waits for the NAS: one thread looks for it, the others wait for that one. False when there is no going on. */
    private fun reach(): Boolean = synchronized(gate) {
        val start = System.nanoTime()
        var pause = pauseMs
        while (!ends) {
            val since = synchronized(lock) { nudges }
            val found = try {
                answers()
            } catch (e: Exception) {
                log("preload: cannot go on, ${e::class.simpleName}")
                over = End.LOGIN
                nudge()
                return false
            }
            if (found) {
                offline = false
                return true
            }
            if (!offline) log("preload: no answer from the NAS, waits")
            offline = true
            if ((System.nanoTime() - start) / 1_000_000 >= patienceMs) {
                over = End.FAILED
                nudge()
                return false
            }
            pause(pause, since)
            pause = minOf(pause * 2, MAX_PAUSE)
        }
        false
    }

    /** Opens [take] to write it, with room for what it lacks beside what the other songs under way still lack. Null without room. */
    private fun hold(take: Taken, total: Long): MediaStore.Media? = synchronized(lock) {
        val store = cache.media
        val others = taken.values.sumOf { if (it === take || it.total == 0L) 0 else store.lacks(it.song, it.total) }
        if (!cache.roomToPreload(take.song, store.lacks(take.song, total) + others, list.since)) return null
        store.keep(take.song, total)?.also { take.total = total }
    }

    /** WHOLE also when the user does not want it any more. */
    private fun download(take: Taken, first: Boolean): Got {
        val song = take.song
        val store = cache.media
        if (store.hasWhole(song)) return Got.WHOLE
        var media: MediaStore.Media? = null
        try {
            store.totalOf(song)?.let { media = hold(take, it) ?: return Got.NO_ROOM }
            while (true) {
                if (media != null && song.key !in list) {
                    // Cleared by the user just before.
                    cache.clear(song)
                    return Got.WHOLE
                }
                if (media?.dropped == true) return Got.WHOLE
                val from = media.let { if (it == null) 0L else it.missing(0) ?: if (store.hasWhole(song)) return Got.WHOLE else throw IOException("not kept") }
                if (ends) return Got.STOPPED
                if (later(first)) return Got.LATER
                if (busy()) {
                    pause(pauseMs)
                    continue
                }
                var to = from + STEP
                media?.let { known ->
                    to = from + 1
                    while (to < known.blocks && to < from + STEP && !known.has(to)) to++
                }
                var room = true
                fetch(song.key, from * blockSize, to * blockSize - 1) { at, block ->
                    val now = media ?: hold(take, block.total)?.also { media = it }
                    if (now == null) room = false else now.write(at / blockSize, block)
                    now != null && !now.dropped && song.key in list && !ends && !busy() && !later(first)
                }
                if (!room) return Got.NO_ROOM
            }
        } finally {
            media?.release()
        }
    }

    /** One song at a time from now on: the first thread takes this one when its turn comes. Unless it takes no more songs. */
    private fun later(first: Boolean) = !first && !full && gentle()

    private companion object {
        /** Blocks asked for at once: 4 MB. Measured at home: four songs at once by 4 MB come twice as fast as one by 1 MB. */
        const val STEP = 32
        const val TRIES = 3
        const val MOST_LOST = 12 // In a row, though the NAS answers.
        const val MAX_PAUSE = 60_000L
    }
}
