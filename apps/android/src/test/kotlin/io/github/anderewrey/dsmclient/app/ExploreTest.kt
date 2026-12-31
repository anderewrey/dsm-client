// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.app

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

/** What the Explore screen compares. */
class ExploreTest {
    private fun told(n: Int) = Told(Told.Kind.SONG, "$n", "music_$n", "/music/A/$n.mp3")

    @Test fun `reads every page`() = runBlocking {
        val asked = mutableListOf<UInt>()
        val answer = NasReport.all { from -> asked += from; (from.toInt() until minOf(from.toInt() + 2, 5)).map(::told) to 5u }
        assertEquals(listOf(0u, 2u, 4u), asked)
        assertEquals(listOf("0.mp3", "1.mp3", "2.mp3", "3.mp3", "4.mp3"), answer.items.map { it.name })
    }

    @Test fun `stops when the NAS gives less than it announces`() = runBlocking {
        val answer = NasReport.all { from -> (if (from == 0u) listOf(told(1)) else emptyList()) to 9u }
        assertEquals(1 to 9, answer.items.size to answer.total)
    }

    @Test fun `tells what one side lacks`() {
        assertEquals(listOf("b", "a") to listOf("c"), NasReport.differences(listOf("a", "b", "a"), listOf("a", "c")))
    }

    @Test fun `what the players asked of a folder and of what is in it`() {
        for (id in listOf("/", "/A", "/A/1.mp3", "/A/B", "/A/B/2.mp3", "/A/1.mp3")) PlayerCalls.add("player", id, "open", "ok")
        assertEquals(listOf("/A/1.mp3", "/A/B", "/A"), PlayerCalls.about("/A").map { it.id })
        assertEquals(listOf("/A", "/"), PlayerCalls.about("/").map { it.id })
    }
}
