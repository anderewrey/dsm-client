// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

//! Audio Station as typed calls. Thin and stateless: the session lives in [`dsm_core::Client`].
//!
//! Shapes come from the captured fixtures `as_*`; filters and sort keys are *reported* by other
//! clients (see `spec/sources.md`).

use dsm_core::{Client, DsmError};
use serde::de::DeserializeOwned;
use serde::{Deserialize, Deserializer};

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
    #[serde(default, deserialize_with = "null_is_missing")]
    additional: Additional,
}

#[derive(Debug, Clone, Default, PartialEq, Eq, Deserialize)]
#[serde(default)]
struct Additional {
    #[serde(deserialize_with = "null_is_missing")]
    song_tag: SongTag,
    #[serde(deserialize_with = "null_is_missing")]
    song_audio: SongAudio,
}

#[derive(Debug, Clone, Default, PartialEq, Eq, Deserialize)]
#[serde(default)]
pub struct SongTag {
    #[serde(deserialize_with = "null_is_missing")]
    pub artist: String,
    #[serde(deserialize_with = "null_is_missing")]
    pub album: String,
    #[serde(deserialize_with = "null_is_missing")]
    pub album_artist: String,
    #[serde(deserialize_with = "null_is_missing")]
    pub disc: u32,
    #[serde(deserialize_with = "null_is_missing")]
    pub track: u32,
}

#[derive(Debug, Clone, Default, PartialEq, Eq, Deserialize)]
#[serde(default)]
pub struct SongAudio {
    /// Seconds.
    #[serde(deserialize_with = "null_is_missing")]
    pub duration: u32,
    #[serde(deserialize_with = "null_is_missing")]
    pub codec: String,
    /// Bytes.
    #[serde(deserialize_with = "null_is_missing")]
    pub filesize: u64,
}

/// One song with a `null` must not hide the whole page it is in.
fn null_is_missing<'de, D, T>(from: D) -> Result<T, D::Error>
where
    D: Deserializer<'de>,
    T: Deserialize<'de> + Default,
{
    Ok(Option::deserialize(from)?.unwrap_or_default())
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

/// A page as DSM sends it: each API has its own name for the items.
#[derive(Deserialize)]
struct Listed<T> {
    total: u32,
    offset: u32,
    #[serde(
        alias = "albums",
        alias = "artists",
        alias = "playlists",
        alias = "songs"
    )]
    items: Vec<T>,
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

/// One page of a list of the whole library. `more`: the parameters of this list only.
async fn list<T: DeserializeOwned>(
    client: &Client,
    api: &str,
    version: u32,
    offset: u32,
    limit: u32,
    more: &[(&str, &str)],
) -> Result<Page<T>, DsmError> {
    let (offset, limit) = (offset.to_string(), limit.to_string());
    let paging = [
        ("offset", offset.as_str()),
        ("limit", &limit),
        ("library", "all"),
    ];
    let params = [&paging, more].concat();
    let listed: Listed<T> = client.call(api, version, "list", &params).await?;
    Ok(Page {
        total: listed.total,
        offset: listed.offset,
        items: listed.items,
    })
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
    let mut more = vec![("sort_by", "name"), ("sort_direction", "ASC")];
    more.extend(artist.map(|name| ("artist", name)));
    list(client, ALBUM, 3, offset, limit, &more).await
}

/// Artists of the whole library. Seen on a NAS (`spec/sources.md`), no fixture yet.
pub async fn list_artists(
    client: &Client,
    offset: u32,
    limit: u32,
) -> Result<Page<Artist>, DsmError> {
    list(client, ARTIST, 4, offset, limit, &[]).await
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
    let more = [
        ("album", album),
        ("album_artist", album_artist),
        ("additional", "song_tag,song_audio"),
    ];
    let mut page: Page<Song> = list(client, SONG, 3, offset, limit, &more).await?;
    page.items.sort_by_key(|s| (s.tag().disc, s.tag().track));
    Ok(page)
}

/// Every song of the library, in the order of DSM: the fastest way to know all its folders too, from the paths. A page may be
/// large: 1000 songs took 0.8 s (*verified*, 7642 songs).
pub async fn list_all_songs(
    client: &Client,
    offset: u32,
    limit: u32,
) -> Result<Page<Song>, DsmError> {
    let more = [("additional", "song_tag,song_audio")];
    list(client, SONG, 3, offset, limit, &more).await
}

/// Folders and songs directly in a folder, by title. Without `folder_id`, those at the top of the library.
/// `total` counts both.
pub async fn list_folder(
    client: &Client,
    folder_id: Option<&str>,
    offset: u32,
    limit: u32,
) -> Result<Page<FolderItem>, DsmError> {
    let mut more = vec![
        ("additional", "song_tag,song_audio"),
        ("sort_by", "title"),
        ("sort_direction", "ASC"),
    ];
    more.extend(folder_id.map(|id| ("id", id)));
    list(client, FOLDER, 3, offset, limit, &more).await
}

/// Playlists of the account and shared ones, in the order of DSM.
pub async fn list_playlists(
    client: &Client,
    offset: u32,
    limit: u32,
) -> Result<Page<Playlist>, DsmError> {
    list(client, PLAYLIST, 3, offset, limit, &[]).await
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
