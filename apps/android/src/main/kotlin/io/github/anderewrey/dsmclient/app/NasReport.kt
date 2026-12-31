// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.app

import io.github.anderewrey.dsmclient.Album
import io.github.anderewrey.dsmclient.CoverOf
import io.github.anderewrey.dsmclient.DsmClient
import io.github.anderewrey.dsmclient.Folder
import io.github.anderewrey.dsmclient.Playlist
import io.github.anderewrey.dsmclient.Song

/** Something Audio Station tells of. [facts] are the names of what it says, with the values. */
class Told(
    val kind: Kind,
    val title: String,
    val id: String = "",
    val path: String = "",
    val albumArtist: String = "",
    val facts: List<Pair<Int, String>> = emptyList(),
) {
    enum class Kind { TOP, FOLDER, SONG, ALBUMS, ALBUM, ARTISTS, ARTIST, PLAYLISTS, PLAYLIST }

    constructor(folder: Folder) : this(Kind.FOLDER, folder.name, folder.id, folder.path, facts = listOf(R.string.fact_path to folder.path, R.string.fact_id to folder.id))

    constructor(album: Album) : this(Kind.ALBUM, album.name, albumArtist = album.albumArtist)

    constructor(playlist: Playlist) : this(Kind.PLAYLIST, playlist.name, playlist.id)

    constructor(song: Song) : this(
        Kind.SONG, song.title, song.id, song.path,
        facts = listOf(
            R.string.fact_path to song.path, R.string.fact_title to song.title, R.string.fact_artist to song.artist, R.string.fact_album to song.album,
            R.string.fact_album_artist to song.albumArtist, R.string.fact_disc to "${song.disc ?: ""}", R.string.fact_track to "${song.track ?: ""}",
            R.string.fact_seconds to "${song.durationSeconds}", R.string.fact_codec to song.codec, R.string.fact_bytes to "${song.fileSize ?: ""}",
            R.string.fact_id to song.id,
        ),
    )

    /** The name that the players see. */
    val name get() = if (path.isEmpty()) title else path.substringAfterLast('/')

    /** Null if Audio Station is not asked for a cover of this kind. */
    val cover: CoverOf? = when {
        id.isEmpty() -> null
        kind == Kind.SONG -> CoverOf.Song(id)
        kind == Kind.FOLDER -> CoverOf.Folder(id)
        else -> null
    }
}

/** An answer of the NAS, asked just now. */
class Answer(val items: List<Told>, val total: Int)

/** Asks Audio Station itself, never what the phone keeps. */
object NasReport {
    suspend fun inside(dsm: DsmClient, of: Told): Answer = when (of.kind) {
        Told.Kind.FOLDER -> all { from -> dsm.listFolder(of.id.ifEmpty { null }, from, PAGE).run { folders.map(::Told) + songs.map(::Told) to total } }
        Told.Kind.ALBUMS -> all { from -> dsm.listAlbums(from, PAGE).run { albums.map(::Told) to total } }
        Told.Kind.ARTISTS -> all { from -> dsm.listArtists(from, PAGE).run { artists.map { Told(Told.Kind.ARTIST, it.name) } to total } }
        Told.Kind.ARTIST -> all { from -> dsm.listArtistAlbums(of.title, from, PAGE).run { albums.map(::Told) to total } }
        Told.Kind.ALBUM -> all { from -> dsm.listSongs(of.title, of.albumArtist, from, PAGE).run { songs.map(::Told) to total } }
        Told.Kind.PLAYLISTS -> all { from -> dsm.listPlaylists(from, PAGE).run { playlists.map(::Told) to total } }
        Told.Kind.PLAYLIST -> all { from -> dsm.listPlaylistSongs(of.id, from, PAGE).run { songs.map(::Told) to total } }
        Told.Kind.TOP, Told.Kind.SONG -> Answer(emptyList(), 0)
    }

    /** Every page, until one is empty or the total is reached. */
    suspend fun all(page: suspend (from: UInt) -> Pair<List<Told>, UInt>): Answer {
        val items = ArrayList<Told>()
        while (true) {
            val (more, total) = page(items.size.toUInt())
            items += more
            if (more.isEmpty() || items.size >= total.toInt()) return Answer(items, total.toInt())
        }
    }

    /** What one side has and the other does not. */
    fun differences(told: List<String>, offered: List<String>): Pair<List<String>, List<String>> {
        val left = offered.toMutableList()
        val missing = told.filterNot { left.remove(it) }
        return missing to left
    }

    private const val PAGE = 1000u
}
