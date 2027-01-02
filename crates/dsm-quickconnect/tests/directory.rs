// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

//! The directory, replayed from the captured fixtures.

use dsm_core::{Address, DsmError, Route};
use dsm_quickconnect::{Directory, Found, QuickConnectId};
use mock_nas::{Cert, DSM_741, MockNas, Reply, Request};

/// The captures: `get_server_info` was asked for two services and answered a list of two.
fn captured(request: &Request) -> Reply {
    assert_eq!(
        (request.method.as_str(), request.path.as_str()),
        ("POST", "/Serv.php")
    );
    if String::from_utf8_lossy(&request.body).contains("request_tunnel") {
        return Reply::fixture(DSM_741, "qc_request_tunnel");
    }
    let list: serde_json::Value =
        serde_json::from_slice(&Reply::fixture(DSM_741, "qc_get_server_info_0").body).unwrap();
    Reply::json(&list[0].to_string())
}

fn id() -> QuickConnectId {
    QuickConnectId::parse("example-qc-2").unwrap()
}

async fn find(
    handler: impl Fn(&Request) -> Reply + Send + Sync + 'static,
) -> Result<Found, DsmError> {
    let server = MockNas::start(Cert::Trusted, handler).await;
    Directory::at(&server.url()).unwrap().find(&id()).await
}

fn list(addresses: &[Address]) -> Vec<(Route, &str)> {
    addresses
        .iter()
        .map(|a| (a.route, a.url.as_str()))
        .collect()
}

#[tokio::test]
async fn the_captured_nas() {
    let server = MockNas::start(Cert::Trusted, captured).await;
    let directory = Directory::at(&server.url()).unwrap();
    let found = directory.find(&id()).await.unwrap();
    assert_eq!(
        list(&found.direct),
        [
            (Route::Lan, "https://nas6.example.com:8192"),
            (Route::Direct, "https://nas4.example.com:8192"),
            (Route::Direct, "https://nas5.example.com:8192"),
            (Route::Direct, "https://nas3.example.com:8192"),
            (Route::Direct, "https://nas1.example.com:8192"),
        ]
    );
    // Not the web portal's address, which Synology decrypts.
    let relay = directory.relay(&id(), &found.control_host).await.unwrap();
    assert_eq!(
        list(&relay),
        [(Route::Relay, "https://synr-us5.nas3.example.com:16448")]
    );
}

#[tokio::test]
async fn an_unknown_id() {
    // What the real directory answered to a made-up ID, 2026-12-30.
    let unknown = r#"{"command":"get_server_info","errinfo":"Alias not found","errno":4,"suberrno":1,"version":1}"#;
    let result = find(|_| Reply::json(unknown)).await;
    assert!(
        matches!(result, Err(DsmError::UnknownQuickConnectId)),
        "{result:?}"
    );
    // Known, but without the DSM service.
    let result = find(|_| Reply::json(r#"{"errno":4,"suberrno":3,"version":1}"#)).await;
    assert!(
        matches!(&result, Err(DsmError::Api { api, code: 4 }) if api == "QuickConnect"),
        "{result:?}"
    );
}

#[tokio::test]
async fn the_id_never_goes_to_another_company() {
    let result = find(|_| Reply::json(r#"{"errno":4,"sites":["evil.example"]}"#)).await;
    assert!(matches!(result, Err(DsmError::Decode(_))), "{result:?}");

    let directory = Directory::new().unwrap();
    let result = directory.relay(&id(), "quickconnect.to.evil.example").await;
    assert!(matches!(result, Err(DsmError::Decode(_))), "{result:?}");
}

#[tokio::test]
async fn a_regional_directory() {
    let calls = std::sync::atomic::AtomicUsize::new(0);
    let found =
        find(
            move |request| match calls.fetch_add(1, std::sync::atomic::Ordering::SeqCst) {
                0 => Reply::json(r#"{"errno":4,"sites":["dec.quickconnect.to"]}"#),
                _ => captured(request),
            },
        )
        .await;
    assert_eq!(found.unwrap().direct.len(), 5);
}

#[test]
fn ids_as_people_type_them() {
    for text in [
        "My-NAS",
        " my-nas ",
        "my-nas.quickconnect.to",
        "https://my-nas.quickconnect.to/",
        "https://quickconnect.to/my-nas",
        "quickconnect.to/my-nas",
        "https://quickconnect.to/my-nas/#/signin",
        // Copied from a browser: the address Synology decrypts must not be used as it is.
        "https://my-nas.us5.quickconnect.to/?launchApp=x",
        "my-nas.us5.quickconnect.to:443",
        "https://192-168-0-2.my-nas.direct.quickconnect.to:5001",
    ] {
        let id = QuickConnectId::parse(text).unwrap_or_else(|| panic!("{text}"));
        assert_eq!(id.as_str(), "my-nas", "{text}");
    }
    for text in [
        "",
        "nas.example.com",
        "nas:5001",
        "https://nas",
        "https://nas:5001",
        "192.168.0.2",
        "a b",
        "quickconnect.to",
        "https://notquickconnect.to/my-nas",
    ] {
        assert_eq!(QuickConnectId::parse(text), None, "{text}");
    }
}

#[tokio::test]
async fn a_path_does_not_make_a_host_of_synology() {
    let directory = Directory::new().unwrap();
    let result = directory.relay(&id(), "localhost:1/.quickconnect.to").await;
    assert!(matches!(result, Err(DsmError::Decode(_))), "{result:?}");
}
