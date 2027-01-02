// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.app

import io.github.anderewrey.dsmclient.CoverOf
import io.github.anderewrey.dsmclient.DsmClient
import io.github.anderewrey.dsmclient.DsmException
import io.github.anderewrey.dsmclient.Folder
import io.github.anderewrey.dsmclient.FolderPage
import io.github.anderewrey.dsmclient.NoHandle
import io.github.anderewrey.dsmclient.Playlist
import io.github.anderewrey.dsmclient.PlaylistPage
import io.github.anderewrey.dsmclient.Route
import io.github.anderewrey.dsmclient.Song
import io.github.anderewrey.dsmclient.SongPage
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.random.Random

/**
 * A NAS in the test itself: the bytes come over HTTP, and [client] takes the place of dsm-client, whose own calls are tested in Rust
 * against `mock-nas`. The native library is not needed.
 */
class FakeNas(val files: List<File>, private val covers: Map<String, ByteArray> = emptyMap()) : AutoCloseable {
    /** A song of the NAS. [folder] is its path under the top of the library. The sound is noise. */
    class File(val id: String, val folder: String, val name: String, size: Int, tag: Int) {
        val bytes = Random(id.hashCode()).nextBytes(size).also {
            "ID3".toByteArray().copyInto(it)
            for (i in 0..3) it[6 + i] = ((tag - 10) shr (7 * (3 - i)) and 0x7f).toByte()
        }

        /** What the players know it by. */
        val document = "/$folder/$name"
        val song = Song(id, "Title of $id", "Artist", "Album", "", null, null, 200u, "mp3", "/music$document", size.toULong())
    }

    /** A block asked for: the song, and the place of the first byte. */
    data class Asked(val song: String, val first: Long)

    val asked = CopyOnWriteArrayList<Asked>()
    val coversAsked = CopyOnWriteArrayList<String>()

    /** No request gets an answer. */
    @Volatile var down = false

    /** A request for a cover gets no answer. */
    @Volatile var coversFail = false

    /** What a request for a cover gets instead, if not 0. */
    @Volatile var coversStatus = 0

    /** The NAS wants a new login. */
    @Volatile var refuses = false

    /** The songs of a playlist do not come. */
    @Volatile var playlistFails = false
    @Volatile var playlistsAsked = 0

    /** What the NAS lists: fewer while it indexes. */
    @Volatile var listed = files

    /** Called after each page of the songs. */
    @Volatile var pageTold: () -> Unit = {}

    /** Another one means that DSM ended the session of before. */
    @Volatile var session = "1"

    private val server = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (down) return MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START)
                val url = request.requestUrl!!
                // DSM answers an ended session like this, not with an HTTP error.
                if (url.queryParameter("_sid") != session) return MockResponse().setBody("""{"error":{"code":105},"success":false}""")
                val (kind, id) = url.pathSegments
                if (kind == "cover") {
                    coversAsked += id
                    if (coversFail) return MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
                    if (coversStatus != 0) return MockResponse().setResponseCode(coversStatus).setBody("<html>")
                    val cover = covers[id] ?: return MockResponse().setResponseCode(404).setBody("<html>")
                    return MockResponse().setHeader("Content-Type", "image/jpeg").setBody(Buffer().write(cover))
                }
                val bytes = files.first { it.id == id }.bytes
                val (first, last) = request.getHeader("Range")!!.removePrefix("bytes=").split('-').map { it.toInt() }
                val end = minOf(last, bytes.size - 1)
                asked += Asked(id, first.toLong())
                return MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes $first-$end/${bytes.size}")
                    .setBody(Buffer().write(bytes, first, end - first + 1))
            }
        }
    }

    /** The folders by id, the one of the path `Rock/Album` being `dir_Rock/Album`. */
    private val folders = files.flatMap { file -> file.folder.split('/').runningReduce { path, name -> "$path/$name" } }.distinct()

    val client: DsmClient = object : DsmClient(NoHandle) {
        @Volatile private var sid = session

        override fun streamUrl(songId: String) = server.url("/song/$songId?_sid=$sid").toString()
        override fun coverUrl(of: CoverOf) =
            server.url("/cover").newBuilder().addPathSegment(if (of is CoverOf.Folder) of.id else (of as CoverOf.Song).id).addQueryParameter("_sid", sid).build().toString()

        override suspend fun login(account: String, password: String, deviceName: String, otpCode: String?, remember: Boolean) = answer { }
        override suspend fun logout() = Unit
        override suspend fun checkSession() = answer { sid = session }
        override fun networkChanged() = Unit
        override fun route() = Route.DIRECT

        override suspend fun listFolder(folderId: String?, offset: UInt, limit: UInt) = answer {
            val path = folderId?.removePrefix("dir_").orEmpty()
            val inside = folders.filter { it.substringBeforeLast('/', "") == path }.map { Folder("dir_$it", it.substringAfterLast('/'), "/music/$it") }
            val songs = files.filter { it.folder == path }.map { it.song }
            val total = inside.size + songs.size
            val page = (inside + songs).drop(offset.toInt()).take(limit.toInt())
            FolderPage(total.toUInt(), offset, page.filterIsInstance<Folder>(), page.filterIsInstance<Song>())
        }

        override suspend fun listAllSongs(offset: UInt, limit: UInt) = answer {
            SongPage(listed.size.toUInt(), offset, listed.map { it.song }.drop(offset.toInt()).take(limit.toInt())).also { pageTold() }
        }

        override suspend fun listPlaylists(offset: UInt, limit: UInt) = answer { PlaylistPage(1u, offset, listOf(Playlist("all", "All of them"))) }

        override suspend fun listPlaylistSongs(playlistId: String, offset: UInt, limit: UInt) = answer {
            playlistsAsked++
            if (playlistFails) throw DsmException.Network("no answer")
            SongPage(files.size.toUInt(), offset, files.map { it.song }.drop(offset.toInt()))
        }

        private fun <T> answer(work: () -> T): T = when {
            down -> throw DsmException.Network("down")
            refuses -> throw DsmException.LoginRequired()
            else -> work()
        }
    }

    override fun close() = server.shutdown()
}
