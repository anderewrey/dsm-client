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
import io.github.anderewrey.dsmclient.DsmException
import io.github.anderewrey.dsmclient.Song
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException

/**
 * Shows the music of the NAS as a folder in Android's file picker, so that a music player can browse it and play from it.
 * Read only. The session never leaves this app: the player gets a file descriptor.
 *
 * Besides the columns of a document it answers the ones of MediaStore (title, artist…), which Fermata asks of it.
 */
class NasDocuments : DocumentsProvider() {
    private val root = NasItem(ROOT, "", Document.MIME_TYPE_DIR, folder = true, id = ROOT)

    private val tree = NasTree(root, KEEP_MS, SystemClock::elapsedRealtime) { parent ->
        AppLog.init(context!!)
        val start = SystemClock.elapsedRealtime()
        nas { list(it, parent) }.also {
            AppLog.add("documents: ${it.size} items in ${SystemClock.elapsedRealtime() - start} ms for $callingPackage")
            PlayerTrace.note { "the NAS lists \"${parent.id}\": ${it.joinToString(" | ") { item -> if (item.folder) item.name + "/" else item.name }}" }
        }
    }

    @Volatile private var noFilesUntil = 0L

    private val scan = ScanAhead(
        SharedNas.blocks, { tree.listed(it)?.filterNot(PlaylistFiles::isOne) }, { SharedNas.unmetered(context!!) },
        fetch = { song, index -> fetchBlock(SharedNas.http, nas { it.streamUrl(song) }, index, BLOCK_SIZE) },
        log = AppLog::add, now = SystemClock::elapsedRealtime, blockSize = BLOCK_SIZE,
    )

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
        PlayerTrace.call(callingPackage, { "type of \"$documentId\"" }, { it }) { find(documentId).mime }

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor =
        PlayerTrace.call(callingPackage, { "about \"$documentId\", ${asked(projection)}" }, { "answered" }) {
            MatrixCursor(projection ?: COLUMNS).apply { add(find(documentId)) }
        }

    override fun queryChildDocuments(parentDocumentId: String, projection: Array<out String>?, sortOrder: String?): Cursor =
        PlayerTrace.call(
            callingPackage, { "list \"$parentDocumentId\", ${asked(projection)}" },
            { "${it.count} items ${it.extras?.getString(DocumentsContract.EXTRA_ERROR).orEmpty()}" },
        ) {
            val cursor = MatrixCursor(projection ?: COLUMNS)
            try {
                tree.children(find(parentDocumentId)).forEach { cursor.add(it) }
            } catch (e: IOException) {
                // Shown by Android's file picker.
                cursor.extras = Bundle().apply { putString(DocumentsContract.EXTRA_ERROR, e.message) }
            }
            cursor
        }

    private fun asked(projection: Array<out String>?) = "columns ${projection?.joinToString(",") ?: "by default"}"

    override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor =
        PlayerTrace.call(callingPackage, { "open \"$documentId\", mode $mode" }, { "opened" }) { open(documentId, mode) }

    private fun open(documentId: String, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw FileNotFoundException("read only")
        val item = find(documentId)
        if (item.folder) throw FileNotFoundException("not a song")
        if (PlaylistFiles.isOne(item)) return openPlaylist(item)
        val song = item.key
        val caller = callingPackage
        val context = context!!
        AppLog.init(context)
        AppLog.add("documents: open $song for $callingPackage")
        ShareService.start(context)
        val opening = scan.opened(item)
        val reader = RangeReader(SharedNas.http, BLOCK_SIZE, song = song, cache = SharedNas.blocks, log = { AppLog.add("documents: $song $it") }) { failed ->
            nas { dsm ->
                if (failed) dsm.checkSession()
                dsm.streamUrl(song)
            }
        }
        val thread = HandlerThread("nas-$song").apply { start() }
        val callback = object : ProxyFileDescriptorCallback() {
            private var bytes = 0L
            private var asked = false
            private val reads = PlayerTrace.Reads()

            override fun onGetSize() = attempt { reader.size }

            override fun onRead(offset: Long, size: Int, data: ByteArray): Int = attempt {
                reader.read(offset, size, data).also {
                    bytes += it
                    reads.add(offset, it)
                }
            }

            private fun <T> attempt(work: () -> T): T {
                val start = SystemClock.elapsedRealtime()
                try {
                    return work()
                } catch (e: Exception) {
                    AppLog.add("documents: $song failed, ${e::class.simpleName}")
                    throw ErrnoException("read", OsConstants.EIO)
                } finally {
                    val took = SystemClock.elapsedRealtime() - start
                    if (!asked || took > 1000) AppLog.add("documents: $song waited $took ms")
                    asked = true
                }
            }

            override fun onRelease() {
                AppLog.add("documents: close $song, $bytes bytes read, ${reader.downloaded} downloaded, blocks ${reader.places}, ${reader.remembered} from memory")
                opening.close(reader.downloaded, reader.runs().size)
                PlayerTrace.note { "$caller closes \"$documentId\" ($song), ${item.size} bytes long, reads $reads" }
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

    /** From a copy, deleted at once: it lives until the player closes it. */
    private fun openPlaylist(file: NasItem): ParcelFileDescriptor = try {
        val bytes = PlaylistFiles.read(SharedNas.http) { failed ->
            nas { dsm ->
                if (failed) dsm.checkSession()
                dsm.fileUrl(file.key)
            }
        }
        AppLog.add("documents: a playlist file of ${bytes.size} bytes for $callingPackage")
        val copy = File.createTempFile("playlist", null, context!!.cacheDir)
        try {
            copy.writeBytes(bytes)
            ParcelFileDescriptor.open(copy, ParcelFileDescriptor.MODE_READ_ONLY)
        } finally {
            copy.delete()
        }
    } catch (e: IOException) {
        AppLog.add("documents: a playlist file failed, ${e.message}")
        throw FileNotFoundException("the NAS does not give this file")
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

    // -- What the NAS holds. The key of a folder or a song is its Audio Station id, none if it does not list it; of a playlist file, its path.

    /** Calls the NAS from one of the provider's own threads. */
    private fun <T> nas(work: suspend (DsmClient) -> T): T = try {
        runBlocking { work(SharedNas.open(context!!)) }
    } catch (e: IOException) {
        throw e
    } catch (e: Exception) {
        AppLog.add("documents: ${e::class.simpleName} ${e.message.orEmpty()}")
        throw IOException(e::class.simpleName)
    }

    private fun find(id: String): NasItem = try {
        tree.find(id)
    } catch (e: FileNotFoundException) {
        throw e
    } catch (e: IOException) {
        throw FileNotFoundException(e.message)
    }

    /** A folder of the NAS as it is: other folders, songs, then the playlist files. */
    private suspend fun list(dsm: DsmClient, folder: NasItem): List<NasItem> = coroutineScope {
        if (folder.id == ROOT) return@coroutineScope top(dsm)
        val files = async { playlistFiles(dsm, folder.path) }
        val music = if (folder.key.isEmpty()) emptyList() else music(dsm, folder.key)
        music + files.await()
    }

    private suspend fun top(dsm: DsmClient): List<NasItem> {
        val music = music(dsm, null)
        // Audio Station does not say where the top of the music is: where its folders are.
        val path = music.firstOrNull { it.folder && it.path.isNotEmpty() }?.path?.substringBeforeLast('/') ?: return music
        // Where Audio Station writes the group playlists made in it. It may not list this folder, since no song is there.
        val made = NasItem("", "playlists", Document.MIME_TYPE_DIR, folder = true, path = "$path/playlists")
        val hidden = music.none { it.folder && it.name.equals(made.name, ignoreCase = true) } && playlistFiles(dsm, made.path).isNotEmpty()
        return music + (if (hidden) listOf(made) else emptyList()) + playlistFiles(dsm, path)
    }

    private suspend fun music(dsm: DsmClient, folder: String?) = buildList {
        do {
            val page = dsm.listFolder(folder, size.toUInt(), 1000u)
            page.folders.forEach { add(NasItem(it.id, it.name, Document.MIME_TYPE_DIR, folder = true, path = it.path)) }
            page.songs.forEach { add(fileOf(it)) }
        } while (page.folders.size + page.songs.size > 0 && size < page.total.toInt())
    }

    /** None if File Station says no: the music does not depend on it. It is then left alone for a while. */
    private suspend fun playlistFiles(dsm: DsmClient, folder: String): List<NasItem> {
        if (SystemClock.elapsedRealtime() < noFilesUntil) return emptyList()
        return try {
            dsm.listFiles(folder, PlaylistFiles.PATTERN).map { NasItem(it.path, it.name, PlaylistFiles.mimeOf(it.name), size = it.size?.toLong()) }
                .also { if (it.isNotEmpty()) AppLog.add("documents: ${it.size} playlist files") }
        } catch (e: DsmException) {
            // Not there: only this folder.
            if (e is DsmException.Api && e.code == 408L) return emptyList()
            AppLog.add("documents: no playlist files, File Station answers ${e::class.simpleName} ${e.message.orEmpty()}")
            if (e !is DsmException.Network && e !is DsmException.Api) noFilesUntil = SystemClock.elapsedRealtime() + KEEP_MS
            emptyList()
        }
    }

    /** Under the name of its file. */
    private fun fileOf(song: Song): NasItem {
        val file = song.path.substringAfterLast('/').ifEmpty { "${song.id}.mp3" }
        val tags = tags(song.title, song.artist, song.album, song.albumArtist, song.durationSeconds.toLong())
        return NasItem(song.id, file, mimeOf(file.substringAfterLast('.', "mp3")), size = song.fileSize?.toLong(), tags = tags)
    }

    private fun tags(title: String, artist: String, album: String, albumArtist: String, seconds: Long) = mapOf(
        "title" to title, "artist" to artist.ifEmpty { null }, "album" to album.ifEmpty { null },
        "album_artist" to albumArtist.ifEmpty { null }, "duration" to seconds * 1000,
    )

    private fun MatrixCursor.add(item: NasItem) {
        val row = newRow()
        row.add(Document.COLUMN_DOCUMENT_ID, item.id)
            .add(Document.COLUMN_DISPLAY_NAME, item.name.ifEmpty { context!!.getString(R.string.app_name) })
            .add(Document.COLUMN_MIME_TYPE, item.mime)
            .add(Document.COLUMN_SIZE, item.size)
            .add(Document.COLUMN_FLAGS, 0)
        item.tags.forEach { (column, value) -> row.add(column, value) }
    }

    private fun mimeOf(extension: String) = when (extension.lowercase()) {
        "mp3" -> "audio/mpeg"
        "m4a", "m4b", "mp4", "aac" -> "audio/mp4"
        "ogg", "oga", "opus" -> "audio/ogg"
        "wma" -> "audio/x-ms-wma"
        else -> "audio/${extension.lowercase()}"
    }

    private companion object {
        /** The ids of the folders begin with `/`. Another root, such as playlists, needs ids that do not: `playlists:/…`. */
        const val ROOT = "/"
        const val BLOCK_SIZE = 128 * 1024
        const val KEEP_MS = 10 * 60_000L

        val COLUMNS = arrayOf(
            Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS,
        )
    }
}
