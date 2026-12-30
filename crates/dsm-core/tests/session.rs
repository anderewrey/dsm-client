// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

//! What happens when DSM ends a session.

use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;

use dsm_core::{
    Client, Credentials, DsmError, LogLevel, Logger, SecondFactor, Secret, Session, SessionKeeper,
    Work,
};
use mock_nas::{FakeDsm, MockNas};

const ALBUM: &str = "SYNO.AudioStation.Album";

fn credentials(second_factor: SecondFactor) -> Credentials {
    Credentials {
        account: FakeDsm::ACCOUNT.to_owned(),
        password: Secret::new(FakeDsm::PASSWORD),
        device_name: FakeDsm::DEVICE_NAME.to_owned(),
        second_factor,
    }
}

/// Offers the password and the device token until DSM refuses them.
struct Keeper {
    credentials: Mutex<Option<Credentials>>,
    renewed: AtomicUsize,
}

impl SessionKeeper for Keeper {
    fn credentials(&self) -> Work<'_, Option<Credentials>> {
        Box::pin(async { self.credentials.lock().unwrap().clone() })
    }

    fn renewed<'a>(&'a self, _: &'a Session) -> Work<'a, ()> {
        Box::pin(async {
            self.renewed.fetch_add(1, Ordering::SeqCst);
        })
    }

    fn refused<'a>(&'a self, _: &'a DsmError) -> Work<'a, ()> {
        Box::pin(async { *self.credentials.lock().unwrap() = None })
    }
}

#[derive(Default)]
struct Lines(Mutex<Vec<String>>);

impl Logger for Lines {
    fn log(&self, _: LogLevel, message: &str) {
        self.0.lock().unwrap().push(message.to_owned());
    }
}

struct Setup {
    nas: MockNas,
    dsm: Arc<FakeDsm>,
    client: Client,
    keeper: Arc<Keeper>,
    lines: Arc<Lines>,
}

/// A client already logged in, whose only login so far is the first one.
async fn logged_in() -> Setup {
    let (nas, dsm) = FakeDsm::start().await;
    let token = SecondFactor::DeviceToken(Secret::new(FakeDsm::DEVICE_TOKEN));
    let keeper = Arc::new(Keeper {
        credentials: Mutex::new(Some(credentials(token.clone()))),
        renewed: AtomicUsize::new(0),
    });
    let lines = Arc::new(Lines::default());
    let client = Client::new(&nas.url(), &[], Some(keeper.clone()), Some(lines.clone())).unwrap();
    client.login(&credentials(token)).await.unwrap();
    Setup {
        nas,
        dsm,
        client,
        keeper,
        lines,
    }
}

async fn albums(client: &Client) -> Result<serde_json::Value, DsmError> {
    client.call(ALBUM, 3, "list", &[]).await
}

#[tokio::test]
async fn an_ended_session_is_renewed_whatever_the_code() {
    for code in [105, 106, 107, 119, 150] {
        let s = logged_in().await;
        s.dsm.end_sessions(code);
        assert_eq!(albums(&s.client).await.unwrap()["total"], 720, "{code}");
        assert_eq!(s.dsm.logins().len(), 2, "{code}");
        assert_eq!(s.dsm.logins()[1].param("otp_code"), "");
        assert_eq!(s.keeper.renewed.load(Ordering::SeqCst), 1);
        let expected = format!("session renewed after code {code}");
        assert!(s.lines.0.lock().unwrap().contains(&expected));
        // The new session is used from now on.
        albums(&s.client).await.unwrap();
        assert_eq!(s.dsm.logins().len(), 2, "{code}");
    }
}

#[tokio::test(flavor = "multi_thread")]
async fn calls_that_fail_together_share_one_login() {
    for code in [105, 119] {
        let s = logged_in().await;
        s.dsm.end_sessions(code);
        s.dsm.delay_logins(Duration::from_millis(100));
        let calls: Vec<_> = (0..50)
            .map(|_| {
                let client = s.client.clone();
                tokio::spawn(async move { albums(&client).await })
            })
            .collect();
        for call in calls {
            call.await.unwrap().unwrap();
        }
        assert_eq!(s.dsm.logins().len(), 2, "{code}");
        assert_eq!(s.dsm.sessions().len(), 1, "{code}");
    }
}

#[tokio::test(flavor = "multi_thread")]
async fn a_changed_password_is_offered_once() {
    let s = logged_in().await;
    s.dsm.change_password();
    s.dsm.end_sessions(105);
    s.dsm.delay_logins(Duration::from_millis(100));
    let calls: Vec<_> = (0..20)
        .map(|_| {
            let client = s.client.clone();
            tokio::spawn(async move { albums(&client).await })
        })
        .collect();
    let mut refused = 0;
    for call in calls {
        match call.await.unwrap() {
            Err(DsmError::InvalidCredentials) => refused += 1,
            Err(DsmError::LoginRequired) => {}
            other => panic!("{other:?}"),
        }
    }
    assert!(refused > 0);
    let later = albums(&s.client).await;
    assert!(matches!(later, Err(DsmError::LoginRequired)), "{later:?}");
    assert_eq!(
        s.dsm.logins().len(),
        2,
        "one attempt, whatever happens next"
    );
}

#[tokio::test]
async fn a_revoked_device_asks_for_an_otp() {
    let s = logged_in().await;
    s.dsm.revoke_device();
    s.dsm.end_sessions(119);
    let result = albums(&s.client).await;
    assert!(matches!(result, Err(DsmError::OtpRequired)), "{result:?}");
    assert!(s.keeper.credentials.lock().unwrap().is_none());
}

#[tokio::test]
async fn a_missing_permission_does_not_log_in_again() {
    let s = logged_in().await;
    s.dsm.deny(ALBUM);
    for _ in 0..3 {
        let result = albums(&s.client).await;
        assert!(
            matches!(&result, Err(DsmError::PermissionDenied { api }) if api == ALBUM),
            "{result:?}"
        );
    }
    assert_eq!(s.dsm.logins().len(), 1);

    // Both at once: the session ends, and the API is still refused afterwards.
    s.dsm.end_sessions(105);
    let result = albums(&s.client).await;
    assert!(matches!(result, Err(DsmError::PermissionDenied { .. })));
    assert_eq!(s.dsm.logins().len(), 2);
}

#[tokio::test]
async fn cancelling_a_call_does_not_cancel_the_renewal() {
    let s = logged_in().await;
    s.dsm.end_sessions(119);
    s.dsm.delay_logins(Duration::from_millis(400));
    let cancelled = tokio::time::timeout(Duration::from_millis(150), albums(&s.client)).await;
    assert!(cancelled.is_err());
    albums(&s.client).await.unwrap();
    assert_eq!(s.dsm.logins().len(), 2);
}

#[tokio::test]
async fn two_devices_do_not_throw_each_other_out_in_a_loop() {
    let s = logged_in().await;
    s.dsm.end_sessions(107);
    albums(&s.client).await.unwrap();
    s.dsm.end_sessions(107);
    let result = albums(&s.client).await;
    assert!(matches!(result, Err(DsmError::LoginRequired)), "{result:?}");
    assert_eq!(s.dsm.logins().len(), 2);
}

#[tokio::test]
async fn without_a_keeper_the_app_is_asked_to_log_in() {
    let (nas, dsm) = FakeDsm::start().await;
    let client = Client::new(&nas.url(), &[], None, None).unwrap();
    let otp = SecondFactor::Otp(Secret::new(FakeDsm::OTP));
    client.login(&credentials(otp)).await.unwrap();
    dsm.end_sessions(119);
    let result = albums(&client).await;
    assert!(matches!(result, Err(DsmError::LoginRequired)), "{result:?}");
    assert_eq!(dsm.logins().len(), 1);
}

#[tokio::test]
async fn a_nas_that_is_down_keeps_everything_for_later() {
    let s = logged_in().await;
    s.dsm.end_sessions(119);
    s.dsm.logins_down(true);
    let result = albums(&s.client).await;
    assert!(
        matches!(result, Err(DsmError::HttpStatus(503))),
        "{result:?}"
    );
    s.dsm.logins_down(false);
    albums(&s.client).await.unwrap();
}

#[tokio::test]
async fn resuming_a_session() {
    let first = logged_in().await;
    let keeper: Arc<dyn SessionKeeper> = first.keeper.clone();
    let restart = || Client::new(&first.nas.url(), &[], Some(keeper.clone()), None).unwrap();

    let sid = Secret::new(first.dsm.sessions()[0].clone());
    let client = restart();
    client.resume(sid.clone()).await.unwrap();
    albums(&client).await.unwrap();
    assert_eq!(first.dsm.logins().len(), 1, "a live session is reused");

    first.dsm.end_sessions(105);
    let client = restart();
    client.resume(sid).await.unwrap();
    albums(&client).await.unwrap();
    assert_eq!(first.dsm.logins().len(), 2, "a dead one is renewed");
}

#[tokio::test]
async fn logout_closes_the_session_and_stays_logged_out() {
    let s = logged_in().await;
    s.client.logout().await;
    assert!(s.dsm.sessions().is_empty());
    let result = albums(&s.client).await;
    assert!(matches!(result, Err(DsmError::LoginRequired)), "{result:?}");
    assert_eq!(s.dsm.logins().len(), 1);
}

#[tokio::test]
async fn logging_out_during_a_renewal_wins() {
    let s = logged_in().await;
    s.dsm.end_sessions(119);
    s.dsm.delay_logins(Duration::from_millis(300));
    let client = s.client.clone();
    let call = tokio::spawn(async move { albums(&client).await });
    tokio::time::sleep(Duration::from_millis(150)).await;
    s.client.logout().await;
    let result = call.await.unwrap();
    assert!(matches!(result, Err(DsmError::LoginRequired)), "{result:?}");
    assert_eq!(s.dsm.logins().len(), 2);
    assert!(s.dsm.sessions().is_empty(), "the late session is closed");
}
