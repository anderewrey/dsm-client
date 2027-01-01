// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import kotlinx.coroutines.runBlocking
import kotlin.concurrent.thread

/** Runs [Preload] with the screen off, in the way of [SyncJob]. */
class PreloadJob : JobService() {
    private val main = Handler(Looper.getMainLooper())

    override fun onStartJob(params: JobParameters): Boolean {
        AppLog.init(applicationContext)
        val run = runs.begin(SyncJob.numberOf(params))
        show(params, run)
        thread(name = "nas-preload") {
            var end = Preload.End.STOPPED
            runs.work(run) {
                end = try {
                    work(run)
                } catch (e: Exception) {
                    AppLog.add("preload: ${e::class.simpleName}")
                    Preload.End.FAILED
                }
                // To go on would take the user: more room, a login.
                if (end == Preload.End.FULL || end == Preload.End.LOGIN) NasLibrary.preloads(applicationContext)?.clear()
                lastEnd = end
                running = null
            }
            if (!run.told) {
                jobFinished(params, end == Preload.End.FAILED)
                // Added just as it ended.
                if (end == Preload.End.DONE && (NasLibrary.preloads(applicationContext)?.left ?: 0) > 0) main.post { start(applicationContext) }
            }
        }
        return true
    }

    private fun work(run: Runs.Run): Preload.End {
        val app = applicationContext
        val list = NasLibrary.preloads(app) ?: return Preload.End.STOPPED
        val cache = NasLibrary.cache(app) ?: return Preload.End.STOPPED
        val preload = Preload(
            list, cache, find = { NasLibrary.catalog(app)?.song(it) }, log = AppLog::add,
            busy = { SharedNas.playerWaits || SystemClock.elapsedRealtime() - SharedNas.waitedAt < QUIET_MS },
            gentle = { SystemClock.elapsedRealtime() - SharedNas.readAt < LISTENING_MS },
            answers = { SharedNas.answers(app) },
        ) { song, from, to, each ->
            fetchBlocks(SharedNas.http, runBlocking { SharedNas.open(app) }.streamUrl(song), from, to, blockSize = 128 * 1024, each)
        }
        running = preload
        run.stopsBy(preload::stop)
        val start = SystemClock.elapsedRealtime()
        val before = list.left
        val used = cache.media.used
        AppLog.add("preload: starts, $before songs, ${Power.describe(app)}")
        val end = preload.run()
        failed = preload.failed
        AppLog.add(
            "preload: $end, ${before - list.left} songs in ${(SystemClock.elapsedRealtime() - start) / 1000} s, " +
                "${(cache.media.used - used) / 1_000_000} MB more on the phone, $failed failed",
        )
        return end
    }

    override fun onStopJob(params: JobParameters): Boolean {
        runs.stop(SyncJob.numberOf(params))
        val reason = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) params.stopReason else 0
        AppLog.add("preload: stopped by Android, reason $reason")
        val list = NasLibrary.preloads(this) ?: return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && reason == JobParameters.STOP_REASON_USER) list.clear()
        return list.left > 0
    }

    /** Android asks for it when the user started the job. */
    private fun show(params: JobParameters, run: Runs.Run) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE || !params.isUserInitiatedJob) return
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.preload_channel), NotificationManager.IMPORTANCE_LOW))
        val list = NasLibrary.preloads(this)
        val open = packageManager.getLaunchIntentForPackage(packageName) ?: Intent()
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.preload_channel))
            .setContentText(status(this))
            .setProgress(list?.asked ?: 0, list?.run { asked - left } ?: 0, false)
            .setContentIntent(PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE))
            .setOngoing(true).setOnlyAlertOnce(true)
            .build()
        setNotification(params, NOTIFICATION, notification, JOB_END_NOTIFICATION_POLICY_REMOVE)
        main.postDelayed({ if (!run.told && !run.over) show(params, run) }, SHOW_MS)
    }

    companion object {
        private const val JOB = 2
        private const val NOTIFICATION = 1003
        private const val CHANNEL = "nas_preload"
        private const val SHOW_MS = 2000L
        private const val QUIET_MS = 3000L
        private const val LISTENING_MS = 15_000L

        private val runs = Runs()

        /** One may still write on the phone. */
        val active get() = runs.active

        /** The one that runs now. */
        @Volatile var running: Preload? = null
            private set
        @Volatile private var lastEnd: Preload.End? = null
        @Volatile private var failed = 0

        /** Has the [songs] downloaded whole. From a screen: only then does Android allow the long form. */
        fun add(context: Context, songs: List<NasItem>) {
            val list = NasLibrary.preloads(context) ?: return
            val media = NasLibrary.media(context) ?: return
            list.add(songs.filterNot(media::hasWhole).map(NasItem::key))
            // Asked for as well: they must not make room for the others.
            songs.forEach(media::played)
            lastEnd = null
            start(context)
        }

        /** Goes on with what is left. */
        fun start(context: Context) {
            val list = NasLibrary.preloads(context) ?: return
            if (runs.going || list.left == 0) return
            SyncJob.schedule(context, JOB, PreloadJob::class.java, shown = true, bytes = list.left * SONG, name = "preload")
        }

        /** Another network may be allowed now. */
        fun restart(context: Context) {
            runs.halt()
            context.getSystemService(JobScheduler::class.java).cancel(JOB)
            thread {
                while (runs.active) Thread.sleep(50)
                start(context)
            }
        }

        /** The user does something about how it ended. */
        fun seen() {
            lastEnd = null
        }

        /** What is downloaded stays. */
        fun cancel(context: Context) {
            NasLibrary.preloads(context)?.clear()
            runs.halt()
            lastEnd = null
            context.getSystemService(JobScheduler::class.java).cancel(JOB)
        }

        /** For the screen: null when there is nothing to tell. */
        fun status(context: Context): String? {
            val list = NasLibrary.preloads(context) ?: return null
            val now = running
            return when {
                list.left > 0 && now == null -> context.getString(if (NasLibrary.Sync(context).wifiOnly && !SharedNas.unmetered(context)) R.string.preload_wifi else R.string.preload_later, list.left)
                list.left > 0 && now?.offline == true -> context.getString(R.string.preload_offline, list.left)
                list.left > 0 -> context.getString(R.string.preload_running, list.asked - list.left, list.asked)
                lastEnd == Preload.End.FULL -> context.getString(R.string.preload_full)
                lastEnd == Preload.End.LOGIN -> context.getString(R.string.sync_login)
                lastEnd == Preload.End.DONE && failed > 0 -> context.getString(R.string.preload_failed, failed)
                else -> null
            }
        }

        private const val SONG = 6_000_000L
    }
}
