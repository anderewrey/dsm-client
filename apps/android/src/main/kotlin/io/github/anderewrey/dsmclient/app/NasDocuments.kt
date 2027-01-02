// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.app

import android.content.Context
import android.content.res.AssetFileDescriptor
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.Point
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.SystemClock
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import android.system.ErrnoException
import android.system.OsConstants
import io.github.anderewrey.dsmclient.DsmClient
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * Shows the music of the NAS as a folder in Android's file picker, so that a music player can browse it and play from it.
 * Read only. The session never leaves this app: the player gets a file descriptor.
 *
 * Besides the columns of a document it answers the ones of MediaStore (title, artist…), which Fermata asks of it.
 */
class NasDocuments : DocumentsProvider() {
    private val root = NasItem(ROOT, "", Document.MIME_TYPE_DIR, folder = true, id = ROOT)

    private val tree = NasTree(root, KEEP_MS, SystemClock::elapsedRealtime, NasLibrary::version) { parent ->
        AppLog.init(context!!)
        NasLibrary.refresh(context!!)
        NasLibrary.catalog(context!!)?.let { songs ->
            val items = songs.children(parent.id.removePrefix(ROOT).let { if (it.isEmpty()) "" else "/$it" })
            AppLog.add("documents: ${items?.size} items from the phone for $callingPackage")
            return@NasTree items ?: throw FileNotFoundException("not on the NAS any more")
        }
        val start = SystemClock.elapsedRealtime()
        nas { NasCovers.list(it, parent.key.takeIf { key -> key != ROOT }) }.also {
            AppLog.add("documents: ${it.size} items in ${SystemClock.elapsedRealtime() - start} ms for $callingPackage")
            PlayerTrace.note { "the NAS lists \"${parent.id}\": ${it.joinToString(" | ") { item -> if (item.folder) item.name + "/" else item.name }}" }
        }
    }

    private val scan = ScanAhead(
        SharedNas.blocks, tree::listed, { SharedNas.unmetered(context!!) },
        ready = { NasLibrary.store(context!!)?.has(it) == true },
        fetch = { song, index ->
            SharedNas.waitedAt = SystemClock.elapsedRealtime()
            fetchBlock(SharedNas.http, nas { it.streamUrl(song) }, index, BLOCK_SIZE)
        },
        log = AppLog::add, now = SystemClock::elapsedRealtime, blockSize = BLOCK_SIZE,
    )

    private val keeper = MediaKeeper({ SharedNas.reading.get() > 0 }, { AppLog.add("media: $it") }, SystemClock::elapsedRealtime, played = { NasLibrary.seekCover(context!!, it.id.substringBeforeLast('/')) })

    override fun onCreate() = true

    override fun onLowMemory() = SharedNas.blocks.clear()

    override fun queryRoots(projection: Array<out String>?): Cursor {
        val columns = projection ?: arrayOf(
            Root.COLUMN_ROOT_ID, Root.COLUMN_DOCUMENT_ID, Root.COLUMN_TITLE, Root.COLUMN_SUMMARY, Root.COLUMN_FLAGS, Root.COLUMN_ICON,
        )
        PlayerTrace.note { "$callingPackage asks for the roots" }
        return MatrixCursor(columns).apply {
            newRow().add(Root.COLUMN_ROOT_ID, "nas")
                .add(Root.COLUMN_DOCUMENT_ID, ROOT)
                .add(Root.COLUMN_TITLE, context!!.getString(R.string.app_name))
                .add(Root.COLUMN_SUMMARY, "Audio Station")
                .add(Root.COLUMN_FLAGS, Root.FLAG_SUPPORTS_IS_CHILD)
                .add(Root.COLUMN_ICON, R.mipmap.ic_launcher)
        }
    }

    /** Android asks this before each access through a chosen folder, and a player to tell if two folders overlap. */
    override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean =
        tree.contains(parentDocumentId, documentId).also {
            if (!it) PlayerTrace.note { "$callingPackage: \"$documentId\" is not in \"$parentDocumentId\"" }
        }

    override fun getDocumentType(documentId: String): String =
        PlayerTrace.call(callingPackage, { "type of \"$documentId\"" }, { it }) { noted(documentId, "type", { it }) { looked(documentId).mime } }

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor =
        PlayerTrace.call(callingPackage, { "about \"$documentId\", ${asked(projection)}" }, { "answered" }) {
            noted(documentId, "type", { it.mime }) { looked(documentId) }.let { item -> MatrixCursor(projection ?: COLUMNS).apply { add(item) } }
        }

    override fun queryChildDocuments(parentDocumentId: String, projection: Array<out String>?, sortOrder: String?): Cursor =
        PlayerTrace.call(
            callingPackage, { "list \"$parentDocumentId\", ${asked(projection)}" },
            { "${it.count} items ${it.extras?.getString(DocumentsContract.EXTRA_ERROR).orEmpty()}" },
        ) {
            val cursor = MatrixCursor(projection ?: COLUMNS)
            try {
                noted(parentDocumentId, "list", { "${it.size}" }) { tree.children(find(parentDocumentId)) }.forEach { cursor.add(it) }
            } catch (e: IOException) {
                // Shown by Android's file picker.
                cursor.extras = Bundle().apply { putString(DocumentsContract.EXTRA_ERROR, e.message) }
            }
            cursor
        }

    private val asksTold = ConcurrentHashMap.newKeySet<String>()

    /** [find], for a player that asks if an image is there: the log tells it once for each answer, as no log of the player says it. */
    private fun looked(id: String): NasItem {
        fun tell(answer: String) {
            val name = id.substringAfterLast('/')
            if (callingPackage == context!!.packageName || !IMAGE.containsMatchIn(name)) return
            AppLog.init(context!!)
            val told = "$callingPackage asks if $name is in #${ScanStore.hash(id.substringBeforeLast('/'))}: $answer"
            if (asksTold.add(told)) AppLog.add("covers: $told")
        }
        try {
            return find(id).also { tell(if (it.key.isEmpty()) "yes, without an image yet" else "yes") }
        } catch (e: FileNotFoundException) {
            tell("no")
            throw e
        }
    }

    /** Remembers for [ExploreView] what a player asked. Not what that screen asks itself. */
    private fun <T> noted(id: String, what: String, answer: (T) -> String, work: () -> T): T {
        val player = callingPackage
        if (player == context!!.packageName) return work()
        try {
            return work().also { PlayerCalls.add(player, id, what, answer(it)) }
        } catch (e: IOException) {
            PlayerCalls.add(player, id, what, if (e is FileNotFoundException) "not found" else "failed")
            throw e
        }
    }

    private fun asked(projection: Array<out String>?) = "columns ${projection?.joinToString(",") ?: "by default"}"

    override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor =
        PlayerTrace.call(callingPackage, { "open \"$documentId\", mode $mode" }, { "opened" }) {
            noted(documentId, "open", { "ok" }) { open(documentId, mode) }
        }

    private fun open(documentId: String, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw FileNotFoundException("read only")
        val item = find(documentId)
        if (item.folder) throw FileNotFoundException("not a song")
        if (item.key.isEmpty() || item.mime.startsWith("image/")) {
            val what = if (item.key.isEmpty()) "there is none" else "${File(item.key).length() / 1000} KB"
            AppLog.add("covers: $callingPackage opens the one of #${ScanStore.hash(documentId.substringBeforeLast('/'))}: $what")
        }
        if (item.key.isEmpty()) throw FileNotFoundException("no cover yet")
        if (item.mime.startsWith("image/")) return ParcelFileDescriptor.open(File(item.key), ParcelFileDescriptor.MODE_READ_ONLY)
        val song = item.key
        val silent = absent(item)
        val caller = callingPackage
        val context = context!!
        AppLog.init(context)
        AppLog.add("documents: open $song for $callingPackage")
        ShareService.start(context)
        val opening = scan.opened(item)
        val store = NasLibrary.store(context)
        val kept = store?.open(item)
        val whole = NasLibrary.cache(context)
        val songs = whole?.media
        val media = songs?.open(item)
        val url = { failed: Boolean ->
            nas { dsm ->
                // Without an answer, the song is asked for all the same: the NAS may be back since the question.
                if (failed) withTimeoutOrNull(CHECK_MS) { dsm.checkSession() }
                dsm.streamUrl(song)
            }
        }
        val reader = RangeReader(
            SharedNas.http, BLOCK_SIZE, song = song, cache = SharedNas.blocks, kept = kept, media = media,
            log = { AppLog.add("documents: $song $it") }, cutOff = { SharedNas.cutOff(context) }, url = url,
        )
        val listening = whole?.takeIf { !silent }?.let {
            keeper.Listening(item, reader, it) { index, failed ->
                SharedNas.blocks.get(song, index, remember = false) { fetchBlock(SharedNas.http, url(failed), index, BLOCK_SIZE) }
            }
        }
        val thread = HandlerThread("nas-$song").apply { start() }
        val callback = object : ProxyFileDescriptorCallback() {
            private var bytes = 0L
            private var asked = false
            private var end = Long.MAX_VALUE
            private val reads = PlayerTrace.Reads()
            private val samples = ScanAhead.Samples()

            override fun onGetSize() = attempt { reader.size }

            override fun onRead(offset: Long, size: Int, data: ByteArray): Int = attempt {
                if (silent && kept != null) return@attempt kept.silent(offset, size, data).also { bytes += it }
                if (offset >= end) return@attempt 0
                SharedNas.readAt = SystemClock.elapsedRealtime()
                try {
                    reader.read(offset, size, data).also {
                        bytes += it
                        reads.add(offset, it)
                        samples.read(offset, it, data, reader.size)
                        listening?.read()
                    }
                } catch (e: IOException) {
                    if (e is ChangedException) throw e
                    unread(offset, size, data) ?: throw e
                }
            }

            /** The user's choice of what a player is told: the song ends there, or null for an error. */
            private fun unread(offset: Long, size: Int, data: ByteArray): Int? {
                val why = if (SharedNas.cutOff(context)) "no network" else "no answer from the NAS"
                val ends = NasLibrary.Sync(context).unread != NasLibrary.Unread.ERROR
                val here = if (ends) reader.readToEnd(offset, size, data) else null
                AppLog.add(
                    "documents: $song, $why at $offset of ${reader.size}: " + when {
                        here != null -> "answers END OF FILE, after $here bytes from the phone"
                        ends -> "answers an ERROR, though the choice is end of file: this part tells about the song"
                        else -> "answers an ERROR"
                    },
                )
                if (here != null) end = offset + here
                return here
            }

            private fun <T> attempt(work: () -> T): T {
                val start = SystemClock.elapsedRealtime()
                if (SharedNas.reading.get() == 0) SharedNas.readingSince = SystemClock.elapsedRealtime()
                SharedNas.reading.incrementAndGet()
                try {
                    return work()
                } catch (e: Exception) {
                    if (e is ChangedException) {
                        store?.drop(item)
                        songs?.drop(item)
                        SharedNas.blocks.clear()
                    }
                    AppLog.add("documents: $song failed, ${e::class.simpleName}")
                    throw ErrnoException("read", OsConstants.EIO)
                } finally {
                    SharedNas.reading.decrementAndGet()
                    val took = SystemClock.elapsedRealtime() - start
                    if (took > SharedNas.WAIT_MS) SharedNas.waitedAt = SystemClock.elapsedRealtime()
                    if (!asked || took > 1000) AppLog.add("documents: $song waited $took ms")
                    asked = true
                }
            }

            override fun onRelease() {
                AppLog.add("documents: close $song, $bytes bytes read, ${reader.downloaded} downloaded, blocks ${reader.places}, ${reader.remembered} from ${if (kept == null && media == null) "memory" else "the phone"}")
                val places = reader.runs().size
                opening.close(reader.downloaded, places, samples.all)
                if (opening.wasScan(places, samples.all)) runCatching { store?.scanned(item) }
                if (opening.playing) runCatching { store?.played(item) }
                PlayerTrace.note { "$caller closes \"$documentId\" ($song), ${item.size} bytes long, reads $reads" }
                // A cover that was not all here.
                if (kept != null && reader.media == null && reader.downloaded > 0) {
                    runCatching { if (store.learn(item, kept.total, reader.inMemory())) AppLog.add("documents: $song, kept what was missing") }
                }
                listening?.close()
                reader.close()
                thread.quitSafely()
            }
        }
        try {
            return context.getSystemService(StorageManager::class.java)
                .openProxyFileDescriptor(ParcelFileDescriptor.MODE_READ_ONLY, callback, Handler(thread.looper))
        } catch (e: IOException) {
            opening.close(0, 0)
            reader.close()
            thread.quitSafely()
            throw FileNotFoundException("no file descriptor: ${e.message}")
        }
    }

    /**
     * Without a network, a song that is not whole on the phone: refused here, or true if it must be opened without its sound. Told
     * only once it plays, that it cannot go on, Musicolet falls silent after the next song.
     */
    private fun absent(item: NasItem): Boolean {
        val context = context!!
        val choice = NasLibrary.Sync(context).unread
        val cache = NasLibrary.cache(context) ?: return false
        if (choice.ordinal > NasLibrary.Unread.SILENT.ordinal || cache.media.hasWhole(item) || !SharedNas.cutOff(context)) return false
        // A scan would take it for a damaged song.
        val silent = choice == NasLibrary.Unread.SILENT && cache.scan.wasScanned(item) && cache.scan.open(item)?.close() != null
        AppLog.add("documents: ${item.key} is not whole here and there is no network: ${if (silent) "opened WITHOUT SOUND" else "REFUSED"} for $callingPackage")
        if (!silent) throw FileNotFoundException("no network")
        return true
    }

    // -- What this provider does not offer: only to see in the log that a player asks for it.

    override fun openDocumentThumbnail(documentId: String, sizeHint: Point?, signal: CancellationSignal?): AssetFileDescriptor? =
        PlayerTrace.call(callingPackage, { "cover of \"$documentId\", size $sizeHint" }, { "$it" }) {
            super.openDocumentThumbnail(documentId, sizeHint, signal)
        }

    override fun openTypedDocument(documentId: String, mimeTypeFilter: String, opts: Bundle?, signal: CancellationSignal?): AssetFileDescriptor =
        PlayerTrace.call(callingPackage, { "open \"$documentId\" as $mimeTypeFilter" }, { "opened" }) {
            super.openTypedDocument(documentId, mimeTypeFilter, opts, signal)
        }

    override fun findDocumentPath(parentDocumentId: String?, childDocumentId: String): DocumentsContract.Path =
        PlayerTrace.call(callingPackage, { "path of \"$childDocumentId\" under \"$parentDocumentId\"" }) {
            super.findDocumentPath(parentDocumentId, childDocumentId)
        }

    override fun querySearchDocuments(rootId: String, query: String, projection: Array<out String>?): Cursor =
        PlayerTrace.call(callingPackage, { "search \"$query\"" }) { super.querySearchDocuments(rootId, query, projection) }

    override fun queryRecentDocuments(rootId: String, projection: Array<out String>?): Cursor =
        PlayerTrace.call(callingPackage, { "recent documents" }) { super.queryRecentDocuments(rootId, projection) }

    override fun getDocumentMetadata(documentId: String): Bundle? =
        PlayerTrace.call(callingPackage, { "metadata of \"$documentId\"" }) { super.getDocumentMetadata(documentId) }

    override fun createDocument(parentDocumentId: String, mimeType: String, displayName: String): String =
        PlayerTrace.call(callingPackage, { "create \"$displayName\" in \"$parentDocumentId\"" }) {
            super.createDocument(parentDocumentId, mimeType, displayName)
        }

    override fun renameDocument(documentId: String, displayName: String): String? =
        PlayerTrace.call(callingPackage, { "rename \"$documentId\" to \"$displayName\"" }) { super.renameDocument(documentId, displayName) }

    override fun deleteDocument(documentId: String) =
        PlayerTrace.call(callingPackage, { "delete \"$documentId\"" }) { super.deleteDocument(documentId) }

    // -- What the NAS holds. The key of a folder or of a song is its Audio Station id.

    /** Calls the NAS from one of the provider's own threads. */
    private fun <T> nas(work: suspend (DsmClient) -> T): T = try {
        runBlocking { SharedNas.call(context!!, work) }
    } catch (e: IOException) {
        throw e
    } catch (e: Exception) {
        AppLog.add("documents: ${e::class.simpleName} ${e.message.orEmpty()}")
        throw IOException(e::class.simpleName)
    }

    private fun find(id: String): NasItem = try {
        tree.find(id)
    } catch (e: FileNotFoundException) {
        cover(id) ?: throw e
    } catch (e: IOException) {
        throw FileNotFoundException(e.message)
    }

    // -- The cover of a folder, as the image file that Musicolet looks for by name. It is in no listing.
    // Musicolet asks once if it is there, and believes it until it is closed for good. So it always is, and cannot be opened as long as
    // there is none: Musicolet tries again each time it shows the folder, and a cover that comes while the music plays is seen.

    private fun cover(id: String): NasItem? {
        val folder = tree.parentOf(id)
        if (id.substringAfterLast('/') != FolderCovers.NAME || folder == ROOT || !tree.contains(ROOT, id)) return null
        try {
            if (!tree.find(folder).folder) return null
        } catch (e: IOException) {
            return null
        }
        if (File(context!!.filesDir, "no-folder-jpg").exists()) return null // TEMPORARY
        fun known() = try {
            NasCovers.of(context!!, folder)
        } catch (e: IOException) {
            AppLog.add("covers: ${e::class.simpleName}")
            null
        }
        val cover = known() ?: (if (NasLibrary.useFound(context!!, folder)) known() else null) ?: return NO_COVER.copy(id = id)
        return NasItem(cover.file.path, FolderCovers.NAME, cover.mime, size = cover.file.length(), id = id)
    }

    private fun MatrixCursor.add(item: NasItem) {
        val row = newRow()
        row.add(Document.COLUMN_DOCUMENT_ID, item.id)
            .add(Document.COLUMN_DISPLAY_NAME, item.name.ifEmpty { context!!.getString(R.string.app_name) })
            .add(Document.COLUMN_MIME_TYPE, item.mime)
            .add(Document.COLUMN_SIZE, item.size)
            .add(Document.COLUMN_FLAGS, 0)
        item.tags.forEach { (column, value) -> row.add(column, value) }
    }

    private companion object {
        /** The ids of the folders begin with `/`. Another root, such as playlists, needs ids that do not: `playlists:/…`. */
        const val ROOT = "/"
        const val BLOCK_SIZE = 128 * 1024
        const val KEEP_MS = 10 * 60_000L
        const val CHECK_MS = 8_000L
        val IMAGE = Regex("\\.(jpe?g|png|webp)$", RegexOption.IGNORE_CASE)

        val NO_COVER = NasItem("", FolderCovers.NAME, "image/jpeg")

        val COLUMNS = arrayOf(
            Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS,
        )
    }
}
