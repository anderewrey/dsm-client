// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.SystemClock
import io.github.anderewrey.dsmclient.CoverOf
import io.github.anderewrey.dsmclient.DsmAndroid
import io.github.anderewrey.dsmclient.DsmClient
import io.github.anderewrey.dsmclient.DsmException
import io.github.anderewrey.dsmclient.LogLevel
import io.github.anderewrey.dsmclient.Logger
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** The one dsm-client of the process: the screen and [NasDocuments] share its session. */
object SharedNas {
    @Volatile var client: DsmClient? = null
        private set
    private val opening = Mutex()
    private var watching = false

    val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    /** 32 MB: the tags and covers of about 60 songs, or four songs played. */
    val blocks = BlockCache(32L * 1024 * 1024, 10 * 60_000L, SystemClock::elapsedRealtime)

    private val logger = object : Logger {
        override fun log(level: LogLevel, message: String) = AppLog.add("[rust ${level.name.lowercase()}] $message")
    }

    /** When a player read last, in the time of [SystemClock.elapsedRealtime]. */
    @Volatile var readAt = -3_600_000L

    /** When a player last had to wait for the NAS, or a scan was helped: nothing else may take its place then. */
    @Volatile var waitedAt = -3_600_000L

    /** A player is listening, or was a moment ago. */
    val listening get() = SystemClock.elapsedRealtime() - readAt < LISTENING_MS

    val waitedLately get() = SystemClock.elapsedRealtime() - waitedAt < QUIET_MS

    private const val LISTENING_MS = 15_000L
    private const val QUIET_MS = 3000L

    /** How many reads of players are under way. */
    val reading = AtomicInteger()

    /** Since when one of them is. */
    @Volatile var readingSince = 0L

    /** A player waits right now: [waitedAt] is only told once it has what it asked for. */
    val playerWaits get() = reading.get() > 0 && SystemClock.elapsedRealtime() - readingSince > WAIT_MS

    /** A read this long came from the NAS, not from the phone. */
    const val WAIT_MS = 20L

    /** One store per NAS, whatever its address of the day. */
    fun keyOf(nas: String) = if (isId(nas)) "quickconnect:${nas.trim().lowercase()}" else nas.trim().trimEnd('/')

    fun isId(nas: String) = nas.isNotBlank() && "." !in nas && "://" !in nas

    /** The login that the NAS refused, until a new one. Nobody insists meanwhile, DSM blocks after a few; Home asks the user. */
    @Volatile var refusal: DsmException? = null
        private set

    /** The client once its login is done. Before that, it has no session: nothing can be told from its answers. */
    @Volatile private var ready: DsmClient? = null

    /** The client is there, and not being opened. */
    val connected get() = client != null && !opening.isLocked

    /** Replaces the client. No network access here. */
    @Synchronized
    fun connect(context: Context, nas: String): DsmClient {
        val app = context.applicationContext
        AppLog.init(app)
        AppLog.hide(nas)
        DsmAndroid.init(app)
        watchNetwork(app)
        client?.close()
        client = null
        refusal = null
        blocks.clear()
        val secrets = KeystoreSecretStore(app, keyOf(nas))
        return DsmClient(nas, secrets, logger).also { client = it }
    }

    /** For another app that comes first: takes up the login remembered by the screen. */
    suspend fun open(context: Context): DsmClient = opening.withLock {
        refusal?.let { throw it }
        client?.let { return it }
        val nas = Login(context).nas
        if (nas.isBlank()) throw IOException(context.getString(R.string.log_in_first))
        val dsm = connect(context, nas)
        try {
            if (!dsm.resume()) throw IOException(context.getString(R.string.log_in_first))
        } catch (e: Exception) {
            if (isRefusal(e)) refuse(e)
            forget(dsm)
            throw e
        }
        ready = dsm
        return dsm
    }

    /** A new login, done by [work]. Players and changes of network may meet the client before it is over. */
    suspend fun login(context: Context, nas: String, work: suspend (DsmClient) -> Unit): DsmClient {
        val dsm = connect(context, nas)
        try {
            work(dsm)
        } catch (e: Exception) {
            forget(dsm)
            throw e
        }
        ready = dsm
        return dsm
    }

    /** Calls the NAS, and keeps in mind a login that it refuses. */
    suspend fun <T> call(context: Context, work: suspend (DsmClient) -> T): T {
        val dsm = open(context)
        try {
            return work(dsm)
        } catch (e: Exception) {
            note(dsm, e)
            throw e
        }
    }

    private fun note(dsm: DsmClient, e: Exception) {
        if (isRefusal(e) && client === dsm && ready === dsm) refuse(e)
    }

    private fun refuse(e: Exception) {
        refusal = e as DsmException
        AppLog.add("login: refused, ${e::class.simpleName}")
    }

    /** Finds the NAS again when it was lost. Throws on a login that was refused, never to insist: DSM blocks after a few. */
    fun answers(context: Context): Boolean = try {
        runBlocking { call(context) { it.checkSession() } }
        true
    } catch (e: Exception) {
        if (isRefusal(e)) throw e
        false
    }

    @Synchronized
    fun forget(dsm: DsmClient) {
        if (client !== dsm) return
        client = null
        dsm.close()
    }

    suspend fun cover(dsm: DsmClient, of: CoverOf): CoverReply = fetchCover(http, { dsm.coverUrl(of) }, dsm::checkSession)

    /** Wi-Fi without a limit, say: whether data may be spent on a guess. */
    fun unmetered(context: Context): Boolean = !context.getSystemService(ConnectivityManager::class.java).isActiveNetworkMetered

    @Volatile private var lostAt = -3_600_000L

    /** No network at all, and not since a moment ago: a tunnel is not a reason to give up a song. */
    fun cutOff(context: Context) = context.getSystemService(ConnectivityManager::class.java).activeNetwork == null && SystemClock.elapsedRealtime() - lostAt > GAP_MS

    private const val GAP_MS = 10_000L

    /** The last network seen, to drop a search begun for one before it. */
    @Volatile private var network: Network? = null
    private val finder = Executors.newSingleThreadExecutor { Thread(it, "find-nas").apply { isDaemon = true } }

    /**
     * The address at home says nothing elsewhere, and the one for elsewhere still answers at home: looks for the right one now, not when
     * a song waits for it. Nothing to do when no client is open yet, as opening one looks for it.
     */
    private fun findAgain(network: Network) = finder.execute {
        val dsm = client
        if (dsm == null || dsm !== ready || refusal != null || network != this.network) return@execute
        try {
            runBlocking { dsm.checkSession() }
            AppLog.add("network: the NAS answers by ${dsm.route()}")
        } catch (e: Exception) {
            note(dsm, e)
            AppLog.add("network: the NAS does not answer, ${e.javaClass.simpleName}")
        }
    }

    fun isRefusal(e: Exception) =
        e is DsmException.InvalidCredentials || e is DsmException.OtpRequired || e is DsmException.OtpRejected || e is DsmException.LoginRequired

    private fun watchNetwork(app: Context) {
        if (watching) return
        watching = true
        val manager = app.getSystemService(ConnectivityManager::class.java)
        manager.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            private var known = false
            private var blocked = false

            override fun onAvailable(network: Network) {
                AppLog.add("network: ${describe(manager.getNetworkCapabilities(network))}")
                // The first call only tells the current network. The client may be closed by now.
                SharedNas.network = network
                if (known) {
                    runCatching { client?.networkChanged() }
                    findAgain(network)
                }
                nudge()
                known = true
            }

            override fun onLost(network: Network) {
                lostAt = SystemClock.elapsedRealtime()
                AppLog.add("network: lost")
            }

            /** By the battery settings, or in the sleep of the phone. */
            override fun onBlockedStatusChanged(network: Network, blocked: Boolean) {
                if (blocked == this.blocked) return
                this.blocked = blocked
                AppLog.add(if (blocked) "network: blocked by Android, ${Power.describe(app)}" else "network: allowed again")
                if (blocked) return
                nudge()
            }
        })
    }

    /** The downloads that wait for the NAS need not wait longer. */
    private fun nudge() {
        NasLibrary.sync?.nudge()
        PreloadJob.running?.nudge()
    }

    private fun describe(now: NetworkCapabilities?) = listOfNotNull(
        "Wi-Fi".takeIf { now?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true },
        "mobile data".takeIf { now?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true },
        "VPN".takeIf { now?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true },
    ).joinToString(" + ").ifEmpty { "another kind" }
}
