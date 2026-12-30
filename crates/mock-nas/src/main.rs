// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

//! Runs the mock for tests written in other languages. Prints the base URL, then the CA file to
//! pass to the client process as `SSL_CERT_FILE`, and serves until killed.
//!
//! `/` is a [`FakeDsm`] (account, password and OTP are its constants), `/slow` the same after 10 s.
//! Asking for the songs of the album `end session <code>` closes the session just after the answer.

use std::time::Duration;

use mock_nas::{Cert, FakeDsm, MockNas, Request, trusted_ca_file};

#[tokio::main]
async fn main() {
    let dsm = FakeDsm::new();
    let nas = MockNas::start(Cert::Trusted, move |request| {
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
