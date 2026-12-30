// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

//! Login with `SYNO.API.Auth`, as observed on DSM 7.4.1 (fixtures `auth_v6_*`).

use serde::Deserialize;

use crate::DsmError;

pub(crate) const API: &str = "SYNO.API.Auth";
/// The session name DSM ties the session to.
pub(crate) const SESSION: &str = "AudioStation";
/// v6 is the version Synology recommends. v7 is only verified up to the login itself.
pub(crate) const VERSION: u32 = 6;

/// A value that must not end up in a log: `Debug` hides it and there is no `Display`.
#[derive(Clone, PartialEq, Eq)]
pub struct Secret(String);

impl Secret {
    pub fn new(value: impl Into<String>) -> Self {
        Self(value.into())
    }

    /// The value itself. Do not log it, do not put it in an error.
    pub fn expose(&self) -> &str {
        &self.0
    }
}

impl std::fmt::Debug for Secret {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str("<redacted>")
    }
}

/// How to prove the second factor, for accounts that have one.
#[derive(Debug, Clone)]
pub enum SecondFactor {
    /// Nothing to offer: DSM answers `OtpRequired` if the account needs a code.
    None,
    /// The code the user just typed. DSM then issues a device token.
    Otp(Secret),
    /// The device token of an earlier login, which replaces the code.
    DeviceToken(Secret),
}

#[derive(Debug, Clone)]
pub struct Credentials {
    pub account: String,
    pub password: Secret,
    /// Name DSM shows for this device. A device token is only valid with the name it was issued for.
    pub device_name: String,
    pub second_factor: SecondFactor,
}

impl Credentials {
    /// The form of the login request. It is sent as a POST body, never in a URL.
    pub(crate) fn form<'a>(&'a self, version: &'a str) -> Vec<(&'static str, &'a str)> {
        let mut form = vec![
            ("api", API),
            ("version", version),
            ("method", "login"),
            ("account", &self.account),
            ("passwd", self.password.expose()),
            ("session", SESSION),
            ("format", "sid"),
        ];
        match &self.second_factor {
            SecondFactor::None => {}
            SecondFactor::Otp(code) => form.extend([
                ("otp_code", code.expose()),
                ("enable_device_token", "yes"),
                ("device_name", &self.device_name),
            ]),
            SecondFactor::DeviceToken(token) => form.extend([
                ("device_name", self.device_name.as_str()),
                ("device_id", token.expose()),
            ]),
        }
        form
    }
}

#[derive(Deserialize)]
pub(crate) struct LoginData {
    pub sid: String,
    /// Device token: `did` in v6, `device_id` in v7.
    #[serde(default, alias = "device_id")]
    pub did: Option<String>,
}

/// Gives the login errors an app must react to their own variants.
pub(crate) fn login_error(e: DsmError) -> DsmError {
    match e {
        DsmError::Api { code: 400, .. } => DsmError::InvalidCredentials,
        DsmError::Api { code: 403, .. } => DsmError::OtpRequired,
        DsmError::Api { code: 404, .. } => DsmError::OtpRejected,
        other => other,
    }
}
