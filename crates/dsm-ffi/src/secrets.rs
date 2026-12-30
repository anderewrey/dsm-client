// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

//! Secrets kept by the app (ADR-0004).

use std::sync::Arc;

use dsm_core::Secret;

use crate::{LogLevel, Logger, runtime};

#[derive(Debug, thiserror::Error, uniffi::Error)]
pub enum SecretStoreError {
    #[error("{detail}")]
    Failed { detail: String },
}

/// Any exception thrown by the app's implementation ends up here.
impl From<uniffi::UnexpectedUniFFICallbackError> for SecretStoreError {
    fn from(e: uniffi::UnexpectedUniFFICallbackError) -> Self {
        SecretStoreError::Failed { detail: e.reason }
    }
}

/// Implemented by the app with the secure storage of its platform (Android Keystore, iOS
/// Keychain…). Use one store per NAS. Called from library threads; it may be slow.
///
/// A failure never fails a login: at worst the user types an OTP again.
#[uniffi::export(with_foreign)]
pub trait SecretStore: Send + Sync {
    fn get(&self, key: String) -> Result<Option<String>, SecretStoreError>;
    fn set(&self, key: String, value: String) -> Result<(), SecretStoreError>;
    fn remove(&self, key: String) -> Result<(), SecretStoreError>;
}

/// The app's store as the library uses it: absent or failing, it only means "nothing kept".
pub(crate) struct Vault {
    store: Option<Arc<dyn SecretStore>>,
    logger: Option<Arc<dyn Logger>>,
}

impl Vault {
    pub fn new(store: Option<Arc<dyn SecretStore>>, logger: Option<Arc<dyn Logger>>) -> Self {
        Self { store, logger }
    }

    pub async fn get(&self, key: &str) -> Option<Secret> {
        let key = key.to_owned();
        let value = self.with_store("get", move |store| store.get(key)).await;
        value.flatten().map(Secret::new)
    }

    pub async fn set(&self, key: &str, value: &Secret) {
        let (key, value) = (key.to_owned(), value.expose().to_owned());
        self.with_store("set", move |store| store.set(key, value))
            .await;
    }

    pub async fn remove(&self, key: &str) {
        let key = key.to_owned();
        self.with_store("remove", move |store| store.remove(key))
            .await;
    }

    async fn with_store<T: Send + 'static>(
        &self,
        operation: &str,
        work: impl FnOnce(Arc<dyn SecretStore>) -> Result<T, SecretStoreError> + Send + 'static,
    ) -> Option<T> {
        let store = self.store.clone()?;
        let result = runtime::blocking(move || work(store)).await;
        if result.is_err()
            && let Some(logger) = &self.logger
        {
            // Without the app's message: it could quote the secret.
            logger.log(
                LogLevel::Warn,
                format!("secret store: {operation} failed in the app"),
            );
        }
        result.ok()
    }
}
