// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.app

import io.github.anderewrey.dsmclient.app.BareFolders.State
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList

/** The long look for the folders without a cover: nothing learned is lost. */
class BareFoldersTest {
    @get:Rule val temp = TemporaryFolder()
    private var time = 1_000_000_000_000L
    private val seen = CopyOnWriteArrayList<String>()
    private val searched = CopyOnWriteArrayList<String>()
    private var covered = setOf("/c")
    private var nas: suspend (String) -> Unit = {}
    private var web: suspend (String) -> Unit = {}

    private fun open() = BareFolders(temp.root.resolve("bare")) { time }
    private fun folders(vararg names: String) = names.associate { "/$it" to Sought(it, "x") }
    private suspend fun BareFolders.look(vararg names: String) = look(
        folders(*names),
        { seen += it; nas(it); it !in covered },
        { searched += it.name; web(it.name); if (it.name == "none") null else WebCovers.Proposal(Found("id-${it.name}", it.name, "x", ""), it.name.toByteArray(), it.name != "b") },
    )
    private fun BareFolders.states() = all.associate { it.folder to it.state }

    @Test fun `stopped anywhere, it goes on from there, with what the user ticked`() = runBlocking {
        val stuck = CompletableDeferred<Unit>()
        web = { if (it == "b") { stuck.complete(Unit); CompletableDeferred<Unit>().await() } }
        val first = open()
        val look = launch(Dispatchers.Default) { first.look("a", "b", "c", "none") }
        stuck.await()
        while (first.progress.seen < 4) Thread.sleep(5)
        first.tick("/a", false)
        look.cancelAndJoin()
        assertFalse(first.progress.running)

        web = {}
        seen.clear()
        searched.clear()
        val again = open()
        assertEquals(mapOf("/a" to State.FOUND, "/b" to State.WAITS, "/none" to State.WAITS), again.states())
        again.look("a", "b", "c", "none")
        assertEquals(emptyList<String>(), seen)
        assertEquals(listOf("b", "none"), searched)
        assertEquals(mapOf("/a" to State.FOUND, "/b" to State.FOUND, "/none" to State.NOTHING), again.states())
        assertTrue("one not sure, one unticked", open().all.none { it.ticked })
        assertArrayEquals("a".toByteArray(), again.image("/a"))
        again.look("a", "b", "c", "none")
        assertEquals(2, searched.size)
    }

    @Test fun `it does not insist when the web or the NAS is silent, and nothing is lost`() = runBlocking {
        web = { throw IOException() }
        val bare = open()
        bare.look("a", "b", "d", "e", "f")
        assertEquals(3, searched.size)
        assertEquals(BareFolders.Stop.WEB, bare.progress.stopped)
        web = {}
        bare.look("a", "b", "d", "e", "f")
        assertNull(bare.progress.stopped)
        assertTrue(bare.states().values.all { it == State.FOUND })

        val names = arrayOf("a", "b", "d", "e", "f", "g", "h", "i", "j")
        nas = { if (it == "/j") throw IOException() }
        bare.look(*names)
        assertEquals(BareFolders.Stop.NAS, bare.progress.stopped)
        assertEquals(5, bare.all.size)
        nas = {}
        seen.clear()
        bare.look(*names)
        // The four asked together.
        assertEquals(listOf("/g", "/h", "/i", "/j"), seen.sorted())
        assertEquals(9, bare.all.size)
    }

    @Test fun `a day later the NAS is asked again, not the web`() = runBlocking {
        val bare = open()
        bare.look("a", "b", "c")
        time += 25 * 3_600_000L
        covered = setOf("/a")
        searched.clear()
        bare.look("a", "b", "c")
        assertEquals(listOf("/b", "/c"), bare.all.map { it.folder })
        assertNull(bare.image("/a"))
        assertEquals(listOf("c"), searched)
    }

    @Test fun `other tags are searched again, and a folder that is gone leaves`() = runBlocking {
        val bare = open()
        bare.look("a", "b")
        searched.clear()
        bare.look(mapOf("/a" to Sought("new", "x")), { true }) { searched += it.name; null }
        assertEquals(listOf("new"), searched)
        assertEquals(mapOf("/a" to State.NOTHING), bare.states())
    }
}
