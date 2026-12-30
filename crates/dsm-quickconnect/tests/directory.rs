// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

//! The directory, replayed from the captured fixtures.

use dsm_core::DsmError;
use dsm_quickconnect::{Addresses, Directory, Kind, QuickConnectId};
use mock_nas::{Cert, DSM_741, MockNas, Reply, Request};

fn command(request: &Request) -> &'static str {
    match String::from_utf8_lossy(&request.body) {
        b if b.contains("request_tunnel") => "request_tunnel",
        _ => "get_server_info",
    }
}

/// The captures: `get_server_info` was asked for two services and answered a list of two.
fn captured(request: &Request) -> Reply {
    assert_eq!(
        (request.method.as_str(), request.path.as_str()),
        ("POST", "/Serv.php")
    );
    if command(request) == "request_tunnel" {
        return Reply::fixture(DSM_741, "qc_request_tunnel");
    }
    let list: serde_json::Value =
        serde_json::from_slice(&Reply::fixture(DSM_741, "qc_get_server_info_0").body).unwrap();
    Reply::json(&list[0].to_string())
}

async fn find(
    relay: bool,
    handler: impl Fn(&Request) -> Reply + Send + Sync + 'static,
) -> Result<Addresses, DsmError> {
    let server = MockNas::start(Cert::Trusted, handler).await;
    let id = QuickConnectId::parse("example-qc-2").unwrap();
    Directory::at(&server.url()).unwrap().find(&id, relay).await
}

#[tokio::test]
async fn the_captured_nas() {
    let found = find(true, captured).await.unwrap();
    let list: Vec<_> = found.candidates.iter().map(|c| (c.kind, c.url())).collect();
    let expected = [
        (Kind::Lan, "https://nas6.example.com:8192"),
        (Kind::External, "https://nas4.example.com:8192"),
        (Kind::ExternalV6, "https://nas5.example.com:8192"),
        (Kind::Host, "https://nas3.example.com:8192"),
        (Kind::Ddns, "https://nas1.example.com:8192"),
        (Kind::RelayPort, "https://synr-us5.nas3.example.com:16448"),
        (
            Kind::RelayPortal,
            "https://example-qc-2.us5.quickconnect.to:443",
        ),
    ];
    assert_eq!(list, expected.map(|(kind, url)| (kind, url.to_owned())));
    assert_eq!(
        found.lan_ips,
        ["192.0.2.2".parse::<std::net::IpAddr>().unwrap()]
    );
    assert!(found.ping_path.starts_with("/webman/pingpong.cgi"));
}

#[tokio::test]
async fn the_relay_is_only_opened_when_asked() {
    let found = find(false, |request| {
        assert_eq!(command(request), "get_server_info");
        captured(request)
    })
    .await
    .unwrap();
    assert_eq!(found.candidates.len(), 5);
}

#[tokio::test]
async fn an_unknown_id() {
    let result = find(true, |_| {
        Reply::json(r#"{"errno":4,"suberrno":1,"version":1}"#)
    })
    .await;
    assert!(
        matches!(&result, Err(DsmError::Api { api, code: 4 }) if api == "QuickConnect"),
        "{result:?}"
    );
}

#[tokio::test]
async fn the_id_never_goes_to_another_company() {
    for answer in [
        r#"{"errno":4,"sites":["evil.example"]}"#,
        r#"{"errno":0,"env":{"control_host":"quickconnect.to.evil.example"}}"#,
    ] {
        let result = find(true, move |_| Reply::json(answer)).await;
        assert!(matches!(result, Err(DsmError::Decode(_))), "{result:?}");
    }
}

#[tokio::test]
async fn a_regional_directory() {
    let calls = std::sync::atomic::AtomicUsize::new(0);
    let found = find(false, move |request| {
        match calls.fetch_add(1, std::sync::atomic::Ordering::SeqCst) {
            0 => Reply::json(r#"{"errno":4,"sites":["dec.quickconnect.to"]}"#),
            _ => captured(request),
        }
    })
    .await;
    assert_eq!(found.unwrap().candidates.len(), 5);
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
    ] {
        let id = QuickConnectId::parse(text).unwrap_or_else(|| panic!("{text}"));
        assert_eq!(id.as_str(), "my-nas", "{text}");
    }
    for text in [
        "",
        "nas.example.com",
        "https://nas:5001",
        "a b",
        "quickconnect.to",
    ] {
        assert_eq!(QuickConnectId::parse(text), None, "{text}");
    }
}
