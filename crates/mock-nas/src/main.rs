// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

//! Runs the mock for tests written in other languages. Prints the base URL, then the CA file to
//! pass to the client process as `SSL_CERT_FILE`, and serves until killed.
//!
//! `/` is a [`FakeDsm`] (account, password and OTP are its constants), `/slow` the same after 10 s.
//! Asking for the songs of the album `end session <code>` closes the session just after the answer.
//!
//! With the argument `music`, its songs can be played, and it takes orders under `/control/` (see [`Music`]),
//! and writes a line per request to the standard error. It then has a second address, printed on a third line: the
//! same NAS as seen from elsewhere. Orders sent to either address are for both.

use std::sync::Arc;
use std::time::Duration;

use mock_nas::{Cert, FakeDsm, MockNas, Music, Request, trusted_ca_file};

#[tokio::main]
async fn main() {
    let dsm = match std::env::args().nth(1).as_deref() {
        Some("music") => FakeDsm::with_music(Music::new()),
        _ => FakeDsm::new(),
    };
    let told = std::env::args().len() > 1;
    let reply = Arc::new(move |address: &str, request: &Request| {
        if told {
            let (method, id) = (request.param("method"), request.param("id"));
            eprintln!(
                "{address} {} {method} {id} {:?}",
                request.path, request.range
            );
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
    });
    let first = reply.clone();
    let nas = MockNas::start(Cert::Trusted, move |request| first("first", request)).await;
    println!("{}\n{}", nas.url(), trusted_ca_file().display());
    let second = MockNas::start(Cert::Trusted, move |request| reply("second", request)).await;
    if told {
        println!("{}", second.url());
    }
    std::future::pending::<()>().await;
}
