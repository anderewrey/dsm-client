// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.app

import android.app.Application
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ListView
import android.widget.TextView
import io.github.anderewrey.dsmclient.app.NasLibrary.coverFor
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowLooper
import java.nio.file.StandardWatchEventKinds
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** The covers that the user chooses: the screens, and what a player gets. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w400dp-h1600dp", application = Application::class, shadows = [ProxyFiles::class], instrumentedPackages = ["io.github.anderewrey.dsmclient.app"])
@GraphicsMode(GraphicsMode.Mode.NATIVE) // Real images.
class ChosenCoversTest {
    private val image = FakeWeb.image(Color.GRAY, 60)

    /** Bare has nothing, Inside a cover in its song, Shown one of its own. */
    private val nas = FakeNas(
        listOf("Bare", "Inside", "Other", "Shown").mapIndexed { n, folder -> FakeNas.File("music_$n", "Rock/$folder", "$n.mp3", 1000, 100) },
        covers = mapOf("music_1" to image, "dir_Rock/Shown" to image),
    )
    private val right = Found("right", "Album", "Artist", "1999")
    private val wrong = Found("wrong", "Album Live", "Artist", "")
    private val web = FakeWeb(mapOf("right" to Color.BLUE, "wrong" to Color.RED)) { listOf(wrong, right) }

    @get:Rule val phone = PhoneRule { nas }
    private var screen: ActivityController<MainActivity>? = null

    private fun open(): MainActivity {
        NasCovers.web = web.covers
        val opened = Robolectric.buildActivity(MainActivity::class.java).setup().also { screen = it }.get()
        until("connected") { "Connected" in opened.findViewById<TextView>(R.id.status).text }
        opened.findViewById<Button>(R.id.tab_explore).performClick()
        return opened
    }

    @After fun close() {
        NasCovers.web = null
        screen?.pause()?.stop()?.destroy()
        phone.app.noBackupFilesDir.deleteRecursively()
    }

    private fun until(what: String, test: () -> Boolean) {
        repeat(1000) {
            ShadowLooper.idleMainLooper()
            if (test()) return
            Thread.sleep(10)
        }
        assertTrue("in time: $what. ${texts(root())}", test())
    }

    private fun root(): View = ShadowDialog.getLatestDialog()?.takeIf { it.isShowing }?.window?.decorView ?: screen!!.get().window.decorView
    private fun all(view: View): List<View> = listOf(view) + if (view is ViewGroup) (0 until view.childCount).flatMap { all(view.getChildAt(it)) } else emptyList()
    private fun texts(view: View) = all(view).filter { it.isShown }.mapNotNull { (it as? TextView)?.text?.toString() ?: it.contentDescription?.toString() }.filter { it.isNotEmpty() }
    private fun find(label: String) = all(root()).find { it.isShown && ((it as? TextView)?.text?.toString() == label || it.contentDescription?.toString() == label) }
    private fun shows(label: String) = until("\"$label\"") { find(label) != null }

    /** Touches what has this label, or the row of a list around it. */
    private fun taps(label: String) {
        shows(label)
        var view = find(label)!!
        while (true) {
            if (view.isClickable) return run { view.performClick(); ShadowLooper.idleMainLooper() }
            val parent = view.parent as View
            if (parent is ListView) return run { parent.performItemClick(view, parent.getPositionForView(view), 0); ShadowLooper.idleMainLooper() }
            view = parent
        }
    }

    private fun offered(folder: String): Int? = NasCovers.of(phone.app, "/Rock/$folder")?.let { BitmapFactory.decodeFile(it.file.path)?.getPixel(5, 5) }
    private fun isNear(color: Int, got: Int?) = got != null && listOf(Color::red, Color::green, Color::blue).all { Math.abs(it(color) - it(got)) < 12 }
    private fun text(id: Int, vararg with: Any) = phone.app.getString(id, *with)

    @Test fun `the one chosen goes before the NAS, and stays after the cache, a restart and a logout`() {
        val jpeg = Pictures.jpeg(FakeWeb.image(Color.GREEN, 1500))
        assertEquals(1200, BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size).width)
        assertNull(NasCovers.of(phone.app, "/Rock/Bare"))
        NasLibrary.chosen(phone.app)!!.keep("/Rock/Bare", jpeg)
        NasLibrary.chosen(phone.app)!!.keep("/Rock/Shown", jpeg)
        nas.coversAsked.clear()
        for (folder in listOf("Bare", "Shown")) assertArrayEquals(jpeg, NasCovers.of(phone.app, "/Rock/$folder")!!.file.readBytes())
        phone.documents.queryDocument("/Rock/Bare/folder.jpg", null).use {
            assertTrue(it.moveToFirst())
            assertEquals(jpeg.size, it.getInt(it.getColumnIndexOrThrow("_size")))
        }
        assertTrue(nas.coversAsked.isEmpty())
        NasLibrary.cache(phone.app)!!.media.clear()
        phone.restart()
        assertTrue(isNear(Color.GREEN, offered("Bare")))
        NasLibrary.forget(phone.app)
        assertNotNull(NasLibrary.chosen(phone.app)!!.of("/Rock/Bare"))
        Login(phone.app).keep("https://another.example", "user")
        NasLibrary.forget(phone.app)
        assertNull(NasLibrary.chosen(phone.app)!!.of("/Rock/Bare"))
    }

    @Test fun `a cover removed is marked so before it leaves, in case Android stops the app there`() {
        val covers = NasLibrary.chosen(phone.app)!!
        covers.keep("/Rock/Bare", image)
        val dir = covers.of("/Rock/Bare")!!.parentFile!!.toPath()
        dir.fileSystem.newWatchService().use { watch ->
            dir.register(watch, StandardWatchEventKinds.ENTRY_CREATE, StandardWatchEventKinds.ENTRY_DELETE)
            covers.remove("/Rock/Bare")
            val seen = mutableListOf<String>()
            while (seen.size < 2) seen += watch.poll(5, TimeUnit.SECONDS)!!.run { pollEvents().map { "${it.context()}".substringAfter('.') }.also { reset() } }
            assertEquals(listOf("removed", "jpg"), seen)
        }
        assertFalse(covers.wants("/Rock/Bare"))
    }

    @Test fun `from a folder, the user chooses an image, then removes it`() {
        open()
        taps(text(R.string.report_folders))
        taps("Rock")
        taps(text(R.string.more, "Shown"))
        until("its own cover") { texts(root()).any { it.startsWith("Preload") } }
        assertNull("it has one", find(text(R.string.cover_find)))
        ShadowDialog.getLatestDialog().dismiss()
        until("no cover known") { "dir_Rock/Bare" in nas.coversAsked }
        Thread.sleep(200)
        taps(text(R.string.more, "Bare"))
        assertTrue("nothing leaves before the user asks", web.asked.isEmpty())
        taps(text(R.string.cover_find))
        shows("Album, Artist, 1999")
        assertEquals(listOf("Album", "Artist"), all(root()).filterIsInstance<EditText>().filter { it.isShown }.map { it.text.toString() })
        assertFalse(find(text(R.string.cover_use))!!.isEnabled)
        taps("Album, Artist, 1999")
        taps(text(R.string.cover_use))
        until("back in the list") { find(text(R.string.more, "Bare")) != null }
        assertTrue(isNear(Color.BLUE, offered("Bare")))
        assertTrue(web.asked.last().url.toString().endsWith("/release-group/right/front-1200"))

        taps(text(R.string.more, "Bare"))
        shows(text(R.string.cover_change))
        taps(text(R.string.cover_remove))
        assertNull(NasCovers.of(phone.app, "/Rock/Bare"))
    }

    @Test fun `the list has the folders with nothing to show, and ticks what is sure`() {
        open()
        taps(text(R.string.bare))
        until("both are found") { texts(root()).count { it == "Album, Artist, 1999" } == 2 }
        until("the whole count") { texts(root()).any { it.startsWith("2 folders") } }
        assertEquals(listOf("Bare", "Other"), texts(root()).filter { it in listOf("Bare", "Inside", "Other", "Shown") })
        val box = find(text(R.string.bare_take, "Other")) as CheckBox
        assertTrue(box.isChecked)
        box.performClick()
        taps("Use 1 cover")
        until("one left") { find("Bare") == null && find("Other") != null }
        assertTrue(isNear(Color.BLUE, offered("Bare")))
        assertNull(offered("Other"))

        // Another image for the one left, from its own page.
        taps("Other")
        taps("Album Live, Artist")
        taps(text(R.string.cover_use))
        until("none left") { find(text(R.string.bare)) != null && find("Other") == null }
        assertTrue(isNear(Color.RED, offered("Other")))
    }

    @Test fun `what was found and ticked is there again at once, after the list is left and the app restarted`() {
        var main = open()
        taps(text(R.string.bare))
        until("the whole count") { texts(root()).any { it.startsWith("2 folders. ") } }
        find(text(R.string.bare_take, "Other"))!!.performClick()
        val asked = web.asked.size
        fun again() {
            taps(text(R.string.bare))
            shows("Bare")
            until("all of it") { texts(root()).count { it == "Album, Artist, 1999" } == 2 && texts(root()).any { it.startsWith("2 folders. ") } }
            assertEquals(listOf(true, false), listOf("Bare", "Other").map { (find(text(R.string.bare_take, it)) as CheckBox).isChecked })
            assertEquals(asked, web.asked.size)
        }
        (main.findViewById<ViewGroup>(R.id.explore).getChildAt(0) as ExploreView).back()
        again()
        screen!!.pause().stop().destroy()
        nas.coversAsked.clear()
        phone.restart()
        main = open()
        again()
        assertTrue("nothing asked of the NAS either", nas.coversAsked.isEmpty())
    }

    @Test fun `what was found before is told, waits in the list, and is used as soon as a player asks`() {
        NasCovers.web = web.covers
        NasLibrary.bare(phone.app)!!.let { runBlocking { it.seek("/Rock/Bare", Sought("Album", "Artist"), { true }) { web.covers.propose(it) } } }
        until("it is found") { NasLibrary.bare(phone.app)!!.all.singleOrNull()?.state == BareFolders.State.FOUND }
        open()
        shows(phone.app.resources.getQuantityString(R.plurals.bare_found, 1, 1))
        taps(text(R.string.bare))
        until("both") { texts(root()).count { it == "Album, Artist, 1999" } == 2 }
        assertEquals(2, web.queries.size)

        // Musicolet asks before the song plays, and not again for that song. Not in place of another one.
        val mine = Pictures.jpeg(FakeWeb.image(Color.GREEN, 300))
        NasLibrary.chosen(phone.app)!!.keep("/Rock/Other", mine)
        val asked = web.asked.size
        fun given() = phone.documents.openDocument("/Rock/Bare/folder.jpg", "r", null).use { BitmapFactory.decodeFileDescriptor(it.fileDescriptor) }
        val small = given().width
        assertTrue("the small one, at once", isNear(Color.BLUE, offered("Bare")))
        assertEquals("nothing asked of the web", asked, web.asked.size)
        assertEquals("not approved", 2, NasLibrary.bare(phone.app)!!.all.size)
        for (folder in listOf("/Rock/Bare", "/Rock/Other")) NasLibrary.seekCover(phone.app, folder)
        until("the large one, once it plays") { given().width > small }
        NasLibrary.seekCover(phone.app, "/Rock/Bare")
        Thread.sleep(200)
        assertEquals("once", asked + 1, web.asked.size)
        NasLibrary.chosen(phone.app)!!.remove("/Rock/Bare")
        assertNull("removed for good", offered("Bare"))
        assertTrue(isNear(Color.GREEN, offered("Other")))
        assertFalse(NasLibrary.chosen(phone.app)!!.keepFound("/Rock/Other", ByteArray(5), right))
        assertEquals(2, web.queries.size)
    }

    @Test fun `one used while the music played stays in the list until the user says yes`() {
        NasCovers.web = web.covers
        for (folder in listOf("/Rock/Bare", "/Rock/Other")) NasLibrary.seekCover(phone.app, folder)
        until("they are used") { offered("Bare") != null && offered("Other") != null }
        val asked = web.asked.size
        open()
        taps(text(R.string.bare))
        val inUse = text(R.string.bare_in_use, "Album, Artist, 1999")
        until("both are there") { texts(root()).count { it == inUse } == 2 && texts(root()).any { it.startsWith("2 folders. ") } }
        find(text(R.string.bare_take, "Other"))!!.performClick()
        taps("Use 1 cover")
        until("one left") { find("Bare") == null && find("Other") != null }
        assertEquals("nothing more to download", asked, web.asked.size)
        assertNotNull(offered("Bare"))
        assertNotNull("used all the same", offered("Other"))

        // A new day, a restart: still there.
        NasLibrary.bare(phone.app)!!.remove(listOf("/Rock/Other"))
        phone.restart()
        until("looked for again") {
            NasLibrary.lookForBare(phone.app) // Nothing if the look before the restart still runs.
            NasLibrary.bare(phone.app)!!.all.map { it.folder } == listOf("/Rock/Other")
        }
        NasLibrary.chosen(phone.app)!!.remove("/Rock/Other")
        assertNull(offered("Other"))
        assertFalse(NasLibrary.chosen(phone.app)!!.wants("/Rock/Other"))
    }

    private fun width(folder: String) = NasCovers.of(phone.app, "/Rock/$folder")?.let { BitmapFactory.decodeFile(it.file.path)?.width }

    @Test fun `covers are saved at once, and their large images come after, without the screen`() {
        open()
        taps(text(R.string.bare))
        until("the whole count") { texts(root()).any { it.startsWith("2 folders. ") } }
        // The author's phone took 4.5 s for each, one after the other: 8 minutes for 101.
        val large = CountDownLatch(1)
        web.large = large
        try {
            taps("Use 2 covers")
            until("saved, though no large image came") { find("Bare") == null && find("Other") == null }
            val covers = NasLibrary.chosen(phone.app)!!
            for (folder in listOf("Bare", "Other")) {
                assertTrue(covers.isApproved("/Rock/$folder"))
                assertEquals(250, width(folder))
            }
            screen!!.pause().stop().destroy()
            screen = null
        } finally {
            large.countDown()
        }
        until("the large ones") { width("Bare") == 1200 && width("Other") == 1200 }
    }

    @Test fun `a large image that did not come is asked for again after a restart, and never takes the place of another choice`() {
        NasCovers.web = web.covers
        val small = Pictures.jpeg(FakeWeb.image(Color.BLUE, 250))
        for (folder in listOf("/Rock/Bare", "/Rock/Other")) NasLibrary.chosen(phone.app)!!.keepSmall(folder, small, right)
        web.statuses += listOf(500, 500)
        NasLibrary.enlargeCovers(phone.app)
        until("both failed") { web.asked.size == 2 }
        phone.restart()
        val covers = NasLibrary.chosen(phone.app)!!
        assertEquals(2, covers.small().size)
        assertEquals(250, width("Bare"))

        covers.keep("/Rock/Other", Pictures.jpeg(FakeWeb.image(Color.GREEN, 300)))
        covers.enlarge(ScanStore.hash("/Rock/Other"), right.id, small)
        assertTrue(isNear(Color.GREEN, offered("Other")))
        val at = covers.approvedAt("/Rock/Bare")
        until("the large one") { NasLibrary.enlargeCovers(phone.app); width("Bare") == 1200 }
        assertEquals("the same choice", at, covers.approvedAt("/Rock/Bare"))
        until("nothing left") { covers.small().isEmpty() }
        assertEquals(300, width("Other"))
    }

    @Test fun `those that build 262 used by itself go back to the list, not those that the user chose`() {
        val covers = NasLibrary.chosen(phone.app)!!
        for (folder in listOf("/a", "/b", "/c")) covers.keep(folder, ByteArray(5))
        fun told(folder: String, what: String) = "19:24:14.428  covers: folder #${ScanStore.hash(folder)}: $what"
        val log = sequenceOf(told("/a", "the one found is used"), told("/b", "the one found is used"), told("/b", "chosen on the web"), told("/c", "image chosen by the user"), "other")
        repeat(2) { covers.correct262 { log } }
        assertEquals(listOf(false, true, true), listOf("/a", "/b", "/c").map(covers::isApproved))
        covers.keep("/a", ByteArray(5))
        covers.correct262 { log }
        assertTrue("once only", covers.isApproved("/a"))
    }

    @Test fun `no proposal is ticked without the same names, and a silent web is told`() {
        val unsure = FakeWeb(mapOf("wrong" to Color.RED)) { listOf(wrong) }
        open()
        NasCovers.web = unsure.covers
        taps(text(R.string.bare))
        until("both are found") { texts(root()).count { it == "Album Live, Artist" } == 2 }
        assertFalse((find(text(R.string.bare_take, "Bare")) as CheckBox).isChecked)
        unsure.statuses += List(20) { 500 }
        taps("Bare")
        shows(text(R.string.cover_failed))
        shows(text(R.string.cover_phone))
    }

    @Test fun `a shared image waits for the user, and for a folder`() {
        open()
        val uri = Uri.parse("content://gallery/1")
        shadowOf(phone.app.contentResolver).registerInputStreamSupplier(uri) { FakeWeb.image(Color.YELLOW, 300).inputStream() }
        fun share(from: Uri) = Robolectric.buildActivity(PictureActivity::class.java, Intent(Intent.ACTION_SEND).setType("image/png").putExtra(Intent.EXTRA_STREAM, from)).setup()
        fun labels(of: ActivityController<PictureActivity>) = texts(of.get().window.decorView)
        val lost = share(uri)
        until("no folder") { text(R.string.picture_for_none) in labels(lost) }

        phone.app.coverFor = "/Rock/Bare"
        val file = share(Uri.parse("file:///data/secret"))
        until("refused") { text(R.string.picture_failed) in labels(file) }
        val shared = share(uri)
        until("the question") { text(R.string.cover_for, "Bare") in labels(shared) }
        assertNull(NasLibrary.chosen(phone.app)!!.of("/Rock/Bare"))
        all(shared.get().window.decorView).filterIsInstance<Button>().first { it.text == text(R.string.cover_use) }.performClick()
        until("kept") { shared.get().isFinishing }
        assertTrue(isNear(Color.YELLOW, offered("Bare")))
        assertNull(phone.app.coverFor)
    }
}
