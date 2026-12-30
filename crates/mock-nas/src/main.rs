//! Runs the mock for tests written in other languages. Prints the base URL, then the CA file to
//! pass to the client process as `SSL_CERT_FILE`, and serves until killed.
//!
//! Base paths: `/` answers discovery from the captured fixture, `/slow` does so after 10 s,
//! `/error` answers DSM error 105.

use std::time::Duration;

use mock_nas::{Cert, DSM_741, MockNas, Reply, trusted_ca_file};

#[tokio::main]
async fn main() {
    let info = Reply::fixture(DSM_741, "info_query_all");
    let nas = MockNas::start(Cert::Trusted, move |path, _| match path {
        "/webapi/query.cgi" => info.clone(),
        "/slow/webapi/query.cgi" => info.clone().after(Duration::from_secs(10)),
        "/error/webapi/query.cgi" => Reply::json(r#"{"error":{"code":105},"success":false}"#),
        _ => Reply::status(404),
    })
    .await;
    println!("{}\n{}", nas.url(), trusted_ca_file().display());
    std::future::pending::<()>().await;
}
