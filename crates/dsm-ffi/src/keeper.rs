// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

//! What the library keeps to open sessions without the user: in memory while the app runs, and in
//! the app's `SecretStore` if the user asked to be remembered.

use std::sync::{Arc, Mutex};

use dsm_core::{Credentials, DsmError, SecondFactor, Secret, Session, SessionKeeper, Work};

use crate::secrets::Vault;
use crate::{Logger, SecretStore};

const ACCOUNT: &str = "login/account";
const DEVICE_NAME: &str = "login/device-name";
const PASSWORD: &str = "login/password";
const SESSION: &str = "login/session";

fn device_token(account: &str) -> String {
    format!("device-token/{account}")
}

#[derive(Clone)]
pub(crate) struct Login {
    pub account: String,
    pub password: Secret,
    pub device_name: String,
}

#[derive(Clone)]
struct Current {
    login: Login,
    remember: bool,
}

pub(crate) struct Keeper {
    vault: Vault,
    current: Mutex<Option<Current>>,
    /// Held while the store changes, so that a logout is not undone by a login or a renewal that ends late.
    storing: tokio::sync::Mutex<()>,
}

impl Keeper {
    pub fn new(store: Option<Arc<dyn SecretStore>>, logger: Option<Arc<dyn Logger>>) -> Self {
        Self {
            vault: Vault::new(store, logger),
            current: Mutex::new(None),
            storing: tokio::sync::Mutex::new(()),
        }
    }

    /// Completes a login with the code the user typed, or else with the device token.
    pub async fn credentials_for(&self, login: &Login, otp_code: Option<Secret>) -> Credentials {
        let second_factor = match otp_code {
            Some(code) => SecondFactor::Otp(code),
            None => match self.vault.get(&device_token(&login.account)).await {
                Some(token) => SecondFactor::DeviceToken(token),
                None => SecondFactor::None,
            },
        };
        Credentials {
            account: login.account.clone(),
            password: login.password.clone(),
            device_name: login.device_name.clone(),
            second_factor,
        }
    }

    pub async fn logged_in(&self, login: Login, session: &Session, remember: bool) {
        let _storing = self.storing.lock().await;
        self.store(login, session, remember).await;
    }

    /// With `storing` held.
    async fn store(&self, login: Login, session: &Session, remember: bool) {
        if let Some(token) = &session.device_token {
            self.vault.set(&device_token(&login.account), token).await;
        }
        if remember {
            let set = async |key, value: &str| self.vault.set(key, &Secret::new(value)).await;
            set(ACCOUNT, &login.account).await;
            set(DEVICE_NAME, &login.device_name).await;
            self.vault.set(PASSWORD, &login.password).await;
            self.vault.set(SESSION, &session.sid).await;
        } else {
            self.forget_stored().await;
        }
        *self.current.lock().unwrap() = Some(Current { login, remember });
    }

    pub async fn login_failed(&self, used: &Credentials, error: &DsmError) {
        // DSM no longer accepts the token (revoked, or issued for another device name).
        if matches!(used.second_factor, SecondFactor::DeviceToken(_))
            && matches!(error, DsmError::OtpRequired)
        {
            self.vault.remove(&device_token(&used.account)).await;
        }
        // A remembered password that DSM refused must not be offered again by `resume`.
        if matches!(error, DsmError::InvalidCredentials)
            && self.vault.get(PASSWORD).await.as_ref() == Some(&used.password)
        {
            self.forget_login().await;
        }
    }

    /// The login kept by the app, which becomes the current one, and its session.
    pub async fn remembered(&self) -> Option<(Login, Option<Secret>)> {
        let login = Login {
            account: self.vault.get(ACCOUNT).await?.expose().to_owned(),
            password: self.vault.get(PASSWORD).await?,
            device_name: self.vault.get(DEVICE_NAME).await?.expose().to_owned(),
        };
        *self.current.lock().unwrap() = Some(Current {
            login: login.clone(),
            remember: true,
        });
        Some((login, self.vault.get(SESSION).await))
    }

    /// Forgets everything but the device token.
    pub async fn forget_login(&self) {
        let _storing = self.storing.lock().await;
        *self.current.lock().unwrap() = None;
        self.forget_stored().await;
    }

    async fn forget_stored(&self) {
        // The password first: it matters most if the app is killed here.
        for key in [PASSWORD, SESSION, ACCOUNT, DEVICE_NAME] {
            self.vault.remove(key).await;
        }
    }

    fn current(&self) -> Option<Current> {
        self.current.lock().unwrap().clone()
    }
}

impl SessionKeeper for Keeper {
    fn credentials(&self) -> Work<'_, Option<Credentials>> {
        Box::pin(async {
            let current = self.current()?;
            Some(self.credentials_for(&current.login, None).await)
        })
    }

    fn renewed<'a>(&'a self, session: &'a Session) -> Work<'a, ()> {
        Box::pin(async {
            let _storing = self.storing.lock().await;
            if let Some(current) = self.current() {
                self.store(current.login, session, current.remember).await;
            }
        })
    }

    fn refused<'a>(&'a self, error: &'a DsmError) -> Work<'a, ()> {
        Box::pin(async {
            if let Some(current) = self.current()
                && matches!(error, DsmError::OtpRequired)
            {
                let key = device_token(&current.login.account);
                self.vault.remove(&key).await;
            }
            self.forget_login().await;
        })
    }
}
