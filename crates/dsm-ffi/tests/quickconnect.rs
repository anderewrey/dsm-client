// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

//! From a QuickConnect ID to the albums, with a mock of Synology's directory.

use std::collections::HashMap;
use std::sync::{Arc, Mutex};

use dsm_ffi::{DsmClient, DsmError, Route, SecretStore, SecretStoreError};
use dsm_quickconnect::{Directory, QuickConnectId};
use mock_nas::{Cert, FakeDsm, MockNas, Reply};

#[derive(Default)]
struct Store(Mutex<HashMap<String, String>>);

impl SecretStore for Store {
    fn get(&self, key: String) -> Result<Option<String>, SecretStoreError> {
        Ok(self.0.lock().unwrap().get(&key).cloned())
    }
    fn set(&self, key: String, value: String) -> Result<(), SecretStoreError> {
        self.0.lock().unwrap().insert(key, value);
        Ok(())
    }
    fn remove(&self, key: String) -> Result<(), SecretStoreError> {
        self.0.lock().unwrap().remove(&key);
        Ok(())
    }
}

fn port(nas: &MockNas) -> String {
    nas.url().rsplit(':').next().unwrap().to_owned()
}

/// Synology's directory, for a NAS at these ports of `localhost`; it counts the questions.
async fn directory(lan: String, relay: String) -> (MockNas, Arc<Mutex<Vec<&'static str>>>) {
    let asked = Arc::new(Mutex::new(Vec::new()));
    let log = asked.clone();
    let server = MockNas::start(Cert::Trusted, move |request| {
        let body = String::from_utf8_lossy(&request.body);
        assert!(body.contains(r#""serverID":"my-nas""#), "{body}");
        if body.contains("request_tunnel") {
            log.lock().unwrap().push("relay");
            return Reply::json(&format!(
                r#"{{"errno":0,"service":{{"relay_dn":"localhost","relay_port":{relay}}}}}"#
            ));
        }
        log.lock().unwrap().push("directory");
        Reply::json(&format!(
            r#"{{"errno":0,"env":{{"control_host":"usc.quickconnect.to"}},
                "service":{{"port":{lan},"ext_port":0}},"smartdns":{{"lan":["localhost"]}}}}"#
        ))
    })
    .await;
    (server, asked)
}

fn client(server: &MockNas, relay_only: bool, store: &Arc<Store>) -> Arc<DsmClient> {
    let directory = Directory::at(&server.url()).unwrap();
    let store = Some(store.clone() as Arc<dyn SecretStore>);
    let id = QuickConnectId::parse("My-NAS").unwrap();
    DsmClient::with_directory(directory, id, relay_only, store, None).unwrap()
}

async fn login(client: &DsmClient, otp: Option<&str>) -> Result<(), DsmError> {
    let (account, password) = (FakeDsm::ACCOUNT.to_owned(), FakeDsm::PASSWORD.to_owned());
    let device = FakeDsm::DEVICE_NAME.to_owned();
    let otp = otp.map(str::to_owned);
    client.login(account, password, device, otp, true).await
}

#[tokio::test]
async fn synology_is_asked_once() {
    let (nas, dsm) = FakeDsm::start().await;
    let (server, asked) = directory(port(&nas), "0".to_owned()).await;
    let store = Arc::new(Store::default());

    let first = client(&server, false, &store);
    assert_eq!(first.route(), None);
    login(&first, Some(FakeDsm::OTP)).await.unwrap();
    assert_eq!(first.route(), Some(Route::Lan));
    assert_eq!(first.list_albums(0, 3).await.unwrap().total, 720);
    let url = first.stream_url("music_1".to_owned()).unwrap();
    assert!(url.starts_with(&nas.url()));

    // The app restarts, without Synology.
    drop(server);
    let (elsewhere, _) = directory("1".to_owned(), "0".to_owned()).await;
    let second = client(&elsewhere, false, &store);
    assert!(second.resume().await.unwrap());
    assert_eq!(second.list_albums(0, 3).await.unwrap().total, 720);
    assert_eq!(*asked.lock().unwrap(), ["directory"]);
    assert_eq!(dsm.logins().len(), 1);
}

#[tokio::test]
async fn through_the_relay() {
    let (nas, _dsm) = FakeDsm::start().await;
    let store = Arc::new(Store::default());
    // Nothing listens on port 1.
    let (server, asked) = directory("1".to_owned(), port(&nas)).await;
    let outside = client(&server, false, &store);
    login(&outside, Some(FakeDsm::OTP)).await.unwrap();
    assert_eq!(outside.route(), Some(Route::Relay));
    assert_eq!(*asked.lock().unwrap(), ["directory", "relay"]);
    let kept = store.0.lock().unwrap()["quickconnect/addresses"].clone();
    assert_eq!(kept, "lan https://localhost:1");

    // The switch of the test app.
    let (server, _) = directory(port(&nas), port(&nas)).await;
    let forced = client(&server, true, &store);
    assert!(forced.resume().await.unwrap());
    assert_eq!(forced.route(), Some(Route::Relay));
}

#[tokio::test]
async fn an_id_that_leads_nowhere() {
    let server = MockNas::always(Reply::json(r#"{"errno":4,"suberrno":1}"#)).await;
    let store = Arc::new(Store::default());
    let result = client(&server, false, &store).discover().await;
    assert!(
        matches!(result, Err(DsmError::UnknownQuickConnectId)),
        "{result:?}"
    );
}

#[tokio::test]
async fn one_field_for_an_address_or_an_id() {
    let (nas, _dsm) = FakeDsm::start().await;
    let without_scheme = nas.url().replace("https://", " ") + " ";
    for typed in [nas.url(), without_scheme] {
        let client = DsmClient::new(typed.clone(), None, None).unwrap();
        // An address is known at once; an ID waits for the first call.
        assert_eq!(client.route(), Some(Route::Direct), "{typed}");
        client.discover().await.unwrap();
    }
    for typed in ["my-nas", "https://my-nas.us5.quickconnect.to/"] {
        let client = DsmClient::new(typed.to_owned(), None, None).unwrap();
        assert_eq!(client.route(), None, "{typed}");
    }
    for typed in ["", "a b", "http://nas.example.com"] {
        let result = DsmClient::new(typed.to_owned(), None, None).err();
        assert!(
            matches!(result, Some(DsmError::InvalidUrl { .. })),
            "{typed}: {result:?}"
        );
    }
}
