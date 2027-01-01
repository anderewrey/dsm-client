// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.app

import java.util.concurrent.ConcurrentHashMap

/**
 * The runs of one job of Android. Scheduled again while it starts, a job gets a second run, maybe before Android tells the first one to
 * stop: each has its own state, by its number, and they work one after the other.
 */
class Runs {
    class Run internal constructor() {
        /** Android stopped it: it knows that it is over. */
        @Volatile var told = false
            internal set
        @Volatile var over = false
            internal set
        @Volatile private var halted = false
        @Volatile private var stop: () -> Unit = {}

        internal val going get() = !halted && !over

        /** How to stop the work, as it begins. At once if it was asked before. */
        fun stopsBy(stop: () -> Unit) {
            this.stop = stop
            if (halted) stop()
        }

        internal fun halt() {
            halted = true
            stop()
        }
    }

    private val all = ConcurrentHashMap<Long, Run>()
    private val turn = Any()

    /** Some work is not over, even if it was asked to stop. */
    val active get() = all.isNotEmpty()

    /** One will do the work: no need for another. */
    val going get() = all.values.any { it.going }

    fun begin(number: Long) = Run().also { all[number] = it }

    /** Does the [work] of [run] once the others are over. */
    fun work(run: Run, work: () -> Unit) = synchronized(turn) {
        try {
            work()
        } finally {
            run.over = true
            all.values.remove(run)
        }
    }

    /** Android stops the run of this [number]. */
    fun stop(number: Long) {
        val run = all[number] ?: return
        run.told = true
        run.halt()
    }

    fun halt() = all.values.forEach { it.halt() }
}
