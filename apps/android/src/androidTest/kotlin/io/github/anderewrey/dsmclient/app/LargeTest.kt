// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.app

import android.content.Intent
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
import kotlin.concurrent.thread

/** A collection of 7600 songs, as large as the one of the author. What is measured goes to the log, as RESULT. */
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

    /** Runs [work], and tells how long it took, and the longest time that the screen was frozen meanwhile, in ms. */
    private fun measured(what: String, work: () -> Unit): Pair<Long, Long> {
        val main = Handler(Looper.getMainLooper())
        var frozen = 0L
        var over = false
        val watch = thread {
            while (!over) {
                val asked = SystemClock.elapsedRealtime()
                val answered = java.util.concurrent.CountDownLatch(1)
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
            over = true
            watch.join()
            AppLog.add("RESULT large, $what: $took ms, screen frozen $frozen ms at most")
            return took to frozen
        }
    }

    /** What the app costs while nothing happens. */
    private fun idles(what: String) {
        Thread.sleep(3000)
        val (cpu, start) = Process.getElapsedCpuTime() to SystemClock.elapsedRealtime()
        measured("idle, $what") { Thread.sleep(8000) }
        AppLog.add("RESULT large, idle, $what: ${(Process.getElapsedCpuTime() - cpu) * 100 / (SystemClock.elapsedRealtime() - start)} % of a processor")
    }

    private fun tellsMemory(what: String) {
        Runtime.getRuntime().gc()
        Thread.sleep(500)
        val runtime = Runtime.getRuntime()
        AppLog.add("RESULT large, memory, $what: ${(runtime.totalMemory() - runtime.freeMemory()) / 1_000_000} MB of Java, ${Debug.getPss() / 1000} MB in all")
    }

    /** Only what is on disk is left, as after a restart. */
    private fun restarts() {
        SharedNas.blocks.clear()
        NasLibrary::class.java.getDeclaredField("kept").apply { isAccessible = true }.set(NasLibrary, null)
    }

    private fun opens() {
        val intent = Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        activity = TestRunner.current.startActivitySync(intent) as MainActivity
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

    private fun goesBack() = onMain { explore.back() }

    @Test fun seven_thousand_songs_are_listed_shown_and_prepared() {
        Phone.logsIn()
        measured("the list asked of the NAS again") { runBlocking { NasLibrary.update(app) } }
        restarts()
        measured("the list read from the phone") { NasLibrary.catalog(app) }
        measured("a player lists a folder") { TestPlayer.list("/Songs") }
        tellsMemory("the list")
        measured("the app opens") { opens(); until("the state of the songs") { NasLibrary.state(app).known } }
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
            until("the songs are prepared", 240, { NasLibrary.state(app).text }) { NasLibrary.lastEnd == ScanSync.End.DONE }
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
            until("they are whole", 240, { PreloadJob.status(app) }) { some.all { NasLibrary.media(app)!!.hasWhole(it) } }
        }
        taps(R.id.tab_explore)
        opensRow("Folders, all prepared", 1, 2)
        assertTrue(NasLibrary.catalog(app)!!.files.size > 7600)
    }
}
