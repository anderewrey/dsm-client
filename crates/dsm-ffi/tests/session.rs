// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

//! Login, device token and playback URL through the facade.

use std::collections::HashMap;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};

use dsm_ffi::{DsmClient, DsmError, SecretStore, SecretStoreError};
use mock_nas::{Cert, FakeDsm, MockNas, Reply};

/// An app's store; `broken` makes every operation fail.
#[derive(Default)]
struct Store {
    values: Mutex<HashMap<String, String>>,
    broken: bool,
}

impl Store {
    fn check(&self) -> Result<(), SecretStoreError> {
        match self.broken {
            true => Err(SecretStoreError::Failed {
                detail: "keystore locked".to_owned(),
            }),
            false => Ok(()),
        }
    }
}

impl SecretStore for Store {
    fn get(&self, key: String) -> Result<Option<String>, SecretStoreError> {
        self.check()?;
        Ok(self.values.lock().unwrap().get(&key).cloned())
    }

    fn set(&self, key: String, value: String) -> Result<(), SecretStoreError> {
        self.check()?;
        self.values.lock().unwrap().insert(key, value);
        Ok(())
    }

    fn remove(&self, key: String) -> Result<(), SecretStoreError> {
        self.check()?;
        self.values.lock().unwrap().remove(&key);
        Ok(())
    }
}

async fn login(client: &DsmClient, otp: Option<&str>) -> Result<(), DsmError> {
    log_in(client, otp, false).await
}

async fn log_in(client: &DsmClient, otp: Option<&str>, remember: bool) -> Result<(), DsmError> {
    client
        .login(
            FakeDsm::ACCOUNT.to_owned(),
            FakeDsm::PASSWORD.to_owned(),
            FakeDsm::DEVICE_NAME.to_owned(),
            otp.map(str::to_owned),
            remember,
        )
        .await
}

const KEY: &str = "device-token/user1";

#[tokio::test]
async fn first_login_then_restart_without_otp() {
    let (nas, _dsm) = FakeDsm::start().await;
    let store = Arc::new(Store::default());
    let client = DsmClient::new(nas.url(), Some(store.clone()), None).unwrap();

    assert!(matches!(
        login(&client, None).await,
        Err(DsmError::OtpRequired)
    ));
    assert!(matches!(
        login(&client, Some("000000")).await,
        Err(DsmError::OtpRejected)
    ));
    login(&client, Some(FakeDsm::OTP)).await.unwrap();
    assert_eq!(store.values.lock().unwrap()[KEY], FakeDsm::DEVICE_TOKEN);

    // The app restarts: same store, no code asked.
    let client = DsmClient::new(nas.url(), Some(store), None).unwrap();
    login(&client, None).await.unwrap();

    let albums = client.list_albums(0, 3).await.unwrap();
    assert_eq!((albums.total, albums.albums.len()), (720, 3));
    assert_eq!(albums.albums[1].year, None, "0 means unknown");
    let album = albums.albums[0].clone();
    let songs = client
        .list_songs(album.name, album.album_artist, 0, 50)
        .await;
    let song = songs.unwrap().songs[0].clone();
    assert_eq!((song.track, song.duration_seconds), (Some(1), 336));
    let url = client.stream_url(song.id).unwrap();
    assert!(url.contains("method=stream&id=music_2560"), "{url}");
}

#[tokio::test]
async fn a_revoked_device_token_is_forgotten() {
    let (nas, dsm) = FakeDsm::start().await;
    let store = Arc::new(Store::default());
    store.set(KEY.to_owned(), "revoked".to_owned()).unwrap();
    let client = DsmClient::new(nas.url(), Some(store.clone()), None).unwrap();
    assert!(matches!(
        login(&client, None).await,
        Err(DsmError::OtpRequired)
    ));
    assert_eq!(dsm.logins()[0].param("device_id"), "revoked");
    assert!(store.values.lock().unwrap().is_empty());
}

#[tokio::test]
async fn a_wrong_password_keeps_the_device_token() {
    let (nas, _dsm) = FakeDsm::start().await;
    let store = Arc::new(Store::default());
    store
        .set(KEY.to_owned(), FakeDsm::DEVICE_TOKEN.to_owned())
        .unwrap();
    let client = DsmClient::new(nas.url(), Some(store.clone()), None).unwrap();
    let account = FakeDsm::ACCOUNT.to_owned();
    let result = client
        .login(
            account,
            "typo".to_owned(),
            FakeDsm::DEVICE_NAME.to_owned(),
            None,
            false,
        )
        .await;
    assert!(matches!(result, Err(DsmError::InvalidCredentials)));
    assert_eq!(store.values.lock().unwrap().len(), 1);
}

#[tokio::test]
async fn a_broken_store_does_not_prevent_login() {
    let (nas, _dsm) = FakeDsm::start().await;
    let store = Arc::new(Store {
        broken: true,
        ..Store::default()
    });
    let client = DsmClient::new(nas.url(), Some(store), None).unwrap();
    assert!(matches!(
        login(&client, None).await,
        Err(DsmError::OtpRequired)
    ));
    login(&client, Some(FakeDsm::OTP)).await.unwrap();
    client.list_albums(0, 1).await.unwrap();
}

// ------------------------------------------------------------------- Staying logged in

async fn login_remembered(client: &DsmClient) -> Result<(), DsmError> {
    log_in(client, Some(FakeDsm::OTP), true).await
}

fn kept(store: &Store) -> Vec<String> {
    let mut keys: Vec<_> = store.values.lock().unwrap().keys().cloned().collect();
    keys.sort();
    keys
}

#[tokio::test]
async fn resume_after_a_restart() {
    let (nas, dsm) = FakeDsm::start().await;
    let store = Arc::new(Store::default());
    let start = || DsmClient::new(nas.url(), Some(store.clone()), None).unwrap();

    assert!(!start().resume().await.unwrap(), "nothing remembered yet");
    login_remembered(&start()).await.unwrap();

    // The session is still open: no login at all.
    let client = start();
    assert!(client.resume().await.unwrap());
    client.list_albums(0, 1).await.unwrap();
    assert_eq!(dsm.logins().len(), 1);
    assert_eq!(dsm.sessions().len(), 1);

    // DSM ended it: one login, no OTP, and the new session is remembered in turn.
    dsm.end_sessions(105);
    assert!(start().resume().await.unwrap());
    assert_eq!(dsm.logins().len(), 2);
    assert_eq!(dsm.logins()[1].param("otp_code"), "");
    assert!(start().resume().await.unwrap());
    assert_eq!(dsm.logins().len(), 2);
}

#[tokio::test]
async fn a_session_ends_while_the_app_runs() {
    let (nas, dsm) = FakeDsm::start().await;
    let store = Arc::new(Store::default());
    let client = DsmClient::new(nas.url(), Some(store.clone()), None).unwrap();
    login(&client, Some(FakeDsm::OTP)).await.unwrap();
    assert_eq!(kept(&store), [KEY], "not remembered: only the device token");

    dsm.end_sessions(119);
    client.list_albums(0, 1).await.unwrap();
    assert_eq!(kept(&store), [KEY]);

    // The player's case: its URL died with the session.
    let old = client.stream_url("music_1".to_owned()).unwrap();
    dsm.end_sessions(105);
    client.check_session().await.unwrap();
    let new = client.stream_url("music_1".to_owned()).unwrap();
    assert_ne!(old, new);
    assert!(new.ends_with(&dsm.sessions()[0]));
}

#[tokio::test]
async fn logout_keeps_only_the_device_token() {
    let (nas, dsm) = FakeDsm::start().await;
    let store = Arc::new(Store::default());
    let client = DsmClient::new(nas.url(), Some(store.clone()), None).unwrap();
    login_remembered(&client).await.unwrap();
    assert_eq!(kept(&store).len(), 5);

    client.logout().await.unwrap();
    assert_eq!(kept(&store), [KEY]);
    assert!(dsm.sessions().is_empty());
    assert!(!client.resume().await.unwrap());
    assert!(matches!(
        client.list_albums(0, 1).await,
        Err(DsmError::LoginRequired)
    ));
    login(&client, None).await.unwrap();
}

#[tokio::test]
async fn a_password_changed_elsewhere_is_forgotten_after_one_attempt() {
    let (nas, dsm) = FakeDsm::start().await;
    let store = Arc::new(Store::default());
    let start = || DsmClient::new(nas.url(), Some(store.clone()), None).unwrap();
    login_remembered(&start()).await.unwrap();
    dsm.change_password();
    dsm.end_sessions(105);

    let result = start().resume().await;
    assert!(matches!(result, Err(DsmError::InvalidCredentials)));
    assert_eq!(kept(&store), [KEY], "the phone is still known to DSM");
    assert!(!start().resume().await.unwrap());
    assert_eq!(dsm.logins().len(), 2);
}

#[tokio::test]
async fn a_nas_that_is_down_does_not_log_the_user_out() {
    let (nas, dsm) = FakeDsm::start().await;
    let store = Arc::new(Store::default());
    let start = || DsmClient::new(nas.url(), Some(store.clone()), None).unwrap();
    login_remembered(&start()).await.unwrap();
    dsm.end_sessions(105);
    dsm.logins_down(true);
    let client = start();
    assert!(client.resume().await.is_err());
    assert_eq!(kept(&store).len(), 5);
    dsm.logins_down(false);
    assert!(client.resume().await.unwrap());
}

#[tokio::test]
async fn a_revoked_device_needs_an_otp_once() {
    let (nas, dsm) = FakeDsm::start().await;
    let store = Arc::new(Store::default());
    let client = DsmClient::new(nas.url(), Some(store.clone()), None).unwrap();
    login_remembered(&client).await.unwrap();
    dsm.revoke_device();
    dsm.end_sessions(105);
    let result = client.list_albums(0, 1).await;
    assert!(matches!(result, Err(DsmError::OtpRequired)), "{result:?}");
    assert!(kept(&store).is_empty());
}

struct SlowStore(Store);
impl SecretStore for SlowStore {
    fn get(&self, key: String) -> Result<Option<String>, SecretStoreError> {
        self.0.get(key)
    }
    fn set(&self, key: String, value: String) -> Result<(), SecretStoreError> {
        std::thread::sleep(std::time::Duration::from_millis(100));
        self.0.set(key, value)
    }
    fn remove(&self, key: String) -> Result<(), SecretStoreError> {
        self.0.remove(key)
    }
}

#[tokio::test]
async fn a_logout_during_the_end_of_a_login_wins() {
    let (nas, _dsm) = FakeDsm::start().await;
    let store = Arc::new(SlowStore(Store::default()));
    let client = DsmClient::new(nas.url(), Some(store.clone()), None).unwrap();
    let logging_in = client.clone();
    let login = tokio::spawn(async move { login_remembered(&logging_in).await });
    while kept(&store.0).len() < 2 {
        tokio::time::sleep(std::time::Duration::from_millis(5)).await;
    }
    client.logout().await.unwrap();
    login.await.unwrap().unwrap();
    assert_eq!(kept(&store.0), [KEY]);
}

#[tokio::test]
async fn a_nas_too_busy_to_log_in_does_not_log_the_user_out() {
    // Unknown error, system busy, and a refusal: the application may not be used.
    let mut kept_with = Vec::new();
    for code in [100, 117, 160] {
        let dsm = FakeDsm::new();
        let (served, busy) = (dsm.clone(), Arc::new(AtomicBool::new(false)));
        let is_busy = busy.clone();
        let nas = MockNas::start(Cert::Trusted, move |request| {
            match request.param("method") == "login" && is_busy.load(Ordering::SeqCst) {
                true => Reply::json(&format!(r#"{{"error":{{"code":{code}}},"success":false}}"#)),
                false => served.reply(request),
            }
        })
        .await;
        let store = Arc::new(Store::default());
        let client = DsmClient::new(nas.url(), Some(store.clone()), None).unwrap();
        login_remembered(&client).await.unwrap();
        dsm.end_sessions(105);
        busy.store(true, Ordering::SeqCst);
        client.list_albums(0, 1).await.unwrap_err();
        kept_with.push((code, kept(&store).len()));
    }
    assert_eq!(
        kept_with,
        [(100, 5), (117, 5), (160, 1)],
        "what the store keeps"
    );
}
