// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.app

import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

/**
 * The covers that the user chose for folders, or that were found while their music played, one file each in [dir]. Not a cache: they cannot be found again by themselves, so they stay
 * when the cache is cleared, and when the user logs out. They are only on this phone.
 */
class ChosenCovers(private val dir: File) {
    private val changes = AtomicInteger()

    /** Another one when a cover came or left. */
    val version get() = changes.get()

    private fun file(folder: String) = File(dir, "${ScanStore.hash(folder)}.jpg")

    /** [folder] is its path for the players: `/Artist/Album`. */
    fun of(folder: String): File? = file(folder).takeIf { it.length() > 0 }

    /** [jpeg] as [Pictures.jpeg] gives it. */
    @Synchronized
    fun keep(folder: String, jpeg: ByteArray) {
        dir.mkdirs()
        val new = File(dir, "new")
        new.writeBytes(jpeg)
        if (!new.renameTo(file(folder))) throw IOException("not saved")
        refusal(folder).delete()
        changes.incrementAndGet()
    }

    /** One that nobody has looked at: it replaces none, and does not come back once removed. False if it was not wanted. */
    @Synchronized
    fun keepFound(folder: String, jpeg: ByteArray): Boolean {
        if (!wants(folder)) return false
        keep(folder, jpeg)
        return true
    }

    fun wants(folder: String) = of(folder) == null && !refusal(folder).exists()

    private fun refusal(folder: String) = File(dir, "${ScanStore.hash(folder)}.removed")

    @Synchronized
    fun remove(folder: String) {
        if (file(folder).delete()) refusal(folder).createNewFile()
        changes.incrementAndGet()
    }
}
