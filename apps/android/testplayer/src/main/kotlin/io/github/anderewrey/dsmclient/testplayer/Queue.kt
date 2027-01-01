// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.testplayer

import android.content.Context
import android.media.MediaPlayer
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import java.util.Collections
import java.util.concurrent.Callable
import java.util.concurrent.FutureTask

/**
 * Plays songs one after the other with Android's MediaPlayer. As Musicolet does, by the logs of the app: it opens the next song
 * [AHEAD_MS] before the end of the one that plays, and goes to it by itself. As it does too, a song that ends without
 * another one ready, or that cannot be opened, is the end of it: nothing more is tried.
 */
class Queue(private val context: Context) {
    private val thread = HandlerThread("queue").apply { start() }
    private val handler = Handler(thread.looper)
    private val told = Collections.synchronizedList(ArrayList<String>())

    // On [thread] only.
    private var songs = emptyList<Uri>()
    private var now: MediaPlayer? = null
    private var next: MediaPlayer? = null
    private var at = 0
    private var asked = false

    /** Starts [list], its first song at [fromMs]. */
    fun play(list: List<Uri>, fromMs: Int) = on {
        quiet()
        told.clear()
        songs = list
        at = 0
        now = open(0) { player ->
            if (fromMs > 0) player.seekTo(fromMs.toLong(), MediaPlayer.SEEK_CLOSEST)
            player.start()
            told += "start 0"
            handler.postDelayed(watch, WATCH_MS)
        }
    }

    fun stop() = on(::quiet)

    /** [told]: what happened, in order, each with the number of the song: opens, start, end, error, refused. */
    fun state() = on {
        Bundle().apply {
            putStringArrayList("told", ArrayList(told))
            putInt("song", at)
            putInt("position", runCatching { now?.currentPosition }.getOrNull() ?: -1)
            putBoolean("plays", runCatching { now?.isPlaying }.getOrNull() == true)
        }
    }

    private val watch = object : Runnable {
        override fun run() {
            val player = now ?: return
            val left = runCatching { player.duration - player.currentPosition }.getOrDefault(Int.MAX_VALUE)
            if (!asked && at + 1 < songs.size && left < AHEAD_MS) {
                asked = true
                next = open(at + 1) { ready -> if (now === player) runCatching { player.setNextMediaPlayer(ready) } }
            }
            handler.postDelayed(this, WATCH_MS)
        }
    }

    private fun open(index: Int, ready: (MediaPlayer) -> Unit): MediaPlayer? {
        told += "opens $index"
        val player = MediaPlayer()
        player.setOnPreparedListener(ready)
        player.setOnErrorListener { _, what, extra ->
            told += "error $index"
            told += "($what, $extra)"
            true
        }
        player.setOnCompletionListener { ended(index) }
        return try {
            context.contentResolver.openFileDescriptor(songs[index], "r")!!.use { player.setDataSource(it.fileDescriptor) }
            player.prepareAsync()
            player
        } catch (e: Exception) {
            told += "refused $index"
            player.release()
            null
        }
    }

    private fun ended(index: Int) {
        told += "end $index"
        val following = next ?: return
        now?.release()
        now = following
        next = null
        at = index + 1
        asked = false
        told += "start $at"
    }

    private fun quiet() {
        handler.removeCallbacksAndMessages(null)
        now?.release()
        next?.release()
        now = null
        next = null
        asked = false
    }

    private fun <T> on(work: () -> T): T = FutureTask(Callable(work)).also(handler::post).get()

    private companion object {
        const val AHEAD_MS = 5500
        const val WATCH_MS = 200L
    }
}
