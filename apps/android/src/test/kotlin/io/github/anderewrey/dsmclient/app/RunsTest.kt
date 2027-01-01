// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread

class RunsTest {
    private val runs = Runs()
    private val told = CopyOnWriteArrayList<String>()

    /** Works until it is stopped. */
    private fun starts(number: Long) = runs.begin(number).let { run ->
        val stopped = CountDownLatch(1)
        run to thread(isDaemon = true) {
            runs.work(run) {
                told += "$number starts"
                run.stopsBy(stopped::countDown)
                stopped.await()
                told += "$number ends"
            }
        }
    }

    private fun until(test: () -> Boolean) {
        repeat(500) { if (test()) return else Thread.sleep(10) }
        assertTrue("$told", test())
    }

    @Test fun `the second run begins before the first is stopped, and goes on alone`() {
        val (first, one) = starts(1)
        until { told.size == 1 }
        val (second, two) = starts(2)
        runs.stop(1)
        one.join(5000)
        until { told.size == 3 }
        assertEquals(listOf("1 starts", "1 ends", "2 starts"), told)
        assertTrue(first.told && first.over && runs.going)
        assertFalse(second.told || second.over)
        runs.halt()
        two.join(5000)
        assertFalse("Android is still to be told", second.told)
        assertFalse(runs.active || runs.going)
    }

    @Test fun `stopped before its work begins, a run ends at once`() {
        val run = runs.begin(1)
        runs.halt()
        assertTrue(runs.active && !runs.going)
        var stopped = false
        runs.work(run) { run.stopsBy { stopped = true } }
        assertTrue(stopped && !runs.active)
    }
}
