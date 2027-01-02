// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.app

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

class FolderCoversTest {
    @get:Rule val temp = TemporaryFolder()

    private val image = CoverReply(200, "image/jpeg", byteArrayOf(-1, -40, -1, 3))
    private val none = CoverReply(404, "text/html", "<html></html>".toByteArray())
    private val refused = CoverReply(200, "text/plain", """{"error":{"code":105},"success":false}""".toByteArray())
    private var answer = image
    private val late = mutableListOf<() -> Unit>()
    private fun later() = late.toList().also { late.clear() }.forEach { it() }
    private val asked = mutableListOf<String>()
    private var time = System.currentTimeMillis() + 60_000 // Files are never newer.

    private fun covers() = FolderCovers({ temp.root }, {}, { time }, { late += it }) { id -> asked += id; answer }
    private fun FolderCovers.look() = of("D/x") { "dir_1" }

    @Test fun `the cover of the folder, kept after a restart`() {
        assertArrayEquals(image.bytes, covers().look()!!.file.readBytes())
        assertEquals("image/jpeg", covers().look()!!.mime)
        assertEquals(listOf("dir_1"), asked)
    }

    @Test fun `nothing for an answer that is not an image, asked again later`() {
        for (no in listOf(none, refused)) {
            asked.clear()
            answer = no
            val covers = covers()
            repeat(3) { assertNull(covers.look()) }
            assertEquals(1, asked.size)
            time += 6 * 60_000
            assertNull(covers.look())
            later()
            assertEquals(2, asked.size)
            temp.root.listFiles()!!.forEach { it.delete() }
        }
    }

    @Test fun `what is known is the answer without the NAS, and is asked again for the next time`() {
        assertTrue(covers().look() != null)
        time += 25 * 3_600_000
        val covers = covers()
        assertArrayEquals(image.bytes, covers.look()!!.file.readBytes())
        assertEquals(1, asked.size)
        answer = none // Removed on the NAS.
        later()
        assertNull(covers.look())
        answer = image // And back.
        time += 6 * 60_000
        assertNull(covers.look())
        later()
        assertTrue(covers.look() != null)
        assertEquals(3, asked.size)
    }

    @Test fun `a cover stays when the NAS does not list its folder, as while it indexes`() {
        covers().look()
        time += 25 * 3_600_000
        repeat(2) {
            assertTrue("still on the phone", covers().of("D/x") { null } != null)
            later()
        }
    }

    @Test fun `a cover stays when a full phone cannot take the new one`() {
        val old = covers().look()!!.file
        time += 25 * 3_600_000
        temp.root.resolve("${old.nameWithoutExtension}.new").mkdir() // Cannot be written.
        covers().look()
        later()
        assertTrue("the cover is still there", old.exists())
    }

    @Test fun `nothing asked for a folder without an id`() {
        assertNull(covers().of("D/x") { null })
        assertTrue(asked.isEmpty())
    }

    @Test fun `asks again after a failure`() {
        var cut = true
        var tried = 0
        val covers = FolderCovers({ temp.root }, {}, { time }) { tried++; if (cut) throw IOException() else image }
        repeat(3) { assertThrows(IOException::class.java) { covers.look() } }
        assertEquals(1, tried) // A player would wait each time.
        cut = false
        time += 31_000
        assertTrue(covers.look() != null)
    }
}
