// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

//! dsm-ffi: the only crate exposed to apps, through UniFFI.
//!
//! Thin facade over `dsm-core`: it converts types and nothing else. Every item here is part of
//! the app-facing surface; see `docs/plan.md` for what each step adds.

use std::future::Future;
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, Ordering};

mod finder;
mod keeper;
mod library;
mod runtime;
mod secrets;

pub use library::{
    Album, AlbumPage, Artist, ArtistPage, CoverOf, Folder, FolderPage, Playlist, PlaylistPage,
    Song, SongPage,
};
pub use secrets::{SecretStore, SecretStoreError};

use dsm_core::Nas;
use dsm_quickconnect::{Directory, QuickConnectId};
use finder::Finder;
use keeper::Keeper;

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
    /// Synology does not know this QuickConnect ID: ask the user to check it.
    #[error("unknown QuickConnect ID")]
    UnknownQuickConnectId,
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
    /// No session, and nothing to open one with: call `login`.
    #[error("login required")]
    LoginRequired,
    /// The session is fine, but the account may not use this API.
    #[error("the account may not use {api}")]
    PermissionDenied { api: String },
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
            E::Network(detail) | E::Unreachable(detail) => DsmError::Network { detail },
            E::UnknownQuickConnectId => DsmError::UnknownQuickConnectId,
            E::HttpStatus(status) => DsmError::HttpStatus { status },
            E::InvalidCredentials => DsmError::InvalidCredentials,
            E::OtpRequired => DsmError::OtpRequired,
            E::OtpRejected => DsmError::OtpRejected,
            E::LoginRequired => DsmError::LoginRequired,
            E::PermissionDenied { api } => DsmError::PermissionDenied { api },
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

/// How the NAS is reached.
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum Route {
    /// On its own network.
    Lan,
    /// Through the Internet, or at the address the app gave.
    Direct,
    /// Through Synology's relay, because nothing else answers. Slower: a good time to ask for less.
    Relay,
}

impl From<dsm_core::Route> for Route {
    fn from(route: dsm_core::Route) -> Self {
        match route {
            dsm_core::Route::Lan => Route::Lan,
            dsm_core::Route::Direct => Route::Direct,
            dsm_core::Route::Relay => Route::Relay,
        }
    }
}

/// A client for one NAS.
///
/// DSM ends sessions when it wants to. The client then logs in again by itself and repeats the
/// call; the app only sees `LoginRequired`, `InvalidCredentials` or `OtpRequired` when the user has
/// something to do. A refused password is never tried again.
///
/// Every call ends by itself, at worst after a timeout. In Kotlin, cancelling the coroutine stops the
/// request at once; UniFFI does not offer that in Swift yet.
#[derive(uniffi::Object)]
pub struct DsmClient {
    inner: dsm_core::Client,
    keeper: Arc<Keeper>,
    logger: Option<Arc<dyn Logger>>,
}

#[uniffi::export]
impl DsmClient {
    /// `nas`: what the user typed, an address or a QuickConnect ID. No network access happens here.
    ///
    /// - `nas.example.com:5001`, with or without `https://`: that address, and no other.
    /// - `my-nas`, or any `quickconnect.to` address: a QuickConnect ID. **It is sent to Synology**,
    ///   which tells where the NAS is. The first call finds it: directly if possible, else through
    ///   Synology's relay. A call that fails because the network changed finds it again and is
    ///   repeated. The addresses are kept in `secrets`, so that Synology is not asked at each start.
    ///
    /// A single word is an ID: a local name needs its `https://`.
    ///
    /// Without `secrets`, DSM asks for an OTP at every login and nothing survives a restart of the
    /// app.
    #[uniffi::constructor]
    pub fn new(
        nas: String,
        secrets: Option<Arc<dyn SecretStore>>,
        logger: Option<Arc<dyn Logger>>,
    ) -> Result<Arc<Self>, DsmError> {
        match QuickConnectId::parse(&nas) {
            Some(id) => Self::with_directory(Directory::new()?, id, false, secrets, logger),
            None => Self::build(Nas::At(address(&nas)), secrets, logger),
        }
    }

    /// Call this when the phone changes network: the NAS is then looked for at once, instead of
    /// after a few seconds without answer. Does nothing by itself, and is harmless if nothing
    /// changed.
    pub fn network_changed(&self) {
        let result = self.inner.network_changed();
        if let Some(logger) = self.logger.clone() {
            runtime::later(move || match result {
                Ok(()) => logger.log(LogLevel::Debug, "network changed".to_owned()),
                Err(e) => logger.log(LogLevel::Warn, format!("network changed: {e}")),
            });
        }
    }

    /// How the NAS is reached now. `None` until a call finds it, and after it is lost.
    pub fn route(&self) -> Option<Route> {
        self.inner.route().map(Into::into)
    }

    /// Lists the NAS APIs (unauthenticated).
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
    ///
    /// With `remember`, the password and the session also go to the [`SecretStore`], so that
    /// [`resume`](Self::resume) works after a restart of the app. Without it, they stay in memory.
    pub async fn login(
        &self,
        account: String,
        password: String,
        device_name: String,
        otp_code: Option<String>,
        remember: bool,
    ) -> Result<(), DsmError> {
        let login = keeper::Login {
            account,
            password: dsm_core::Secret::new(password),
            device_name,
        };
        let otp_code = otp_code.map(dsm_core::Secret::new);
        let keeper = self.keeper.clone();
        self.run("login", |client| async move {
            let credentials = keeper.credentials_for(&login, otp_code).await;
            match client.login(&credentials).await {
                Ok(session) => {
                    keeper.logged_in(login, &session, remember).await;
                    Ok(())
                }
                Err(e) => {
                    keeper.login_failed(&credentials, &e).await;
                    Err(e.into())
                }
            }
        })
        .await
    }

    /// Takes up the login remembered in the [`SecretStore`], after a restart of the app. Returns
    /// `false` if there is none: show the login screen. Fails like `login` if DSM no longer
    /// accepts it, and with `Network` if the NAS cannot be reached: then call it again later.
    pub async fn resume(&self) -> Result<bool, DsmError> {
        let keeper = self.keeper.clone();
        self.run("resume", |client| async move {
            let Some((login, sid)) = keeper.remembered().await else {
                return Ok(false);
            };
            match sid {
                Some(sid) => client.resume(sid).await?,
                None => {
                    let credentials = keeper.credentials_for(&login, None).await;
                    match client.login(&credentials).await {
                        Ok(session) => keeper.logged_in(login, &session, true).await,
                        Err(e) => {
                            keeper.login_failed(&credentials, &e).await;
                            return Err(e.into());
                        }
                    }
                }
            }
            Ok(true)
        })
        .await
    }

    /// Checks the session with a cheap call and renews it if DSM ended it. For a player that fails
    /// in the middle of a song: call this, then ask for a new `stream_url`.
    pub async fn check_session(&self) -> Result<(), DsmError> {
        self.run("check_session", |client| async move {
            Ok(client.check_session().await?)
        })
        .await
    }

    /// Closes the session and forgets the password. This device stays known to DSM: no OTP at the
    /// next login. Works without network too, but DSM then keeps the session open for a while.
    pub async fn logout(&self) -> Result<(), DsmError> {
        let keeper = self.keeper.clone();
        self.run("logout", |client| async move {
            keeper.forget_login().await;
            client.logout().await;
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

    /// Artists of the whole library. For their songs, go through their albums.
    pub async fn list_artists(&self, offset: u32, limit: u32) -> Result<ArtistPage, DsmError> {
        self.run("list_artists", |client| async move {
            let page = dsm_audiostation::list_artists(&client, offset, limit).await?;
            Ok(page.into())
        })
        .await
    }

    /// Albums of one artist, by name.
    pub async fn list_artist_albums(
        &self,
        artist: String,
        offset: u32,
        limit: u32,
    ) -> Result<AlbumPage, DsmError> {
        self.run("list_artist_albums", |client| async move {
            let page =
                dsm_audiostation::list_artist_albums(&client, &artist, offset, limit).await?;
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

    /// Every song of the library, in the order of DSM. For an app that keeps a catalog: ask for pages of 1000 until `total`. The
    /// `path` of the songs tells the folders.
    pub async fn list_all_songs(&self, offset: u32, limit: u32) -> Result<SongPage, DsmError> {
        self.run("list_all_songs", |client| async move {
            let page = dsm_audiostation::list_all_songs(&client, offset, limit).await?;
            Ok(page.into())
        })
        .await
    }

    /// What is directly in a folder, by title. Without `folder_id`, the folders at the top of the library.
    pub async fn list_folder(
        &self,
        folder_id: Option<String>,
        offset: u32,
        limit: u32,
    ) -> Result<FolderPage, DsmError> {
        self.run("list_folder", |client| async move {
            let page =
                dsm_audiostation::list_folder(&client, folder_id.as_deref(), offset, limit).await?;
            Ok(page.into())
        })
        .await
    }

    /// Playlists of the account and shared ones, in the order of DSM.
    pub async fn list_playlists(&self, offset: u32, limit: u32) -> Result<PlaylistPage, DsmError> {
        self.run("list_playlists", |client| async move {
            let page = dsm_audiostation::list_playlists(&client, offset, limit).await?;
            Ok(page.into())
        })
        .await
    }

    /// Songs of a playlist, in its order. The same song may come more than once.
    pub async fn list_playlist_songs(
        &self,
        playlist_id: String,
        offset: u32,
        limit: u32,
    ) -> Result<SongPage, DsmError> {
        self.run("list_playlist_songs", |client| async move {
            let page =
                dsm_audiostation::list_playlist_songs(&client, &playlist_id, offset, limit).await?;
            Ok(page.into())
        })
        .await
    }

    /// URL of the original file of a song, for the app's player. **It contains the session id**:
    /// do not log it, store it or publish it outside the app (media session, widget…).
    pub fn stream_url(&self, song_id: String) -> Result<String, DsmError> {
        Ok(dsm_audiostation::stream_url(&self.inner, &song_id)?)
    }

    /// URL of a cover, JPEG or PNG. **It contains the session id**, as `stream_url` does.
    ///
    /// HTTP 404 means that there is none. An ended session answers HTTP 200 with JSON, so look at the first bytes: then call
    /// `check_session` and ask for the URL again. If it is the same one, the session was fine. A folder without an image
    /// file may get the cover of one of its songs.
    pub fn cover_url(&self, of: CoverOf) -> Result<String, DsmError> {
        Ok(dsm_audiostation::cover_url(&self.inner, &of.into())?)
    }
}

#[cfg(feature = "test-app")]
#[uniffi::export]
impl DsmClient {
    /// Never tries the direct addresses.
    #[uniffi::constructor]
    pub fn quick_connect_by_relay(
        id: String,
        secrets: Option<Arc<dyn SecretStore>>,
        logger: Option<Arc<dyn Logger>>,
    ) -> Result<Arc<Self>, DsmError> {
        let id = QuickConnectId::parse(&id).ok_or(DsmError::UnknownQuickConnectId)?;
        Self::with_directory(Directory::new()?, id, true, secrets, logger)
    }
}

impl DsmClient {
    /// With a directory of its own for the tests. Not exported to apps.
    #[doc(hidden)]
    pub fn with_directory(
        directory: Directory,
        id: QuickConnectId,
        relay_only: bool,
        secrets: Option<Arc<dyn SecretStore>>,
        logger: Option<Arc<dyn Logger>>,
    ) -> Result<Arc<Self>, DsmError> {
        let finder = Finder::new(id, directory, relay_only, secrets.clone(), logger.clone());
        Self::build(Nas::Find(Arc::new(finder)), secrets, logger)
    }

    fn build(
        nas: Nas,
        secrets: Option<Arc<dyn SecretStore>>,
        logger: Option<Arc<dyn Logger>>,
    ) -> Result<Arc<Self>, DsmError> {
        let core_logger = logger
            .clone()
            .map(|l| Arc::new(LoggerAdapter(l)) as Arc<dyn dsm_core::Logger>);
        let keeper = Arc::new(Keeper::new(secrets, logger.clone()));
        let apis = dsm_audiostation::APIS;
        let inner = dsm_core::Client::new(nas, apis, Some(keeper.clone()), core_logger)?;
        Ok(Arc::new(Self {
            inner,
            keeper,
            logger,
        }))
    }

    /// Runs one call on the library's threads, and logs it if the app cancels it.
    async fn run<T, W, F>(&self, name: &'static str, work: W) -> Result<T, DsmError>
    where
        T: Send + 'static,
        W: FnOnce(dsm_core::Client) -> F,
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

/// People rarely type `https://`.
fn address(typed: &str) -> String {
    let typed = typed.trim();
    match typed.contains("://") {
        true => typed.to_owned(),
        false => format!("https://{typed}"),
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
