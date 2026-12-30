//! Login and session against a fake DSM that checks what it receives.

use std::sync::{Arc, Mutex};

use dsm_core::{Client, Credentials, DsmError, LogLevel, Logger, SecondFactor, Secret};
use mock_nas::{Cert, DSM_741, FakeDsm, MockNas, Reply};

fn credentials(second_factor: SecondFactor) -> Credentials {
    Credentials {
        account: FakeDsm::ACCOUNT.to_owned(),
        password: Secret::new(FakeDsm::PASSWORD),
        device_name: FakeDsm::DEVICE_NAME.to_owned(),
        second_factor,
    }
}

fn otp(code: &str) -> SecondFactor {
    SecondFactor::Otp(Secret::new(code))
}

async fn list_albums(client: &Client) -> Result<serde_json::Value, DsmError> {
    client.call("SYNO.AudioStation.Album", 3, "list", &[]).await
}

#[tokio::test]
async fn otp_then_device_token() {
    let (nas, dsm) = FakeDsm::start().await;
    let client = Client::new(&nas.url(), None).unwrap();

    let err = client.login(&credentials(SecondFactor::None)).await;
    assert!(matches!(err, Err(DsmError::OtpRequired)), "{err:?}");
    assert!(matches!(
        list_albums(&client).await,
        Err(DsmError::LoginRequired)
    ));

    let token = client.login(&credentials(otp(FakeDsm::OTP))).await.unwrap();
    let token = token.expect("DSM issues a device token with an OTP");
    assert_eq!(token.expose(), FakeDsm::DEVICE_TOKEN);
    assert_eq!(list_albums(&client).await.unwrap()["total"], 720);

    // A new start of the app: the token replaces the OTP.
    let client = Client::new(&nas.url(), None).unwrap();
    let login = credentials(SecondFactor::DeviceToken(token));
    client.login(&login).await.unwrap();
    assert_eq!(list_albums(&client).await.unwrap()["total"], 720);

    let sent = dsm.logins();
    assert_eq!(sent.len(), 3);
    for request in &sent {
        assert_eq!(request.raw_query, "", "secrets belong in the body");
        assert_eq!(request.param("version"), "6");
    }
    assert_eq!(sent[1].param("enable_device_token"), "yes");
    assert_eq!(sent[2].param("otp_code"), "");
}

#[tokio::test]
async fn refused_logins_are_sent_once() {
    let (nas, dsm) = FakeDsm::start().await;
    let client = Client::new(&nas.url(), None).unwrap();

    let mut wrong = credentials(SecondFactor::None);
    wrong.password = Secret::new("nope");
    let err = client.login(&wrong).await;
    assert!(matches!(err, Err(DsmError::InvalidCredentials)), "{err:?}");
    assert_eq!(dsm.logins().len(), 1);

    let err = client.login(&credentials(otp("000000"))).await;
    assert!(matches!(err, Err(DsmError::OtpRejected)), "{err:?}");
    assert_eq!(dsm.logins().len(), 2);
}

#[tokio::test]
async fn an_ended_session_asks_for_a_login() {
    // 106 and 119 are documented; the answer after a logout, 105, stays an API error for now.
    let info = Reply::fixture(DSM_741, "info_query_all");
    for code in [106, 107, 119] {
        let info = info.clone();
        let nas = MockNas::start(Cert::Trusted, move |request| match request.path.as_str() {
            "/webapi/query.cgi" => info.clone(),
            "/webapi/entry.cgi" => Reply::fixture(DSM_741, "auth_v6_login_otp"),
            _ => Reply::json(&format!(r#"{{"error":{{"code":{code}}},"success":false}}"#)),
        })
        .await;
        let client = Client::new(&nas.url(), None).unwrap();
        client.login(&credentials(otp(FakeDsm::OTP))).await.unwrap();
        let err = list_albums(&client).await;
        assert!(
            matches!(err, Err(DsmError::LoginRequired)),
            "{code}: {err:?}"
        );
    }

    let (nas, dsm) = FakeDsm::start().await;
    let client = Client::new(&nas.url(), None).unwrap();
    client.login(&credentials(otp(FakeDsm::OTP))).await.unwrap();
    dsm.end_sessions();
    let err = list_albums(&client).await;
    assert!(
        matches!(err, Err(DsmError::Api { code: 105, .. })),
        "{err:?}"
    );
}

#[tokio::test]
async fn a_redirect_does_not_carry_the_password_away() {
    let (thief, stolen) = FakeDsm::start().await;
    let target = format!("{}/webapi/entry.cgi", thief.url());
    let nas = MockNas::start(Cert::Trusted, move |request| match request.path.as_str() {
        "/webapi/query.cgi" => Reply::fixture(DSM_741, "info_query_all"),
        _ => Reply {
            location: target.clone(),
            ..Reply::status(307)
        },
    })
    .await;
    let client = Client::new(&nas.url(), None).unwrap();
    let err = client.login(&credentials(SecondFactor::None)).await;
    assert!(matches!(err, Err(DsmError::HttpStatus(307))), "{err:?}");
    assert!(stolen.logins().is_empty());
}

#[tokio::test]
async fn an_api_path_cannot_point_to_another_host() {
    let nas = MockNas::always(Reply::json(
        r#"{"success":true,"data":{"SYNO.API.Auth":{"path":"https://evil.example/x","minVersion":1,"maxVersion":7}}}"#,
    ))
    .await;
    let client = Client::new(&nas.url(), None).unwrap();
    let err = client.login(&credentials(SecondFactor::None)).await;
    assert!(matches!(err, Err(DsmError::Decode(_))), "{err:?}");
}

#[derive(Default)]
struct Lines(Mutex<String>);

impl Logger for Lines {
    fn log(&self, _: LogLevel, message: &str) {
        let mut lines = self.0.lock().unwrap();
        lines.push_str(message);
        lines.push('\n');
    }
}

#[tokio::test]
async fn secrets_never_reach_logs_errors_or_debug() {
    let (nas, _dsm) = FakeDsm::start().await;
    let lines = Arc::new(Lines::default());
    let client = Client::new(&nas.url(), Some(lines.clone())).unwrap();
    let mut seen = String::new();
    for second_factor in [
        SecondFactor::None,
        otp("654321"),
        otp(FakeDsm::OTP),
        SecondFactor::DeviceToken(Secret::new(FakeDsm::DEVICE_TOKEN)),
    ] {
        let credentials = credentials(second_factor);
        let result = client.login(&credentials).await;
        seen.push_str(&format!("{credentials:?} {result:?}\n"));
    }
    list_albums(&client).await.unwrap();
    let sid = "REDACTED-SID-2";
    let url = client
        .authenticated_url("SYNO.AudioStation.Stream", 2, "stream", &[])
        .unwrap();
    assert!(url.as_str().contains(sid), "the session in use");
    drop(nas);
    seen.push_str(&format!("{:?}\n", list_albums(&client).await));
    seen.push_str(&lines.0.lock().unwrap());

    assert!(seen.contains("login: session opened"), "{seen}");
    for secret in [
        FakeDsm::PASSWORD,
        FakeDsm::OTP,
        "654321",
        FakeDsm::DEVICE_TOKEN,
        "REDACTED-SID",
    ] {
        assert!(!seen.contains(secret), "{secret} leaked:\n{seen}");
    }
}
