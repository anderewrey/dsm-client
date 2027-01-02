// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

//! A made-up collection that real players can scan, show and play: MP3 files with tags and covers, tones that tell the song and
//! the second, no two places alike. Tests can make the NAS fail while a player reads them.

use std::sync::{LazyLock, Mutex};
use std::time::Duration;

use serde_json::{Value, json};

use crate::{Reply, Request};

/// 320 kbit/s at 44.1 kHz.
const FRAME: usize = 1044;
const FRAMES_PER_SECOND: f64 = 44_100.0 / 1152.0;

/// As many songs as the collection of the author, ten per album and ten albums per artist, in `/music/Large`.
const MANY: usize = 7600;

/// The file of each of them: 3 s, without a cover.
static SMALL: LazyLock<Vec<u8>> = LazyLock::new(|| mp3("Small", &[], 3, 1));

/// Their list, as the NAS tells it.
static LARGE: LazyLock<Vec<Value>> = LazyLock::new(|| {
    (0..MANY)
        .map(|n| {
            let (artist, album) = (format!("Artist {:02}", n / 100), format!("Album {:03}", n / 10));
            let title = format!("Title {n:04}");
            json!({
                "id": format!("music_many_{n}"), "path": format!("/music/Large/{artist}/{album}/{title}.mp3"), "title": title, "type": "file",
                "additional": {
                    "song_audio": {"bitrate": 320_000, "channel": 2, "codec": "mp3", "container": "mp3",
                        "duration": 3, "filesize": SMALL.len(), "frequency": 44_100},
                    "song_tag": {"album": album, "album_artist": artist, "artist": artist, "comment": "",
                        "composer": "", "disc": 0, "genre": "", "track": n % 10 + 1, "year": 0},
                },
            })
        })
        .collect()
});

struct Song {
    id: String,
    path: String,
    title: String,
    seconds: u32,
    file: Vec<u8>,
    cover: Vec<u8>,
}

struct Folder {
    id: String,
    path: String,
    /// Whether it has an image of its own.
    cover: bool,
}

/// How the NAS fails.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum Failure {
    None,
    /// Every connection is cut.
    Down,
    /// Nothing is answered.
    Silent,
}

struct State {
    failure: Failure,
    delay: Duration,
    /// How fast each answer comes, in kB/s: 0 for as fast as it can.
    speed: u64,
    /// As while the NAS indexes its songs again.
    empty: bool,
    /// With [`MANY`] songs more.
    many: bool,
    /// As if no folder had an image.
    bare: bool,
    /// The parts of songs asked for: id, first byte, last byte.
    streams: Vec<(String, u64, u64)>,
}

pub struct Music {
    folders: Vec<Folder>,
    songs: Vec<Song>,
    state: Mutex<State>,
}

impl Music {
    /// `/music/Songs`: ten songs of 30 s, some with a cover, up to a large one. `/music/Songs/Long`: two of 3 min.
    #[allow(clippy::new_without_default)]
    pub fn new() -> Self {
        let folder = |n: u32, path: &str, cover| Folder {
            id: format!("dir_{n}"),
            path: path.to_owned(),
            cover,
        };
        // The side of the square image inside the file: 0 for none, 181 KB for 246, 865 KB for 537.
        let covers = [0, 60, 246, 537, 0, 246, 60, 0, 246, 0];
        let short = (1u32..)
            .zip(covers)
            .map(|(n, side)| song(n, "/music/Songs", 30, side));
        let long = (11..=12).map(|n| song(n, "/music/Songs/Long", 180, 246));
        Self {
            folders: vec![
                folder(1, "/music/Songs", true),
                folder(2, "/music/Songs/Long", false),
            ],
            songs: short.chain(long).collect(),
            state: Mutex::new(State {
                failure: Failure::None,
                delay: Duration::ZERO,
                speed: 0,
                empty: false,
                many: false,
                bare: false,
                streams: Vec::new(),
            }),
        }
    }

    /// The answer to a request about the music, or `None` for the others.
    pub(crate) fn reply(&self, request: &Request) -> Option<Reply> {
        let (id, method) = (request.param("id"), request.param("method"));
        let many = self.state.lock().unwrap().many;
        if many && let Some(reply) = large(request) {
            return Some(reply);
        }
        match (request.path.rsplit('/').next()?, method) {
            ("folder.cgi", "list") => Some(self.folder(request)),
            ("song.cgi", "list") => {
                let (empty, many) = {
                    let state = self.state.lock().unwrap();
                    (state.empty, state.many)
                };
                let songs = self.songs.iter().filter(|_| !empty).map(Song::json);
                let more = LARGE.iter().filter(|_| many).cloned();
                let songs = songs.chain(more).collect();
                Some(page(request, "songs", songs, json!({})))
            }
            ("stream.cgi", "stream") => {
                let song = self.songs.iter().find(|s| s.id == id);
                Some(song.map_or(Reply::status(404), |s| self.stream(s, request)))
            }
            ("cover.cgi", "getsongcover") => {
                let song = self.songs.iter().find(|s| s.id == id);
                Some(image(song.map_or(&[], |s| &s.cover)))
            }
            ("cover.cgi", "getfoldercover") => {
                let bare = self.state.lock().unwrap().bare;
                let known = !bare && self.folders.iter().any(|f| f.id == id && f.cover);
                Some(image(if known { &self.songs[1].cover } else { &[] }))
            }
            _ => None,
        }
    }

    /// Makes `reply` fail as the test asked.
    pub(crate) fn failing(&self, reply: Reply) -> Reply {
        let state = self.state.lock().unwrap();
        match state.failure {
            Failure::None => {
                // All at the end: the app asks for parts that are small beside the delay.
                let transfer = (reply.body.len() as u64).checked_div(state.speed);
                let transfer = Duration::from_millis(transfer.unwrap_or(0));
                let delay = reply.delay + state.delay + transfer;
                reply.after(delay)
            }
            Failure::Down => Reply { cut: true, ..reply },
            Failure::Silent => reply.after(Duration::from_secs(3600)),
        }
    }

    /// The orders of a test, never failing themselves: `/control/set?failure=none|down|silent&delay_ms=…&kb_s=…&songs=all|none|many&covers=all|none`,
    /// `/control/streams` (what was asked since the last time), `/control/file?id=…`.
    pub(crate) fn control(&self, request: &Request) -> Option<Reply> {
        let mut state = self.state.lock().unwrap();
        let answer = match request.path.strip_prefix("/control/")? {
            "set" => {
                match request.param("failure") {
                    "none" => state.failure = Failure::None,
                    "down" => state.failure = Failure::Down,
                    "silent" => state.failure = Failure::Silent,
                    _ => {}
                }
                if let Ok(ms) = request.param("delay_ms").parse() {
                    state.delay = Duration::from_millis(ms);
                }
                if let Ok(speed) = request.param("kb_s").parse() {
                    state.speed = speed;
                }
                match request.param("songs") {
                    "all" => (state.empty, state.many) = (false, false),
                    "none" => state.empty = true,
                    "many" => state.many = true,
                    _ => {}
                }
                match request.param("covers") {
                    "all" => state.bare = false,
                    "none" => state.bare = true,
                    _ => {}
                }
                Value::Null
            }
            "streams" => json!(std::mem::take(&mut state.streams)),
            "file" => {
                let song = self.songs.iter().find(|s| s.id == request.param("id"))?;
                return Some(file("audio/mpeg", &song.file));
            }
            _ => return Some(Reply::status(404)),
        };
        Some(Reply::json(&answer.to_string()))
    }

    fn folder(&self, request: &Request) -> Reply {
        let id = request.param("id");
        let path = match self.folders.iter().find(|f| f.id == id) {
            Some(folder) => &folder.path,
            None if id.is_empty() => "/music",
            None => {
                return Reply::json(r#"{"data":{"items":[],"offset":0,"total":0},"success":true}"#);
            }
        };
        let inside = |other: &str| {
            other
                .rsplit_once('/')
                .is_some_and(|(parent, _)| parent == path)
        };
        let many = self.state.lock().unwrap().many && id.is_empty();
        let large = many.then_some(("dir_large", "/music/Large"));
        let folders = self.folders.iter().map(|f| (&*f.id, &*f.path));
        let folders = folders.filter(|f| inside(f.1)).chain(large).map(|(id, path)| {
            let title = path.rsplit('/').next();
            json!({"id": id, "is_personal": false, "path": path, "title": title, "type": "folder"})
        });
        let songs = self.songs.iter().filter(|s| inside(&s.path));
        let items = folders.chain(songs.map(Song::json)).collect();
        page(request, "items", items, json!({"id": id}))
    }

    fn stream(&self, song: &Song, request: &Request) -> Reply {
        let total = song.file.len() as u64;
        let Some((first, last)) = request.range else {
            return file("audio/mpeg", &song.file);
        };
        let mut state = self.state.lock().unwrap();
        state.streams.push((song.id.clone(), first, last));
        if first >= total {
            return Reply::status(416);
        }
        let last = last.min(total - 1);
        Reply {
            status: 206,
            content_range: format!("bytes {first}-{last}/{total}"),
            ..file("audio/mpeg", &song.file[first as usize..=last as usize])
        }
    }
}

/// What is asked of the [`MANY`] songs alone, or of every album and artist.
fn large(request: &Request) -> Option<Reply> {
    let (id, method) = (request.param("id"), request.param("method"));
    match (request.path.rsplit('/').next()?, method) {
        ("stream.cgi", "stream") if id.starts_with("music_many_") => {
            let total = SMALL.len() as u64;
            let (first, last) = request.range.unwrap_or((0, total));
            let last = last.min(total - 1);
            Some(Reply {
                status: 206,
                content_range: format!("bytes {first}-{last}/{total}"),
                ..file("audio/mpeg", &SMALL[first as usize..=last as usize])
            })
        }
        ("album.cgi", "list") => {
            let albums = (0..MANY / 10).map(|n| {
                json!({"name": format!("Album {n:03}"), "album_artist": format!("Artist {:02}", n / 10), "artist": "",
                    "display_artist": format!("Artist {:02}", n / 10), "year": 0})
            });
            Some(page(request, "albums", albums.collect(), json!({})))
        }
        ("artist.cgi", "list") => {
            let artists = (0..MANY / 100).map(|n| json!({"name": format!("Artist {n:02}")}));
            Some(page(request, "artists", artists.collect(), json!({})))
        }
        ("folder.cgi", "list") if id == "dir_large" => {
            let folders = (0..MANY / 100).map(|n| {
                let (title, path) = (format!("Artist {n:02}"), format!("/music/Large/Artist {n:02}"));
                json!({"id": format!("dir_large_{n}"), "is_personal": false, "path": path, "title": title, "type": "folder"})
            });
            Some(page(request, "items", folders.collect(), json!({"id": id})))
        }
        _ => None,
    }
}

impl Song {
    fn json(&self) -> Value {
        json!({
            "id": self.id, "path": self.path, "title": self.title, "type": "file",
            "additional": {
                "song_audio": {"bitrate": 320_000, "channel": 2, "codec": "mp3", "container": "mp3",
                    "duration": self.seconds, "filesize": self.file.len(), "frequency": 44_100},
                "song_tag": {"album": "Test album", "album_artist": "", "artist": "Test artist", "comment": "",
                    "composer": "", "disc": 0, "genre": "", "track": 0, "year": 0},
            },
        })
    }
}

/// One page of `all`, as the request asks for it.
fn page(request: &Request, name: &str, all: Vec<Value>, more: Value) -> Reply {
    let number = |name| request.param(name).parse().unwrap_or(0);
    let mut data = more;
    data["total"] = all.len().into();
    data["offset"] = number("offset").into();
    let limit = number("limit");
    data[name] = all.into_iter().skip(number("offset")).take(limit).collect();
    Reply::json(&json!({"data": data, "success": true}).to_string())
}

fn file(content_type: &str, bytes: &[u8]) -> Reply {
    Reply {
        content_type: content_type.to_owned(),
        body: bytes.to_vec(),
        ..Reply::status(200)
    }
}

fn image(bytes: &[u8]) -> Reply {
    match bytes {
        [] => Reply::status(404),
        _ => file("image/png", bytes),
    }
}

fn song(n: u32, folder: &str, seconds: u32, side: usize) -> Song {
    let title = format!("Song {n:02}");
    let cover = if side == 0 {
        Vec::new()
    } else {
        png(side, n as u8)
    };
    Song {
        id: format!("music_{n}"),
        path: format!("{folder}/{title}.mp3"),
        file: mp3(&title, &cover, seconds, n),
        title,
        seconds,
        cover,
    }
}

/// An ID3v2.3 tag, then frames that sound: each second has the tone of the song, then that of the second. Their unused bytes hold
/// their number: a byte served from the wrong place shows.
fn mp3(title: &str, cover: &[u8], seconds: u32, seed: u32) -> Vec<u8> {
    let mut tag = Vec::new();
    let mut frame = |id: &[u8], content: &[&[u8]]| {
        let content = content.concat();
        tag.extend_from_slice(id);
        tag.extend_from_slice(&(content.len() as u32).to_be_bytes());
        tag.extend_from_slice(&[0, 0]);
        tag.extend_from_slice(&content);
    };
    frame(b"TIT2", &[b"\0", title.as_bytes()]);
    frame(b"TPE1", &[b"\0", b"Test artist"]);
    frame(b"TALB", &[b"\0", b"Test album"]);
    if !cover.is_empty() {
        frame(b"APIC", &[b"\0image/png\0\x03\0", cover]);
    }
    let size = tag.len() as u32;
    let mut file = b"ID3\x03\0\0".to_vec();
    file.extend([21, 14, 7, 0].map(|shift| (size >> shift) as u8 & 0x7f));
    file.extend(tag);

    let frames = (f64::from(seconds) * FRAMES_PER_SECOND).round() as u32;
    for n in 0..frames {
        let start = file.len();
        // MPEG 1 layer III, no CRC, 320 kbit/s, 44.1 kHz, stereo.
        file.extend([0xff, 0xfb, 0xe0, 0x00]);
        // What is heard tells the song, then the second it is at, modulo 30.
        let at = f64::from(n) / FRAMES_PER_SECOND;
        let tells_song = at.fract() < 0.35;
        file.extend(tone(if tells_song {
            3 + seed
        } else {
            20 + at as u32 % 30
        }));
        let mut noise = seed.wrapping_mul(0x9e37_79b9) ^ n;
        while file.len() < start + FRAME {
            noise = noise.wrapping_mul(1_664_525).wrapping_add(1_013_904_223);
            // Under 0x80, so that nothing looks like the start of a frame.
            file.push((noise >> 24) as u8 & 0x7f);
        }
    }
    file
}

/// The sound of a frame, the same in both channels: a tone of about `n` times 153 Hz at -18 dB. Its side information, then its
/// four parts: `4 * n` coefficients of 0, which take no place, then a 1 with its sign. Nothing looks like the start of a frame.
fn tone(n: u32) -> Vec<u8> {
    let part = format!("{:012b}{:09b}{:08b}{:029b}1", 5, 2 * n, 200, 0);
    let bits = "0".repeat(20) + &part.repeat(4) + &"01110".repeat(4);
    let byte = |bits: &[u8]| {
        bits.iter()
            .enumerate()
            .fold(0, |byte, (i, bit)| byte | (bit & 1) << (7 - i))
    };
    bits.as_bytes().chunks(8).map(byte).collect()
}

/// A square image, not compressed: three bytes per pixel.
fn png(side: usize, color: u8) -> Vec<u8> {
    let mut rows = Vec::new();
    for y in 0..side {
        rows.push(0);
        rows.extend((0..side).flat_map(|x| [color.wrapping_mul(20), x as u8, y as u8]));
    }
    let mut data = vec![0x78, 0x01];
    let mut parts = rows.chunks(0xffff).peekable();
    while let Some(part) = parts.next() {
        let size = part.len() as u16;
        data.push(parts.peek().is_none().into());
        data.extend(size.to_le_bytes());
        data.extend((!size).to_le_bytes());
        data.extend(part);
    }
    let (a, b) = rows.iter().fold((1u32, 0u32), |(a, b), byte| {
        let a = (a + u32::from(*byte)) % 65_521;
        (a, (b + a) % 65_521)
    });
    data.extend((b << 16 | a).to_be_bytes());

    let mut file = b"\x89PNG\r\n\x1a\n".to_vec();
    let mut chunk = |name: &[u8], content: &[u8]| {
        let body = [name, content].concat();
        file.extend((content.len() as u32).to_be_bytes());
        file.extend(&body);
        file.extend(crc(&body).to_be_bytes());
    };
    let side = (side as u32).to_be_bytes();
    chunk(b"IHDR", &[&side[..], &side, &[8, 2, 0, 0, 0]].concat());
    chunk(b"IDAT", &data);
    chunk(b"IEND", &[]);
    file
}

fn crc(bytes: &[u8]) -> u32 {
    !bytes.iter().fold(!0, |crc, byte| {
        (0..8).fold(crc ^ u32::from(*byte), |crc, _| {
            (crc >> 1) ^ (0xedb8_8320 * (crc & 1))
        })
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn request(path: String, params: &[(&str, &str)], range: Option<(u64, u64)>) -> Request {
        let query = params
            .iter()
            .map(|(k, v)| ((*k).to_owned(), (*v).to_owned()));
        Request {
            path,
            query: query.collect(),
            range,
            ..Request::default()
        }
    }

    fn get(music: &Music, path: &str, params: &[(&str, &str)], range: Option<(u64, u64)>) -> Reply {
        let path = format!("/webapi/AudioStation/{path}");
        music.reply(&request(path, params, range)).unwrap()
    }

    fn body(reply: &Reply) -> Value {
        serde_json::from_slice(&reply.body).unwrap()
    }

    #[test]
    fn the_folders_hold_what_the_list_of_songs_says() {
        let music = Music::new();
        let list = |id| {
            body(&get(
                &music,
                "folder.cgi",
                &[("method", "list"), ("id", id), ("limit", "100")],
                None,
            ))
        };
        assert_eq!(list("")["data"]["items"][0]["path"], "/music/Songs");
        assert_eq!(list("dir_1")["data"]["total"], 11);
        assert_eq!(list("dir_2")["data"]["total"], 2);
        let last = [("method", "list"), ("offset", "10"), ("limit", "5")];
        let songs = body(&get(&music, "song.cgi", &last, None));
        assert_eq!(songs["data"]["total"], 12);
        assert_eq!(songs["data"]["songs"].as_array().unwrap().len(), 2);
    }

    #[test]
    fn a_large_collection_when_asked() {
        let music = Music::new();
        let set = |songs| music.control(&request("/control/set".into(), &[("songs", songs)], None));
        let total =
            |path, params: &[_]| body(&get(&music, path, params, None))["data"]["total"].clone();
        set("many");
        let last = [("method", "list"), ("offset", "7000"), ("limit", "1000")];
        assert_eq!(total("song.cgi", &last), MANY + 12);
        assert_eq!(
            total("folder.cgi", &[("method", "list"), ("limit", "10")]),
            2
        );
        let large = [("method", "list"), ("id", "dir_large"), ("limit", "10")];
        assert_eq!(total("folder.cgi", &large), MANY / 100);
        let song = [("method", "stream"), ("id", "music_many_7599")];
        assert_eq!(
            get(&music, "stream.cgi", &song, Some((10, 19))).body,
            SMALL[10..20]
        );
        set("all");
        assert_eq!(total("song.cgi", &last), 12);
    }

    #[test]
    fn a_song_is_its_tag_then_whole_frames() {
        let music = Music::new();
        for song in &music.songs {
            let file = &song.file;
            let tag = 10
                + file[6..10]
                    .iter()
                    .fold(0, |size, b| size << 7 | *b as usize);
            assert_eq!((file.len() - tag) % FRAME, 0, "{}", song.id);
            assert_eq!(file[tag..tag + 2], [0xff, 0xfb], "{}", song.id);
            assert!(tag > song.cover.len());
            // A player that looks for the next frame finds a real one.
            let starts = file[tag..]
                .windows(2)
                .filter(|b| b[0] == 0xff && b[1] >= 0xe0);
            assert_eq!(starts.count(), (file.len() - tag) / FRAME, "{}", song.id);
        }
        assert_eq!(crc(b"123456789"), 0xcbf4_3926);
    }

    #[test]
    fn parts_of_a_song_and_failures() {
        let music = Music::new();
        let ask = |range| {
            get(
                &music,
                "stream.cgi",
                &[("method", "stream"), ("id", "music_1")],
                range,
            )
        };
        let whole = ask(None).body;
        let total = whole.len() as u64;
        let end = ask(Some((total - 10, total + 90)));
        assert_eq!(
            (end.status, end.body.as_slice()),
            (206, &whole[whole.len() - 10..])
        );
        assert_eq!(
            end.content_range,
            format!("bytes {}-{}/{total}", total - 10, total - 1)
        );

        let order = |path: &str, params: &[(&str, &str)]| {
            music.control(&request(format!("/control/{path}"), params, None))
        };
        assert_eq!(body(&order("streams", &[]).unwrap())[0][0], "music_1");
        assert_eq!(body(&order("streams", &[]).unwrap()), json!([]));
        order("set", &[("failure", "down")]);
        assert!(music.failing(Reply::status(200)).cut);
        order("set", &[("failure", "none"), ("delay_ms", "70")]);
        assert_eq!(
            music.failing(Reply::status(200)).delay,
            Duration::from_millis(70)
        );
        order("set", &[("kb_s", "100")]);
        assert_eq!(
            music.failing(ask(Some((0, 9_999)))).delay,
            Duration::from_millis(170)
        );
    }
}
