// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

//! Asks Synology's QuickConnect directory where a NAS can be reached.
//!
//! No session, no credentials, nothing kept. The protocol is undocumented: shapes come from the
//! captured fixtures `qc_*` (see `spec/sources.md`). The directory receives the QuickConnect ID, so
//! this must only run when the user chose QuickConnect.
//!
//! Only names are returned, never bare IP addresses: no certificate covers those.

use std::net::IpAddr;
use std::time::Duration;

use dsm_core::{Address, DsmError, Route};
use serde::Deserialize;

const DIRECTORY: &str = "global.quickconnect.to";
const API: &str = "QuickConnect";
/// The DSM service, over HTTPS.
const SERVICE: &str = "dsm_portal_https";
const TIMEOUT: Duration = Duration::from_secs(10);

/// A QuickConnect ID, as the user may type or paste it.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct QuickConnectId(String);

impl QuickConnectId {
    /// Finds the ID in what a user types or copies from a browser: `my-nas`,
    /// `my-nas.quickconnect.to`, `https://quickconnect.to/my-nas`, `https://my-nas.us5.quickconnect.to/…`.
    /// `None` for anything else, such as `nas.example.com`, `nas:5001` or `https://nas`.
    pub fn parse(input: &str) -> Option<Self> {
        let text = input.trim().to_ascii_lowercase();
        let (scheme, rest) = match text.split_once("://") {
            Some((scheme, rest)) => (Some(scheme), rest),
            None => (None, text.as_str()),
        };
        let mut parts = rest.split(['/', '?', '#']);
        let host = parts.next()?;
        let id = match host_of_synology(host) {
            Some("") => parts.next()?,
            // The NAS's own names, `….my-nas.direct`, or the web portal's, `my-nas.us5`.
            Some(name) => match name.strip_suffix(".direct") {
                Some(name) => name.rsplit('.').next()?,
                None => name.split('.').next()?,
            },
            None if scheme.is_none() => rest.trim_end_matches('/'),
            None => return None,
        };
        let valid = !id.is_empty()
            && id.len() <= 63
            && id.chars().all(|c| c.is_ascii_alphanumeric() || c == '-');
        valid.then(|| Self(id.to_owned()))
    }

    pub fn as_str(&self) -> &str {
        &self.0
    }
}

/// What comes before QuickConnect's domain; empty for the domain itself.
fn host_of_synology(host: &str) -> Option<&str> {
    let host = host.split(':').next()?;
    ["quickconnect.to", "quickconnect.cn"]
        .iter()
        .find_map(|domain| match host.strip_suffix(domain)? {
            "" => Some(""),
            name => name.strip_suffix('.'),
        })
}

/// What the directory says of a NAS.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Found {
    /// Addresses that lead straight to the NAS.
    pub direct: Vec<Address>,
    /// The server to ask for the relay, see [`Directory::relay`].
    pub control_host: String,
}

#[derive(Deserialize, Default)]
#[serde(default)]
struct Answer {
    errno: i64,
    suberrno: i64,
    env: Env,
    server: Server,
    service: Service,
    smartdns: SmartDns,
    /// Other directories to ask, when this one does not know the NAS.
    sites: Vec<String>,
}

#[derive(Deserialize, Default)]
#[serde(default)]
struct Env {
    control_host: String,
}

#[derive(Deserialize, Default)]
#[serde(default)]
struct Server {
    ddns: String,
    fqdn: String,
}

#[derive(Deserialize, Default)]
#[serde(default)]
struct Service {
    port: u16,
    ext_port: u16,
    relay_dn: String,
    relay_port: u16,
}

#[derive(Deserialize, Default)]
#[serde(default)]
struct SmartDns {
    host: String,
    external: String,
    externalv6: String,
    lan: Vec<String>,
}

/// Synology's directory.
pub struct Directory {
    http: reqwest::Client,
    /// Replaces every Synology server, for tests.
    only: Option<String>,
}

impl Directory {
    pub fn new() -> Result<Self, DsmError> {
        let http = reqwest::Client::builder()
            .https_only(true)
            .redirect(reqwest::redirect::Policy::none())
            .connect_timeout(TIMEOUT)
            .timeout(TIMEOUT)
            // Rarely used, and often just after a change of network, which kills old connections.
            .pool_max_idle_per_host(0)
            .build()?;
        Ok(Self { http, only: None })
    }

    /// Asks `base_url` instead of Synology's servers, for tests.
    pub fn at(base_url: &str) -> Result<Self, DsmError> {
        Ok(Self {
            only: Some(base_url.to_owned()),
            ..Self::new()?
        })
    }

    /// Where the NAS can be reached without the relay.
    pub async fn find(&self, id: &QuickConnectId) -> Result<Found, DsmError> {
        let answer = self.server_info(id).await?;
        Ok(Found {
            direct: direct_addresses(&answer),
            control_host: answer.env.control_host,
        })
    }

    /// Asks Synology to open its relay, which makes the NAS connect to it. Empty if it has none to
    /// offer. Its port changes from one time to the next.
    ///
    /// The relay has two addresses. This one passes the encrypted connection on to the NAS, whose
    /// certificate it shows (seen on one NAS). The other, the web portal's (`<id>.<region>.quickconnect.to`), shows
    /// Synology's: what goes through can be read there, so it is not used.
    pub async fn relay(
        &self,
        id: &QuickConnectId,
        control_host: &str,
    ) -> Result<Vec<Address>, DsmError> {
        let tunnel = self.ask(control_host, "request_tunnel", id).await?;
        if tunnel.errno != 0 {
            return Err(failure(&tunnel));
        }
        let (host, port) = (&tunnel.service.relay_dn, tunnel.service.relay_port);
        Ok(address(Route::Relay, host, port).into_iter().collect())
    }

    async fn server_info(&self, id: &QuickConnectId) -> Result<Answer, DsmError> {
        const COMMAND: &str = "get_server_info";
        let first = self.ask(DIRECTORY, COMMAND, id).await?;
        if first.errno == 0 {
            return Ok(first);
        }
        for site in &first.sites {
            let answer = self.ask(site, COMMAND, id).await?;
            if answer.errno == 0 {
                return Ok(answer);
            }
        }
        Err(failure(&first))
    }

    async fn ask(
        &self,
        server: &str,
        command: &str,
        id: &QuickConnectId,
    ) -> Result<Answer, DsmError> {
        // The server's name comes from an earlier answer: the ID only goes to Synology.
        let synology = [".quickconnect.to", ".quickconnect.cn"];
        let is_name = server
            .chars()
            .all(|c| c.is_ascii_alphanumeric() || "-.".contains(c));
        if !is_name || !synology.iter().any(|domain| server.ends_with(domain)) {
            return Err(DsmError::Decode("directory outside of Synology".to_owned()));
        }
        let base = match &self.only {
            Some(base) => base.clone(),
            None => format!("https://{server}"),
        };
        let question = serde_json::json!({
            "version": 1,
            "command": command,
            "id": SERVICE,
            "serverID": id.as_str(),
            "stop_when_error": false,
            "stop_when_success": false,
            "is_gofile": false,
            "path": "",
        });
        let response = self
            .http
            .post(format!("{base}/Serv.php"))
            .header("Content-Type", "application/json")
            .body(question.to_string())
            .send()
            .await?;
        if !response.status().is_success() {
            return Err(DsmError::HttpStatus(response.status().as_u16()));
        }
        serde_json::from_slice(&response.bytes().await?)
            .map_err(|e| DsmError::Decode(format!("{API}: {e}")))
    }
}

/// The directory writes `NULL` for a name it does not have.
fn known(name: &str) -> bool {
    !name.is_empty() && name != "NULL" && name.parse::<IpAddr>().is_err()
}

fn address(route: Route, host: &str, port: u16) -> Option<Address> {
    let usable = known(host) && port != 0;
    usable.then(|| Address {
        route,
        url: format!("https://{host}:{port}"),
    })
}

fn direct_addresses(answer: &Answer) -> Vec<Address> {
    let (names, server, service) = (&answer.smartdns, &answer.server, &answer.service);
    let outside = match service.ext_port {
        0 => service.port,
        port => port,
    };
    let lan = names
        .lan
        .iter()
        .map(|n| address(Route::Lan, n, service.port));
    let direct = [
        &names.external,
        &names.externalv6,
        &names.host,
        &server.ddns,
        &server.fqdn,
    ];
    let direct = direct.map(|n| address(Route::Direct, n, outside));
    lan.chain(direct).flatten().collect()
}

fn failure(answer: &Answer) -> DsmError {
    match (answer.errno, answer.suberrno) {
        // "Alias not found".
        (4, 1) => DsmError::UnknownQuickConnectId,
        (code, _) => DsmError::Api {
            api: API.to_owned(),
            code,
        },
    }
}
