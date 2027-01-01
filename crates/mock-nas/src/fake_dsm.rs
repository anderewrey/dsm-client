// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

//! A stateful DSM: it checks the password, the OTP, the device token and the session, and answers
//! with the captured fixtures. Tests can close sessions behind the client's back.

use std::sync::{Arc, Mutex};
use std::time::Duration;

use crate::{Cert, DSM_741, MockNas, Music, Reply, Request};

struct State {
    /// Open sessions.
    sids: Vec<String>,
    opened: u32,
    logins: Vec<Request>,
    password: String,
    device_token: String,
    /// What DSM answers to a session that is not open.
    closed_code: u32,
    /// APIs the account may not use.
    denied: Vec<String>,
    login_delay: Duration,
    logins_down: bool,
}

pub struct FakeDsm {
    state: Mutex<State>,
    /// Songs that can be played, in place of the fixtures.
    music: Option<Music>,
}

impl FakeDsm {
    pub const ACCOUNT: &str = "user1";
    /// Contains characters that must survive form encoding.
    pub const PASSWORD: &str = "p&ss=w+rd %é";
    pub const OTP: &str = "123456";
    /// The device token of the fixtures.
    pub const DEVICE_TOKEN: &str = "REDACTED-TOKEN-2";
    pub const DEVICE_NAME: &str = "test-phone";

    #[allow(clippy::new_without_default)]
    pub fn new() -> Arc<Self> {
        Self::build(None)
    }

    /// With songs that can be played, and orders under `/control/` to make it fail.
    pub fn with_music(music: Music) -> Arc<Self> {
        Self::build(Some(music))
    }

    fn build(music: Option<Music>) -> Arc<Self> {
        Arc::new(Self {
            music,
            state: Mutex::new(State {
                sids: Vec::new(),
                opened: 0,
                logins: Vec::new(),
                password: Self::PASSWORD.to_owned(),
                device_token: Self::DEVICE_TOKEN.to_owned(),
                closed_code: 105,
                denied: Vec::new(),
                login_delay: Duration::ZERO,
                logins_down: false,
            }),
        })
    }

    /// Starts it on its own mock NAS.
    pub async fn start() -> (MockNas, Arc<Self>) {
        let dsm = Self::new();
        let served = dsm.clone();
        let nas = MockNas::start(Cert::Trusted, move |request| served.reply(request)).await;
        (nas, dsm)
    }

    fn with<T>(&self, f: impl FnOnce(&mut State) -> T) -> T {
        f(&mut self.state.lock().unwrap())
    }

    /// Login requests received so far.
    pub fn logins(&self) -> Vec<Request> {
        self.with(|s| s.logins.clone())
    }

    /// Ids of the sessions still open.
    pub fn sessions(&self) -> Vec<String> {
        self.with(|s| s.sids.clone())
    }

    /// Closes every session; calls that use one then get `code`.
    pub fn end_sessions(&self, code: u32) {
        self.with(|s| {
            s.sids.clear();
            s.closed_code = code;
        });
    }

    pub fn change_password(&self) {
        self.with(|s| s.password = "another one".to_owned());
    }

    /// What removing the device from DSM's trusted devices does.
    pub fn revoke_device(&self) {
        self.with(|s| s.device_token = "none".to_owned());
    }

    /// Refuses an API to the account, with the same code as a closed session.
    pub fn deny(&self, api: &str) {
        self.with(|s| s.denied.push(api.to_owned()));
    }

    pub fn delay_logins(&self, delay: Duration) {
        self.with(|s| s.login_delay = delay);
    }

    /// Makes logins fail with HTTP 503, as while the NAS restarts.
    pub fn logins_down(&self, down: bool) {
        self.with(|s| s.logins_down = down);
    }

    pub fn reply(&self, request: &Request) -> Reply {
        let Some(music) = &self.music else {
            return self.answer(request);
        };
        if request.path == "/control/end_sessions" {
            self.end_sessions(105);
            return Reply::status(200);
        }
        if request.path == "/control/password" {
            let new = match request.param("is") {
                "" => Self::PASSWORD,
                new => new,
            };
            self.with(|s| s.password = new.to_owned());
            return Reply::status(200);
        }
        music
            .control(request)
            .unwrap_or_else(|| music.failing(self.answer(request)))
    }

    fn answer(&self, request: &Request) -> Reply {
        let fixture = |name| Reply::fixture(DSM_741, name);
        if request.path == "/webapi/query.cgi" {
            let mut reply = fixture("info_query_all");
            if request.param("query") != "all" {
                let names: Vec<_> = request.param("query").split(',').collect();
                let mut body: serde_json::Value = serde_json::from_slice(&reply.body).unwrap();
                let apis = body["data"].as_object_mut().unwrap();
                apis.retain(|api, _| names.contains(&api.as_str()));
                reply.body = serde_json::to_vec(&body).unwrap();
            }
            return reply;
        }
        let (api, method) = (request.param("api"), request.param("method"));
        if (api, method) == ("SYNO.API.Auth", "login") {
            return self.login(request);
        }
        let sid = request.param("_sid");
        let (open, denied, code) = self.with(|s| {
            let open = s.sids.iter().any(|s| s == sid);
            (open, s.denied.iter().any(|a| a == api), s.closed_code)
        });
        if !open {
            return error(code);
        }
        if denied {
            return error(105);
        }
        if let Some(reply) = self.music.as_ref().and_then(|music| music.reply(request)) {
            return reply;
        }
        match (request.path.as_str(), method) {
            ("/webapi/entry.cgi", "logout") => {
                self.with(|s| s.sids.retain(|s| s != sid));
                fixture("auth_v6_logout")
            }
            ("/webapi/AudioStation/info.cgi", "getinfo") => fixture("as_info"),
            ("/webapi/AudioStation/album.cgi", "list") => fixture("as_album_list"),
            // NOT CAPTURED: seen on a NAS, names only and one of them empty.
            ("/webapi/AudioStation/artist.cgi", "list") => Reply::json(
                r#"{"data":{"artists":[{"name":""},{"name":"Artist"}],"offset":0,"total":2},"success":true}"#,
            ),
            // The songs of odd ids have a cover, and the folders of odd ids.
            ("/webapi/AudioStation/cover.cgi", "getsongcover" | "getfoldercover")
                if request.param("id").ends_with(['1', '3', '5', '7', '9'])
                    && request.param("id") != "dir_393" =>
            {
                Reply {
                    content_type: "image/jpeg".to_owned(),
                    body: b"\xff\xd8\xff not really an image".to_vec(),
                    ..Reply::status(200)
                }
            }
            ("/webapi/AudioStation/cover.cgi", "getsongcover" | "getfoldercover") => {
                Reply::status(404)
            }
            ("/webapi/AudioStation/folder.cgi", "list") => {
                fixture(match (request.param("id"), request.param("offset")) {
                    ("", "0") => "as_folder_root",
                    ("dir_393", "0") => "as_folder_plain",
                    ("dir_393", "3") => "as_folder_page_2",
                    ("dir_393", _) => "as_folder_past_end",
                    ("dir_485", "0") => "as_folder_various",
                    ("dir_514", "0") => "as_folder_mixed",
                    ("dir_514", _) => "as_folder_mixed_boundary",
                    _ => "as_folder_unknown_id",
                })
            }
            ("/webapi/AudioStation/playlist.cgi", "list") => fixture("as_playlist_list"),
            ("/webapi/AudioStation/playlist.cgi", "getinfo") => playlist_info(request),
            ("/webapi/AudioStation/song.cgi", "list") => fixture("as_song_list"),
            ("/webapi/AudioStation/stream.cgi", "stream") => Reply {
                content_type: "audio/mpeg".to_owned(),
                body: b"ID3 not really music".to_vec(),
                ..Reply::status(200)
            },
            _ => error(103),
        }
    }

    fn login(&self, request: &Request) -> Reply {
        let (password, device_token, delay) = self.with(|s| {
            s.logins.push(request.clone());
            (s.password.clone(), s.device_token.clone(), s.login_delay)
        });
        if self.with(|s| s.logins_down) {
            return Reply::status(503);
        }
        if request.method != "POST" || request.path != "/webapi/entry.cgi" {
            return error(103);
        }
        if request.param("account") != Self::ACCOUNT || request.param("passwd") != password {
            return error(400).after(delay);
        }
        let known_device = request.param("device_id") == device_token
            && request.param("device_name") == Self::DEVICE_NAME;
        let name = match request.param("otp_code") {
            Self::OTP => "auth_v6_login_otp",
            "" if known_device => "auth_v6_login_device_token",
            "" => return Reply::fixture(DSM_741, "auth_v6_login").after(delay),
            _ => return error(404).after(delay),
        };
        let sid = self.with(|s| {
            s.opened += 1;
            let sid = format!("SID-{}", s.opened);
            s.sids.push(sid.clone());
            sid
        });
        // The fixture, with a session id of its own.
        let mut reply = Reply::fixture(DSM_741, name).after(delay);
        let mut body: serde_json::Value = serde_json::from_slice(&reply.body).unwrap();
        body["data"]["sid"] = sid.into();
        reply.body = serde_json::to_vec(&body).unwrap();
        reply
    }
}

/// NOT CAPTURED: the shape *reported* by Sillon, around the songs of a fixture. A playlist of four songs, the first one
/// also in third place; `playlist_shared_normal/4` is empty.
fn playlist_info(request: &Request) -> Reply {
    let songs: serde_json::Value =
        serde_json::from_slice(&Reply::fixture(DSM_741, "as_song_list").body).unwrap();
    let songs = &songs["data"]["songs"];
    let id = request.param("id");
    let all = match id {
        "playlist_shared_normal/3" => vec![&songs[2], &songs[0], &songs[2], &songs[1]],
        _ => Vec::new(),
    };
    let number = |name| request.param(name).parse().unwrap_or(0);
    let page: Vec<_> = all
        .iter()
        .skip(number("songs_offset"))
        .take(number("songs_limit"))
        .collect();
    let additional = serde_json::json!({ "songs": page, "songs_total": all.len() });
    let playlist = serde_json::json!({ "id": id, "name": "REDACTED", "additional": additional });
    let body = serde_json::json!({ "data": { "playlists": [playlist] }, "success": true });
    Reply::json(&body.to_string())
}

fn error(code: u32) -> Reply {
    Reply::json(&format!(r#"{{"error":{{"code":{code}}},"success":false}}"#))
}
