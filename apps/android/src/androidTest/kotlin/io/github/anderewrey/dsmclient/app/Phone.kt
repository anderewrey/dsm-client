// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.app

import android.content.Intent
import android.graphics.Rect
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.DocumentsContract
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.runBlocking
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import java.util.zip.CRC32

val app get() = TestRunner.current.targetContext

/** Waits for [test], and fails with [state] when it does not come. */
fun until(what: String, seconds: Int = 20, state: () -> Any? = { "" }, test: () -> Boolean) {
    val end = SystemClock.elapsedRealtime() + seconds * 1000
    while (SystemClock.elapsedRealtime() < end) if (test()) return else Thread.sleep(100)
    fail("not in $seconds s: $what. ${state()}")
}

/** mock-nas, started with `music`. Its orders pass in airplane mode too: adb brings its port into the emulator. */
object Nas {
    /** A part of a song that the app asked for. */
    data class Asked(val song: String, val first: Long, val last: Long)

    val url: String get() = TestRunner.arguments.getString("nas")!!
    /** The same NAS at its two addresses, as the phone reaches the computer: the first one answers on Wi-Fi only (emulator/test.sh). */
    val home get() = url.replace("localhost", "10.0.2.2")
    val away get() = TestRunner.arguments.getString("away")!!.replace("localhost", "10.0.2.2")
    private val files = HashMap<Int, ByteArray>()

    private fun order(order: String) = SharedNas.http.newCall(Request.Builder().url("$url/control/$order").build()).execute().use { it.body!!.bytes() }

    fun works(delayMs: Int = 0) = run { order("set?failure=none&songs=all&covers=all&delay_ms=$delayMs&kb_s=0") }
    /** No image for any folder: those inside the songs stay. */
    fun losesItsCovers() = run { order("set?covers=none") }
    /** 7600 songs more, in `/Large`. */
    fun hasManySongs() = run { order("set?songs=many") }
    fun losesItsSongs() = run { order("set?songs=none") }

    /** Null for the one of [Phone.logsIn]. */
    fun password(new: String?) = run { order("password?is=${new.orEmpty()}") }
    fun goesDown() = run { order("set?failure=down") }
    fun endsSessions() = run { order("end_sessions") }

    /** The parts of songs asked for since the last time. */
    fun asked(): List<Asked> = org.json.JSONArray(String(order("streams"))).let { all ->
        List(all.length()) { all.getJSONArray(it).run { Asked(getString(0), getLong(1), getLong(2)) } }
    }

    fun file(song: Int) = files.getOrPut(song) { order("file?id=music_$song") }
}

/** The app itself, and the network of the phone. */
object Phone {
    private const val PLAYER = "io.github.anderewrey.dsmclient.testplayer"

    /** What the user gives to the player with Android's file picker. */
    val tree: Uri = DocumentsContract.buildTreeDocumentUri("${app.packageName}.nas", "/Songs")

    /**
     * A new login, with nothing kept and the settings of a new installation. With [twoAddresses], the NAS has a QuickConnect ID, and
     * its addresses are known from before: nobody is asked for them. [meanwhile] comes before the NAS is asked.
     */
    fun logsIn(twoAddresses: Boolean = false, meanwhile: () -> Unit = {}) {
        NasLibrary.forget(app)
        app.getSharedPreferences("sync", 0).edit().clear().commit()
        val nas = if (twoAddresses) "nas-of-the-tests" else Nas.url
        if (twoAddresses) KeystoreSecretStore(app, SharedNas.keyOf(nas)).set("quickconnect/addresses", "lan ${Nas.home}\ndirect ${Nas.away}")
        runBlocking {
            SharedNas.login(app, nas) {
                meanwhile()
                it.login("user1", "p&ss=w+rd %é", "test-phone", "123456", true)
            }
        }
        Login(app).keep(nas, "user1")
        // On disk now: the instrumentation may end before Android writes them, and another player be tried after it.
        for (kept in listOf("login", "dsm_client_secrets")) app.getSharedPreferences(kept, 0).edit().putLong("written", System.nanoTime()).commit()
        runBlocking { NasLibrary.update(app) }
        app.grantUriPermission(PLAYER, tree, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION)
    }

    fun item(song: Int): NasItem = NasLibrary.catalog(app)!!.files.first { it.key == "music_$song" }

    fun keepsWhole(song: Int) = NasLibrary.media(app)!!.hasWhole(item(song))

    fun wasScanned(song: Int) = NasLibrary.store(app)!!.wasScanned(item(song))

    fun answers(choice: NasLibrary.Unread) {
        NasLibrary.Sync(app).unread = choice
    }

    /** Keeps these songs whole, as Preload does. */
    fun preloads(vararg songs: Int) {
        PreloadJob.add(app, songs.map(::item))
        until("${songs.toList()} are whole", 60, { PreloadJob.status(app) }) { songs.all(::keepsWhole) }
    }

    /** What the button of Home does. */
    fun prepares() {
        NasLibrary.Sync(app).on = true
        SyncJob.start(app, shown = false)
        until("the songs are prepared", 60, { NasLibrary.state(app).text }) { NasLibrary.lastEnd == ScanSync.End.DONE }
    }

    /** As after a while without the app: only what is on disk is left. */
    fun forgetsMemory() = SharedNas.blocks.clear()

    fun shell(command: String): String {
        val (out, into) = TestRunner.current.uiAutomation.executeShellCommandRw("sh")
        ParcelFileDescriptor.AutoCloseOutputStream(into).use { it.write(command.toByteArray()) }
        return ParcelFileDescriptor.AutoCloseInputStream(out).use { String(it.readBytes()) }
    }

    /** From Wi-Fi to mobile data, or back, until the app is told. */
    fun wifi(on: Boolean) {
        val (before, wanted) = log().size to if (on) "network: Wi-Fi" else "network: mobile data"
        shell("svc wifi ${if (on) "enable" else "disable"}")
        until(wanted, 60, { log().drop(before) }) { log().drop(before).any { it.endsWith(wanted) } }
    }

    val onWifi get() = app.getSystemService(android.net.ConnectivityManager::class.java).run {
        getNetworkCapabilities(activeNetwork)?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true
    }

    /** What the app wrote in its log since the tests began. */
    fun log(): List<String> = app.filesDir.resolve("logs").listFiles().orEmpty().sorted().flatMap { it.readLines() }

    /** Airplane mode, long enough for the app to believe it. Turned off, the network is back. */
    fun airplaneMode(on: Boolean) {
        shell("cmd connectivity airplane-mode ${if (on) "enable" else "disable"}")
        val network = app.getSystemService(android.net.ConnectivityManager::class.java)
        if (!on) return until("a network", 60) { network.activeNetwork != null }
        // Android may take the network away a moment before it tells the app, which only then counts its 10 s.
        repeat(2) { until("no network", 30) { SharedNas.cutOff(app) }; Thread.sleep(1000) }
    }
}

/** What is on the screen, whatever the app, as a person sees and touches it. */
object Screen {
    private val automation get() = TestRunner.current.uiAutomation

    private fun nodes(node: AccessibilityNodeInfo? = automation.rootInActiveWindow): List<AccessibilityNodeInfo> =
        if (node == null) emptyList() else listOf(node) + (0 until node.childCount).flatMap { nodes(node.getChild(it)) }

    private val AccessibilityNodeInfo.labels get() = listOfNotNull(text, contentDescription).map(CharSequence::toString)

    fun texts() = nodes().filter { it.isVisibleToUser }.flatMap { it.labels }

    fun shows(text: String, seconds: Int = 30) = until("the screen shows $text", seconds, ::texts) { texts().any { text in it } }

    fun opens() {
        Phone.shell("am start -W --activity-clear-task -n ${app.packageName}/${MainActivity::class.java.name}")
    }

    fun taps(text: String, long: Boolean = false) = taps(Regex(Regex.escape(text)), long)

    /** Touches what has this label, further down or up if need be. */
    fun taps(label: Regex, long: Boolean = false) {
        var tries = 0
        var down = true
        var place: Rect? = null
        var before = emptyList<String>()
        until("$label to touch", 30, ::texts) {
            val node = nodes().find { it.isVisibleToUser && it.labels.any(label::matches) }
            // Twice at the same place: while the screen fills, it moves.
            val last = place
            place = node?.let { Rect().apply(it::getBoundsInScreen) }
            val still = place != null && place == last
            if (still) {
                val (x, y) = place!!.run { centerX() to centerY() }
                Phone.shell("input swipe $x $y $x $y ${if (long) 2000 else 50}")
            } else if (node == null && ++tries % 20 == 0) {
                val (width, height) = app.resources.displayMetrics.run { widthPixels to heightPixels }
                // Nothing new since the last time: that was the end of the list.
                if (texts() == before) down = !down
                before = texts()
                val (from, to) = (height * 2 / 3 to height / 3).let { if (down) it else it.second to it.first }
                Phone.shell("input swipe ${width / 2} $from ${width / 2} $to 300")
            }
            still
        }
        Thread.sleep(1000)
    }

    fun types(text: String) = Phone.shell("input text ${text.replace(" ", "%s")}")
}

/** The other app, that reads the music as real players do: `testplayer`. */
object TestPlayer {
    class Tags(val title: String?, val artist: String?, val seconds: Int, val cover: Int, val ms: Long)
    class State(val told: List<String>, val song: Int, val position: Int, val plays: Boolean) {
        override fun toString() = "$told, song $song at $position ms${if (plays) "" else ", silent"}"
    }

    // Held for as long as the tests run: Android would freeze an app that nobody uses.
    private val orders by lazy { app.contentResolver.acquireContentProviderClient("io.github.anderewrey.dsmclient.testplayer")!! }

    private fun order(method: String, of: String? = null, extras: Bundle? = null): Bundle = orders.call(method, of, extras)!!

    private fun Bundle.orFail() = apply { assertNull(getString("failed")) }

    private fun uri(song: Int): String {
        val folder = if (song > 10) "/Songs/Long" else "/Songs"
        return DocumentsContract.buildDocumentUriUsingTree(Phone.tree, "$folder/Song %02d.mp3".format(song)).toString()
    }

    fun list(folder: String): List<String> =
        order("list", DocumentsContract.buildDocumentUriUsingTree(Phone.tree, folder).toString()).orFail().getStringArrayList("names")!!

    /** Reads these places in one opening, each from an offset, so many bytes, and checks each byte. */
    fun reads(song: Int, vararg places: Pair<Long, Int>) {
        val asked = places.flatMap { listOf(it.first, it.second.toLong()) }.toLongArray()
        val got = order("read", uri(song), Bundle().apply { putLongArray("places", asked) }).orFail()
        val file = Nas.file(song)
        places.forEachIndexed { n, (from, count) ->
            val right = minOf(count.toLong(), file.size - from).toInt()
            assertEquals("bytes at $from of song $song", right, got.getIntArray("bytes")!![n])
            assertEquals("sum at $from of song $song", CRC32().apply { update(file, from.toInt(), right) }.value, got.getLongArray("sums")!![n])
        }
    }

    /** Why the song cannot be opened or read, or null. */
    fun failure(song: Int): String? = order("read", uri(song), Bundle().apply { putLongArray("places", longArrayOf(0, 1000)) }).getString("failed")

    /** The size of the image that a player finds in this folder, by its name, or null. */
    fun cover(folder: String): Int? = order(
        "read", DocumentsContract.buildDocumentUriUsingTree(Phone.tree, "$folder/folder.jpg").toString(),
        Bundle().apply { putLongArray("places", longArrayOf(0, 5_000_000)) },
    ).run { if (getString("failed") != null) null else getIntArray("bytes")!![0] }

    fun tags(song: Int) = order("tags", uri(song)).orFail().run {
        Tags(getString("title"), getString("artist"), ((getLong("duration") + 500) / 1000).toInt(), getInt("cover"), getLong("ms"))
    }

    fun plays(vararg songs: Int, fromSecond: Int = 0) {
        order("play", null, Bundle().apply {
            putStringArray("songs", songs.map(::uri).toTypedArray())
            putInt("from", fromSecond * 1000)
        }).orFail()
    }

    fun state() = order("state").orFail().run { State(getStringArrayList("told")!!, getInt("song"), getInt("position"), getBoolean("plays")) }

    fun until(what: String, seconds: Int = 20, test: (State) -> Boolean) = until(what, seconds, ::state) { test(state()) }

    fun stops() = run { order("stop").orFail() }
}
