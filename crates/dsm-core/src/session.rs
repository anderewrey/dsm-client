// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

//! The session: opening it, noticing that DSM ended it, renewing it, closing it.
//!
//! DSM has no renewal: a new session is a new login, without OTP thanks to the device token. DSM
//! blocks an address after a few refused logins, so nothing here ever repeats a refused one.

use std::future::Future;
use std::pin::Pin;
use std::sync::Arc;
use std::time::{Duration, Instant};

use serde::de::DeserializeOwned;
use tokio::sync::watch;

use crate::auth::{self, Credentials, LoginData, Secret};
use crate::client::Client;
use crate::log::LogLevel;
use crate::nas::Connection;
use crate::{DsmError, client};

/// A cheap call that every account allowed to use Audio Station may make. It tells a closed session
/// from a missing permission, which DSM both reports as 105.
const PROBE: (&str, u32, &str) = ("SYNO.AudioStation.Info", 6, "getinfo");

/// The APIs used here.
pub(crate) const APIS: [&str; 2] = [auth::API, PROBE.0];

/// Two devices whose logins end each other's session (107) must not do so in a loop.
const DUPLICATE_LOGIN_PAUSE: Duration = Duration::from_secs(60);

pub type Work<'a, T> = Pin<Box<dyn Future<Output = T> + Send + 'a>>;

/// A session just opened.
#[derive(Debug, Clone)]
pub struct Session {
    pub sid: Secret,
    /// Replaces the OTP at the next logins, if DSM issued one.
    pub device_token: Option<Secret>,
}

/// What dsm-core needs to renew a session. dsm-core itself keeps no password.
pub trait SessionKeeper: Send + Sync {
    /// What to log in with, or `None` to let the app ask the user.
    fn credentials(&self) -> Work<'_, Option<Credentials>>;
    /// A session was renewed.
    fn renewed<'a>(&'a self, session: &'a Session) -> Work<'a, ()>;
    /// DSM refused the credentials: do not offer them again.
    fn refused<'a>(&'a self, error: &'a DsmError) -> Work<'a, ()>;
}

type Outcome = Option<Result<(), DsmError>>;

/// At most one renewal runs at a time; calls that need one wait for its outcome.
#[derive(Default)]
pub(crate) struct Renewal {
    running: Option<watch::Receiver<Outcome>>,
    last: Option<Instant>,
}

/// The error code, if it can mean that the session is over. 150: opened from another IP, which
/// happens when the phone changes network.
fn session_code<T>(result: &Result<T, DsmError>) -> Option<i64> {
    match result {
        Err(DsmError::Api { code, .. }) if [105, 106, 107, 119, 150].contains(code) => Some(*code),
        _ => None,
    }
}

impl Client {
    /// Opens the session used by every later call. One request, never retried.
    pub async fn login(&self, credentials: &Credentials) -> Result<Session, DsmError> {
        let session = self.open(credentials).await?;
        self.set_sid(Some(session.sid.clone()));
        self.log(LogLevel::Info, || "login: session opened".to_owned());
        Ok(session)
    }

    /// Takes up a session opened earlier, renewing it if DSM ended it in the meantime.
    pub async fn resume(&self, sid: Secret) -> Result<(), DsmError> {
        self.set_sid(Some(sid));
        self.check_session().await
    }

    /// Makes a cheap call to find out whether the session is alive, and renews it if not.
    pub async fn check_session(&self) -> Result<(), DsmError> {
        let sid = self.sid().ok_or(DsmError::LoginRequired)?;
        match self.probe(&sid).await? {
            None => Ok(()),
            Some(code) => self.renew(&sid, code).await,
        }
    }

    /// Forgets the session, then closes it on the NAS. If the NAS cannot be reached, the session
    /// stays open there until DSM ends it.
    pub async fn logout(&self) {
        let sid = self.0.sid.write().unwrap().take();
        if let Some(sid) = sid {
            self.close(&sid).await;
        }
    }

    /// Calls a method of a DSM API with the current session. `supported` is the highest version of
    /// the API the caller implements. If DSM ended the session, it is renewed and the call is made
    /// again, once.
    pub async fn call<T: DeserializeOwned>(
        &self,
        api: &str,
        supported: u32,
        method: &str,
        params: &[(&str, &str)],
    ) -> Result<T, DsmError> {
        let denied = || DsmError::PermissionDenied {
            api: api.to_owned(),
        };
        let sid = self.sid().ok_or(DsmError::LoginRequired)?;
        let first = self.call_with(&sid, api, supported, method, params).await;
        let Some(code) = session_code(&first) else {
            return first;
        };
        // Another call may have renewed the session already: then `renew` returns at once.
        if code == 105 && self.sid().as_ref() == Some(&sid) && self.probe(&sid).await?.is_none() {
            return Err(denied());
        }
        self.renew(&sid, code).await?;

        let sid = self.sid().ok_or(DsmError::LoginRequired)?;
        let second = self.call_with(&sid, api, supported, method, params).await;
        match session_code(&second) {
            None => second,
            Some(105) => Err(denied()),
            Some(_) => Err(DsmError::LoginRequired),
        }
    }

    async fn call_with<T: DeserializeOwned>(
        &self,
        sid: &Secret,
        api: &str,
        supported: u32,
        method: &str,
        params: &[(&str, &str)],
    ) -> Result<T, DsmError> {
        let nas = self.connection().await?;
        let at = |nas| self.call_at(nas, sid, api, supported, method, params);
        let first = tokio::select! {
            result = at(nas.clone()) => result,
            nas = self.better_than(&nas) => return at(nas).await,
        };
        match first {
            // Safe to repeat: these calls only read.
            Err(e) if e.is_network() => match self.elsewhere(&nas, &e).await? {
                Some(nas) => at(nas).await,
                None => Err(e),
            },
            result => result,
        }
    }

    async fn call_at<T: DeserializeOwned>(
        &self,
        nas: Arc<Connection>,
        sid: &Secret,
        api: &str,
        supported: u32,
        method: &str,
        params: &[(&str, &str)],
    ) -> Result<T, DsmError> {
        let registry = self.registry(&nas).await?;
        let url = self.url_with(&nas, &registry, sid, api, supported, method, params)?;
        self.log(LogLevel::Debug, || format!("call: {api} {method}"));
        self.send(api, self.0.http.get(url)).await
    }

    /// `None` if the session is alive, else the code DSM ended it with.
    async fn probe(&self, sid: &Secret) -> Result<Option<i64>, DsmError> {
        let (api, version, method) = PROBE;
        let result: Result<serde_json::Value, _> =
            self.call_with(sid, api, version, method, &[]).await;
        match session_code(&result) {
            Some(code) => Ok(Some(code)),
            None => result.map(|_| None),
        }
    }

    /// Replaces the session `dead`, or waits for the renewal already running. It runs as its own
    /// task: cancelling a call does not cancel the login other calls wait for, nor leave one
    /// half-done.
    async fn renew(&self, dead: &Secret, code: i64) -> Result<(), DsmError> {
        let mut outcome = {
            let mut renewal = self.0.renewal.lock().unwrap();
            match self.sid() {
                None => return Err(DsmError::LoginRequired),
                Some(current) if current != *dead => return Ok(()),
                Some(_) => {}
            }
            match &renewal.running {
                Some(running) => running.clone(),
                None => {
                    let recent = renewal
                        .last
                        .is_some_and(|t| t.elapsed() < DUPLICATE_LOGIN_PAUSE);
                    if code == 107 && recent {
                        self.set_sid(None);
                        drop(renewal);
                        self.log(LogLevel::Warn, || {
                            "session ended by another login twice in a minute, not renewed"
                                .to_owned()
                        });
                        return Err(DsmError::LoginRequired);
                    }
                    let (sender, receiver) = watch::channel(None);
                    renewal.running = Some(receiver.clone());
                    let (client, dead) = (self.clone(), dead.clone());
                    tokio::spawn(async move {
                        let result = client.replace(&dead, code).await;
                        let mut renewal = client.0.renewal.lock().unwrap();
                        renewal.running = None;
                        if result.is_ok() {
                            renewal.last = Some(Instant::now());
                        }
                        drop(renewal);
                        let _ = sender.send(Some(result));
                    });
                    receiver
                }
            }
        };
        match outcome.wait_for(Option::is_some).await {
            Ok(result) => result.clone().unwrap_or(Err(DsmError::LoginRequired)),
            // The task stopped without an answer.
            Err(_) => Err(DsmError::LoginRequired),
        }
    }

    async fn replace(&self, dead: &Secret, code: i64) -> Result<(), DsmError> {
        self.log(LogLevel::Info, || format!("session ended, code {code}"));
        let keeper = self.0.keeper.as_ref();
        let credentials = match keeper {
            Some(keeper) => keeper.credentials().await,
            None => None,
        };
        let (Some(keeper), Some(credentials)) = (keeper, credentials) else {
            self.swap_sid(dead, None);
            return Err(DsmError::LoginRequired);
        };
        match self.open(&credentials).await {
            Ok(session) => {
                if self.swap_sid(dead, Some(session.sid.clone())) {
                    keeper.renewed(&session).await;
                    self.log(LogLevel::Info, || {
                        format!("session renewed after code {code}")
                    });
                } else {
                    // The app logged out, or in, meanwhile: this session is not wanted.
                    self.close(&session.sid).await;
                }
                Ok(())
            }
            // DSM answered no: offering the same again could get this address blocked.
            Err(e) if e.is_login_refusal() => {
                self.swap_sid(dead, None);
                keeper.refused(&e).await;
                Err(e)
            }
            // The NAS could not be reached: the next call may try again.
            Err(e) => Err(e),
        }
    }

    async fn open(&self, credentials: &Credentials) -> Result<Session, DsmError> {
        let nas = self.connection().await?;
        match self.open_at(&nas, credentials).await {
            // Only if the login was not sent: DSM must never receive a refused one twice.
            Err(e @ DsmError::Unreachable(_)) => match self.elsewhere(&nas, &e).await? {
                Some(nas) => self.open_at(&nas, credentials).await,
                None => Err(e),
            },
            result => result,
        }
        .inspect_err(|e| self.log(LogLevel::Warn, || format!("login: {e}")))
    }

    async fn open_at(
        &self,
        nas: &Connection,
        credentials: &Credentials,
    ) -> Result<Session, DsmError> {
        let registry = self.registry(nas).await?;
        let version = registry.version_for(auth::API, auth::VERSION)?.to_string();
        let url = nas.endpoint(&registry.require(auth::API)?.path)?;
        self.log(LogLevel::Debug, || format!("login: POST {url}"));
        let request = self
            .0
            .http
            .post(url)
            .header("Content-Type", "application/x-www-form-urlencoded")
            .body(client::encode(credentials.form(&version)));
        let data: LoginData = self
            .send(auth::API, request)
            .await
            .map_err(auth::login_error)?;
        Ok(Session {
            sid: Secret::new(data.sid),
            device_token: data.did.map(Secret::new),
        })
    }

    async fn close(&self, sid: &Secret) {
        // Not worth a search: DSM ends the session by itself some day.
        let Some(nas) = self.current() else {
            return;
        };
        let session = [("session", auth::SESSION)];
        let result: Result<serde_json::Value, _> = self
            .call_at(nas, sid, auth::API, auth::VERSION, "logout", &session)
            .await;
        match result {
            Ok(_) => self.log(LogLevel::Info, || "logout: session closed".to_owned()),
            Err(e) => self.log(LogLevel::Warn, || format!("logout: {e}")),
        }
    }

    pub(crate) fn sid(&self) -> Option<Secret> {
        self.0.sid.read().unwrap().clone()
    }

    fn set_sid(&self, sid: Option<Secret>) {
        *self.0.sid.write().unwrap() = sid;
    }

    /// Replaces the session if it is still `expected`.
    fn swap_sid(&self, expected: &Secret, sid: Option<Secret>) -> bool {
        let mut current = self.0.sid.write().unwrap();
        let same = current.as_ref() == Some(expected);
        if same {
            *current = sid;
        }
        same
    }
}
