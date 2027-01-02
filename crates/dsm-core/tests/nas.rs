// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

//! Finding a NAS that has several addresses, and finding it again when the network changes.

use std::net::TcpListener;
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use dsm_core::{
    Address, Client, Credentials, DsmError, Locator, Nas, Route, SecondFactor, Secret, Session,
    SessionKeeper, Stage, Work,
};
use mock_nas::{Cert, FakeDsm, MockNas, Reply, Request};

const INFO: (&str, u32, &str) = ("SYNO.AudioStation.Info", 6, "getinfo");

#[derive(Default)]
struct Book {
    remembered: Mutex<Vec<Address>>,
    directory: Mutex<Vec<Address>>,
    relay: Mutex<Vec<Address>>,
    unknown_id: bool,
    /// Leaves the relay at the first occasion.
    impatient: bool,
    asked: Mutex<Vec<Stage>>,
}

impl Book {
    fn asked(&self) -> Vec<Stage> {
        std::mem::take(&mut self.asked.lock().unwrap())
    }
}

impl Locator for Book {
    fn addresses(&self, stage: Stage) -> Work<'_, Result<Vec<Address>, DsmError>> {
        self.asked.lock().unwrap().push(stage);
        let list = match stage {
            Stage::Remembered => &self.remembered,
            Stage::Directory if self.unknown_id => {
                return Box::pin(async { Err(DsmError::UnknownQuickConnectId) });
            }
            Stage::Directory => &self.directory,
            Stage::Relay => &self.relay,
        };
        let list = list.lock().unwrap().clone();
        Box::pin(async move { Ok(list) })
    }

    fn relay_patience(&self) -> Duration {
        match self.impatient {
            true => Duration::ZERO,
            false => Duration::from_secs(60),
        }
    }
}

fn at(route: Route, url: String) -> Address {
    Address { route, url }
}

fn remembering<const N: usize>(addresses: [Address; N]) -> Arc<Book> {
    Arc::new(Book {
        remembered: Mutex::new(addresses.into()),
        ..Book::default()
    })
}

fn client(book: &Arc<Book>) -> Client {
    Client::new(Nas::Find(book.clone()), &[], Some(Arc::new(Keeper)), None).unwrap()
}

/// The same DSM behind one more address.
async fn door(dsm: &Arc<FakeDsm>) -> MockNas {
    let dsm = dsm.clone();
    MockNas::start(Cert::Trusted, move |request| dsm.reply(request)).await
}

/// Connects, then never says anything: a LAN address seen from outside.
fn silent() -> (TcpListener, String) {
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let url = format!(
        "https://localhost:{}",
        listener.local_addr().unwrap().port()
    );
    (listener, url)
}

/// Nothing listens there.
fn closed() -> String {
    silent().1
}

fn known_device() -> Credentials {
    Credentials {
        account: FakeDsm::ACCOUNT.to_owned(),
        password: Secret::new(FakeDsm::PASSWORD),
        device_name: FakeDsm::DEVICE_NAME.to_owned(),
        second_factor: SecondFactor::DeviceToken(Secret::new(FakeDsm::DEVICE_TOKEN)),
    }
}

struct Keeper;

impl SessionKeeper for Keeper {
    fn credentials(&self) -> Work<'_, Option<Credentials>> {
        Box::pin(async { Some(known_device()) })
    }
    fn renewed<'a>(&'a self, _: &'a Session) -> Work<'a, ()> {
        Box::pin(async {})
    }
    fn refused<'a>(&'a self, _: &'a DsmError) -> Work<'a, ()> {
        Box::pin(async {})
    }
}

async fn info(client: &Client) -> Result<serde_json::Value, DsmError> {
    client.call(INFO.0, INFO.1, INFO.2, &[]).await
}

#[tokio::test]
async fn a_lan_address_that_does_not_answer_delays_nothing() {
    let dsm = FakeDsm::new();
    let outside = door(&dsm).await;
    let (_listener, lan) = silent();
    let book = remembering([at(Route::Lan, lan), at(Route::Direct, outside.url())]);

    let client = client(&book);
    assert_eq!(client.route(), None);
    let start = Instant::now();
    client.login(&known_device()).await.unwrap();
    assert!(start.elapsed() < Duration::from_secs(2), "{start:?}");
    assert_eq!(client.route(), Some(Route::Direct));
    assert_eq!(book.asked(), [Stage::Remembered], "Synology is not asked");
}

#[tokio::test]
async fn the_lan_is_preferred_even_when_it_answers_later() {
    let dsm = FakeDsm::new();
    let outside = door(&dsm).await;
    let served = dsm.clone();
    let home = MockNas::start(Cert::Trusted, move |request| {
        let reply = served.reply(request);
        match request.param("method") {
            "query" => reply.after(Duration::from_millis(700)),
            _ => reply,
        }
    })
    .await;
    let book = remembering([at(Route::Lan, home.url()), at(Route::Direct, outside.url())]);
    let client = client(&book);
    let start = Instant::now();
    client.login(&known_device()).await.unwrap();
    assert!(start.elapsed() < Duration::from_millis(600), "{start:?}");
    assert_eq!(client.route(), Some(Route::Direct), "nothing waits");

    while client.route() != Some(Route::Lan) {
        assert!(start.elapsed() < Duration::from_secs(5));
        tokio::time::sleep(Duration::from_millis(20)).await;
    }
    info(&client).await.unwrap();
    assert_eq!(dsm.logins().len(), 1, "the session goes on");
}

#[tokio::test]
async fn another_machine_at_the_lan_address_gets_nothing() {
    let dsm = FakeDsm::new();
    let outside = door(&dsm).await;
    let stranger = MockNas::start(Cert::WrongName, |r| panic!("received {r:?}")).await;
    let book = remembering([
        at(Route::Lan, stranger.url()),
        at(Route::Direct, outside.url()),
    ]);
    let client = client(&book);
    client.login(&known_device()).await.unwrap();
    assert_eq!(client.route(), Some(Route::Direct));
}

#[tokio::test]
async fn something_else_than_a_dsm_is_not_the_nas() {
    let dsm = FakeDsm::new();
    let outside = door(&dsm).await;
    let router = MockNas::always(Reply::json("<html>my router</html>")).await;
    let book = remembering([at(Route::Lan, router.url())]);
    *book.directory.lock().unwrap() = vec![at(Route::Direct, outside.url())];
    let client = client(&book);
    client.login(&known_device()).await.unwrap();
    assert_eq!(client.route(), Some(Route::Direct));
}

#[tokio::test]
async fn an_outdated_list_then_the_directory_and_the_relay_last() {
    let dsm = FakeDsm::new();
    let (direct, relay) = (door(&dsm).await, door(&dsm).await);
    let book = remembering([at(Route::Lan, closed())]);
    *book.directory.lock().unwrap() = vec![at(Route::Direct, direct.url())];
    *book.relay.lock().unwrap() = vec![at(Route::Relay, relay.url())];

    let first = client(&book);
    first.login(&known_device()).await.unwrap();
    assert_eq!(first.route(), Some(Route::Direct));
    assert_eq!(book.asked(), [Stage::Remembered, Stage::Directory]);

    *book.directory.lock().unwrap() = vec![at(Route::Direct, closed())];
    let second = client(&book);
    second.login(&known_device()).await.unwrap();
    assert_eq!(second.route(), Some(Route::Relay));
    assert_eq!(
        book.asked(),
        [Stage::Remembered, Stage::Directory, Stage::Relay]
    );
}

#[tokio::test]
async fn leaving_home_during_use() {
    let dsm = FakeDsm::new();
    let (home, outside) = (door(&dsm).await, door(&dsm).await);
    let book = remembering([at(Route::Lan, home.url())]);
    let client = client(&book);
    client.login(&known_device()).await.unwrap();
    assert_eq!(client.route(), Some(Route::Lan));
    let url = |c: &Client| c.authenticated_url(INFO.0, INFO.1, INFO.2, &[]).unwrap();
    assert!(url(&client).as_str().starts_with(&home.url()));
    book.asked();

    book.remembered
        .lock()
        .unwrap()
        .push(at(Route::Direct, outside.url()));
    drop(home);
    // Together: one search for all.
    let calls = (0..5).map(|_| {
        let client = client.clone();
        tokio::spawn(async move { info(&client).await })
    });
    for call in calls.collect::<Vec<_>>() {
        call.await.unwrap().unwrap();
    }
    assert_eq!(client.route(), Some(Route::Direct));
    assert_eq!(book.asked(), [Stage::Remembered]);
    assert_eq!(dsm.logins().len(), 1, "the session goes on");
    assert!(url(&client).as_str().starts_with(&outside.url()));
}

/// A NAS known by two addresses, one of which can be made silent.
struct House {
    dsm: Arc<FakeDsm>,
    _home: MockNas,
    _outside: MockNas,
    silent: Arc<AtomicBool>,
    client: Client,
}

impl House {
    /// Logged in through the address that `leave` silences.
    async fn new() -> Self {
        let dsm = FakeDsm::new();
        let outside = door(&dsm).await;
        let silent = Arc::new(AtomicBool::new(false));
        let (served, is_silent) = (dsm.clone(), silent.clone());
        let home = MockNas::start(Cert::Trusted, move |request| {
            let hour = Duration::from_secs(3600);
            match is_silent.load(Ordering::SeqCst) {
                true => Reply::status(200).after(hour),
                false => served.reply(request),
            }
        })
        .await;
        let book = remembering([at(Route::Lan, home.url())]);
        let client = client(&book);
        client.login(&known_device()).await.unwrap();
        book.remembered
            .lock()
            .unwrap()
            .push(at(Route::Direct, outside.url()));
        Self {
            dsm,
            _home: home,
            _outside: outside,
            silent,
            client,
        }
    }

    fn leave(&self) {
        self.silent.store(true, Ordering::SeqCst);
    }

    async fn check(&self, start: Instant, limit: Duration) {
        assert!(start.elapsed() < limit, "{:?}", start.elapsed());
        assert_eq!(self.client.route(), Some(Route::Direct));
        assert_eq!(self.dsm.logins().len(), 1);
    }
}

#[tokio::test]
async fn an_address_that_goes_silent_is_not_waited_for() {
    let house = House::new().await;
    house.leave();
    let start = Instant::now();
    info(&house.client).await.unwrap();
    house.check(start, Duration::from_secs(5)).await;
}

#[tokio::test]
async fn told_that_the_network_changed_the_next_call_does_not_wait() {
    let house = House::new().await;
    house.leave();
    let start = Instant::now();
    house.client.network_changed().unwrap();
    // The player may still ask for a URL before that call.
    let url = house.client.authenticated_url(INFO.0, INFO.1, INFO.2, &[]);
    assert!(url.is_ok());
    info(&house.client).await.unwrap();
    house.check(start, Duration::from_secs(2)).await;
}

#[tokio::test]
async fn told_that_the_network_changed_calls_under_way_do_not_wait() {
    let house = House::new().await;
    house.leave();
    let start = Instant::now();
    let client = house.client.clone();
    let call = tokio::spawn(async move { info(&client).await });
    tokio::time::sleep(Duration::from_millis(200)).await;
    house.client.network_changed().unwrap();
    call.await.unwrap().unwrap();
    house.check(start, Duration::from_secs(2)).await;
}

#[tokio::test]
async fn a_search_starts_again_when_the_network_changes() {
    let house = House::new().await;
    let book = remembering([at(Route::Lan, house._home.url())]);
    let client = client(&book);
    house.leave();
    let start = Instant::now();
    let searching = client.clone();
    let login = tokio::spawn(async move { searching.login(&known_device()).await });
    tokio::time::sleep(Duration::from_millis(200)).await;
    house.silent.store(false, Ordering::SeqCst);
    client.network_changed().unwrap();
    login.await.unwrap().unwrap();
    assert!(start.elapsed() < Duration::from_secs(2));
    // The one of `House::new`, and this one, sent once.
    assert_eq!(house.dsm.logins().len(), 2);
}

#[tokio::test]
async fn a_call_under_way_at_a_single_address_is_made_again() {
    let dsm = FakeDsm::new();
    let served = dsm.clone();
    let calls = Arc::new(AtomicUsize::new(0));
    let count = calls.clone();
    let nas = MockNas::start(Cert::Trusted, move |request| {
        let reply = served.reply(request);
        match request.param("method") {
            "getinfo" if count.fetch_add(1, Ordering::SeqCst) == 0 => {
                reply.after(Duration::from_secs(3600))
            }
            _ => reply,
        }
    })
    .await;
    let client = Client::new(&nas.url(), &[], None, None).unwrap();
    client.login(&known_device()).await.unwrap();
    let start = Instant::now();
    let calling = client.clone();
    let call = tokio::spawn(async move { info(&calling).await });
    tokio::time::sleep(Duration::from_millis(200)).await;
    client.network_changed().unwrap();
    call.await.unwrap().unwrap();
    assert!(start.elapsed() < Duration::from_secs(2));
    assert_eq!(calls.load(Ordering::SeqCst), 2);
}

#[tokio::test]
async fn a_change_of_network_with_a_single_address() {
    let (nas, dsm) = FakeDsm::start().await;
    let client = Client::new(&nas.url(), &[], None, None).unwrap();
    client.network_changed().unwrap();
    client.login(&known_device()).await.unwrap();
    client.network_changed().unwrap();
    info(&client).await.unwrap();
    assert_eq!(dsm.logins().len(), 1);
}

#[tokio::test]
async fn a_slow_nas_is_not_asked_twice() {
    let dsm = FakeDsm::new();
    let served = dsm.clone();
    let calls = Arc::new(AtomicUsize::new(0));
    let count = calls.clone();
    let nas = MockNas::start(Cert::Trusted, move |request| {
        let reply = served.reply(request);
        match request.param("method") {
            "getinfo" => {
                count.fetch_add(1, Ordering::SeqCst);
                reply.after(Duration::from_secs(4))
            }
            _ => reply,
        }
    })
    .await;
    let book = remembering([at(Route::Lan, nas.url())]);
    let client = client(&book);
    client.login(&known_device()).await.unwrap();
    info(&client).await.unwrap();
    assert_eq!(calls.load(Ordering::SeqCst), 1);
}

#[tokio::test]
async fn a_session_tied_to_an_ip_is_renewed_at_the_new_address() {
    let dsm = FakeDsm::new();
    let (home, outside) = (door(&dsm).await, door(&dsm).await);
    let book = remembering([at(Route::Lan, home.url())]);
    let client = client(&book);
    client.login(&known_device()).await.unwrap();

    *book.remembered.lock().unwrap() = vec![at(Route::Direct, outside.url())];
    drop(home);
    dsm.end_sessions(150);
    info(&client).await.unwrap();
    assert_eq!(dsm.logins().len(), 2);
}

#[tokio::test]
async fn a_lost_nas_is_an_error_until_it_comes_back() {
    let dsm = FakeDsm::new();
    let home = door(&dsm).await;
    let book = remembering([at(Route::Lan, home.url())]);
    let client = client(&book);
    client.login(&known_device()).await.unwrap();

    drop(home);
    let error = info(&client).await.unwrap_err();
    assert!(matches!(error, DsmError::Unreachable(_)), "{error:?}");
    assert_eq!(client.route(), None);
    let url = client.authenticated_url(INFO.0, INFO.1, INFO.2, &[]);
    assert!(matches!(url, Err(DsmError::Unreachable(_))), "{url:?}");

    let back = door(&dsm).await;
    *book.remembered.lock().unwrap() = vec![at(Route::Lan, back.url())];
    info(&client).await.unwrap();
    assert_eq!(dsm.logins().len(), 1, "the session was kept meanwhile");
}

#[tokio::test]
async fn an_unknown_id_is_said_as_such() {
    let book = Arc::new(Book {
        unknown_id: true,
        ..Book::default()
    });
    *book.remembered.lock().unwrap() = vec![at(Route::Lan, closed())];
    let result = client(&book).login(&known_device()).await;
    assert!(
        matches!(result, Err(DsmError::UnknownQuickConnectId)),
        "{result:?}"
    );
}

#[tokio::test]
async fn the_relay_is_left_when_a_direct_address_answers() {
    let dsm = FakeDsm::new();
    let (relay, home) = (door(&dsm).await, door(&dsm).await);
    let book = Arc::new(Book {
        impatient: true,
        ..Book::default()
    });
    *book.relay.lock().unwrap() = vec![at(Route::Relay, relay.url())];
    let client = client(&book);
    client.login(&known_device()).await.unwrap();
    assert_eq!(client.route(), Some(Route::Relay));

    *book.remembered.lock().unwrap() = vec![at(Route::Lan, home.url())];
    let start = Instant::now();
    while client.route() != Some(Route::Lan) {
        assert!(start.elapsed() < Duration::from_secs(5));
        info(&client).await.unwrap();
        tokio::time::sleep(Duration::from_millis(20)).await;
    }
    info(&client).await.unwrap();
    assert_eq!(dsm.logins().len(), 1);
}

#[tokio::test]
async fn a_refused_login_is_not_tried_at_every_address() {
    let dsm = FakeDsm::new();
    let (home, outside) = (door(&dsm).await, door(&dsm).await);
    let book = remembering([at(Route::Lan, home.url()), at(Route::Direct, outside.url())]);
    let mut wrong = known_device();
    wrong.password = Secret::new("no");
    let result = client(&book).login(&wrong).await;
    assert!(matches!(result, Err(DsmError::InvalidCredentials)));
    assert_eq!(dsm.logins().len(), 1);
}

#[tokio::test]
async fn a_nas_that_does_not_understand_the_short_question() {
    let dsm = FakeDsm::new();
    let served = dsm.clone();
    let nas = MockNas::start(Cert::Trusted, move |request| match request.param("query") {
        "" | "all" => served.reply(request),
        // Only the first of the names asked for.
        names => served.reply(&Request {
            query: [(
                "query".to_owned(),
                names.split(',').next().unwrap().to_owned(),
            )]
            .into(),
            ..request.clone()
        }),
    })
    .await;
    let client = Client::new(
        &nas.url(),
        &["SYNO.API.Auth", "SYNO.AudioStation.Album"],
        None,
        None,
    )
    .unwrap();
    client.login(&known_device()).await.unwrap();
    let album: Result<serde_json::Value, _> =
        client.call("SYNO.AudioStation.Album", 3, "list", &[]).await;
    album.unwrap();
}

#[tokio::test]
async fn audio_station_that_starts_after_dsm_is_found() {
    let dsm = FakeDsm::new();
    let home = door(&dsm).await;
    let book = remembering([at(Route::Lan, home.url())]);
    let client = client(&book);
    client.login(&known_device()).await.unwrap();
    drop(home);

    // The NAS starts again: DSM answers before its packages are there.
    let (served, started) = (dsm.clone(), Arc::new(AtomicBool::new(false)));
    let is_started = started.clone();
    let back = MockNas::start(Cert::Trusted, move |request| {
        if request.param("method") == "query" && !is_started.load(Ordering::SeqCst) {
            return Reply::json(
                r#"{"data":{"SYNO.API.Auth":{"path":"entry.cgi","minVersion":1,"maxVersion":7}},"success":true}"#,
            );
        }
        served.reply(request)
    })
    .await;
    *book.remembered.lock().unwrap() = vec![at(Route::Lan, back.url())];
    let early = info(&client).await;
    assert!(
        matches!(early, Err(DsmError::ApiNotFound { .. })),
        "{early:?}"
    );

    started.store(true, Ordering::SeqCst);
    info(&client).await.unwrap();
}
