//! Secrets kept by the app (ADR-0004), today the device token only.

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

/// The device token of one account.
pub(crate) struct DeviceTokens {
    store: Option<Arc<dyn SecretStore>>,
    logger: Option<Arc<dyn Logger>>,
    key: String,
}

impl DeviceTokens {
    pub fn new(
        store: Option<Arc<dyn SecretStore>>,
        logger: Option<Arc<dyn Logger>>,
        account: &str,
    ) -> Self {
        Self {
            store,
            logger,
            key: format!("device-token/{account}"),
        }
    }

    pub async fn load(&self) -> Option<Secret> {
        let key = self.key.clone();
        let token = self.with_store("get", move |store| store.get(key)).await;
        token.flatten().map(Secret::new)
    }

    pub async fn save(&self, token: Secret) {
        let key = self.key.clone();
        self.with_store("set", move |store| {
            store.set(key, token.expose().to_owned())
        })
        .await;
    }

    pub async fn forget(&self) {
        let key = self.key.clone();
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
