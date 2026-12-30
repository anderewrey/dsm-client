// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

//! The addresses of a NAS known by its QuickConnect ID: those kept in the app's `SecretStore`, then
//! what Synology says.

use std::sync::{Arc, Mutex};

use dsm_core::{Address, DsmError, Locator, Route, Secret, Stage, Work};
use dsm_quickconnect::{Directory, QuickConnectId};

use crate::secrets::Vault;
use crate::{Logger, SecretStore};

/// Not a secret, but it is the only storage the library has (ADR-0004).
const ADDRESSES: &str = "quickconnect/addresses";

pub(crate) struct Finder {
    id: QuickConnectId,
    directory: Directory,
    vault: Vault,
    control_host: Mutex<String>,
    /// For tests on a phone: as if no direct address ever answered.
    relay_only: bool,
}

impl Finder {
    pub fn new(
        id: &str,
        directory: Directory,
        relay_only: bool,
        store: Option<Arc<dyn SecretStore>>,
        logger: Option<Arc<dyn Logger>>,
    ) -> Result<Self, DsmError> {
        Ok(Self {
            id: QuickConnectId::parse(id).ok_or(DsmError::UnknownQuickConnectId)?,
            directory,
            vault: Vault::new(store, logger),
            control_host: Mutex::default(),
            relay_only,
        })
    }

    async fn remembered(&self) -> Vec<Address> {
        let kept = self.vault.get(ADDRESSES).await;
        kept.map(|k| read(k.expose())).unwrap_or_default()
    }

    async fn ask_directory(&self) -> Result<Vec<Address>, DsmError> {
        let found = self.directory.find(&self.id).await?;
        *self.control_host.lock().unwrap() = found.control_host;
        let kept = Secret::new(write(&found.direct));
        self.vault.set(ADDRESSES, &kept).await;
        Ok(found.direct)
    }

    async fn ask_relay(&self) -> Result<Vec<Address>, DsmError> {
        let control_host = self.control_host.lock().unwrap().clone();
        match control_host.is_empty() {
            // The directory did not answer.
            true => Ok(Vec::new()),
            false => self.directory.relay(&self.id, &control_host).await,
        }
    }
}

impl Locator for Finder {
    fn addresses(&self, stage: Stage) -> Work<'_, Result<Vec<Address>, DsmError>> {
        Box::pin(async move {
            let found = match stage {
                Stage::Remembered => self.remembered().await,
                Stage::Directory => self.ask_directory().await?,
                Stage::Relay => return self.ask_relay().await,
            };
            Ok(match self.relay_only {
                true => Vec::new(),
                false => found,
            })
        })
    }
}

/// One address per line: `lan https://…` or `direct https://…`. The relay is never kept: its port
/// changes.
fn write(addresses: &[Address]) -> String {
    let line = |a: &Address| match a.route {
        Route::Lan => Some(format!("lan {}", a.url)),
        Route::Direct => Some(format!("direct {}", a.url)),
        Route::Relay => None,
    };
    let lines: Vec<_> = addresses.iter().filter_map(line).collect();
    lines.join("\n")
}

fn read(text: &str) -> Vec<Address> {
    let address = |line: &str| {
        let (route, url) = line.split_once(' ')?;
        let route = match route {
            "lan" => Route::Lan,
            "direct" => Route::Direct,
            _ => return None,
        };
        let url = url.to_owned();
        Some(Address { route, url })
    };
    text.lines().filter_map(address).collect()
}
