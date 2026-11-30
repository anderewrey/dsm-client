//! Discovery against a mock server replaying the captured fixtures.

use std::path::PathBuf;

use dsm_core::{Client, DsmError};
use wiremock::matchers::{method, path, query_param};
use wiremock::{Mock, MockServer, ResponseTemplate};

const DSM_741: &str = "dsm-7.4.1-90080-Update-2";

/// Status, content type and body of a captured fixture.
fn fixture(dsm: &str, name: &str) -> (u16, String, Vec<u8>) {
    let file: PathBuf = [
        env!("CARGO_MANIFEST_DIR"),
        "..",
        "..",
        "fixtures",
        dsm,
        &format!("{name}.json"),
    ]
    .iter()
    .collect();
    let text = std::fs::read_to_string(&file).unwrap_or_else(|e| panic!("{}: {e}", file.display()));
    let record: serde_json::Value = serde_json::from_str(&text).unwrap();
    let response = &record["response"];
    let content_type = response["headers"]
        .as_array()
        .unwrap()
        .iter()
        .find(|h| h[0].as_str().unwrap().eq_ignore_ascii_case("content-type"))
        .map(|h| h[1].as_str().unwrap().to_owned())
        .unwrap_or_else(|| "application/json".to_owned());
    let body = serde_json::to_vec(&response["body"]).unwrap();
    (
        response["status"].as_u64().unwrap() as u16,
        content_type,
        body,
    )
}

async fn serve(server: &MockServer, dsm: &str, name: &str) {
    let (status, content_type, body) = fixture(dsm, name);
    Mock::given(method("GET"))
        .and(path("/webapi/query.cgi"))
        .and(query_param("api", "SYNO.API.Info"))
        .and(query_param("query", "all"))
        .respond_with(ResponseTemplate::new(status).set_body_raw(body, &content_type))
        .mount(server)
        .await;
}

#[tokio::test]
async fn discovers_the_captured_nas() {
    let server = MockServer::start().await;
    serve(&server, DSM_741, "info_query_all").await;

    let client = Client::new(&server.uri(), None).unwrap();
    let apis = client.discover().await.unwrap();

    assert_eq!(apis.len(), 987);
    let auth = apis.get("SYNO.API.Auth").unwrap();
    assert_eq!((auth.min_version, auth.max_version), (1, 7));
    assert_eq!(apis.version_for("SYNO.API.Auth", 6).unwrap(), 6);
    assert_eq!(apis.names_with_prefix("SYNO.AudioStation.").len(), 27);
    let album = apis.get("SYNO.AudioStation.Album").unwrap();
    assert_eq!(album.path, "AudioStation/album.cgi");
    assert!(
        apis.get("SYNO.AudioStation.Pin")
            .unwrap()
            .json_request_format()
    );
}

#[tokio::test]
async fn base_url_with_a_path_prefix() {
    let server = MockServer::start().await;
    Mock::given(method("GET"))
        .and(path("/prefix/webapi/query.cgi"))
        .respond_with(ResponseTemplate::new(200).set_body_raw(
            r#"{"success":true,"data":{"SYNO.API.Info":{"path":"query.cgi","minVersion":1,"maxVersion":1}}}"#,
            "text/plain",
        ))
        .mount(&server)
        .await;
    let client = Client::new(&format!("{}/prefix", server.uri()), None).unwrap();
    assert_eq!(client.discover().await.unwrap().len(), 1);
}

#[tokio::test]
async fn dsm_error_is_reported_with_its_api() {
    let server = MockServer::start().await;
    Mock::given(method("GET"))
        .respond_with(
            ResponseTemplate::new(200)
                .set_body_raw(r#"{"error":{"code":105},"success":false}"#, "text/plain"),
        )
        .mount(&server)
        .await;
    let err = Client::new(&server.uri(), None)
        .unwrap()
        .discover()
        .await
        .unwrap_err();
    assert!(matches!(err, DsmError::Api { code: 105, ref api } if api == "SYNO.API.Info"));
}

#[tokio::test]
async fn http_error_status() {
    let server = MockServer::start().await;
    Mock::given(method("GET"))
        .respond_with(ResponseTemplate::new(404))
        .mount(&server)
        .await;
    let err = Client::new(&server.uri(), None)
        .unwrap()
        .discover()
        .await
        .unwrap_err();
    assert!(matches!(err, DsmError::HttpStatus(404)));
}

#[test]
fn rejects_unusable_urls() {
    for url in ["nas.local:5001", "ftp://nas", "https://"] {
        assert!(
            matches!(Client::new(url, None), Err(DsmError::InvalidUrl(_))),
            "{url}"
        );
    }
}
