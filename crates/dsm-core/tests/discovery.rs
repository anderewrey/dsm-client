// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

//! Discovery against an HTTPS mock NAS replaying the captured fixtures.

use dsm_core::{Client, DsmError};
use mock_nas::{Cert, DSM_741, MockNas, Reply};

async fn discover_error(url: &str) -> DsmError {
    Client::new(url, &[], None, None)
        .unwrap()
        .discover()
        .await
        .unwrap_err()
}

#[tokio::test]
async fn discovers_the_captured_nas() {
    let nas = MockNas::start(Cert::Trusted, |request| {
        assert_eq!(request.path, "/webapi/query.cgi");
        assert_eq!(
            request.raw_query,
            "api=SYNO.API.Info&version=1&method=query&query=all"
        );
        Reply::fixture(DSM_741, "info_query_all")
    })
    .await;

    let apis = Client::new(&nas.url(), &[], None, None)
        .unwrap()
        .discover()
        .await
        .unwrap();

    assert_eq!(apis.len(), 987);
    let auth = apis.get("SYNO.API.Auth").unwrap();
    assert_eq!((auth.min_version, auth.max_version), (1, 7));
    assert_eq!(apis.version_for("SYNO.API.Auth", 6).unwrap(), 6);
    assert_eq!(apis.names_with_prefix("SYNO.AudioStation.").len(), 27);
    let album = apis.get("SYNO.AudioStation.Album").unwrap();
    assert_eq!(album.path, "AudioStation/album.cgi");
    let pin = apis.get("SYNO.AudioStation.Pin").unwrap();
    assert!(pin.json_request_format());
}

#[tokio::test]
async fn base_url_with_a_path_prefix() {
    let nas = MockNas::start(Cert::Trusted, |request| match request.path.as_str() {
        "/prefix/webapi/query.cgi" => Reply::fixture(DSM_741, "info_query_all"),
        _ => Reply::status(404),
    })
    .await;
    let client = Client::new(&format!("{}/prefix", nas.url()), &[], None, None).unwrap();
    assert_eq!(client.discover().await.unwrap().len(), 987);
}

#[tokio::test]
async fn dsm_error_is_reported_with_its_api() {
    let nas = MockNas::always(Reply::fixture(DSM_741, "expired_album_list")).await;
    let err = discover_error(&nas.url()).await;
    assert!(matches!(err, DsmError::Api { code: 105, ref api } if api == "SYNO.API.Info"));
}

#[tokio::test]
async fn http_error_status() {
    let nas = MockNas::always(Reply::status(404)).await;
    let err = discover_error(&nas.url()).await;
    assert!(matches!(err, DsmError::HttpStatus(404)));
}

#[tokio::test]
async fn refuses_certificates_that_do_not_prove_the_nas_identity() {
    for (cert, reason) in [
        (Cert::SelfSigned, "UnknownIssuer"),
        (Cert::Expired, "expired"),
        (Cert::WrongName, "not valid for name"),
    ] {
        let nas = MockNas::start(cert, |_| panic!("the request must not be sent")).await;
        let err = discover_error(&nas.url()).await;
        assert!(
            matches!(&err, DsmError::Unreachable(m) if m.contains(reason)),
            "{cert:?}: {err}"
        );
    }
}

/// The author's NAS on the LAN: a valid certificate, issued for the DDNS name, not for the IP.
#[tokio::test]
async fn refuses_a_valid_certificate_reached_by_ip() {
    let nas = MockNas::always(Reply::fixture(DSM_741, "info_query_all")).await;
    let err = discover_error(&nas.url_by_ip()).await;
    assert!(
        matches!(&err, DsmError::Unreachable(m) if m.contains("not valid for name")),
        "{err}"
    );
}

#[tokio::test]
async fn network_errors_do_not_contain_the_url() {
    // Later calls carry the session id in the query.
    let err = discover_error("https://localhost:1/secret-path").await;
    let text = format!("{err} {err:?}");
    assert!(matches!(err, DsmError::Unreachable(_)));
    assert!(!text.contains("secret-path"), "{text}");
    assert!(!text.contains("SYNO.API.Info"), "{text}");
}

#[test]
fn only_https_urls_are_accepted() {
    for url in ["nas.local:5001", "ftp://nas", "https://", "http://nas:5000"] {
        assert!(
            matches!(
                Client::new(url, &[], None, None),
                Err(DsmError::InvalidUrl(_))
            ),
            "{url}"
        );
    }
}
