// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.app

/**
 * A preload that would pass what the user set in "Clean up above", or fill the phone. Known before it starts, so that the user decides:
 * nothing is cleaned for it by itself, and it does not stop midway.
 */
class Above(
    /** What is on the phone, and what would come, with the songs already waiting. */
    val used: Long, val adds: Long,
    /** What the user set. */
    val threshold: Long,
    /** In GB, what to set for all to stay under it. Null when the phone has no room for it. */
    val raise: Int?,
    /** The songs used least recently, just enough of them. Null when all of them are not enough. */
    val unused: MediaStore.Unused?,
) {
    val total get() = used + adds

    companion object {
        const val GB = 1_000_000_000L

        /** Null when [songs] can be preloaded as they are. [room] is what the phone can still take. */
        fun of(cache: SongCache, songs: Collection<NasItem>, threshold: Long, room: Long, steps: List<Int>): Above? {
            val adds = OnPhone.of(songs, cache, null).missing
            val used = cache.used
            val over = maxOf(used + adds - threshold, adds - room)
            if (adds == 0L || over <= 0) return null
            val raise = if (adds > room) null else steps.firstOrNull { it * GB >= used + adds } ?: ((used + adds + 10 * GB - 1) / (10 * GB) * 10).toInt()
            // A song that leaves gives back its start and its end, for its tags and its cover.
            return Above(used, adds, threshold, raise, cache.media.unused(over + over / 10, songs.mapTo(HashSet(), NasItem::version)))
        }
    }
}
