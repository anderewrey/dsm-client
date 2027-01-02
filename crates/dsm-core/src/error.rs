// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

//! The single error type of dsm-core.

/// Everything that can go wrong while talking to DSM.
#[derive(Debug, Clone, thiserror::Error)]
pub enum DsmError {
    /// The base URL given by the app cannot be used.
    #[error("invalid URL: {0}")]
    InvalidUrl(String),

    /// No connection to the NAS, TLS included: the request was not sent.
    #[error("network error: {0}")]
    Unreachable(String),

    /// Synology's directory does not know this QuickConnect ID, or it cannot be one.
    #[error("unknown QuickConnect ID")]
    UnknownQuickConnectId,

    /// The connection was lost, or too slow, before the whole answer: DSM may have received the
    /// request.
    #[error("network error: {0}")]
    Network(String),

    /// DSM answered with an HTTP status other than 2xx.
    #[error("HTTP status {0}")]
    HttpStatus(u16),

    /// Wrong account or password. Never retried: DSM blocks an address after a few failures.
    #[error("wrong account or password")]
    InvalidCredentials,

    /// The account needs an OTP code: ask the user and log in again with it.
    #[error("an OTP code is required")]
    OtpRequired,

    /// DSM refused the OTP code (wrong, expired or already used).
    #[error("the OTP code was refused")]
    OtpRejected,

    /// No session yet, or DSM ended it: log in (again).
    #[error("login required")]
    LoginRequired,

    /// The session is fine, but the account may not use this API.
    #[error("the account may not use {api}")]
    PermissionDenied { api: String },

    /// DSM answered `success: false`. Codes are only meaningful together with the API name:
    /// the same number means different things in different API namespaces.
    #[error("{api} returned error {code}")]
    Api { api: String, code: i64 },

    /// The API is not listed by `SYNO.API.Info` on this NAS.
    #[error("{api} is not available on this NAS")]
    ApiNotFound { api: String },

    /// The NAS and the library share no version of this API.
    #[error(
        "{api}: no common version (NAS supports {min}..={max}, library supports up to {wanted})"
    )]
    Unsupported {
        api: String,
        min: u32,
        max: u32,
        wanted: u32,
    },

    /// The response could not be decoded.
    #[error("unexpected response: {0}")]
    Decode(String),
}

impl DsmError {
    /// True when the NAS could not be talked to: another address may do better.
    pub(crate) fn is_network(&self) -> bool {
        matches!(self, Self::Unreachable(_) | Self::Network(_))
    }

    /// True when DSM received the login and said no, whatever the reason. An unknown error or a busy
    /// system says nothing of the login.
    pub(crate) fn is_login_refusal(&self) -> bool {
        match self {
            Self::InvalidCredentials | Self::OtpRequired | Self::OtpRejected => true,
            Self::Api { code, .. } => ![100, 109, 110, 111, 117, 118].contains(code),
            _ => false,
        }
    }
}

impl From<reqwest::Error> for DsmError {
    fn from(e: reqwest::Error) -> Self {
        let not_sent = e.is_connect();
        // The URL may carry a session id in its query: it must never reach an error or a log.
        let e = e.without_url();
        // Keep the whole source chain: TLS failures are only visible deep inside it.
        let mut message = e.to_string();
        let mut source = std::error::Error::source(&e);
        while let Some(s) = source {
            message.push_str(": ");
            message.push_str(&s.to_string());
            source = s.source();
        }
        match not_sent {
            true => DsmError::Unreachable(message),
            false => DsmError::Network(message),
        }
    }
}
