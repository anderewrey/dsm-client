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
    /// Number of albums in the library, not in this page.
    pub total: u32,
    pub offset: u32,
    pub albums: Vec<Album>,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct Song {
    pub id: String,
    pub title: String,
    pub artist: String,
    pub album: String,
    pub album_artist: String,
    pub disc: Option<u32>,
    pub track: Option<u32>,
    pub duration_seconds: u32,
    /// As DSM names it, e.g. `mp3` or `flac`.
    pub codec: String,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct SongPage {
    /// Number of songs in the album, not in this page.
    pub total: u32,
    pub offset: u32,
    pub songs: Vec<Song>,
}

/// DSM writes 0 for an unknown number.
fn known(n: u32) -> Option<u32> {
    (n != 0).then_some(n)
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
        }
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

impl From<audio::Page<audio::Song>> for SongPage {
    fn from(p: audio::Page<audio::Song>) -> Self {
        SongPage {
            total: p.total,
            offset: p.offset,
            songs: p.items.into_iter().map(Into::into).collect(),
        }
    }
}
