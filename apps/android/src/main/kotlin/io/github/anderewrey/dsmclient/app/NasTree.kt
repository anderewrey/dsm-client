// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.app

import java.io.FileNotFoundException
import java.util.concurrent.ConcurrentHashMap

/** A folder or a song as [NasDocuments] shows it. [key] is what to ask the NAS for, [id] what the players know. */
data class NasItem(
    val key: String,
    val name: String,
    val mime: String,
    val folder: Boolean = false,
    val size: Long? = null,
    val tags: Map<String, Any?> = emptyMap(),
    val id: String = "",
    /** Shown before the name, but not in the id, which stays the same when a song moves in its playlist. */
    val rank: String = "",
)

/**
 * Names what the NAS holds by its path: `/Artist/song.mp3`, or `playlists:/Rock/song.mp3` from another [root]. A player may show this id, look for the extension
 * in it, or keep it, whatever number Audio Station gives the song later. Finding an id again after a restart lists the
 * folders of its path.
 */
class NasTree(
    private val root: NasItem,
    private val keepMs: Long,
    private val now: () -> Long,
    private val load: (NasItem) -> List<NasItem>,
) {
    private class Listing(val items: List<NasItem>, val at: Long)

    private val listings = ConcurrentHashMap<String, Listing>()

    // Kept for the life of the process, so that playing a song does not wait for a listing.
    private val known = ConcurrentHashMap<String, NasItem>()

    fun find(id: String): NasItem {
        if (id == root.id) return root
        known[id]?.let { return it }
        if (id !in this) throw FileNotFoundException("not a folder or a song")
        return children(find(parentOf(id))).find { it.id == id }
            ?: throw FileNotFoundException("not on the NAS any more")
    }

    /** If [id] is of this tree, and not of another root. */
    operator fun contains(id: String) = contains(root.id, id)

    /** The id of the folder that holds [id]. */
    fun parentOf(id: String) = id.substringBeforeLast('/').ifEmpty { "/" }

    /** If [id] is [parent] itself, or in it at any depth. Told by the path alone. */
    fun contains(parent: String, id: String) = id == parent || id.startsWith("${parent.removeSuffix("/")}/")

    fun children(parent: NasItem): List<NasItem> {
        fresh(parent)?.let { return it }
        // One listing at a time: a player asks for a whole folder's songs one by one.
        synchronized(listings) {
            fresh(parent)?.let { return it }
            val items = distinct(load(parent)).map { it.copy(id = "${parent.id.removeSuffix("/")}/${it.name}") }
            items.forEach { known[it.id] = it }
            listings[parent.id] = Listing(items, now())
            return items
        }
    }

    /** The last listing of a folder, without asking the NAS. */
    fun listed(id: String): List<NasItem>? = listings[id]?.items

    private fun fresh(parent: NasItem) = listings[parent.id]?.takeIf { now() - it.at < keepMs }?.items

    /** No slash in a name, and no two alike in a folder. */
    private fun distinct(items: List<NasItem>): List<NasItem> {
        val seen = HashSet<String>()
        return items.map { item ->
            val plain = item.name.replace('/', '-')
            var name = plain
            var n = 2
            while (!seen.add(name)) {
                val dot = if (item.folder) -1 else plain.lastIndexOf('.')
                name = if (dot > 0) "${plain.take(dot)} (${n++})${plain.drop(dot)}" else "$plain (${n++})"
            }
            item.copy(name = name)
        }
    }
}

/** Numbers [songs] from 1, all with as many digits: `007 `. */
fun ranked(songs: List<NasItem>): List<NasItem> {
    val digits = maxOf(3, songs.size.toString().length)
    return songs.mapIndexed { i, song -> song.copy(rank = "${(i + 1).toString().padStart(digits, '0')} ") }
}
