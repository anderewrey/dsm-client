// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

import io.github.anderewrey.dsmclient.Album
import io.github.anderewrey.dsmclient.CoverOf
import io.github.anderewrey.dsmclient.DsmClient
import io.github.anderewrey.dsmclient.DsmException
import io.github.anderewrey.dsmclient.Route
import io.github.anderewrey.dsmclient.LogLevel
import io.github.anderewrey.dsmclient.Logger
import io.github.anderewrey.dsmclient.SecretStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

// The constants of FakeDsm (crates/mock-nas).
const val ACCOUNT = "user1"
const val PASSWORD = "p&ss=w+rd %é"
const val DEVICE = "test-phone"
const val OTP = "123456"

class MemoryStore : SecretStore {
    val values = ConcurrentHashMap<String, String>()
    override fun get(key: String): String? = values[key]
    override fun set(key: String, value: String) { values[key] = value }
    override fun remove(key: String) { values.remove(key) }
}

class BrokenStore : SecretStore {
    override fun get(key: String): String? = error("locked")
    override fun set(key: String, value: String): Unit = error("cannot store $value")
    override fun remove(key: String): Unit = error("locked")
}

class Lines : Logger {
    val all = CopyOnWriteArrayList<String>()
    val threads: MutableSet<String> = ConcurrentHashMap.newKeySet()
    override fun log(level: LogLevel, message: String) {
        all += message
        threads += Thread.currentThread().name
    }
}

inline fun <reified E : DsmException> expect(what: String, call: () -> Unit) {
    val error = runCatching(call).exceptionOrNull()
    check(error is E) { "$what: expected ${E::class.simpleName}, got $error" }
    println("ok  $what: ${E::class.simpleName}")
}

fun ok(what: String, condition: Boolean) {
    check(condition) { what }
    println("ok  $what")
}

fun main() = runBlocking {
    val url = System.getenv("MOCK_URL")
    val store = MemoryStore()
    val lines = Lines()

    expect<DsmException.InvalidUrl>("http is refused") { DsmClient("http://nas", null, null) }
    expect<DsmException.InvalidUrl>("neither an address nor an ID") { DsmClient("no id", null, null) }
    DsmClient("my-nas", null, null).use { ok("a QuickConnect ID waits for a call", it.route() == null) }
    DsmClient("nas.example.com:5001", null, null).use { ok("an address without https", it.route() == Route.DIRECT) }
    DsmClient(url, store, lines).use { dsm ->
        ok("discover", dsm.discover().audioStationApiCount == 27u)
        ok("nothing to resume", !dsm.resume())
        expect<DsmException.LoginRequired>("no session") { dsm.listAlbums(0u, 1u) }
        expect<DsmException.InvalidCredentials>("wrong password") { dsm.login(ACCOUNT, "no", DEVICE, null, true) }
        expect<DsmException.OtpRequired>("new device") { dsm.login(ACCOUNT, PASSWORD, DEVICE, null, true) }
        dsm.login(ACCOUNT, PASSWORD, DEVICE, OTP, true)
        val albums = dsm.listAlbums(0u, 3u)
        ok("route", dsm.route() == Route.DIRECT)
        dsm.networkChanged()
        ok("albums", albums.total == 720u && albums.albums.size == 3)
        val folder = dsm.listFolder("dir_514", 11u, 3u)
        ok("folders", dsm.listFolder(null, 0u, 3u).folders.size == 3 && folder.folders.size == 1)
        ok("a song of a folder", folder.songs.single().run { path.startsWith("/music/") && fileSize == 3107331uL })
        ok("every song", dsm.listAllSongs(0u, 3u).run { total == 7642u && songs.size == 3 })
        val playlist = dsm.listPlaylists(0u, 3u).playlists[1]
        ok("a playlist", dsm.listPlaylistSongs(playlist.id, 0u, 10u).run { total == 4u && songs[0] == songs[2] })
        ok("artists", dsm.listArtists(0u, 3u).run { total == 2u && artists.size == 2 })
        ok("albums of an artist", dsm.listArtistAlbums("Artist", 0u, 3u).albums.size == 3)
        ok("a cover", "getfoldercover&id=dir_485" in dsm.coverUrl(CoverOf.Folder("dir_485")))
        ok("a record", albums.albums[0] is Album && albums.albums[1].year == null)
    }
    DsmClient(url, store, lines).use { dsm ->
        ok("resume after a restart", dsm.resume())
        for (code in listOf(105, 119)) {
            val before = dsm.streamUrl("music_1")
            dsm.listSongs("end session $code", "", 0u, 1u)
            ok("session ended ($code) and renewed", dsm.listAlbums(0u, 1u).total == 720u)
            ok("new stream url", dsm.streamUrl("music_1") != before)
            ok("the log says so", "session renewed after code $code" in lines.all)
        }
        dsm.logout()
        ok("logout keeps the device token only", store.values.keys == setOf("device-token/$ACCOUNT"))
    }
    DsmClient(url, BrokenStore(), lines).use { it.login(ACCOUNT, PASSWORD, DEVICE, OTP, true) }
    ok("a store that throws does not prevent a login", true)

    DsmClient("$url/slow", null, lines).use { dsm ->
        var cancelled = false
        val job = launch(Dispatchers.Default) {
            try { dsm.discover() } catch (e: CancellationException) { cancelled = true; throw e }
        }
        delay(500)
        job.cancelAndJoin()
        ok("cancelled in Kotlin", cancelled)
        delay(200)
        ok("cancelled in Rust", "discover: dropped before completion" in lines.all)
    }
    ok("callbacks never run on the caller's thread", Thread.currentThread().name !in lines.threads)
    val log = lines.all.joinToString("\n")
    ok("no secret in the log", listOf(PASSWORD, OTP, "REDACTED-TOKEN", "SID-").none { it in log })
}
