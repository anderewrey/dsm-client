// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

//! Browsing and streaming against a fake DSM replaying the captured fixtures.

use dsm_audiostation::{
    CoverOf, FolderItem, cover_url, list_albums, list_all_songs, list_artist_albums, list_artists,
    list_folder, list_playlist_songs, list_playlists, list_songs, stream_url,
};
use dsm_core::{Client, Credentials, DsmError, SecondFactor, Secret};
use mock_nas::{Cert, FakeDsm, MockNas, Reply, Request};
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
    client.login(&credentials()).await.unwrap();
    (nas, client, requests)
}

fn credentials() -> Credentials {
    Credentials {
        account: FakeDsm::ACCOUNT.to_owned(),
        password: Secret::new(FakeDsm::PASSWORD),
        device_name: FakeDsm::DEVICE_NAME.to_owned(),
        second_factor: SecondFactor::Otp(Secret::new(FakeDsm::OTP)),
    }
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
async fn folders_then_songs() {
    let (_nas, client, requests) = logged_in().await;

    let root = list_folder(&client, None, 0, 3).await.unwrap();
    assert_eq!((root.total, root.offset, root.items.len()), (93, 0, 3));
    let FolderItem::Folder(folder) = &root.items[1] else {
        panic!("not a folder: {:?}", root.items[1]);
    };
    assert_eq!(folder.id, "dir_485");
    assert!(folder.path.ends_with(&folder.name));
    let sent = requests.lock().unwrap().last().unwrap().clone();
    assert!(!sent.query.contains_key("id"));

    let inside = list_folder(&client, Some(&folder.id), 0, 3).await.unwrap();
    let songs: Vec<_> = inside
        .items
        .iter()
        .map(|item| match item {
            FolderItem::Song(song) => song,
            other => panic!("not a song: {other:?}"),
        })
        .collect();
    assert_eq!(songs[0].id, "music_2520");
    assert_eq!(songs[0].audio().filesize, 5469330);
    assert!(songs[0].path.starts_with(&format!("{}/", folder.path)));
    // Each song of a mixed folder keeps its own tags.
    assert_ne!(songs[0].tag().album, songs[2].tag().album);
}

#[tokio::test]
async fn a_folder_page_by_page() {
    let (_nas, client, _) = logged_in().await;
    let page = async |id, offset| list_folder(&client, Some(id), offset, 3).await.unwrap();

    // The folders come first.
    let items = page("dir_514", 11).await.items;
    assert!(matches!(
        items[..],
        [FolderItem::Folder(_), FolderItem::Song(_)]
    ));

    let (first, second, past) = (
        page("dir_393", 0).await,
        page("dir_393", 3).await,
        page("dir_393", 4).await,
    );
    assert_eq!((first.items.len(), second.items.len()), (3, 1));
    assert_eq!((past.total, past.items.len()), (4, 0));
}

#[tokio::test]
async fn an_unknown_folder_is_not_an_ended_session() {
    let (nas, client, requests) = logged_in().await;
    let _nas = nas;
    let before = requests.lock().unwrap().len();
    let error = list_folder(&client, Some("dir_1"), 0, 3).await.unwrap_err();
    assert!(
        matches!(error, DsmError::Api { code: 401, .. }),
        "{error:?}"
    );
    assert_eq!(requests.lock().unwrap().len(), before + 1);
}

#[tokio::test]
async fn playlists_keep_their_order() {
    let (_nas, client, requests) = logged_in().await;
    let playlists = list_playlists(&client, 0, 3).await.unwrap();
    assert_eq!((playlists.total, playlists.items.len()), (15, 3));
    assert!(playlists.items[0].id.contains("__SYNO_"));
    let id = &playlists.items[1].id;
    assert_eq!(id, "playlist_shared_normal/3");

    let first = list_playlist_songs(&client, id, 0, 3).await.unwrap();
    let rest = list_playlist_songs(&client, id, 3, 3).await.unwrap();
    assert_eq!((first.total, first.items.len()), (4, 3));
    assert_eq!((rest.offset, rest.items.len()), (3, 1));
    assert_eq!(first.items[0], first.items[2]);
    assert_ne!(first.items[0], first.items[1]);
    assert!(first.items[0].audio().duration > 0);
    let sent = requests.lock().unwrap().last().unwrap().clone();
    assert_eq!(sent.param("library"), "shared");
    assert_eq!(sent.param("songs_offset"), "3");

    let empty = list_playlist_songs(&client, &playlists.items[2].id, 0, 3).await;
    assert_eq!(empty.unwrap().total, 0);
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
async fn cover_urls_are_the_captured_requests() {
    let (nas, client, _) = logged_in().await;
    let expected = |method, id| {
        format!(
            "{}/webapi/AudioStation/cover.cgi?api=SYNO.AudioStation.Cover&version=3\
             &method={method}&id={id}&_sid=SID-1",
            nas.url()
        )
    };
    let url = |of| cover_url(&client, &of).unwrap();
    assert_eq!(
        url(CoverOf::Song("music_2560".to_owned())),
        expected("getsongcover", "music_2560")
    );
    assert_eq!(
        url(CoverOf::Folder("dir_393".to_owned())),
        expected("getfoldercover", "dir_393")
    );
}

#[tokio::test]
async fn artists_then_their_albums() {
    let (_nas, client, requests) = logged_in().await;
    let artists = list_artists(&client, 0, 3).await.unwrap();
    assert_eq!((artists.total, artists.items.len()), (2, 2));
    assert_eq!(artists.items[0].name, "");
    let name = &artists.items[1].name;
    let albums = list_artist_albums(&client, name, 0, 3).await.unwrap();
    assert_eq!(albums.items.len(), 3);
    let sent = requests.lock().unwrap().last().unwrap().clone();
    assert_eq!(sent.param("artist"), name);
}

#[tokio::test]
async fn nothing_works_without_a_session() {
    let (nas, _dsm) = FakeDsm::start().await;
    let client = Client::new(&nas.url(), dsm_audiostation::APIS, None, None).unwrap();
    client.discover().await.unwrap();
    let required = |e| matches!(e, DsmError::LoginRequired);
    assert!(required(list_albums(&client, 0, 1).await.unwrap_err()));
    assert!(required(stream_url(&client, "music_1").unwrap_err()));
    let folder = CoverOf::Folder("dir_1".to_owned());
    assert!(required(cover_url(&client, &folder).unwrap_err()));
}

#[tokio::test]
async fn every_song() {
    let (_nas, client, requests) = logged_in().await;
    let page = list_all_songs(&client, 0, 3).await.unwrap();
    assert_eq!((page.total, page.items.len()), (7642, 3));
    assert!(page.items.iter().all(|s| !s.path.is_empty()));
    let requests = requests.lock().unwrap();
    let sent = requests.last().unwrap();
    assert_eq!((sent.param("album"), sent.param("library")), ("", "all"));
}

/// What `list_all_songs` gives for an ordinary song and an `odd` one.
async fn songs_with(odd: &'static str) -> Result<Vec<String>, DsmError> {
    let dsm = FakeDsm::new();
    let nas = MockNas::start(Cert::Trusted, move |request| {
        match request.path.ends_with("song.cgi") {
            true => Reply::json(&format!(
                r#"{{"data":{{"offset":0,"total":2,"songs":[{{"id":"music_1","title":"One","path":"/music/1.mp3"}},{odd}]}},"success":true}}"#
            )),
            false => dsm.reply(request),
        }
    })
    .await;
    let client = Client::new(&nas.url(), dsm_audiostation::APIS, None, None).unwrap();
    client.login(&credentials()).await.unwrap();
    let page = list_all_songs(&client, 0, 1000).await?;
    Ok(page.items.into_iter().map(|song| song.id).collect())
}

#[tokio::test]
async fn a_song_with_a_null_tag_does_not_hide_the_others() {
    let mut failed = Vec::new();
    for odd in [
        r#"{"id":"music_2","title":"Two","path":"/music/2.mp3","additional":{"song_tag":{"artist":null}}}"#,
        r#"{"id":"music_2","title":"Two","path":"/music/2.mp3","additional":{"song_tag":{"track":null}}}"#,
        r#"{"id":"music_2","title":"Two","path":"/music/2.mp3","additional":{"song_audio":null}}"#,
    ] {
        match songs_with(odd).await {
            Ok(songs) => assert_eq!(songs, ["music_1", "music_2"]),
            Err(e) => failed.push(e.to_string()),
        }
    }
    assert!(failed.is_empty(), "{failed:#?}");
}
