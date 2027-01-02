// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.app

import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import kotlin.concurrent.thread

/** What Audio Station answers when asked for a cover: 404 if there is none. */
class CoverReply(val status: Int, val type: String, val bytes: ByteArray) {
    /** From the bytes: DSM may label an error as it likes. */
    val mime = when {
        status != 200 || bytes.size < 4 -> null
        bytes[0] == 0xff.toByte() && bytes[1] == 0xd8.toByte() -> "image/jpeg"
        bytes[0] == 0x89.toByte() && bytes[1] == 'P'.code.toByte() -> "image/png"
        else -> null
    }

    override fun toString() = "$status ${type.substringBefore(';')} ${bytes.size} bytes"
}

/**
 * Asks for a cover at [url]. An ended session answers HTTP 200 with an error in place of the image: [check] is then called, and
 * the cover asked for again if that changed the URL. The same error for a missing permission changes nothing.
 */
suspend fun fetchCover(http: OkHttpClient, url: () -> String, check: suspend () -> Unit): CoverReply {
    var used = ""
    val first = finding({ check() }) {
        used = url()
        fetchCover(http, used)
    }
    if (first.mime != null || first.status != 200) return first
    check()
    val now = url()
    return if (now == used) first else fetchCover(http, now)
}

private fun fetchCover(http: OkHttpClient, url: String): CoverReply =
    http.newCall(Request.Builder().url(url).build()).execute().use {
        // Not known, which is not the same as none.
        if (it.code != 200 && it.code != 404) throw IOException("HTTP ${it.code}")
        CoverReply(it.code, it.header("Content-Type").orEmpty(), it.body!!.bytes())
    }

/**
 * The image of a folder, which Audio Station does not list, asked for as the folder's cover. Kept in [dir]. A player
 * asks for `folder.jpg` by name, so nothing is asked of the NAS before that.
 *
 * What is known of a folder, cover or not, is the answer at once, whatever its age: a player asks before it plays, with or
 * without a network. When it is old, the NAS is asked [later], for the next time.
 *
 * For a folder without an image file, Audio Station may answer with the cover inside one of its songs. Taken as it is:
 * nothing in the answer tells.
 */
class FolderCovers(
    private val dir: () -> File?,
    private val log: (String) -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
    private val later: (() -> Unit) -> Unit = { work -> thread(name = "nas-cover", isDaemon = true) { work() } },
    /** The one that the user chose for a folder. It goes before the one of the NAS, which is then not asked. */
    private val chosen: (folder: String) -> File? = { null },
    /** The answer for the folder with this id. */
    private val ask: (id: String) -> CoverReply,
) {
    class Cover(val file: File, val mime: String)

    private class Look(val task: FutureTask<Cover?>, val at: Long)

    private val found = ConcurrentHashMap<String, Look>()

    /** When the NAS failed to answer: not asked again at once, a player would wait each time. */
    @Volatile private var failedAt: Long? = null

    fun forget() = found.clear()

    /** Null if there is none. [folder] is its path, [folderId] its id for Audio Station. */
    fun of(folder: String, folderId: () -> String?): Cover? {
        chosen(folder)?.let { return Cover(it, "image/jpeg") }
        // The image may be added or replaced on the NAS.
        found[folder]?.let { if (now() - it.at > KEEP_MS) found.remove(folder, it) }
        val mine = Look(FutureTask { look(folder, folderId) }, now())
        val task = found.putIfAbsent(folder, mine) ?: mine.also { it.task.run() }
        return try {
            task.task.get()
        } catch (e: ExecutionException) {
            found.remove(folder, task) // Maybe the network: asked again next time.
            throw e.cause as? IOException ?: IOException(e.cause?.let { it::class.simpleName })
        }
    }

    private fun look(folder: String, folderId: () -> String?): Cover? {
        val home = dir() ?: return null
        val name = ScanStore.hash(folder)
        val none = File(home, "$name.$NONE")
        val cover = KINDS.firstNotNullOfOrNull { (mime, extension) -> File(home, "$name.$extension").takeIf { it.length() > 0 }?.let { Cover(it, mime) } }
        val age = now() - (cover?.file ?: none).lastModified()
        if (cover == null && !none.exists()) return ask(home, name, folderId)
        if (age !in 0..if (cover == null) KEEP_MS else KEEP_FILE_MS) {
            later {
                try {
                    val new = ask(home, name, folderId)
                    if (new?.file != cover?.file) found.remove(folder)
                } catch (e: Exception) {
                    log("covers: folder #$name not asked again: ${e::class.simpleName}")
                }
            }
        }
        return cover
    }

    private fun ask(home: File, name: String, folderId: () -> String?): Cover? {
        failedAt?.let { if (now() - it in 0..RETRY_MS) throw IOException("the NAS did not answer") }
        val answer = try {
            folderId()?.let(ask)
        } catch (e: IOException) {
            failedAt = now()
            throw e
        }
        failedAt = null
        // No cover: 404, with a page.
        log("covers: folder #$name: ${answer ?: "no id"}")
        // Not listed, maybe while the NAS indexes: what is here stays.
        if (answer == null) return null
        // Nothing leaves before what replaces it is on disk.
        home.mkdirs()
        val none = File(home, "$name.$NONE")
        val mime = answer.mime
        if (mime == null) {
            none.writeText("")
            none.setLastModified(now())
            for (extension in KINDS.values) File(home, "$name.$extension").delete()
            return null
        }
        val new = File(home, "$name.new")
        new.writeBytes(answer.bytes)
        val file = File(home, "$name.${KINDS.getValue(mime)}")
        for (extension in KINDS.values - file.extension) File(home, "$name.$extension").delete()
        if (!new.renameTo(file)) throw FileNotFoundException("not saved")
        none.delete()
        file.setLastModified(now())
        return Cover(file, mime)
    }

    companion object {
        /** What a player asks for. */
        const val NAME = "folder.jpg"

        private val KINDS = mapOf("image/jpeg" to "jpg", "image/png" to "png")
        /** Marks a folder without a cover. */
        private const val NONE = "none"
        private const val RETRY_MS = 30_000L
        private const val KEEP_MS = 5 * 60_000L
        private const val KEEP_FILE_MS = 24 * 3_600_000L
    }
}
