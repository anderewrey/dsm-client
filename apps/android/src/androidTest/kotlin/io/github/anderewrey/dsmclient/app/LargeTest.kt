// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.app

import android.os.Debug
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ListView
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** A collection of 7600 songs, as large as the one of the author. What is measured is told in the report, and the screen must never freeze. */
class LargeTest {
    private var activity: MainActivity? = null

    @Before fun start() {
        Nas.works()
        Nas.hasManySongs()
    }

    @After fun end() {
        NasLibrary.Sync(app).on = false
        SyncJob.cancel(app)
        PreloadJob.cancel(app)
        activity?.let { screen -> TestRunner.current.runOnMainSync(screen::finish) }
        Nas.works()
    }

    /** Runs [work], and tells how long it took, and the longest time that the screen was frozen meanwhile, in ms: not more than [mostFrozen]. */
    private fun measured(what: String, mostFrozen: Long = MOST_FROZEN, work: () -> Unit) {
        val main = Handler(Looper.getMainLooper())
        var frozen = 0L
        val over = AtomicBoolean()
        val watch = thread {
            while (!over.get()) {
                val asked = SystemClock.elapsedRealtime()
                val answered = CountDownLatch(1)
                main.post(answered::countDown)
                answered.await()
                frozen = maxOf(frozen, SystemClock.elapsedRealtime() - asked)
                Thread.sleep(5)
            }
        }
        val start = SystemClock.elapsedRealtime()
        try {
            work()
        } finally {
            val took = SystemClock.elapsedRealtime() - start
            over.set(true)
            watch.join()
            TestRunner.tells("$what: $took ms, screen frozen $frozen ms at most")
        }
        assertTrue("$what: screen frozen $frozen ms", frozen <= mostFrozen)
    }

    /** What the app costs while nothing happens. */
    private fun idles(what: String) {
        Thread.sleep(500)
        val (cpu, start) = Process.getElapsedCpuTime() to SystemClock.elapsedRealtime()
        measured("idle, $what") { Thread.sleep(2000) }
        TestRunner.tells("idle, $what: ${(Process.getElapsedCpuTime() - cpu) * 100 / (SystemClock.elapsedRealtime() - start)} % of a processor")
    }

    private fun tellsMemory(what: String) {
        Runtime.getRuntime().gc()
        Thread.sleep(500)
        val runtime = Runtime.getRuntime()
        TestRunner.tells("memory, $what: ${(runtime.totalMemory() - runtime.freeMemory()) / 1_000_000} MB of Java, ${Debug.getPss() / 1000} MB in all")
    }

    /** Only what is on disk is left, as after a restart. */
    private fun restarts() {
        SharedNas.blocks.clear()
        NasLibrary::class.java.getDeclaredField("kept").apply { isAccessible = true }.set(NasLibrary, null)
    }

    private fun opens() {
        val seen = TestRunner.current.addMonitor(MainActivity::class.java.name, null, false)
        Screen.opens()
        activity = seen.waitForActivityWithTimeout(20_000) as MainActivity
    }

    private fun <T> onMain(work: () -> T): T {
        var got: Result<T>? = null
        TestRunner.current.runOnMainSync { got = runCatching(work) }
        return got!!.getOrThrow()
    }

    private fun views(of: View): List<View> = listOf(of) + ((of as? ViewGroup)?.let { group -> (0 until group.childCount).flatMap { views(group.getChildAt(it)) } }.orEmpty())

    private val explore get() = activity!!.findViewById<ViewGroup>(R.id.explore).getChildAt(0) as ExploreView

    private fun taps(id: Int) = onMain { activity!!.findViewById<Button>(id).performClick() }

    /** Touches the row at [position] of the page, and waits for [rows] in the next one, with their marks. */
    private fun opensRow(what: String, position: Int, rows: Int) {
        measured(what) {
            onMain { views(explore).filterIsInstance<ListView>().first().run { performItemClick(null, position, 0) } }
            val here = ExploreView::class.java.getDeclaredField("here").apply { isAccessible = true }
            until("$rows rows, marked", 60) { onMain { (here.get(explore) as Map<*, *>).size >= rows && views(explore).filterIsInstance<ListView>().first().count >= rows } }
        }
        idles(what)
    }

    /** Why a job does not run: what the app and Android know of it. */
    private fun explains() = (listOf(NasLibrary.state(app).text, PreloadJob.status(app)) + Phone.log().filterNot { "documents:" in it }.takeLast(40)).joinToString("\n") + "\n" +
        Phone.shell("dumpsys jobscheduler ${app.packageName} | head -250; dumpsys connectivity | grep -A3 'Current Networks'")

    private fun goesBack() = onMain { explore.back() }

    @Test fun seven_thousand_songs_are_listed_shown_and_prepared() {
        Phone.logsIn()
        measured("the list asked of the NAS again") { runBlocking { NasLibrary.update(app) } }
        restarts()
        measured("the list read from the phone") { NasLibrary.catalog(app) }
        measured("a player lists a folder") { TestPlayer.list("/Songs") }
        tellsMemory("the list")
        measured("the app opens", mostFrozen = 10_000) { opens(); until("the state of the songs") { NasLibrary.state(app).known } }
        idles("Home, nothing prepared")
        taps(R.id.tab_explore)
        Thread.sleep(1000)
        opensRow("Folders", 1, 2)
        goesBack()
        opensRow("Albums", 2, 760)
        goesBack()
        opensRow("Artists", 3, 76)
        tellsMemory("Explore")
        taps(R.id.tab_home)
        measured("the preparation") {
            NasLibrary.Sync(app).on = true
            SyncJob.start(app, shown = false)
            until("the songs are prepared", 120, ::explains) { NasLibrary.lastEnd == ScanSync.End.DONE }
        }
        idles("Home, all prepared")
        measured("the state of the songs, worked out") { NasLibrary.state(app) }
        measured("the cache tidied") { NasLibrary.tidy(app) }
        tellsMemory("all prepared")
        restarts()
        measured("the list and the cache read from the phone") { NasLibrary.cache(app) }
        val some = NasLibrary.catalog(app)!!.files.take(1000)
        measured("1000 songs preloaded") {
            PreloadJob.add(app, some)
            until("they are whole", 120, ::explains) { some.all { NasLibrary.media(app)!!.hasWhole(it) } }
        }
        taps(R.id.tab_explore)
        opensRow("Folders, all prepared", 1, 2)
        assertTrue(NasLibrary.catalog(app)!!.files.size > 7600)
    }

    private companion object {
        /** In ms. Seen: 140 at most. The emulator of the CI has bad moments. */
        const val MOST_FROZEN = 1500L
    }
}
