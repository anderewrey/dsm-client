// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.app

import io.github.anderewrey.dsmclient.Album
import io.github.anderewrey.dsmclient.CoverOf
import io.github.anderewrey.dsmclient.DsmClient
import io.github.anderewrey.dsmclient.Folder
import io.github.anderewrey.dsmclient.Playlist
import io.github.anderewrey.dsmclient.Song
import java.text.Normalizer
import java.util.Locale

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
    suspend fun inside(dsm: DsmClient, of: Told): Answer = ask(dsm, of).let { Answer(ordered(of, it.items), it.total) }

    /**
     * As a player lists files: a name that begins with "()" comes first. Audio Station sorts as if such signs were not there. Folders
     * before songs, and songs by the name of their file, which is the one shown. What is in an album or a playlist has its own order.
     */
    fun ordered(of: Told, items: List<Told>): List<Told> = when (of.kind) {
        Told.Kind.ALBUM, Told.Kind.PLAYLIST -> items
        else -> items.map { Triple(it.kind != Told.Kind.FOLDER, plain(if (it.kind == Told.Kind.SONG) it.name else it.title), it) }
            .sortedWith(compareBy({ it.first }, { it.second })).map { it.third }
    }

    /** Without case or accents. */
    private fun plain(name: String) = Normalizer.normalize(name, Normalizer.Form.NFD).replace(MARKS, "").lowercase(Locale.ROOT)

    private val MARKS = Regex("\\p{Mn}+")

    private suspend fun ask(dsm: DsmClient, of: Told): Answer = when (of.kind) {
        Told.Kind.FOLDER -> all { from -> dsm.listFolder(of.id.ifEmpty { null }, from, PAGE).run { folders.map(::Told) + songs.map(::Told) to total } }
        Told.Kind.ALBUMS -> all { from -> dsm.listAlbums(from, PAGE).run { albums.map(::Told) to total } }
        Told.Kind.ARTISTS -> all { from -> dsm.listArtists(from, PAGE).run { artists.map { Told(Told.Kind.ARTIST, it.name) } to total } }
        Told.Kind.ARTIST -> all { from -> dsm.listArtistAlbums(of.title, from, PAGE).run { albums.map(::Told) to total } }
        Told.Kind.ALBUM -> all { from -> dsm.listSongs(of.title, of.albumArtist, from, PAGE).run { songs.map(::Told) to total } }
        Told.Kind.PLAYLISTS -> all { from -> dsm.listPlaylists(from, PAGE).run { playlists.map(::Told) to total } }
        Told.Kind.PLAYLIST -> all { from -> dsm.listPlaylistSongs(of.id, from, PAGE).run { songs.map(::Told) to total } }
        Told.Kind.TOP, Told.Kind.SONG -> Answer(emptyList(), 0)
    }

    /** The same from the list on the phone, when the NAS does not answer. Null for what that list does not tell. */
    fun local(catalog: Catalog, of: Told): Answer? {
        fun albums(songs: List<Song>) = songs.map { it.album to it.albumArtist }.distinct()
            .map { (name, artist) -> Told(Told.Kind.ALBUM, name, albumArtist = artist) }
        val items = when (of.kind) {
            Told.Kind.FOLDER -> {
                val folders = LinkedHashMap<String, Told>()
                val songs = ArrayList<Told>()
                if (of.path.isEmpty()) catalog.tops.forEach { (path, name) -> folders[path] = Told(Told.Kind.FOLDER, name, path = path) }
                for (song in catalog.songs) {
                    if (of.path.isEmpty()) {
                        if (catalog.folderOf(song.path) == "") songs += Told(song)
                    } else if (song.path.startsWith("${of.path}/")) {
                        val rest = song.path.substring(of.path.length + 1)
                        if ('/' !in rest) songs += Told(song)
                        else rest.substringBefore('/').let { folders.getOrPut(it) { Told(Told.Kind.FOLDER, it, path = "${of.path}/$it") } }
                    }
                }
                folders.values + songs
            }
            Told.Kind.ALBUMS -> albums(catalog.songs)
            Told.Kind.ARTISTS -> catalog.songs.map { it.albumArtist }.distinct().map { Told(Told.Kind.ARTIST, it) }
            Told.Kind.ARTIST -> albums(catalog.songs.filter { it.albumArtist == of.title || it.artist == of.title })
            Told.Kind.ALBUM -> catalog.songs.filter { it.album == of.title && it.albumArtist == of.albumArtist }.sortedBy { it.path }.map { Told(it) }
            else -> return null
        }
        return Answer(ordered(of, items), items.size)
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
