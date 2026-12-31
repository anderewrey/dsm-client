// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

//! Runs the mock for tests written in other languages. Prints the base URL, then the CA file to
//! pass to the client process as `SSL_CERT_FILE`, and serves until killed.
//!
//! `/` is a [`FakeDsm`] (account, password and OTP are its constants), `/slow` the same after 10 s.
//! Asking for the songs of the album `end session <code>` closes the session just after the answer.
//!
//! With the argument `music`, its songs can be played, and it takes orders under `/control/` (see [`Music`]),
//! and writes a line per request to the standard error.

use std::time::Duration;

use mock_nas::{Cert, FakeDsm, MockNas, Music, Request, trusted_ca_file};

#[tokio::main]
async fn main() {
    let dsm = match std::env::args().nth(1).as_deref() {
        Some("music") => FakeDsm::with_music(Music::new()),
        _ => FakeDsm::new(),
    };
    let told = std::env::args().len() > 1;
    let nas = MockNas::start(Cert::Trusted, move |request| {
        if told {
            let (method, id) = (request.param("method"), request.param("id"));
            eprintln!("{} {method} {id} {:?}", request.path, request.range);
        }
        if let Some(code) = request.param("album").strip_prefix("end session ") {
            let reply = dsm.reply(request);
            dsm.end_sessions(code.parse().unwrap());
            return reply;
        }
        match request.path.strip_prefix("/slow") {
            None => dsm.reply(request),
            Some(path) => dsm
                .reply(&Request {
                    path: path.to_owned(),
                    ..request.clone()
                })
                .after(Duration::from_secs(10)),
        }
    })
    .await;
    println!("{}\n{}", nas.url(), trusted_ca_file().display());
    std::future::pending::<()>().await;
}
