// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

//! The facade as an app sees it, minus the foreign language.

use std::sync::{Arc, Mutex};
use std::time::Duration;

use dsm_ffi::{DsmClient, DsmError, LogLevel, Logger};
use mock_nas::{DSM_741, MockNas, Reply};

/// Records each line with the thread it came from.
#[derive(Default)]
struct Lines(Mutex<Vec<(String, String)>>);

impl Logger for Lines {
    fn log(&self, _level: LogLevel, message: String) {
        let thread = std::thread::current().name().unwrap_or("?").to_owned();
        self.0.lock().unwrap().push((thread, message));
    }
}

impl Lines {
    fn contains(&self, needle: &str) -> bool {
        let lines = self.0.lock().unwrap();
        lines.iter().any(|(_, m)| m.contains(needle))
    }
}

fn info() -> Reply {
    Reply::fixture(DSM_741, "info_query_all")
}

#[tokio::test]
async fn discover_summary_and_logs() {
    let nas = MockNas::always(info()).await;
    let lines = Arc::new(Lines::default());
    let client = DsmClient::new(nas.url(), None, Some(lines.clone())).unwrap();

    let summary = client.discover().await.unwrap();

    assert_eq!(summary.api_count, 987);
    assert_eq!(summary.auth_max_version, Some(7));
    assert_eq!(summary.audio_station_api_count, 27);
    assert!(lines.contains("discover: 987 APIs"));
    assert!(!lines.contains("dropped before completion"));
}

#[tokio::test]
async fn work_runs_on_the_library_threads() {
    let nas = MockNas::always(info()).await;
    let lines = Arc::new(Lines::default());
    let client = DsmClient::new(nas.url(), None, Some(lines.clone())).unwrap();
    client.discover().await.unwrap();
    let lines = lines.0.lock().unwrap();
    assert!(!lines.is_empty());
    for (thread, message) in lines.iter() {
        assert_eq!(thread, "dsm-client", "{message}");
    }
}

/// Apps call this from their UI thread, where a callback could block for ever.
#[test]
fn network_changed_does_not_call_the_app_back_on_its_thread() {
    let lines = Arc::new(Lines::default());
    let client = DsmClient::new("my-nas".into(), None, Some(lines.clone())).unwrap();
    client.network_changed();
    let start = std::time::Instant::now();
    while !lines.contains("network changed") {
        assert!(start.elapsed() < Duration::from_secs(5), "not logged");
        std::thread::sleep(Duration::from_millis(5));
    }
    for (thread, message) in lines.0.lock().unwrap().iter() {
        assert_eq!(thread, "dsm-client", "{message}");
    }
}

#[tokio::test]
async fn cancelling_stops_the_request() {
    let nas = MockNas::always(info().after(Duration::from_secs(10))).await;
    let lines = Arc::new(Lines::default());
    let client = DsmClient::new(nas.url(), None, Some(lines.clone())).unwrap();

    // What a cancelled coroutine does to the Rust future: drop it before completion.
    let result = tokio::time::timeout(Duration::from_millis(300), client.discover()).await;
    assert!(result.is_err(), "the call should still have been pending");

    // The work stops on the library's threads, shortly after.
    for _ in 0..100 {
        if lines.contains("discover: dropped before completion") {
            return;
        }
        tokio::time::sleep(Duration::from_millis(10)).await;
    }
    panic!("the request kept running after the call was cancelled");
}

#[tokio::test]
async fn an_error_is_not_logged_as_a_cancellation() {
    let nas = MockNas::always(Reply::status(500)).await;
    let lines = Arc::new(Lines::default());
    let client = DsmClient::new(nas.url(), None, Some(lines.clone())).unwrap();
    let err = client.discover().await.unwrap_err();
    assert!(matches!(err, DsmError::HttpStatus { status: 500 }));
    assert!(!lines.contains("dropped before completion"));
}

#[test]
fn bad_url_is_an_error_not_a_panic() {
    let err = DsmClient::new("http://nas.local".into(), None, None)
        .err()
        .unwrap();
    assert!(matches!(err, DsmError::InvalidUrl { .. }));
}
