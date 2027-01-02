// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.app

import android.content.Context
import android.os.SystemClock
import io.github.anderewrey.dsmclient.DsmClient
import io.github.anderewrey.dsmclient.Song
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.IOException
import java.util.Queue
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

/** What the phone keeps of the NAS of the last login: the list of its songs, and the parts that a scan reads. */
object NasLibrary {
    private const val GB = 1_000_000_000L
    private const val LEFT_FREE = 2 * GB
    private const val PAGE = 1000u
    private const val STALE_MS = 15 * 60_000L
    private const val STALE_METERED_MS = 24 * 3_600_000L // A list is some 4 MB for 7600 songs.
    private const val TRY_MS = 60_000L

    val limits = listOf(2, 5, 10, 20, 50)

    private class Kept(val dir: File, var catalog: Catalog?, val cache: SongCache, val preloads: PreloadList, val chosen: ChosenCovers, val bare: BareFolders) {
        /** A list of the NAS that lost many songs: the user decides. */
        var doubtful: Catalog? = null
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val updating = Mutex()
    private val versions = AtomicInteger()
    private var kept: Kept? = null
    private var triedAt = 0L

    /** Changes with what [catalog] gives. */
    val version get() = versions.get()

    /** The sync that runs now, for the screen. */
    @Volatile var sync: ScanSync? = null
    @Volatile var lastEnd: ScanSync.End? = null

    fun catalog(context: Context): Catalog? = kept(context)?.catalog

    fun cache(context: Context): SongCache? = kept(context)?.cache

    /** The parts of the songs that a scan and a cover need. */
    fun store(context: Context): ScanStore? = cache(context)?.scan

    /** The songs played. */
    fun media(context: Context): MediaStore? = cache(context)?.media

    /** The songs that the user wants whole, still to download. */
    fun preloads(context: Context): PreloadList? = kept(context)?.preloads

    /** The images of [FolderCovers]. */
    fun covers(context: Context): File? = kept(context)?.dir?.resolve("covers")

    /** The covers that the user chose. */
    fun chosen(context: Context): ChosenCovers? = kept(context)?.chosen

    /** The folders without a cover, with what the web has for them. */
    fun bare(context: Context): BareFolders? = kept(context)?.bare

    private var looking: Job? = null

    /** Goes on with the look for these folders, unless it runs: it lives as long as the app, not as the screen. */
    @Synchronized
    fun lookForBare(context: Context) {
        val app = context.applicationContext
        val kept = kept(app) ?: return
        val catalog = kept.catalog ?: return
        if (looking?.isActive == true) return
        looking = scope.launch {
            try {
                kept.chosen.correct262 { File(app.filesDir, "logs").listFiles().orEmpty().sorted().asSequence().flatMap { it.readLines() } }
                val start = SystemClock.elapsedRealtime()
                val folders = catalog.holders.filterNot(kept.chosen::isApproved).associateWith { Sought.of(it.substringAfterLast('/'), catalog.songsIn(it)) }
                enlargeCovers(app)
                kept.bare.look(folders, { NasCovers.isBare(app, catalog, it) }, { NasCovers.web(app).propose(it) })
                AppLog.add("covers: ${kept.bare.all.size} folders without one, ${kept.bare.progress}, in ${(SystemClock.elapsedRealtime() - start) / 1000} s")
            } catch (e: IOException) {
                AppLog.add("covers: list not kept, ${e::class.simpleName}")
            }
        }
    }

    /**
     * For the [folder] of a song that plays: what [lookForBare] would do for it. Returns at once, and lets the player be served first.
     * What is found is used at once, as the music plays now, and stays in the list until the user approves it or chooses another one.
     */
    fun seekCover(context: Context, folder: String) {
        val app = context.applicationContext
        enlargeCovers(app)
        scope.launch {
            val kept = kept(app) ?: return@launch
            val catalog = kept.catalog ?: return@launch
            if (folder.isEmpty() || !kept.chosen.wants(folder) && !kept.chosen.isSmall(folder)) return@launch
            while (SharedNas.playerWaits) delay(500)
            if (SharedNas.cutOff(app)) return@launch
            val sought = Sought.of(folder.substringAfterLast('/'), catalog.songsIn(folder))
            val state = kept.bare.seek(folder, sought, { NasCovers.isBare(app, catalog, it) }, { NasCovers.web(app).propose(it, first = true) }) ?: return@launch
            AppLog.add("covers: folder #${ScanStore.hash(folder)} plays without one: $state")
            val found = kept.bare.one(folder)?.found ?: return@launch
            try {
                val image = try {
                    NasCovers.web(app).large(found) ?: throw IOException("no large image")
                } catch (e: IOException) {
                    useFound(app, folder)
                    return@launch
                }
                if (!kept.chosen.keepFound(folder, Pictures.jpeg(image), found)) return@launch
                AppLog.add("covers: folder #${ScanStore.hash(folder)}: the one found is used")
            } catch (e: IOException) {
                AppLog.add("covers: not kept, ${e::class.simpleName}")
            }
        }
    }

    private var enlarging: Job? = null

    /**
     * Downloads the large images of the covers that were saved small, a few at once, while the app lives. What does not come is asked for
     * again the next time a song plays or the list is opened.
     */
    @Synchronized
    fun enlargeCovers(context: Context) {
        val app = context.applicationContext
        val chosen = kept(app)?.chosen ?: return
        if (enlarging?.isActive == true) return
        enlarging = scope.launch {
            val failures = AtomicInteger()
            val tried = HashSet<String>()
            while (failures.get() < MOST_FAILURES) {
                // More may be saved meanwhile.
                val left = ConcurrentLinkedQueue(chosen.small().filterKeys(tried::add).toList())
                if (left.isEmpty()) break
                coroutineScope { repeat(LARGE_AT_ONCE) { launch { enlarge(app, chosen, left, failures) } } }
            }
        }
    }

    private suspend fun enlarge(app: Context, chosen: ChosenCovers, left: Queue<Pair<String, String>>, failures: AtomicInteger) {
        while (failures.get() < MOST_FAILURES) {
            val (hash, album) = left.poll() ?: return
            while (SharedNas.playerWaits) delay(500)
            if (SharedNas.cutOff(app)) return
            try {
                val image = NasCovers.web(app).large(Found(album, "", "", ""))
                chosen.enlarge(hash, album, image?.let(Pictures::jpeg))
                failures.set(0)
                AppLog.add("covers: folder #$hash: ${if (image == null) "no large image" else "the large image is here"}")
            } catch (e: IOException) {
                failures.incrementAndGet()
            }
        }
    }

    private const val LARGE_AT_ONCE = 4
    private const val MOST_FAILURES = 3

    /**
     * A player asks for the cover of [folder], and there is none but the one found on the web: used from now on, in the small size that
     * is here. Musicolet does not ask again for the song that it shows, so nothing later would be seen. True if there is one now.
     */
    fun useFound(context: Context, folder: String): Boolean {
        val kept = kept(context) ?: return false
        if (!kept.chosen.wants(folder)) return false
        val found = kept.bare.one(folder)?.found ?: return false
        val image = kept.bare.image(folder) ?: return false
        return try {
            kept.chosen.keepFound(folder, Pictures.jpeg(image), found, small = true).also {
                if (it) AppLog.add("covers: folder #${ScanStore.hash(folder)}: the one found is used, small")
            }
        } catch (e: IOException) {
            AppLog.add("covers: not kept, ${e::class.simpleName}")
            false
        }
    }

    private fun chosenOf(context: Context, nas: String) = File(context.noBackupFilesDir, "chosen-covers/${ScanStore.hash(SharedNas.keyOf(nas))}")

    /** The folder that waits for an image from the phone or from the browser: Android may stop the app meanwhile. */
    var Context.coverFor: String?
        get() = kept(this)?.dir?.resolve("cover_for")?.takeIf { it.exists() }?.readText()
        set(folder) {
            val file = kept(this)?.dir?.resolve("cover_for") ?: return
            if (folder == null) file.delete() else file.writeText(folder)
        }

    /** Nothing is loaded before a login. */
    @Synchronized
    private fun kept(context: Context): Kept? {
        kept?.let { return it }
        val app = context.applicationContext
        val nas = Login(context).nas
        if (nas.isBlank()) return null
        val dir = File(home(context), ScanStore.hash(SharedNas.keyOf(nas)))
        // Of another NAS, or of an account that logged out.
        home(context).listFiles()?.filter { it != dir }?.forEach { it.deleteRecursively() }
        dir.mkdirs()
        val catalog = Catalog.load(File(dir, "songs"))
        if (catalog != null) AppLog.add("list: ${catalog.songs.size} songs from the phone")
        val cache = SongCache(ScanStore(File(dir, "scan")), MediaStore(File(dir, "media"))) { limit(app, it) }
        return Kept(dir, catalog, cache, PreloadList(File(dir, "preload")), ChosenCovers(chosenOf(app, nas)), BareFolders(File(dir, "bare"))).also {
            kept = it
            versions.incrementAndGet()
        }
    }

    private fun home(context: Context) = File(context.noBackupFilesDir, "nas")

    /** After a login with another account or NAS, or a logout. */
    @Synchronized
    fun forget(context: Context) {
        SyncJob.cancel(context)
        if (kept != null) PreloadJob.cancel(context)
        kept?.cache?.media?.clear() // One may be growing.
        looking?.cancel()
        looking = null
        kept = null
        lastEnd = null
        triedAt = 0
        home(context).deleteRecursively()
        versions.incrementAndGet()
    }

    /** Asks the NAS again in the background, if the list is old, or at once when the user has [opened] the app on a network without a limit. */
    fun refresh(context: Context, opened: Boolean = false) {
        val app = context.applicationContext
        scope.launch {
            try {
                val old = System.currentTimeMillis() - ((kept(app)?.doubtful ?: catalog(app))?.at ?: 0)
                if (old in 0..if (!SharedNas.unmetered(app)) STALE_METERED_MS else if (opened) TRY_MS else STALE_MS) return@launch
                if (!turn()) return@launch
                update(app)
                if (Sync(app).on) SyncJob.start(app, shown = false)
            } catch (e: Exception) {
                AppLog.add("list: not updated, ${e::class.simpleName}")
            }
        }
    }

    /** Not again and again when the NAS does not answer. */
    @Synchronized
    private fun turn(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (triedAt != 0L && now - triedAt < TRY_MS) return false
        triedAt = now
        return true
    }

    suspend fun update(context: Context) = updating.withLock {
        val start = SystemClock.elapsedRealtime()
        val target = kept(context) ?: throw IOException(context.getString(R.string.log_in_first))
        val new = SharedNas.call(context, ::ask)
        synchronized(this) {
            if (kept !== target) return@withLock // Logged out meanwhile.
            val old = target.catalog
            if (old?.doubts(new) == true) {
                target.doubtful = new
                AppLog.add("list: ${new.files.size} songs from the NAS instead of ${old.files.size}, the old list stays until the user decides")
                return@withLock
            }
            val same = take(target, new)
            AppLog.add(
                "list: ${new.songs.size} songs from the NAS in ${SystemClock.elapsedRealtime() - start} ms, " +
                    (if (same) "no change" else "changed") + if (new.astray > 0) ", ${new.astray} in no folder" else "",
            )
        }
        tidy(context)
    }

    /** True if nothing changed. */
    private fun take(target: Kept, new: Catalog): Boolean {
        val same = new.sameAs(target.catalog)
        try {
            new.save(File(target.dir, "songs"))
        } catch (e: IOException) {
            // No room: used all the same, and asked for again after a restart.
            AppLog.add("list: not kept, ${e::class.simpleName}")
        }
        target.catalog = new
        target.doubtful = null
        if (!same) versions.incrementAndGet()
        return same
    }

    /** How many songs the NAS has, when they are so few that the user must decide. */
    fun doubtful(context: Context): Int? = kept(context)?.doubtful?.files?.size

    /** The user says that the songs are really gone: so are their files. */
    fun accept(context: Context) {
        synchronized(this) {
            val target = kept(context) ?: return
            val new = target.doubtful ?: return
            take(target, new)
            AppLog.add("list: the user takes the one of ${new.files.size} songs")
        }
        tidy(context)
    }

    private suspend fun ask(dsm: DsmClient): Catalog {
        val tops = LinkedHashMap<String, String>()
        pages { offset ->
            val page = dsm.listFolder(null, offset, PAGE)
            page.folders.forEach { tops[it.path] = it.name }
            page.folders.size + page.songs.size to page.total
        }
        val songs = LinkedHashMap<String, Song>()
        pages { offset ->
            val page = dsm.listAllSongs(offset, PAGE)
            page.songs.forEach { songs[it.id] = Catalog.kept(it) }
            page.songs.size to page.total
        }
        return Catalog(tops, songs.values.toList(), System.currentTimeMillis())
    }

    /**
     * Every page of a list: [page] tells how many items came, and the total. The NAS may be indexing: a part of the list would make
     * players forget the rest, and another total means that the items moved from one page to another.
     */
    private inline fun pages(page: (offset: UInt) -> Pair<Int, UInt>) {
        var offset = 0u
        var first: UInt? = null
        do {
            val (count, total) = page(offset)
            offset += count.toUInt()
            if (total != (first ?: total) || count == 0 && offset < total) throw IOException("incomplete")
            first = total
        } while (offset < total)
    }

    /** What is not needed any more leaves, and more if the songs kept take more than the user wants. */
    fun tidy(context: Context) {
        val now = kept(context) ?: return
        val songs = now.catalog?.files ?: return
        val parts = now.cache.scan.used
        val played = now.cache.media.used
        now.cache.tidy(songs)
        if (now.cache.used < parts + played) {
            AppLog.add("cache: ${(parts - now.cache.scan.used) / 1_000_000} MB of parts and ${(played - now.cache.media.used) / 1_000_000} MB of songs left the phone")
        }
    }

    /** What is to be decided before [songs] are preloaded, with those already waiting. Null when nothing is. */
    fun above(context: Context, songs: Collection<NasItem>): Above? {
        val now = kept(context) ?: return null
        val waiting = now.preloads.songs().mapNotNull { now.catalog?.song(it) }
        return Above.of(now.cache, (songs + waiting).distinctBy(NasItem::key), Sync(context).limitGb * GB, home(context).usableSpace - LEFT_FREE, limits)
    }

    /** What the songs kept may take on disk: the user's limit, or less when the phone is short of room. */
    private fun limit(context: Context, used: Long) =
        minOf(Sync(context).limitGb * GB, used + home(context).usableSpace - LEFT_FREE).coerceAtLeast(0)

    /** [prepared] songs are on the phone, [left] are not and no player has scanned them. */
    class State(
        val title: String, val text: String, val running: Boolean = false,
        val prepared: Int = 0, val left: Int = 0, val songs: Int = 0, val percent: Int = 0, val used: Long = 0, val known: Boolean = false,
    )

    fun percent(prepared: Int, songs: Int) = if (songs == 0) 0 else (prepared * 100L / songs).toInt()

    /** For the screen. Looks at every song: not for the main thread. */
    fun state(context: Context): State {
        val catalog = catalog(context) ?: return State(context.getString(R.string.sync_title_new), context.getString(R.string.sync_listing))
        val cache = cache(context) ?: return State("", "")
        val store = cache.scan
        val left = catalog.files.count(store::wants)
        val scanned = catalog.files.count(store::wasScanned)
        val songs = catalog.files.size
        val prepared = catalog.files.count(store::has)
        val limit = cache.limit
        val now = sync
        val on = now != null || Sync(context).on
        val done = left == 0 && (on || prepared == songs)
        val percent = if (done) 100 else percent(prepared, songs)
        val title = when {
            done -> context.getString(R.string.sync_title_done)
            on -> context.getString(R.string.sync_title_on, percent)
            prepared > 0 -> context.getString(R.string.sync_title_stopped, percent)
            else -> context.getString(R.string.sync_title_new)
        }
        val lines = mutableListOf<String>()
        lines += when {
            now != null && now.offline -> context.getString(R.string.sync_offline)
            now != null && now.waiting -> context.getString(R.string.sync_waiting)
            now != null && now.slow -> context.getString(R.string.sync_slow)
            now != null -> context.getString(R.string.sync_running)
            lastEnd == ScanSync.End.FULL -> context.getString(R.string.sync_full, English.size(context, limit))
            done -> context.getString(R.string.sync_done)
            lastEnd == ScanSync.End.LOGIN -> context.getString(R.string.sync_login)
            on && lastEnd != ScanSync.End.DONE -> context.getString(R.string.sync_later)
            else -> context.getString(
                R.string.sync_needs, songs - prepared, English.size(context, minOf(ScanSync.estimate(songs - prepared), limit)),
                English.size(context, home(context).usableSpace),
            )
        }
        // Without it, "0 B" looks like a failure when nothing was asked.
        if (on || cache.used > 0) {
            lines += context.getString(
                R.string.sync_space, prepared, songs, English.size(context, store.used), cache.media.wholeSongs, English.size(context, cache.media.used),
                English.size(context, cache.used), English.size(context, limit),
            )
        }
        if (scanned > 0) lines += context.getString(R.string.sync_scanned, scanned)
        return State(title, lines.joinToString("\n\n"), now != null, prepared, left, songs, percent, cache.used, known = true)
    }

    /**
     * What a player is told of a song that is not whole on the phone, without a network: that it is not there, a song without sound,
     * or what is there and then an end or an error. No player is known to go on to the next song with all of them.
     */
    enum class Unread(val label: Int) {
        REFUSE(R.string.unread_refuse), SILENT(R.string.unread_silent), END(R.string.unread_end), ERROR(R.string.unread_error)
    }

    /** The user's choices. */
    class Sync(context: Context) {
        private val prefs = context.applicationContext.getSharedPreferences("sync", Context.MODE_PRIVATE)

        /** Started by the user: new songs are then prepared by themselves. */
        var on: Boolean
            get() = prefs.getBoolean("on", false)
            set(value) = prefs.edit().putBoolean("on", value).apply()

        var limitGb: Int
            get() = prefs.getInt("limit_gb", 10)
            set(value) = prefs.edit().putInt("limit_gb", value).apply()

        /** For a song that cannot be read. */
        var unread: Unread
            get() = Unread.entries.find { it.name == prefs.getString("unread", null) } ?: Unread.REFUSE
            set(value) = prefs.edit().putString("unread", value.name).apply()

        /** Or on any network, at the user's cost. */
        var wifiOnly: Boolean
            get() = prefs.getBoolean("wifi_only", true)
            set(value) = prefs.edit().putBoolean("wifi_only", value).apply()
    }
}
