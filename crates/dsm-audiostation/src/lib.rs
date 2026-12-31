// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

//! Audio Station as typed calls. Thin and stateless: the session lives in [`dsm_core::Client`].
//!
//! Shapes come from the captured fixtures `as_*`; filters and sort keys are *reported* by other
//! clients (see `spec/sources.md`).

use dsm_core::{Client, DsmError};
use serde::Deserialize;

const ALBUM: &str = "SYNO.AudioStation.Album";
const ARTIST: &str = "SYNO.AudioStation.Artist";
const COVER: &str = "SYNO.AudioStation.Cover";
const FOLDER: &str = "SYNO.AudioStation.Folder";
const PLAYLIST: &str = "SYNO.AudioStation.Playlist";
const SONG: &str = "SYNO.AudioStation.Song";
const STREAM: &str = "SYNO.AudioStation.Stream";

/// The APIs used here, to be given to [`Client::new`].
pub const APIS: &[&str] = &[ALBUM, ARTIST, COVER, FOLDER, PLAYLIST, SONG, STREAM];

/// Part of a list, with the size of the whole.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Page<T> {
    pub total: u32,
    pub offset: u32,
    pub items: Vec<T>,
}

/// An album. DSM gives albums no id: the pair (`name`, `album_artist`) identifies one.
#[derive(Debug, Clone, PartialEq, Eq, Deserialize)]
pub struct Album {
    pub name: String,
    #[serde(default)]
    pub album_artist: String,
    /// 0 when unknown.
    #[serde(default)]
    pub year: u32,
}

/// An artist. DSM gives nothing but the name, which may be empty.
#[derive(Debug, Clone, PartialEq, Eq, Deserialize)]
pub struct Artist {
    pub name: String,
}

/// What a cover is asked for, by the id DSM gives it.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum CoverOf {
    Song(String),
    Folder(String),
}

/// A song with its tags. Missing tags are empty strings or 0, as DSM sends them.
#[derive(Debug, Clone, PartialEq, Eq, Deserialize)]
pub struct Song {
    pub id: String,
    /// The file's name without its extension when the file has no title.
    pub title: String,
    /// On the NAS, from the shared folder: `/music/…/name.mp3`.
    #[serde(default)]
    pub path: String,
    #[serde(default)]
    additional: Additional,
}

#[derive(Debug, Clone, Default, PartialEq, Eq, Deserialize)]
#[serde(default)]
struct Additional {
    song_tag: SongTag,
    song_audio: SongAudio,
}

#[derive(Debug, Clone, Default, PartialEq, Eq, Deserialize)]
#[serde(default)]
pub struct SongTag {
    pub artist: String,
    pub album: String,
    pub album_artist: String,
    pub disc: u32,
    pub track: u32,
}

#[derive(Debug, Clone, Default, PartialEq, Eq, Deserialize)]
#[serde(default)]
pub struct SongAudio {
    /// Seconds.
    pub duration: u32,
    pub codec: String,
    /// Bytes.
    pub filesize: u64,
}

impl Song {
    pub fn tag(&self) -> &SongTag {
        &self.additional.song_tag
    }

    pub fn audio(&self) -> &SongAudio {
        &self.additional.song_audio
    }
}

/// A folder of the library.
#[derive(Debug, Clone, PartialEq, Eq, Deserialize)]
pub struct Folder {
    pub id: String,
    #[serde(rename = "title")]
    pub name: String,
    #[serde(default)]
    pub path: String,
}

/// What a folder holds: other folders first, then songs.
#[derive(Debug, Clone, PartialEq, Eq, Deserialize)]
#[serde(tag = "type")]
pub enum FolderItem {
    #[serde(rename = "folder")]
    Folder(Folder),
    #[serde(rename = "file")]
    Song(Song),
}

/// A playlist made in Audio Station, by this account or shared.
#[derive(Debug, Clone, PartialEq, Eq, Deserialize)]
pub struct Playlist {
    /// `playlist_shared_normal/3`. One that contains `__SYNO_` is made by Audio Station itself.
    pub id: String,
    pub name: String,
}

#[derive(Deserialize)]
struct PlaylistList {
    total: u32,
    offset: u32,
    playlists: Vec<Playlist>,
}

#[derive(Deserialize)]
struct PlaylistInfo {
    playlists: Vec<PlaylistDetails>,
}

#[derive(Deserialize)]
struct PlaylistDetails {
    additional: Option<PlaylistSongs>,
}

#[derive(Deserialize)]
struct PlaylistSongs {
    songs: Vec<Song>,
    songs_total: u32,
}

#[derive(Deserialize)]
struct FolderList {
    total: u32,
    offset: u32,
    items: Vec<FolderItem>,
}

#[derive(Deserialize)]
struct AlbumList {
    total: u32,
    offset: u32,
    albums: Vec<Album>,
}

#[derive(Deserialize)]
struct ArtistList {
    total: u32,
    offset: u32,
    artists: Vec<Artist>,
}

#[derive(Deserialize)]
struct SongList {
    total: u32,
    offset: u32,
    songs: Vec<Song>,
}

/// Albums of the whole library, by name.
pub async fn list_albums(
    client: &Client,
    offset: u32,
    limit: u32,
) -> Result<Page<Album>, DsmError> {
    albums(client, None, offset, limit).await
}

/// Albums of one artist, by name. The filter is *reported* by other clients: no fixture yet.
pub async fn list_artist_albums(
    client: &Client,
    artist: &str,
    offset: u32,
    limit: u32,
) -> Result<Page<Album>, DsmError> {
    albums(client, Some(artist), offset, limit).await
}

async fn albums(
    client: &Client,
    artist: Option<&str>,
    offset: u32,
    limit: u32,
) -> Result<Page<Album>, DsmError> {
    let (offset, limit) = (offset.to_string(), limit.to_string());
    let mut params = vec![
        ("offset", offset.as_str()),
        ("limit", &limit),
        ("library", "all"),
        ("sort_by", "name"),
        ("sort_direction", "ASC"),
    ];
    params.extend(artist.map(|name| ("artist", name)));
    let list: AlbumList = client.call(ALBUM, 3, "list", &params).await?;
    Ok(Page {
        total: list.total,
        offset: list.offset,
        items: list.albums,
    })
}

/// Artists of the whole library. Seen on a NAS (`spec/sources.md`), no fixture yet.
pub async fn list_artists(
    client: &Client,
    offset: u32,
    limit: u32,
) -> Result<Page<Artist>, DsmError> {
    let (offset, limit) = (offset.to_string(), limit.to_string());
    let params = [
        ("offset", offset.as_str()),
        ("limit", &limit),
        ("library", "all"),
    ];
    let list: ArtistList = client.call(ARTIST, 4, "list", &params).await?;
    Ok(Page {
        total: list.total,
        offset: list.offset,
        items: list.artists,
    })
}

/// Songs of one album. Each page is in disc and track order; ask for the whole album at once to have
/// all of it in order.
pub async fn list_songs(
    client: &Client,
    album: &str,
    album_artist: &str,
    offset: u32,
    limit: u32,
) -> Result<Page<Song>, DsmError> {
    let (offset, limit) = (offset.to_string(), limit.to_string());
    let mut list: SongList = client
        .call(
            SONG,
            3,
            "list",
            &[
                ("album", album),
                ("album_artist", album_artist),
                ("offset", &offset),
                ("limit", &limit),
                ("library", "all"),
                ("additional", "song_tag,song_audio"),
            ],
        )
        .await?;
    list.songs.sort_by_key(|s| (s.tag().disc, s.tag().track));
    Ok(Page {
        total: list.total,
        offset: list.offset,
        items: list.songs,
    })
}

/// Every song of the library, in the order of DSM: the fastest way to know all its folders too, from the paths. A page may be
/// large: 1000 songs took 0.8 s (*verified*, 7642 songs).
pub async fn list_all_songs(
    client: &Client,
    offset: u32,
    limit: u32,
) -> Result<Page<Song>, DsmError> {
    let (offset, limit) = (offset.to_string(), limit.to_string());
    let params = [
        ("offset", offset.as_str()),
        ("limit", &limit),
        ("library", "all"),
        ("additional", "song_tag,song_audio"),
    ];
    let list: SongList = client.call(SONG, 3, "list", &params).await?;
    Ok(Page {
        total: list.total,
        offset: list.offset,
        items: list.songs,
    })
}

/// Folders and songs directly in a folder, by title. Without `folder_id`, those at the top of the library.
/// `total` counts both.
pub async fn list_folder(
    client: &Client,
    folder_id: Option<&str>,
    offset: u32,
    limit: u32,
) -> Result<Page<FolderItem>, DsmError> {
    let (offset, limit) = (offset.to_string(), limit.to_string());
    let mut params = vec![
        ("offset", offset.as_str()),
        ("limit", &limit),
        ("library", "all"),
        ("additional", "song_tag,song_audio"),
        ("sort_by", "title"),
        ("sort_direction", "ASC"),
    ];
    params.extend(folder_id.map(|id| ("id", id)));
    let list: FolderList = client.call(FOLDER, 3, "list", &params).await?;
    Ok(Page {
        total: list.total,
        offset: list.offset,
        items: list.items,
    })
}

/// Playlists of the account and shared ones, in the order of DSM.
pub async fn list_playlists(
    client: &Client,
    offset: u32,
    limit: u32,
) -> Result<Page<Playlist>, DsmError> {
    let (offset, limit) = (offset.to_string(), limit.to_string());
    let params = [
        ("offset", offset.as_str()),
        ("limit", &limit),
        ("library", "all"),
    ];
    let list: PlaylistList = client.call(PLAYLIST, 3, "list", &params).await?;
    Ok(Page {
        total: list.total,
        offset: list.offset,
        items: list.playlists,
    })
}

/// Songs of a playlist, in its order. The same song may come more than once.
///
/// The shape of this answer is *reported* by another client: no fixture yet (`docs/plan.md`, step 4f).
pub async fn list_playlist_songs(
    client: &Client,
    playlist_id: &str,
    offset: u32,
    limit: u32,
) -> Result<Page<Song>, DsmError> {
    let library = if playlist_id.starts_with("playlist_shared") {
        "shared"
    } else {
        "personal"
    };
    let (from, limit) = (offset.to_string(), limit.to_string());
    let info: PlaylistInfo = client
        .call(
            PLAYLIST,
            3,
            "getinfo",
            &[
                ("id", playlist_id),
                ("library", library),
                ("songs_offset", &from),
                ("songs_limit", &limit),
                // DSM only counts the songs when it is asked for them too.
                (
                    "additional",
                    "songs,songs_total,songs_song_tag,songs_song_audio",
                ),
            ],
        )
        .await?;
    let songs = info.playlists.into_iter().next().and_then(|p| p.additional);
    let (items, total) = songs.map_or((Vec::new(), 0), |s| (s.songs, s.songs_total));
    Ok(Page {
        total,
        offset,
        items,
    })
}

/// URL of the original file of a song, for the app's player. **It contains the session id**: do
/// not log it, store it or hand it to another app. It stops working when the session ends.
pub fn stream_url(client: &Client, song_id: &str) -> Result<String, DsmError> {
    client
        .authenticated_url(STREAM, 2, "stream", &[("id", song_id)])
        .map(String::from)
}

/// URL of a cover. **It contains the session id**, as [`stream_url`] does.
///
/// DSM answers HTTP 404 when there is none. A folder without an image file may get the cover of one of its songs.
pub fn cover_url(client: &Client, of: &CoverOf) -> Result<String, DsmError> {
    let (method, id) = match of {
        CoverOf::Song(id) => ("getsongcover", id),
        CoverOf::Folder(id) => ("getfoldercover", id),
    };
    client
        .authenticated_url(COVER, 3, method, &[("id", id)])
        .map(String::from)
}
