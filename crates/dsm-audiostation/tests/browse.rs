// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

//! Browsing and streaming against a fake DSM replaying the captured fixtures.

use dsm_audiostation::{list_albums, list_songs, stream_url};
use dsm_core::{Client, Credentials, DsmError, SecondFactor, Secret};
use mock_nas::{Cert, FakeDsm, MockNas, Request};
use std::sync::{Arc, Mutex};

async fn logged_in() -> (MockNas, Client, Arc<Mutex<Vec<Request>>>) {
    let (dsm, requests) = (FakeDsm::new(), Arc::new(Mutex::new(Vec::new())));
    let log = requests.clone();
    let nas = MockNas::start(Cert::Trusted, move |request| {
        log.lock().unwrap().push(request.clone());
        dsm.reply(request)
    })
    .await;
    let client = Client::new(&nas.url(), dsm_audiostation::APIS, None, None).unwrap();
    let credentials = Credentials {
        account: FakeDsm::ACCOUNT.to_owned(),
        password: Secret::new(FakeDsm::PASSWORD),
        device_name: FakeDsm::DEVICE_NAME.to_owned(),
        second_factor: SecondFactor::Otp(Secret::new(FakeDsm::OTP)),
    };
    client.login(&credentials).await.unwrap();
    (nas, client, requests)
}

#[tokio::test]
async fn albums_then_songs() {
    let (_nas, client, requests) = logged_in().await;

    let albums = list_albums(&client, 0, 3).await.unwrap();
    assert_eq!((albums.total, albums.offset), (720, 0));
    assert_eq!(albums.items.len(), 3);
    assert_eq!(albums.items[0].year, 2001);
    assert!(!albums.items[0].album_artist.is_empty());

    let songs = list_songs(&client, "A & B + C", "Émile/Zoé", 0, 50)
        .await
        .unwrap();
    let song = &songs.items[0];
    assert_eq!(song.id, "music_2560");
    assert_eq!((song.tag().disc, song.tag().track), (1, 1));
    assert_eq!(song.audio().duration, 336);
    assert_eq!(song.audio().codec, "mp3");

    let requests = requests.lock().unwrap();
    let sent = requests.last().unwrap();
    assert_eq!(sent.param("album"), "A & B + C");
    assert!(
        sent.raw_query.contains("album=A%20%26%20B%20%2B%20C&"),
        "{}",
        sent.raw_query
    );
    assert_eq!(sent.param("album_artist"), "Émile/Zoé");
}

#[tokio::test]
async fn stream_url_is_the_captured_request() {
    let (nas, client, _) = logged_in().await;
    assert_eq!(
        stream_url(&client, "music_2560").unwrap(),
        format!(
            "{}/webapi/AudioStation/stream.cgi?api=SYNO.AudioStation.Stream&version=2\
             &method=stream&id=music_2560&_sid=SID-1",
            nas.url()
        )
    );
}

#[tokio::test]
async fn nothing_works_without_a_session() {
    let (nas, _dsm) = FakeDsm::start().await;
    let client = Client::new(&nas.url(), dsm_audiostation::APIS, None, None).unwrap();
    client.discover().await.unwrap();
    let required = |e| matches!(e, DsmError::LoginRequired);
    assert!(required(list_albums(&client, 0, 1).await.unwrap_err()));
    assert!(required(stream_url(&client, "music_1").unwrap_err()));
}
