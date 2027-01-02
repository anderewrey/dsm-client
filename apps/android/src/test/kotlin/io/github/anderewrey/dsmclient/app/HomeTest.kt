// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.app

import android.app.Application
import android.net.ConnectivityManager
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ListView
import android.widget.TextView
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.TimeUnit

/** What Home tells of the NAS, and what stays on the phone. Opened without the NAS, it is tested in an emulator. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class, shadows = [Comes::class], instrumentedPackages = ["io.github.anderewrey.dsmclient.app"])
class HomeTest {
    private val nas = FakeNas((1..3).map { FakeNas.File("music_$it", "Rock", "$it.mp3", 1000, 100) })

    @get:Rule val phone = PhoneRule { nas }

    private lateinit var screen: ActivityController<MainActivity>

    @Before fun open() {
        for (song in NasLibrary.catalog(phone.app)!!.files) NasLibrary.media(phone.app)!!.run {
            keep(song, 1000)!!.run { write(0, Block(ByteArray(1000), 1000)); release() }
        }
        screen = Robolectric.buildActivity(MainActivity::class.java).setup()
        until("connected") { "Connected" in text(R.id.status) }
    }

    @After fun close() {
        screen.pause().stop().destroy()
    }

    private fun <T : View> view(id: Int): T = screen.get().findViewById(id)
    private fun text(id: Int) = view<TextView>(id).text.toString()
    private fun shown(id: Int) = view<View>(id).isShown
    private val kept get() = NasLibrary.media(phone.app)!!.wholeSongs

    private fun until(what: String, test: () -> Boolean) {
        repeat(500) {
            ShadowLooper.idleMainLooper()
            if (test()) return
            Thread.sleep(10)
        }
        assertTrue("in time: $what, ${text(R.id.status)}", test())
    }

    @Test fun `a login refused is told, never tried again by itself, and takes nothing from the phone`() {
        nas.refuses = true
        assertTrue(runCatching { SharedNas.answers(phone.app) }.isFailure)
        until("the form") { shown(R.id.form) }
        assertEquals(phone.app.getString(R.string.login_again), text(R.id.status))
        assertFalse(shown(R.id.log_out) || shown(R.id.retry))
        nas.refuses = false
        assertTrue("nobody insists", runCatching { SharedNas.answers(phone.app) }.isFailure)
        view<Button>(R.id.tab_explore).performClick()
        assertTrue(screen.get().findViewById<android.view.ViewGroup>(R.id.explore).getChildAt(0) is ExploreView)
        assertEquals(3, kept)
    }

    @Test fun `coming back to the app on Wi-Fi asks for the list at once`() {
        screen.pause().stop()
        val connectivity = phone.app.getSystemService(ConnectivityManager::class.java)
        shadowOf(connectivity).setActiveNetworkInfo(connectivity.getNetworkInfo(ConnectivityManager.TYPE_WIFI))
        nas.listed = nas.files.drop(1)
        phone.pass(120)
        Thread.sleep(100)
        assertEquals(3, NasLibrary.catalog(phone.app)!!.files.size)
        screen.start().resume()
        until("the new list") { NasLibrary.catalog(phone.app)!!.files.size == 2 }
        until("the song gone leaves the phone") { kept == 2 }
    }

    @Test fun `a new list is used though a full phone cannot keep it`() {
        NasLibrary.covers(phone.app)!!.resolveSibling("songs.new").mkdir() // Cannot be written.
        nas.listed = nas.files.drop(1)
        runCatching { runBlocking { NasLibrary.update(phone.app) } }
        assertEquals(2, NasLibrary.catalog(phone.app)!!.files.size)
    }

    @Test fun `a list accepted on a full phone does not stop the app`() {
        nas.listed = emptyList()
        runBlocking { NasLibrary.update(phone.app) }
        NasLibrary.covers(phone.app)!!.resolveSibling("songs.new").mkdir() // Cannot be written.
        NasLibrary.accept(phone.app)
        assertEquals(0, NasLibrary.catalog(phone.app)!!.files.size)
    }

    @Test fun `a list that lost everything waits for the user, and the songs stay`() {
        nas.listed = emptyList()
        runBlocking { NasLibrary.update(phone.app) }
        until("the question") { shown(R.id.doubt) }
        assertTrue(text(R.id.doubt_text), "0 songs instead of 3" in text(R.id.doubt_text))
        assertEquals(3, NasLibrary.catalog(phone.app)!!.files.size)
        assertEquals(3, kept)

        // Found again by itself: nothing to decide any more.
        nas.listed = nas.files
        runBlocking { NasLibrary.update(phone.app) }
        until("no question") { !shown(R.id.doubt) }

        nas.listed = emptyList()
        runBlocking { NasLibrary.update(phone.app) }
        until("the question") { shown(R.id.doubt) }
        view<Button>(R.id.doubt_accept).performClick()
        until("the new list") { NasLibrary.catalog(phone.app)!!.files.isEmpty() && !shown(R.id.doubt) }
        until("the songs left") { kept == 0 }
    }

    private fun logIn(nas: String) {
        view<TextView>(R.id.nas).text = nas
        view<TextView>(R.id.account).text = "user"
        view<TextView>(R.id.password).text = "secret"
        view<Button>(R.id.action).performClick()
        until("logged in") { "Connected" in text(R.id.status) }
    }

    private fun refuse() {
        nas.refuses = true
        runCatching { SharedNas.answers(phone.app) }
        until("the form") { shown(R.id.form) }
    }

    private val explore get() = view<ViewGroup>(R.id.explore).getChildAt(0)
    private fun views(of: View): List<View> = listOf(of) + ((of as? ViewGroup)?.let { group -> (0 until group.childCount).flatMap { views(group.getChildAt(it)) } }.orEmpty())
    private fun explored() = views(explore).filterIsInstance<TextView>().filter { it.isShown }.map { it.text.toString() }

    @Test fun `after a login to another NAS, Explore shows nothing of the one before`() {
        view<Button>(R.id.tab_explore).performClick()
        val list = views(explore).filterIsInstance<ListView>().first()
        list.performItemClick(null, 1, 1)
        until("the folders") { "Rock" in explored() }
        view<Button>(R.id.tab_home).performClick()
        refuse()
        FakeNas(listOf(FakeNas.File("music_1", "Jazz", "1.mp3", 1000, 100))).use { other ->
            LoginNas.nas = other
            logIn("https://other.example")
            view<Button>(R.id.tab_explore).performClick()
            until("the other list") { NasLibrary.catalog(phone.app)?.children("")?.map { it.name } == listOf("Jazz") }
            until("a second more") { ShadowLooper.idleMainLooper(1500, TimeUnit.MILLISECONDS); true }
            assertFalse("${explored()}", "Rock" in explored())
        }
    }

    @Test fun `what belongs to another NAS is still there after a restart, though a player asked during the login`() {
        refuse()
        FakeNas(listOf(FakeNas.File("music_1", "Jazz", "1.mp3", 1000, 100))).use { other ->
            LoginNas.nas = other
            Comes.during = { NasLibrary.catalog(phone.app) }
            try {
                logIn("https://other.example")
            } finally {
                Comes.during = {}
            }
            until("the other list") { NasLibrary.catalog(phone.app)?.children("")?.map { it.name } == listOf("Jazz") }
            NasLibrary.chosen(phone.app)!!.keep("/Jazz", ByteArray(10))
            phone.restart()
            assertTrue("the cover chosen", NasLibrary.chosen(phone.app)!!.of("/Jazz") != null)
            assertEquals("the list", listOf("Jazz"), NasLibrary.catalog(phone.app)?.children("")?.map { it.name })
        }
    }
}
