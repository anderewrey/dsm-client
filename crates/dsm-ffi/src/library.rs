// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

//! Audio Station records as apps see them.

use dsm_audiostation as audio;

/// An album. DSM gives albums no id: the pair (`name`, `album_artist`) identifies one.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct Album {
    pub name: String,
    pub album_artist: String,
    pub year: Option<u32>,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct AlbumPage {
    /// Number of albums of the library or of the artist, not in this page.
    pub total: u32,
    pub offset: u32,
    pub albums: Vec<Album>,
}

/// An artist. DSM gives nothing but the name, which may be empty.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct Artist {
    pub name: String,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct ArtistPage {
    /// Number of artists in the library, not in this page.
    pub total: u32,
    pub offset: u32,
    pub artists: Vec<Artist>,
}

/// What a cover is asked for.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Enum)]
pub enum CoverOf {
    Song { id: String },
    Folder { id: String },
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct Song {
    pub id: String,
    /// The file's name without its extension when the file has no title.
    pub title: String,
    pub artist: String,
    pub album: String,
    pub album_artist: String,
    pub disc: Option<u32>,
    pub track: Option<u32>,
    pub duration_seconds: u32,
    /// As DSM names it, e.g. `mp3` or `flac`.
    pub codec: String,
    /// On the NAS, from the shared folder: `/music/…/name.mp3`. Tags may be wrong or missing, this is not.
    pub path: String,
    /// Bytes. `None` if DSM does not know.
    pub file_size: Option<u64>,
}

/// A folder of the library.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct Folder {
    pub id: String,
    pub name: String,
    pub path: String,
}

/// Part of what a folder holds. DSM lists the folders first, then the songs, in one sequence: the next page
/// starts at `offset` + the folders and songs of this one.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FolderPage {
    /// Number of folders and songs directly in the folder, not in this page.
    pub total: u32,
    pub offset: u32,
    pub folders: Vec<Folder>,
    pub songs: Vec<Song>,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct SongPage {
    /// Number of songs in the album, playlist or library, not in this page.
    pub total: u32,
    pub offset: u32,
    pub songs: Vec<Song>,
}

/// A playlist made in Audio Station, by this account or shared.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct Playlist {
    /// One that contains `__SYNO_` is made by Audio Station itself: apps usually hide it.
    pub id: String,
    pub name: String,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct PlaylistPage {
    /// Number of playlists, not in this page.
    pub total: u32,
    pub offset: u32,
    pub playlists: Vec<Playlist>,
}

/// DSM writes 0 for an unknown number.
fn known<N: Default + PartialEq>(n: N) -> Option<N> {
    (n != N::default()).then_some(n)
}

impl From<audio::Album> for Album {
    fn from(a: audio::Album) -> Self {
        Album {
            name: a.name,
            album_artist: a.album_artist,
            year: known(a.year),
        }
    }
}

impl From<audio::Song> for Song {
    fn from(s: audio::Song) -> Self {
        let (tag, audio) = (s.tag().clone(), s.audio().clone());
        Song {
            id: s.id,
            title: s.title,
            artist: tag.artist,
            album: tag.album,
            album_artist: tag.album_artist,
            disc: known(tag.disc),
            track: known(tag.track),
            duration_seconds: audio.duration,
            codec: audio.codec,
            path: s.path,
            file_size: known(audio.filesize),
        }
    }
}

impl From<audio::Page<audio::FolderItem>> for FolderPage {
    fn from(p: audio::Page<audio::FolderItem>) -> Self {
        let mut page = FolderPage {
            total: p.total,
            offset: p.offset,
            folders: Vec::new(),
            songs: Vec::new(),
        };
        for item in p.items {
            match item {
                audio::FolderItem::Folder(f) => page.folders.push(Folder {
                    id: f.id,
                    name: f.name,
                    path: f.path,
                }),
                audio::FolderItem::Song(s) => page.songs.push(s.into()),
            }
        }
        page
    }
}

impl From<audio::Page<audio::Album>> for AlbumPage {
    fn from(p: audio::Page<audio::Album>) -> Self {
        AlbumPage {
            total: p.total,
            offset: p.offset,
            albums: p.items.into_iter().map(Into::into).collect(),
        }
    }
}

impl From<audio::Page<audio::Artist>> for ArtistPage {
    fn from(p: audio::Page<audio::Artist>) -> Self {
        let artists = p.items.into_iter().map(|a| Artist { name: a.name });
        ArtistPage {
            total: p.total,
            offset: p.offset,
            artists: artists.collect(),
        }
    }
}

impl From<CoverOf> for audio::CoverOf {
    fn from(of: CoverOf) -> Self {
        match of {
            CoverOf::Song { id } => audio::CoverOf::Song(id),
            CoverOf::Folder { id } => audio::CoverOf::Folder(id),
        }
    }
}

impl From<audio::Page<audio::Playlist>> for PlaylistPage {
    fn from(p: audio::Page<audio::Playlist>) -> Self {
        let playlists = p.items.into_iter().map(|p| Playlist {
            id: p.id,
            name: p.name,
        });
        PlaylistPage {
            total: p.total,
            offset: p.offset,
            playlists: playlists.collect(),
        }
    }
}

impl From<audio::Page<audio::Song>> for SongPage {
    fn from(p: audio::Page<audio::Song>) -> Self {
        SongPage {
            total: p.total,
            offset: p.offset,
            songs: p.items.into_iter().map(Into::into).collect(),
        }
    }
}
