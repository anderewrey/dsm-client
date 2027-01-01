// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.testplayer

import android.content.ContentProvider
import android.content.ContentValues
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.system.Os
import java.util.zip.CRC32

/**
 * What a test makes the player do. The names of the calls and of what they take and give are in `TestPlayer`, on the side of the
 * tests. What the storage answers with an exception comes back as "failed".
 */
class Orders : ContentProvider() {
    private val queue by lazy { Queue(context!!) }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle = try {
        when (method) {
            "list" -> list(Uri.parse(arg))
            "read" -> read(Uri.parse(arg), extras!!.getLongArray("places")!!)
            "tags" -> tags(Uri.parse(arg))
            "play" -> Bundle().also { queue.play(extras!!.getStringArray("songs")!!.map(Uri::parse), extras.getInt("from")) }
            "stop" -> Bundle().also { queue.stop() }
            "state" -> queue.state()
            "hear" -> Bundle().also { Ear.hear(arg!!.toLong()) }
            else -> throw IllegalArgumentException(method)
        }
    } catch (e: Exception) {
        Bundle().apply { putString("failed", "${e::class.simpleName}: ${e.message}") }
    }

    private fun list(folder: Uri): Bundle {
        val inside = DocumentsContract.buildChildDocumentsUriUsingTree(folder, DocumentsContract.getDocumentId(folder))
        val names = ArrayList<String>()
        val ids = ArrayList<String>()
        val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_LAST_MODIFIED)
        context!!.contentResolver.query(inside, columns, null, null, null)!!.use {
            while (it.moveToNext()) {
                ids += it.getString(0)
                names += it.getString(1)
            }
        }
        return Bundle().apply {
            putStringArrayList("ids", ids)
            putStringArrayList("names", names)
        }
    }

    /** Reads [places], each one an offset then a number of bytes, in one opening of the file, as fast as it can. */
    private fun read(song: Uri, places: LongArray): Bundle {
        val count = places.size / 2
        val bytes = IntArray(count)
        val sums = LongArray(count)
        val start = SystemClock.elapsedRealtime()
        context!!.contentResolver.openFileDescriptor(song, "r")!!.use { file ->
            for (n in 0 until count) {
                val data = ByteArray(places[2 * n + 1].toInt())
                while (bytes[n] < data.size) {
                    val got = Os.pread(file.fileDescriptor, data, bytes[n], data.size - bytes[n], places[2 * n] + bytes[n])
                    if (got <= 0) break
                    bytes[n] += got
                }
                sums[n] = CRC32().apply { update(data, 0, bytes[n]) }.value
            }
        }
        return Bundle().apply {
            putIntArray("bytes", bytes)
            putLongArray("sums", sums)
            putLong("ms", SystemClock.elapsedRealtime() - start)
        }
    }

    /** What Android's own reader of tags finds. */
    private fun tags(song: Uri): Bundle {
        val start = SystemClock.elapsedRealtime()
        val reader = MediaMetadataRetriever()
        try {
            context!!.contentResolver.openFileDescriptor(song, "r")!!.use { reader.setDataSource(it.fileDescriptor) }
            return Bundle().apply {
                putString("title", reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE))
                putString("artist", reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST))
                putLong("duration", reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLong() ?: 0)
                putInt("cover", reader.embeddedPicture?.size ?: 0)
                putLong("ms", SystemClock.elapsedRealtime() - start)
            }
        } finally {
            reader.release()
        }
    }

    override fun onCreate() = true
    override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, order: String?) = null
    override fun getType(uri: Uri) = null
    override fun insert(uri: Uri, values: ContentValues?) = null
    override fun delete(uri: Uri, selection: String?, args: Array<String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?) = 0
}
