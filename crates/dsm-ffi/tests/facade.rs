//! The facade as an app sees it, minus the foreign language.

use std::sync::{Arc, Mutex};
use std::time::Duration;

use dsm_ffi::{DsmClient, DsmError, LogLevel, Logger};
use wiremock::matchers::{method, path};
use wiremock::{Mock, MockServer, ResponseTemplate};

#[derive(Default)]
struct Lines(Mutex<Vec<(LogLevel, String)>>);

impl Logger for Lines {
    fn log(&self, level: LogLevel, message: String) {
        self.0.lock().unwrap().push((level, message));
    }
}

impl Lines {
    fn contains(&self, needle: &str) -> bool {
        self.0
            .lock()
            .unwrap()
            .iter()
            .any(|(_, m)| m.contains(needle))
    }
}

const INFO: &str = r#"{"success":true,"data":{
  "SYNO.API.Info":{"path":"query.cgi","minVersion":1,"maxVersion":1},
  "SYNO.API.Auth":{"path":"entry.cgi","minVersion":1,"maxVersion":7},
  "SYNO.AudioStation.Album":{"path":"AudioStation/album.cgi","minVersion":1,"maxVersion":3},
  "SYNO.AudioStation.Song":{"path":"AudioStation/song.cgi","minVersion":1,"maxVersion":3}}}"#;

#[tokio::test]
async fn discover_summary_and_logs() {
    let server = MockServer::start().await;
    Mock::given(method("GET"))
        .and(path("/webapi/query.cgi"))
        .respond_with(ResponseTemplate::new(200).set_body_raw(INFO, "text/plain"))
        .mount(&server)
        .await;
    let lines = Arc::new(Lines::default());
    let client = DsmClient::new(server.uri(), Some(lines.clone())).unwrap();

    let summary = client.discover().await.unwrap();

    assert_eq!(summary.api_count, 4);
    assert_eq!(summary.auth_max_version, Some(7));
    assert_eq!(summary.audio_station_api_count, 2);
    assert!(lines.contains("discover: 4 APIs"));
    assert!(!lines.contains("dropped before completion"));
}

#[tokio::test]
async fn cancelling_drops_the_request() {
    let server = MockServer::start().await;
    Mock::given(method("GET"))
        .respond_with(
            ResponseTemplate::new(200)
                .set_body_raw(INFO, "text/plain")
                .set_delay(Duration::from_secs(10)),
        )
        .mount(&server)
        .await;
    let lines = Arc::new(Lines::default());
    let client = DsmClient::new(server.uri(), Some(lines.clone())).unwrap();

    // What a cancelled coroutine does to the Rust future: drop it before completion.
    let result = tokio::time::timeout(Duration::from_millis(200), client.discover()).await;

    assert!(result.is_err(), "the call should still have been pending");
    assert!(lines.contains("discover: dropped before completion"));
}

#[test]
fn bad_url_is_an_error_not_a_panic() {
    let err = DsmClient::new("nas.local".into(), None).err().unwrap();
    assert!(matches!(err, DsmError::InvalidUrl { .. }));
}
