// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

//! Debug only (feature `probe`), for step 3a of `docs/plan.md`: tries every address QuickConnect
//! gives for a NAS and reports what works. Not part of the API.

use std::net::{IpAddr, ToSocketAddrs};
use std::time::{Duration, Instant};

use dsm_quickconnect::{Candidate, Directory, Kind, QuickConnectId};

use crate::{DsmError, runtime};

const DNS_TIMEOUT: Duration = Duration::from_secs(10);

/// One address, tried.
#[derive(Debug, Clone, uniffi::Record)]
pub struct ProbedAddress {
    pub kind: String,
    /// What happened, with the names and IPs of the NAS.
    pub report: String,
    /// The address itself, to try it with another HTTP client.
    pub url: String,
    /// Path the web portal calls first. Only for the relay portal.
    pub ping_path: Option<String>,
}

/// Asks Synology's directory about `id`, then tries every address it gives, without any login.
#[uniffi::export]
pub async fn probe_quick_connect(id: String) -> Result<Vec<ProbedAddress>, DsmError> {
    let id = QuickConnectId::parse(&id).ok_or_else(|| DsmError::InvalidUrl {
        detail: "not a QuickConnect ID".to_owned(),
    })?;
    runtime::run(async move {
        let found = Directory::new()?.find(&id, true).await?;
        let tried = found.candidates.into_iter().map(|candidate| {
            let lan_ips = found.lan_ips.clone();
            let ping_path = (candidate.kind == Kind::RelayPortal).then(|| found.ping_path.clone());
            // Together: an address that does not answer must not delay the others.
            tokio::spawn(async move {
                ProbedAddress {
                    kind: format!("{:?}", candidate.kind),
                    report: try_address(&candidate, &lan_ips).await,
                    url: candidate.url(),
                    ping_path,
                }
            })
        });
        let tried: Vec<_> = tried.collect();
        let mut results = Vec::new();
        for task in tried {
            match task.await {
                Ok(result) => results.push(result),
                Err(e) => std::panic::resume_unwind(e.into_panic()),
            }
        }
        Ok(results)
    })
    .await
}

async fn try_address(candidate: &Candidate, lan_ips: &[IpAddr]) -> String {
    let dns = dns(candidate, lan_ips).await;
    let outcome = match discover_twice(&candidate.url()).await {
        Ok((apis, first, second)) => format!("OK, {apis} APIs, {first} ms then {second} ms"),
        Err((e, ms)) => format!("FAILED after {ms} ms: {e}"),
    };
    format!("{}, DNS: {dns}, {outcome}", candidate.url())
}

/// The second call uses the same connection: its time is that of the list of APIs alone.
async fn discover_twice(url: &str) -> Result<(usize, u128, u128), (dsm_core::DsmError, u128)> {
    let start = Instant::now();
    let client = dsm_core::Client::new(url, None, None).map_err(|e| (e, 0))?;
    let failed = |e| (e, start.elapsed().as_millis());
    let apis = client.discover().await.map_err(failed)?.len();
    let first = start.elapsed().as_millis();
    client.discover().await.map_err(failed)?;
    Ok((apis, first, start.elapsed().as_millis() - first))
}

async fn dns(candidate: &Candidate, lan_ips: &[IpAddr]) -> String {
    let address = (candidate.host.clone(), candidate.port);
    let lookup = runtime::blocking(move || address.to_socket_addrs().map(Vec::from_iter));
    let found = match tokio::time::timeout(DNS_TIMEOUT, lookup).await {
        Ok(Ok(found)) => found,
        Ok(Err(_)) => return "no such name".to_owned(),
        Err(_) => return "no answer".to_owned(),
    };
    let mut addresses: Vec<_> = found
        .iter()
        .map(|a| match a.ip() {
            ip if lan_ips.contains(&ip) => format!("{ip} (the NAS on its LAN)"),
            ip => ip.to_string(),
        })
        .collect();
    addresses.sort_unstable();
    addresses.dedup();
    match addresses.as_slice() {
        [] => "empty".to_owned(),
        addresses => addresses.join(" + "),
    }
}
