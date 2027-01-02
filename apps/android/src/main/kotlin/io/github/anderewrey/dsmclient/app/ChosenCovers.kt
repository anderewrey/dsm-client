// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.app

import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

/**
 * The covers that the user chose for folders, or that were found and given to a player, one file each in [dir]. Not a cache: they
 * stay when the cache is cleared, and when the user logs out. They are only on this phone.
 */
class ChosenCovers(private val dir: File) {
    private val changes = AtomicInteger()

    /** Another one when a cover came or left. */
    val version get() = changes.get()

    private fun file(folder: String) = File(dir, "${ScanStore.hash(folder)}.jpg")

    /** [folder] is its path for the players: `/Artist/Album`. */
    fun of(folder: String): File? = file(folder).takeIf { it.length() > 0 }

    /** The user said yes to it: one found by itself is used too, but waits for that in the list of [BareFolders]. */
    fun isApproved(folder: String) = of(folder) != null && !waiting(folder).exists()

    /** When the one approved came, to see another one come. */
    fun approvedAt(folder: String): Long? = if (isApproved(folder)) file(folder).lastModified() else null

    /** [jpeg] as [Pictures.jpeg] gives it. */
    @Synchronized
    fun keep(folder: String, jpeg: ByteArray) {
        write(folder, jpeg)
        waiting(folder).delete()
        refusal(folder).delete()
        wanted(ScanStore.hash(folder)).delete()
        changes.incrementAndGet()
    }

    /** The user said yes to [found], of which only the small image is here: used at once, until [enlarge]. */
    @Synchronized
    fun keepSmall(folder: String, jpeg: ByteArray, found: Found) {
        dir.mkdirs()
        keep(folder, jpeg)
        wanted(ScanStore.hash(folder)).writeText(found.id)
    }

    /** The album of each cover with a yes whose large image is still to come, by the hash of its folder. */
    fun small(): Map<String, String> = dir.listFiles { file -> file.extension == WANTED }.orEmpty().associate { it.nameWithoutExtension to it.readText() }

    /** The large image of [album] came, or there is none: null. Nothing if the user chose another cover meanwhile, or none. */
    @Synchronized
    fun enlarge(hash: String, album: String, jpeg: ByteArray?) {
        val wanted = wanted(hash).takeIf { it.exists() && it.readText() == album } ?: return
        if (jpeg != null) {
            val cover = File(dir, "$hash.jpg")
            // The same cover for the user: see [approvedAt].
            val at = cover.lastModified()
            write(cover, jpeg)
            cover.setLastModified(at)
            changes.incrementAndGet()
        }
        wanted.delete()
    }

    private fun wanted(hash: String) = File(dir, "$hash.$WANTED")

    private fun write(folder: String, jpeg: ByteArray) = write(file(folder), jpeg)

    private fun write(cover: File, jpeg: ByteArray) {
        dir.mkdirs()
        val new = File(dir, "new")
        new.writeBytes(jpeg)
        if (!new.renameTo(cover)) throw IOException("not saved")
    }

    /**
     * [found] was found by itself: it replaces none but a [small] one, and does not come back once removed. False if it was not wanted.
     */
    @Synchronized
    fun keepFound(folder: String, jpeg: ByteArray, found: Found, small: Boolean = false): Boolean {
        if (!wants(folder) && (small || !isSmall(folder))) return false
        dir.mkdirs()
        waiting(folder).writeText(if (small) found.id + SMALL else found.id)
        write(folder, jpeg)
        changes.incrementAndGet()
        return true
    }

    /** True if it is the one in use already. A small one stays so until [enlarge]. */
    @Synchronized
    fun approve(folder: String, found: Found): Boolean {
        if (of(folder) == null || !waiting(folder).exists() || waiting(folder).readText().removeSuffix(SMALL) != found.id) return false
        if (isSmall(folder)) wanted(ScanStore.hash(folder)).writeText(found.id)
        waiting(folder).delete()
        changes.incrementAndGet()
        return true
    }

    /** Once: build 262 used what it found without a word that the user had not approved it. [log] tells which, by their hash. */
    @Synchronized
    fun correct262(log: () -> Sequence<String>) {
        val done = File(dir, "corrected-262")
        if (done.exists() || !dir.isDirectory) return
        val found = HashSet<String>()
        for (line in log()) {
            val (hash, what) = TOLD.find(line)?.destructured ?: continue
            if (what == "the one found is used") found += hash else if ("chosen" in what) found -= hash
        }
        for (hash in found) if (File(dir, "$hash.jpg").exists()) File(dir, "$hash.$WAITING").createNewFile()
        done.createNewFile()
    }

    fun wants(folder: String) = of(folder) == null && !refusal(folder).exists()

    /** Found by itself, and only its small image was here when a player asked for it. */
    fun isSmall(folder: String) = of(folder) != null && waiting(folder).let { it.exists() && it.readText().endsWith(SMALL) }

    private fun waiting(folder: String) = File(dir, "${ScanStore.hash(folder)}.$WAITING")

    private fun refusal(folder: String) = File(dir, "${ScanStore.hash(folder)}.removed")

    @Synchronized
    fun remove(folder: String) {
        // First: stopped after it, none comes back by itself.
        if (file(folder).exists()) refusal(folder).createNewFile()
        waiting(folder).delete()
        wanted(ScanStore.hash(folder)).delete()
        file(folder).delete()
        changes.incrementAndGet()
    }

    private companion object {
        const val WAITING = "waiting"
        const val SMALL = " small"
        const val WANTED = "large-wanted"
        val TOLD = Regex("covers: folder #([0-9a-f]{16}): (.*)")
    }
}
