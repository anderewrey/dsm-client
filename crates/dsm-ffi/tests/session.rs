//! Login, device token and playback URL through the facade.

use std::collections::HashMap;
use std::sync::{Arc, Mutex};

use dsm_ffi::{DsmClient, DsmError, SecretStore, SecretStoreError};
use mock_nas::FakeDsm;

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
    client
        .login(
            FakeDsm::ACCOUNT.to_owned(),
            FakeDsm::PASSWORD.to_owned(),
            FakeDsm::DEVICE_NAME.to_owned(),
            otp.map(str::to_owned),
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
