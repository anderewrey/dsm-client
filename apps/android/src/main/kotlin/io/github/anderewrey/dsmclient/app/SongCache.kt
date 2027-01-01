// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.app

/**
 * The one cache of the songs that the user sees, within one [limit]: the parts of all songs that a scan and a cover need
 * ([scan]), and the songs played ([media]).
 *
 * When room is needed, what is missed least leaves first: the places that only served a scan already done, then the songs
 * played least recently, then the starts and the ends, with the tags and the covers. A tenth of the room at once.
 *
 * Nothing is kept twice: a song that is whole gives up its parts, and gets back its start and its end when it leaves.
 */
class SongCache(
    val scan: ScanStore, val media: MediaStore,
    private val now: () -> Long = System::currentTimeMillis,
    /** What the cache may take, while it takes [used]. */
    private val most: (used: Long) -> Long,
) {
    val used get() = scan.used + media.used

    /** For now: less when the phone is short of room. */
    val limit get() = most(used)

    /** What [scan] could take if the songs played left. */
    val scanLimit get() = limit - media.busy

    init {
        media.whole = scan::hold
        media.leaves = scan::back
        scan.holdOnly(media.wholeNames())
    }

    /** Makes room for [bytes] more of the [song] played. False when it cannot be. */
    @Synchronized
    fun roomToPlay(song: NasItem, bytes: Long): Boolean {
        val limit = limit
        if (bytes > limit - media.busy) return false // Nothing leaves for nothing.
        return free(bytes, limit, song, Long.MAX_VALUE) || scan.leave(bytes, limit - media.used)
    }

    /** The same for a song that is not played yet. Nothing used [since] leaves for it, nor any tag or cover. */
    @Synchronized
    fun roomToPreload(song: NasItem, bytes: Long, since: Long): Boolean {
        val limit = limit
        return bytes <= limit - media.busy && free(bytes, limit, song, since)
    }

    /** What the user can hear of a song without the NAS. */
    enum class Here { WHOLE, PART, NOT }

    fun here(song: NasItem) = if (media.hasWhole(song)) Here.WHOLE else if (media.bytesOf(song) > 0) Here.PART else Here.NOT

    /** The sound of a song leaves. Its tags and its cover stay. */
    @Synchronized
    fun clear(song: NasItem) = media.remove(song)

    /** The same for songs not used for long. */
    @Synchronized
    fun clear(unused: MediaStore.Unused) = media.remove(unused)

    /** The same for parts of [song], to prepare it. */
    @Synchronized
    fun roomToScan(song: NasItem, bytes: Long): Boolean {
        val limit = limit
        return free(bytes, limit, song, scan.usedAt(song) ?: Long.MAX_VALUE) || scan.room(song, bytes, limit - media.used)
    }

    private fun free(bytes: Long, limit: Long, song: NasItem, playedBefore: Long): Boolean {
        if (used + bytes <= limit) return true
        val missing = { used + bytes > limit - limit / 10 }
        scan.trim(Long.MAX_VALUE, missing)
        media.leave(song, playedBefore, missing)
        return used + bytes <= limit
    }

    /** Forgets the songs that are not on the NAS any more, and what only served a scan that is over. Then makes room. */
    @Synchronized
    fun tidy(songs: Collection<NasItem>) {
        media.clean(songs)
        scan.clean(songs)
        scan.trim(now() - SCAN_MS)
        val limit = limit
        if (used <= limit) return
        val missing = { used > limit - limit / 10 }
        media.leave(null, Long.MAX_VALUE, missing)
        if (used > limit) scan.leave(0, limit - media.used)
    }

    /** Everything leaves. What was scanned is still known. */
    @Synchronized
    fun clear() {
        media.clear()
        scan.empty()
    }

    private companion object {
        /** A player may go twice over the songs of one scan. */
        const val SCAN_MS = 3_600_000L
    }
}
