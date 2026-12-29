//! dsm-ffi: the only crate exposed to apps, through UniFFI.
//!
//! Thin facade over `dsm-core`: it converts types and nothing else. Every item here is part of
//! the app-facing surface; see `docs/plan.md` for what each step adds.

use std::sync::Arc;
use std::sync::atomic::{AtomicBool, Ordering};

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

/// Implemented by the app to receive log lines. Called from library threads.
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

/// A client for one NAS endpoint.
#[derive(uniffi::Object)]
pub struct DsmClient {
    inner: dsm_core::Client,
    logger: Option<Arc<dyn Logger>>,
}

#[uniffi::export(async_runtime = "tokio")]
impl DsmClient {
    /// `base_url`: `https://host[:port]`. No network access happens here.
    #[uniffi::constructor]
    pub fn new(base_url: String, logger: Option<Arc<dyn Logger>>) -> Result<Arc<Self>, DsmError> {
        let core_logger = logger
            .clone()
            .map(|l| Arc::new(LoggerAdapter(l)) as Arc<dyn dsm_core::Logger>);
        let inner = dsm_core::Client::new(&base_url, core_logger)?;
        Ok(Arc::new(Self { inner, logger }))
    }

    /// Lists the NAS APIs (unauthenticated). Cancelling the calling coroutine cancels the request.
    pub async fn discover(&self) -> Result<DiscoverySummary, DsmError> {
        let guard = CancelGuard::new("discover", self.logger.clone());
        let registry = self.inner.discover().await?;
        guard.finish();
        Ok(DiscoverySummary {
            api_count: registry.len() as u32,
            auth_max_version: registry.get("SYNO.API.Auth").map(|a| a.max_version),
            audio_station_api_count: registry.names_with_prefix("SYNO.AudioStation.").len() as u32,
        })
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
        // Dropped without finish(): either an error was returned, or the future was cancelled.
        // Errors are reported to the app anyway; this line is the proof of cancellation.
        if !self.finished.load(Ordering::Relaxed) {
            if let Some(logger) = &self.logger {
                logger.log(
                    LogLevel::Debug,
                    format!("{}: dropped before completion", self.call),
                );
            }
        }
    }
}
