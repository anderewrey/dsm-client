//! Runs the mock for tests written in other languages. Prints the base URL, then the CA file to
//! pass to the client process as `SSL_CERT_FILE`, and serves until killed.
//!
//! `/` is a [`FakeDsm`] (account, password and OTP are its constants), `/slow` the same after 10 s.

use std::time::Duration;

use mock_nas::{Cert, FakeDsm, MockNas, Request, trusted_ca_file};

#[tokio::main]
async fn main() {
    let dsm = FakeDsm::new();
    let nas = MockNas::start(Cert::Trusted, move |request| {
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
