//! A stateful DSM: it checks the password, the OTP, the device token and the session, and answers
//! with the captured fixtures.

use std::sync::{Arc, Mutex};

use crate::{Cert, DSM_741, MockNas, Reply, Request};

#[derive(Default)]
struct State {
    sids: Vec<String>,
    logins: Vec<Request>,
}

pub struct FakeDsm {
    state: Mutex<State>,
}

impl FakeDsm {
    pub const ACCOUNT: &str = "user1";
    /// Contains characters that must survive form encoding.
    pub const PASSWORD: &str = "p&ss=w+rd %é";
    pub const OTP: &str = "123456";
    /// The device token and session ids are those of the fixtures.
    pub const DEVICE_TOKEN: &str = "REDACTED-TOKEN-2";
    pub const DEVICE_NAME: &str = "test-phone";

    #[allow(clippy::new_without_default)]
    pub fn new() -> Arc<Self> {
        Arc::new(Self {
            state: Mutex::default(),
        })
    }

    /// Starts it on its own mock NAS.
    pub async fn start() -> (MockNas, Arc<Self>) {
        let dsm = Self::new();
        let served = dsm.clone();
        let nas = MockNas::start(Cert::Trusted, move |request| served.reply(request)).await;
        (nas, dsm)
    }

    /// Login requests received so far.
    pub fn logins(&self) -> Vec<Request> {
        self.state.lock().unwrap().logins.clone()
    }

    /// Ends every session, as a NAS restart would.
    pub fn end_sessions(&self) {
        self.state.lock().unwrap().sids.clear();
    }

    pub fn reply(&self, request: &Request) -> Reply {
        let fixture = |name| Reply::fixture(DSM_741, name);
        if request.path == "/webapi/query.cgi" {
            return fixture("info_query_all");
        }
        if request.param("api") == "SYNO.API.Auth" {
            return self.login(request);
        }
        let sid = request.param("_sid").to_owned();
        if !self.state.lock().unwrap().sids.contains(&sid) {
            return fixture("expired_album_list");
        }
        match (request.path.as_str(), request.param("method")) {
            ("/webapi/AudioStation/album.cgi", "list") => fixture("as_album_list"),
            ("/webapi/AudioStation/song.cgi", "list") => fixture("as_song_list"),
            ("/webapi/AudioStation/stream.cgi", "stream") => Reply {
                content_type: "audio/mpeg".to_owned(),
                body: b"ID3 not really music".to_vec(),
                ..Reply::status(200)
            },
            _ => Reply::json(r#"{"error":{"code":103},"success":false}"#),
        }
    }

    fn login(&self, request: &Request) -> Reply {
        let error =
            |code| Reply::json(&format!(r#"{{"error":{{"code":{code}}},"success":false}}"#));
        self.state.lock().unwrap().logins.push(request.clone());
        if request.method != "POST" || request.path != "/webapi/entry.cgi" {
            return error(103);
        }
        if request.param("account") != Self::ACCOUNT || request.param("passwd") != Self::PASSWORD {
            return error(400);
        }
        let known_device = request.param("device_id") == Self::DEVICE_TOKEN
            && request.param("device_name") == Self::DEVICE_NAME;
        let (name, sid) = match request.param("otp_code") {
            Self::OTP => ("auth_v6_login_otp", "REDACTED-SID-1"),
            "" if known_device => ("auth_v6_login_device_token", "REDACTED-SID-2"),
            "" => return Reply::fixture(DSM_741, "auth_v6_login"),
            _ => return error(404),
        };
        self.state.lock().unwrap().sids.push(sid.to_owned());
        Reply::fixture(DSM_741, name)
    }
}
