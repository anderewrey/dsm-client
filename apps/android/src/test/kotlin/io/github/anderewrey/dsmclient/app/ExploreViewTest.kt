// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.app

import android.app.Application
import android.graphics.Bitmap
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ListView
import android.widget.TextView
import io.github.anderewrey.dsmclient.CoverOf
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowLooper
import java.io.ByteArrayOutputStream

/** The lists of Explore, when an answer of the NAS fails or comes late. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class, instrumentedPackages = ["io.github.anderewrey.dsmclient.app"])
class ExploreViewTest {
    private val image = ByteArrayOutputStream().also { Bitmap.createBitmap(300, 300, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
    private val nas = FakeNas((1..3).map { FakeNas.File("music_$it", "Rock", "$it.mp3", 1000, 100) }, mapOf("dir_Rock" to image))

    @get:Rule val phone = PhoneRule { nas }

    private lateinit var screen: ActivityController<MainActivity>

    @Before fun open() {
        screen = Robolectric.buildActivity(MainActivity::class.java).setup()
        until("connected") { "Connected" in screen.get().findViewById<TextView>(R.id.status).text }
        screen.get().findViewById<Button>(R.id.tab_explore).performClick()
    }

    @After fun close() {
        screen.pause().stop().destroy()
    }

    private val explore get() = screen.get().findViewById<ViewGroup>(R.id.explore).getChildAt(0) as ExploreView

    private fun views(of: View): List<View> = listOf(of) + ((of as? ViewGroup)?.let { group -> (0 until group.childCount).flatMap { views(group.getChildAt(it)) } }.orEmpty())
    private fun texts(of: View) = views(of).filterIsInstance<TextView>().filter { it.isShown }.map { it.text.toString() }
    private val list get() = views(explore).filterIsInstance<ListView>().first()
    private fun row(name: String) = (0 until list.childCount).map(list::getChildAt).find { name in texts(it) }

    private fun tap(name: String) {
        // Also one below the screen.
        fun position() = (0 until list.adapter.count).indexOfFirst { name in views(list.adapter.getView(it, null, list)).filterIsInstance<TextView>().map { text -> text.text.toString() } }
        until("the row $name") { position() >= 0 }
        list.performItemClick(null, position(), 0)
    }

    /** The three dots of a row: there once its songs are known. */
    private fun dots(name: String) = row(name)?.let { row -> views(row).find { it.isShown && it.contentDescription == phone.app.getString(R.string.more, name) } }

    private fun until(what: String, seconds: Int = 5, test: () -> Boolean) {
        repeat(seconds * 100) {
            ShadowLooper.idleMainLooper()
            if (test()) return
            Thread.sleep(10)
        }
        assertTrue("in time: $what", test())
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> field(name: String) = ExploreView::class.java.getDeclaredField(name).apply { isAccessible = true }.get(explore) as T

    @Test fun `a cover that failed is asked for again, and is not taken for none`() {
        nas.coversFail = true
        tap("Folders")
        until("the cover asked") { "dir_Rock" in nas.coversAsked && dots("Rock") != null }
        Thread.sleep(300)
        ShadowLooper.idleMainLooper()
        dots("Rock")!!.performClick()
        val choices = texts(ShadowDialog.getLatestDialog().window!!.decorView)
        assertTrue("$choices", choices.any { "Preload" in it })
        assertEquals("the folder may have one", emptyList<String>(), choices.filter { it == phone.app.getString(R.string.cover_find) })

        nas.coversFail = false
        phone.pass(60)
        until("the cover") { field<Map<CoverOf, Bitmap?>>("covers")[CoverOf.Folder("dir_Rock")] != null }
    }

    @Test fun `the songs of a playlist are asked for again after a failure`() {
        nas.playlistFails = true
        tap("Playlists")
        until("the songs asked") { row("All of them") != null && nas.playlistsAsked > 0 }
        Thread.sleep(100)
        ShadowLooper.idleMainLooper()
        nas.playlistFails = false
        phone.pass(60)
        until("the mark") { dots("All of them") != null }
    }

    @Test fun `the songs of a playlist are asked for again after a change of the list`() {
        tap("Playlists")
        until("the mark") { dots("All of them") != null }
        nas.listed = nas.files.drop(1)
        runBlocking { NasLibrary.update(phone.app) }
        assertEquals(2, NasLibrary.catalog(phone.app)!!.files.size)
        until("no mark for a moment, or the new one") { field<Map<Told, OnPhone>>("here").values.none { it.songs == 3 } }
        until("the mark of the new list") { dots("All of them") != null }
    }

    @Test fun `the covers seen do not fill the memory`() {
        val covers = field<MutableMap<CoverOf, Bitmap?>>("covers")
        for (n in 1..1000) covers[CoverOf.Song("music_seen_$n")] = null
        tap("Folders")
        until("the cover") { covers[CoverOf.Folder("dir_Rock")] != null }
        assertTrue("${covers.size} covers", covers.size <= 1000)
    }
}
