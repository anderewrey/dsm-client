// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import io.github.anderewrey.dsmclient.DsmException
import kotlinx.coroutines.runBlocking
import kotlin.concurrent.thread

/**
 * Runs [ScanSync] with the screen off, on a network without a limit unless the user says otherwise: Android stops it when
 * that network goes, and starts it again later. When the user starts it, Android 14 and later let it run as long as it
 * takes, in the sleep of the phone too, with a notification. Otherwise it goes on by turns of about ten minutes, and the
 * sleep of the phone puts it off. Android keeps the processor awake meanwhile.
 */
class SyncJob : JobService() {
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var sync: ScanSync? = null
    @Volatile private var stopped = false

    override fun onStartJob(params: JobParameters): Boolean {
        AppLog.init(applicationContext)
        stopped = false
        show(params)
        thread(name = "nas-sync-job") {
            val end = try {
                work()
            } catch (e: Exception) {
                AppLog.add("sync: ${e::class.simpleName}")
                ScanSync.End.FAILED
            }
            NasLibrary.sync = null
            sync = null
            NasLibrary.lastEnd = end
            main.removeCallbacksAndMessages(null)
            if (!stopped) jobFinished(params, end == ScanSync.End.FAILED)
        }
        return true
    }

    private fun work(): ScanSync.End {
        val app = applicationContext
        val store = NasLibrary.store(app) ?: return ScanSync.End.STOPPED
        if (NasLibrary.catalog(app) == null) runBlocking { NasLibrary.update(app) }
        val songs = NasLibrary.catalog(app)?.files ?: return ScanSync.End.STOPPED
        val sync = ScanSync(
            store, room = { song, bytes -> NasLibrary.cache(app)?.roomToScan(song, bytes) == true }, log = AppLog::add,
            busy = { SystemClock.elapsedRealtime() - SharedNas.waitedAt < QUIET_MS },
            gentle = { SystemClock.elapsedRealtime() - SharedNas.readAt < LISTENING_MS },
            answers = { answers(app) },
        ) { song, from, to -> fetchRange(SharedNas.http, runBlocking { SharedNas.open(app) }.streamUrl(song), from, to) }
        this.sync = sync
        NasLibrary.sync = sync
        if (stopped) sync.stop()
        val start = SystemClock.elapsedRealtime()
        val before = songs.count(store::wants)
        val used = store.used
        AppLog.add("sync: starts, $before of ${songs.size} songs to prepare, ${songs.count(store::lacks) - before} to complete, ${Power.describe(app)}")
        val end = sync.run(songs)
        val done = before - songs.count(store::wants)
        AppLog.add("sync: $end, $done songs in ${(SystemClock.elapsedRealtime() - start) / 1000} s, ${(store.used - used) / 1_000_000} MB more on the phone")
        return end
    }

    /** Finds the NAS again when it was lost. Never insists on a login that was refused: DSM blocks after a few. */
    private fun answers(app: Context): Boolean = try {
        runBlocking { SharedNas.open(app).checkSession() }
        true
    } catch (e: Exception) {
        when (e) {
            is DsmException.InvalidCredentials, is DsmException.OtpRequired, is DsmException.OtpRejected, is DsmException.LoginRequired -> throw e
            else -> false
        }
    }

    override fun onStopJob(params: JobParameters): Boolean {
        stopped = true
        sync?.stop()
        main.removeCallbacksAndMessages(null)
        val reason = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) params.stopReason else 0
        AppLog.add("sync: stopped by Android, reason $reason")
        val byUser = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && reason == JobParameters.STOP_REASON_USER
        if (byUser) NasLibrary.Sync(this).on = false
        return NasLibrary.Sync(this).on
    }

    /** Android asks for it when the user started the job. */
    private fun show(params: JobParameters) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE || !params.isUserInitiatedJob) return
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.sync_channel), NotificationManager.IMPORTANCE_LOW))
        val store = NasLibrary.store(this)
        val songs = NasLibrary.catalog(this)?.files.orEmpty()
        val prepared = if (store == null) 0 else songs.count(store::has)
        val open = packageManager.getLaunchIntentForPackage(packageName) ?: Intent()
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.sync_channel))
            .setContentText(getString(
                when {
                    sync?.offline == true -> R.string.sync_offline
                    sync?.waiting == true -> R.string.sync_waiting
                    sync?.slow == true -> R.string.sync_slow
                    else -> R.string.sync_running
                },
            ))
            .setProgress(100, NasLibrary.percent(prepared, songs.size), songs.isEmpty())
            .setContentIntent(PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE))
            .setOngoing(true).setOnlyAlertOnce(true)
            .build()
        setNotification(params, NOTIFICATION, notification, JOB_END_NOTIFICATION_POLICY_REMOVE)
        main.postDelayed({ if (!stopped) show(params) }, SHOW_MS)
    }

    companion object {
        private const val JOB = 1
        private const val NOTIFICATION = 1002
        private const val CHANNEL = "nas_sync"
        private const val SHOW_MS = 5000L
        private const val QUIET_MS = 3000L
        private const val LISTENING_MS = 15_000L

        /** [shown] when the user asked for it on the screen: only then does Android allow the long form. */
        fun start(context: Context, shown: Boolean) {
            val scheduler = context.getSystemService(JobScheduler::class.java)
            if (NasLibrary.sync != null || !shown && scheduler.getPendingJob(JOB) != null) return
            val catalog = NasLibrary.catalog(context)
            val store = NasLibrary.store(context) ?: return
            val left = catalog?.files?.count(store::wants)
            if (catalog != null && !ScanSync.needed(catalog.files, store, NasLibrary.cache(context)?.scanLimit ?: 0)) {
                if (shown && catalog.files.any(store::lacks)) NasLibrary.lastEnd = ScanSync.End.FULL
                return
            }
            NasLibrary.lastEnd = null
            val wifiOnly = NasLibrary.Sync(context).wifiOnly
            // One minute more after each failure, instead of twice as long, up to hours.
            fun job() = JobInfo.Builder(JOB, ComponentName(context, SyncJob::class.java)).setBackoffCriteria(60_000, JobInfo.BACKOFF_POLICY_LINEAR)
            if (shown && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val network = NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .apply { if (wifiOnly) addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) }
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build()
                val bytes = ScanSync.estimate((left ?: 1000).coerceAtLeast(1))
                val asked = runCatching {
                    scheduler.schedule(job().setUserInitiated(true).setRequiredNetwork(network).setEstimatedNetworkBytes(bytes, 0).build())
                }
                if (asked.getOrNull() == JobScheduler.RESULT_SUCCESS) return
                AppLog.add("sync: Android refuses the long form, ${asked.exceptionOrNull()?.let { it::class.simpleName }.orEmpty()}")
            }
            scheduler.schedule(job().setRequiredNetworkType(if (wifiOnly) JobInfo.NETWORK_TYPE_UNMETERED else JobInfo.NETWORK_TYPE_ANY).build())
        }

        fun cancel(context: Context) {
            NasLibrary.sync?.stop()
            context.getSystemService(JobScheduler::class.java).cancel(JOB)
        }
    }
}
