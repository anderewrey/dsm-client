//! dsm-ffi: the only crate exposed to apps, through UniFFI.
//!
//! Thin facade over `dsm-core`: it converts types and nothing else. Every item here is part of
//! the app-facing surface; see `docs/plan.md` for what each step adds.

use std::future::Future;
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, Ordering};

mod library;
mod runtime;
mod secrets;

pub use library::{Album, AlbumPage, Song, SongPage};
pub use secrets::{SecretStore, SecretStoreError};

use dsm_core::{Credentials, SecondFactor};

uniffi::setup_scaffolding!();

#[cfg(target_os = "android")]
mod android;

// ------------------------------------------------------------------------------------- Logging

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum LogLevel {
    Debug,
    Info,
    Warn,
    Error,
}

impl From<dsm_core::LogLevel> for LogLevel {
    fn from(level: dsm_core::LogLevel) -> Self {
        match level {
            dsm_core::LogLevel::Debug => LogLevel::Debug,
            dsm_core::LogLevel::Info => LogLevel::Info,
            dsm_core::LogLevel::Warn => LogLevel::Warn,
            dsm_core::LogLevel::Error => LogLevel::Error,
        }
    }
}

/// Implemented by the app to receive log lines. Called from the library's own threads, never from
/// the thread that made the call. Return quickly: a slow logger holds up the library.
#[uniffi::export(with_foreign)]
pub trait Logger: Send + Sync {
    fn log(&self, level: LogLevel, message: String);
}

struct LoggerAdapter(Arc<dyn Logger>);

impl dsm_core::Logger for LoggerAdapter {
    fn log(&self, level: dsm_core::LogLevel, message: &str) {
        self.0.log(level.into(), message.to_owned());
    }
}

// --------------------------------------------------------------------------------------- Errors

// Fields must not be called `message`: it clashes with Throwable.message in Kotlin.
#[derive(Debug, thiserror::Error, uniffi::Error)]
pub enum DsmError {
    #[error("invalid URL: {detail}")]
    InvalidUrl { detail: String },
    #[error("network error: {detail}")]
    Network { detail: String },
    #[error("HTTP status {status}")]
    HttpStatus { status: u16 },
    /// Wrong account or password. Do not retry without the user: DSM blocks after a few failures.
    #[error("wrong account or password")]
    InvalidCredentials,
    /// Ask the user for an OTP code and call `login` again with it.
    #[error("an OTP code is required")]
    OtpRequired,
    /// The OTP code was refused: ask for a new one.
    #[error("the OTP code was refused")]
    OtpRejected,
    /// No session, or DSM ended it: call `login`.
    #[error("login required")]
    LoginRequired,
    #[error("{api} returned error {code}")]
    Api { api: String, code: i64 },
    #[error("{api} is not available on this NAS")]
    ApiNotFound { api: String },
    #[error("{api}: no common version (NAS {min}..={max}, library up to {wanted})")]
    Unsupported {
        api: String,
        min: u32,
        max: u32,
        wanted: u32,
    },
    #[error("unexpected response: {detail}")]
    Decode { detail: String },
}

impl From<dsm_core::DsmError> for DsmError {
    fn from(e: dsm_core::DsmError) -> Self {
        use dsm_core::DsmError as E;
        match e {
            E::InvalidUrl(detail) => DsmError::InvalidUrl { detail },
            E::Network(detail) => DsmError::Network { detail },
            E::HttpStatus(status) => DsmError::HttpStatus { status },
            E::InvalidCredentials => DsmError::InvalidCredentials,
            E::OtpRequired => DsmError::OtpRequired,
            E::OtpRejected => DsmError::OtpRejected,
            E::LoginRequired => DsmError::LoginRequired,
            E::Api { api, code } => DsmError::Api { api, code },
            E::ApiNotFound { api } => DsmError::ApiNotFound { api },
            E::Unsupported {
                api,
                min,
                max,
                wanted,
            } => DsmError::Unsupported {
                api,
                min,
                max,
                wanted,
            },
            E::Decode(detail) => DsmError::Decode { detail },
        }
    }
}

// --------------------------------------------------------------------------------------- Client

/// What discovery found on the NAS.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct DiscoverySummary {
    /// Number of APIs listed by `SYNO.API.Info`.
    pub api_count: u32,
    /// Highest `SYNO.API.Auth` version the NAS supports, if Auth is listed.
    pub auth_max_version: Option<u32>,
    /// Number of `SYNO.AudioStation.*` APIs (0 when Audio Station is not installed).
    pub audio_station_api_count: u32,
}

/// A client for one NAS endpoint. It holds the session in memory; nothing is written to disk
/// except the device token, by the app, through [`SecretStore`].
#[derive(uniffi::Object)]
pub struct DsmClient {
    inner: Arc<dsm_core::Client>,
    secrets: Option<Arc<dyn SecretStore>>,
    logger: Option<Arc<dyn Logger>>,
}

#[uniffi::export]
impl DsmClient {
    /// `base_url`: `https://host[:port]`. No network access happens here. Without `secrets`, DSM
    /// asks for an OTP at every login.
    #[uniffi::constructor]
    pub fn new(
        base_url: String,
        secrets: Option<Arc<dyn SecretStore>>,
        logger: Option<Arc<dyn Logger>>,
    ) -> Result<Arc<Self>, DsmError> {
        let core_logger = logger
            .clone()
            .map(|l| Arc::new(LoggerAdapter(l)) as Arc<dyn dsm_core::Logger>);
        let inner = Arc::new(dsm_core::Client::new(&base_url, core_logger)?);
        Ok(Arc::new(Self {
            inner,
            secrets,
            logger,
        }))
    }

    /// Lists the NAS APIs (unauthenticated). Cancelling the calling coroutine cancels the request.
    pub async fn discover(&self) -> Result<DiscoverySummary, DsmError> {
        self.run("discover", |client| async move {
            let registry = client.discover().await?;
            Ok(DiscoverySummary {
                api_count: registry.len() as u32,
                auth_max_version: registry.get("SYNO.API.Auth").map(|a| a.max_version),
                audio_station_api_count: registry.names_with_prefix("SYNO.AudioStation.").len()
                    as u32,
            })
        })
        .await
    }

    /// Opens a session. If the account has 2FA and this device is not known yet, throws
    /// `OtpRequired`: ask the user for the code and call again with `otp_code`. The device token
    /// DSM then gives goes to the [`SecretStore`] and replaces the code at the next logins.
    ///
    /// `device_name` is what DSM shows in its list of trusted devices; keep it constant.
    pub async fn login(
        &self,
        account: String,
        password: String,
        device_name: String,
        otp_code: Option<String>,
    ) -> Result<(), DsmError> {
        let tokens =
            secrets::DeviceTokens::new(self.secrets.clone(), self.logger.clone(), &account);
        let password = dsm_core::Secret::new(password);
        let otp_code = otp_code.map(dsm_core::Secret::new);
        self.run("login", |client| async move {
            let second_factor = match otp_code {
                Some(code) => SecondFactor::Otp(code),
                None => match tokens.load().await {
                    Some(token) => SecondFactor::DeviceToken(token),
                    None => SecondFactor::None,
                },
            };
            let used_token = matches!(second_factor, SecondFactor::DeviceToken(_));
            let result = client
                .login(&Credentials {
                    account,
                    password,
                    device_name,
                    second_factor,
                })
                .await;
            match result {
                Ok(Some(token)) => tokens.save(token).await,
                Ok(None) => {}
                Err(e) => {
                    // DSM no longer accepts the token (revoked, or issued for another name).
                    if used_token && matches!(e, dsm_core::DsmError::OtpRequired) {
                        tokens.forget().await;
                    }
                    return Err(e.into());
                }
            }
            Ok(())
        })
        .await
    }

    /// Albums of the whole library, by name.
    pub async fn list_albums(&self, offset: u32, limit: u32) -> Result<AlbumPage, DsmError> {
        self.run("list_albums", |client| async move {
            let page = dsm_audiostation::list_albums(&client, offset, limit).await?;
            Ok(page.into())
        })
        .await
    }

    /// Songs of one album, identified by its name and album artist. Each page is in disc and track
    /// order; ask for the whole album at once to have all of it in order.
    pub async fn list_songs(
        &self,
        album: String,
        album_artist: String,
        offset: u32,
        limit: u32,
    ) -> Result<SongPage, DsmError> {
        self.run("list_songs", |client| async move {
            let page =
                dsm_audiostation::list_songs(&client, &album, &album_artist, offset, limit).await?;
            Ok(page.into())
        })
        .await
    }

    /// URL of the original file of a song, for the app's player. **It contains the session id**:
    /// do not log it, store it or publish it outside the app (media session, widget…).
    pub fn stream_url(&self, song_id: String) -> Result<String, DsmError> {
        Ok(dsm_audiostation::stream_url(&self.inner, &song_id)?)
    }
}

impl DsmClient {
    /// Runs one call on the library's threads, and logs it if the app cancels it.
    async fn run<T, W, F>(&self, name: &'static str, work: W) -> Result<T, DsmError>
    where
        T: Send + 'static,
        W: FnOnce(Arc<dsm_core::Client>) -> F,
        F: Future<Output = Result<T, DsmError>> + Send + 'static,
    {
        let guard = CancelGuard::new(name, self.logger.clone());
        let work = work(self.inner.clone());
        runtime::run(async move {
            let result = work.await;
            guard.finish();
            result
        })
        .await
    }
}

/// Logs when an async call is dropped before it finished, i.e. when the app cancelled it.
struct CancelGuard {
    call: &'static str,
    logger: Option<Arc<dyn Logger>>,
    finished: AtomicBool,
}

impl CancelGuard {
    fn new(call: &'static str, logger: Option<Arc<dyn Logger>>) -> Self {
        Self {
            call,
            logger,
            finished: AtomicBool::new(false),
        }
    }

    fn finish(&self) {
        self.finished.store(true, Ordering::Relaxed);
    }
}

impl Drop for CancelGuard {
    fn drop(&mut self) {
        // Dropped without finish(): the call was cancelled (or panicked).
        if !self.finished.load(Ordering::Relaxed)
            && let Some(logger) = &self.logger
        {
            logger.log(
                LogLevel::Debug,
                format!("{}: dropped before completion", self.call),
            );
        }
    }
}
