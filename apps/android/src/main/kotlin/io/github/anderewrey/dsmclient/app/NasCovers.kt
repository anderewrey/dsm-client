// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.app

import android.annotation.SuppressLint
import android.content.Context
import android.provider.DocumentsContract.Document
import io.github.anderewrey.dsmclient.CoverOf
import io.github.anderewrey.dsmclient.DsmClient
import kotlinx.coroutines.runBlocking
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/** The cover of each folder, for the players and for the screen: the one that the user chose, else the one of Audio Station. */
@SuppressLint("StaticFieldLeak") // The application itself.
object NasCovers {
    @Volatile private lateinit var app: Context
    private val covers = FolderCovers(
        { NasLibrary.covers(app) }, AppLog::add, chosen = { NasLibrary.chosen(app)?.of(it) },
    ) { id -> nas { SharedNas.cover(it, CoverOf.Folder(id)) } }
    private val folderIds = ConcurrentHashMap<String, String>()
    @Volatile private var of = -1

    /** What looks on the web. Another one in the tests. */
    @Volatile var web: WebCovers? = null

    fun web(context: Context): WebCovers = web ?: synchronized(this) {
        web ?: WebCovers(
            SharedNas.http,
            "DsmAudio/${context.packageManager.getPackageInfo(context.packageName, 0).versionName} ( https://github.com/anderewrey/dsm-client )",
            log = { AppLog.add("web: $it") },
        ).also { web = it }
    }

    /** Null if there is none. [folder] is its path for the players: `/Artist/Album`. Waits for the NAS the first time. */
    fun of(context: Context, folder: String): FolderCovers.Cover? {
        app = context.applicationContext
        // Another login, or a new list of songs.
        if (of != NasLibrary.version) {
            of = NasLibrary.version
            covers.forget()
            folderIds.clear()
        }
        return covers.of(folder) { folderId(folder) }
    }

    /** Neither the folder nor its first song has a cover: a player has nothing to show. Or only one that waits for the user. */
    fun isBare(context: Context, catalog: Catalog, folder: String): Boolean {
        NasLibrary.chosen(context)?.run { if (of(folder) != null) return !isApproved(folder) }
        if (of(context, folder) != null) return false
        val song = catalog.songsIn(folder).firstOrNull() ?: return false
        return nas { SharedNas.cover(it, CoverOf.Song(song.key)) }.mime == null
    }

    /** The list on the phone has no ids for the folders: found from the top. */
    private fun folderId(path: String): String? {
        folderIds[path]?.let { return it }
        val parent = path.substringBeforeLast('/')
        val above = if (parent.isEmpty()) null else folderId(parent) ?: return null
        nas { list(it, above) }.filter { it.folder }.forEach { folderIds["$parent/${it.name}"] = it.key }
        return folderIds[path]
    }

    /** The music of the NAS as it is in its folders: [folder] null for the top. */
    suspend fun list(dsm: DsmClient, folder: String?) = buildList {
        do {
            val page = dsm.listFolder(folder, size.toUInt(), 1000u)
            page.folders.forEach { add(NasItem(it.id, it.name, Document.MIME_TYPE_DIR, folder = true)) }
            page.songs.forEach { add(fileOf(it)) }
        } while (page.folders.size + page.songs.size > 0 && size < page.total.toInt())
    }

    private fun <T> nas(work: suspend (DsmClient) -> T): T = try {
        runBlocking { SharedNas.call(app, work) }
    } catch (e: IOException) {
        throw e
    } catch (e: Exception) {
        AppLog.add("covers: ${e::class.simpleName} ${e.message.orEmpty()}")
        throw IOException(e::class.simpleName)
    }
}
