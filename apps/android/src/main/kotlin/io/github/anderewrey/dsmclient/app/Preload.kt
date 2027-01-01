// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.app

import java.io.File
import java.io.IOException
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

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

    @Synchronized
    fun first(): String? = waiting.firstOrNull()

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
 * Downloads the songs of [list] whole into the [cache], one after the other. What is there already is not asked again, so it
 * can be stopped at any time. Nothing that was used since the list was begun leaves to make room: it stops there instead.
 *
 * [fetch] gives a part of a song. [busy] tells that a player waits for the NAS: it goes first. [answers] looks for the NAS
 * after a failure, and throws when only the user can help.
 */
class Preload(
    private val list: PreloadList,
    private val cache: SongCache,
    private val find: (String) -> NasItem?,
    private val busy: () -> Boolean = { false },
    private val log: (String) -> Unit = {},
    private val blockSize: Int = 128 * 1024,
    private val pauseMs: Long = 1000,
    private val patienceMs: Long = 10 * 60_000L,
    private val answers: () -> Boolean = { true },
    private val fetch: (song: String, from: Long, to: Long) -> Block,
) {
    enum class End { DONE, FULL, STOPPED, FAILED, LOGIN }

    @Volatile private var stopped = false
    private val wake = Semaphore(0)

    /** The network or the NAS is gone: looked for again from time to time. */
    @Volatile var offline = false
        private set

    /** The song that is being downloaded. */
    @Volatile var current: String? = null
        private set

    /** Songs given up: the NAS answers, but not for them. */
    @Volatile var failed = 0
        private set

    fun stop() {
        stopped = true
        wake.release()
    }

    /** There is a network again. */
    fun nudge() = wake.release()

    fun run(): End {
        var tries = 0
        while (!stopped) {
            val key = list.first() ?: return End.DONE
            val song = find(key)
            if (song == null) { // Not on the NAS any more.
                list.remove(listOf(key))
                continue
            }
            current = key
            try {
                if (!download(song)) return if (stopped) End.STOPPED else End.FULL
                list.remove(listOf(key))
                tries = 0
            } catch (e: Exception) {
                // The kind only: a message can quote the URL, which carries the session.
                log("preload: $key failed, ${e::class.simpleName}")
                if (e is ChangedException) cache.media.drop(song)
                try {
                    if (!reach()) return if (stopped) End.STOPPED else End.FAILED
                } catch (e: Exception) {
                    log("preload: cannot go on, ${e::class.simpleName}")
                    return End.LOGIN
                }
                if (++tries >= TRIES) {
                    failed++
                    tries = 0
                    list.remove(listOf(key))
                }
            }
        }
        return End.STOPPED
    }

    /** Waits for the NAS. False when there is no going on. */
    private fun reach(): Boolean {
        val start = System.nanoTime()
        var pause = pauseMs
        try {
            while (!stopped) {
                wake.drainPermits()
                if (answers()) return true
                if (!offline) log("preload: no answer from the NAS, waits")
                offline = true
                if ((System.nanoTime() - start) / 1_000_000 >= patienceMs) return false
                if (!stopped) wake.tryAcquire(pause, TimeUnit.MILLISECONDS)
                pause = minOf(pause * 2, MAX_PAUSE)
            }
            return false
        } finally {
            offline = false
        }
    }

    /** False without room for it, or when stopped. True also when the user does not want it any more. */
    private fun download(song: NasItem): Boolean {
        val store = cache.media
        if (store.hasWhole(song)) return true
        var first: Block? = null
        val total = store.totalOf(song) ?: fetch(song.key, 0, STEP * blockSize - 1L).let {
            first = it
            it.total
        }
        if (!cache.roomToPreload(song, store.lacks(song, total), list.since)) return false
        val media = store.keep(song, total) ?: return false
        try {
            // Cleared by the user just before.
            if (song.key !in list) {
                cache.clear(song)
                return true
            }
            first?.let { media.writeAll(0, it) }
            while (!media.dropped) {
                val from = media.missing(0) ?: return true
                if (stopped) return false
                if (busy()) {
                    wake.tryAcquire(pauseMs, TimeUnit.MILLISECONDS)
                    continue
                }
                var to = from + 1
                while (to < media.blocks && to < from + STEP && !media.has(to)) to++
                media.writeAll(from, fetch(song.key, from * blockSize, minOf(to * blockSize, total) - 1))
            }
            return true
        } finally {
            media.release()
        }
    }

    /** From block [first] on. */
    private fun MediaStore.Media.writeAll(first: Long, part: Block) {
        for (at in part.bytes.indices step blockSize) {
            write(first + at / blockSize, Block(part.bytes.copyOfRange(at, minOf(at + blockSize, part.bytes.size)), part.total))
        }
    }

    private companion object {
        /** Blocks asked for at once: 1 MB. */
        const val STEP = 8
        const val TRIES = 3
        const val MAX_PAUSE = 60_000L
    }
}
