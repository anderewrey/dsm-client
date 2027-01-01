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

    @Test fun `what was found before is told, waits in the list, and is used once the music plays`() {
        NasCovers.web = web.covers
        NasLibrary.bare(phone.app)!!.let { runBlocking { it.seek("/Rock/Bare", Sought("Album", "Artist"), { true }) { web.covers.propose(it) } } }
        until("it is found") { NasLibrary.bare(phone.app)!!.all.singleOrNull()?.state == BareFolders.State.FOUND }
        assertNull(offered("Bare"))
        open()
        shows(phone.app.resources.getQuantityString(R.plurals.bare_found, 1, 1))
        taps(text(R.string.bare))
        until("both") { texts(root()).count { it == "Album, Artist, 1999" } == 2 }
        assertEquals(2, web.queries.size)

        // It waited for the user since an earlier version, or since the list was seen: used once it plays. Not in place of another one.
        val mine = Pictures.jpeg(FakeWeb.image(Color.GREEN, 300))
        NasLibrary.chosen(phone.app)!!.keep("/Rock/Other", mine)
        web.statuses += listOf(500)
        for (folder in listOf("/Rock/Bare", "/Rock/Other")) NasLibrary.seekCover(phone.app, folder)
        until("it is used") { offered("Bare") != null }
        assertTrue("the small one, as the large one did not come", isNear(Color.BLUE, offered("Bare")))
        assertTrue(isNear(Color.GREEN, offered("Other")))
        assertFalse(NasLibrary.chosen(phone.app)!!.keepFound("/Rock/Other", ByteArray(5)))
        assertEquals(2, web.queries.size)
    }

    @Test fun `no proposal is ticked without the same names, and a silent web is told`() {
        NasCovers.web = null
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
