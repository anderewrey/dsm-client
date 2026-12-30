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

use dsm_core::DsmError;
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
    /// Accepts `my-nas`, `my-nas.quickconnect.to` and `https://quickconnect.to/my-nas`.
    pub fn parse(input: &str) -> Option<Self> {
        let text = input.trim().to_ascii_lowercase();
        let text = text.strip_prefix("https://").unwrap_or(&text);
        let text = text.trim_end_matches('/');
        let id = ["quickconnect.to", "quickconnect.cn"]
            .iter()
            .find_map(|domain| {
                text.strip_prefix(&format!("{domain}/"))
                    .or_else(|| text.strip_suffix(&format!(".{domain}")))
            })
            .unwrap_or(text);
        let valid = !id.is_empty()
            && id.len() <= 63
            && id.chars().all(|c| c.is_ascii_alphanumeric() || c == '-');
        valid.then(|| Self(id.to_owned()))
    }

    pub fn as_str(&self) -> &str {
        &self.0
    }
}

/// What an address of the NAS is.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum Kind {
    /// Synology's name for an address on the NAS's own network.
    Lan,
    /// Synology's name for the public address of the NAS.
    External,
    /// The same, over IPv6.
    ExternalV6,
    /// Synology's name for the NAS, whatever the address.
    Host,
    /// The user's own name for the NAS.
    Ddns,
    /// Synology's relay, on the port opened for this NAS.
    RelayPort,
    /// Synology's relay, as the web portal uses it. Said to need cookies and headers.
    RelayPortal,
}

/// An address to try: always `https://`.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Candidate {
    pub kind: Kind,
    pub host: String,
    pub port: u16,
}

impl Candidate {
    pub fn url(&self) -> String {
        format!("https://{}:{}", self.host, self.port)
    }
}

/// What the directory says of a NAS.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Addresses {
    pub candidates: Vec<Candidate>,
    /// Addresses of the NAS on its own network.
    pub lan_ips: Vec<IpAddr>,
    /// Path the web portal calls to find out whether an address answers.
    pub ping_path: String,
}

#[derive(Deserialize)]
struct Answer {
    #[serde(default)]
    errno: i64,
    #[serde(default)]
    env: Env,
    #[serde(default)]
    server: Server,
    #[serde(default)]
    service: Service,
    #[serde(default)]
    smartdns: SmartDns,
    /// Other directories to ask, when this one does not know the NAS.
    #[serde(default)]
    sites: Vec<String>,
}

#[derive(Deserialize, Default)]
#[serde(default)]
struct Env {
    control_host: String,
    relay_region: String,
}

#[derive(Deserialize, Default)]
#[serde(default)]
struct Server {
    ddns: String,
    fqdn: String,
    interface: Vec<Interface>,
    pingpong_path: String,
}

#[derive(Deserialize, Default)]
#[serde(default)]
struct Interface {
    ip: String,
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

    /// Where the NAS can be reached. With `relay`, also asks Synology to open its relay, which makes
    /// the NAS connect to it.
    pub async fn find(&self, id: &QuickConnectId, relay: bool) -> Result<Addresses, DsmError> {
        let answer = self.server_info(id).await?;
        let mut candidates = direct_candidates(&answer);
        if relay && !answer.env.control_host.is_empty() {
            let tunnel = self
                .ask(&answer.env.control_host, "request_tunnel", id)
                .await?;
            // Without a relay the direct addresses are still worth trying.
            if tunnel.errno == 0 {
                candidates.extend(relay_candidates(&tunnel, id));
            }
        }
        let ips = answer.server.interface.iter();
        Ok(Addresses {
            candidates,
            lan_ips: ips.filter_map(|i| i.ip.parse().ok()).collect(),
            ping_path: answer.server.pingpong_path,
        })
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
        Err(DsmError::Api {
            api: API.to_owned(),
            code: first.errno,
        })
    }

    async fn ask(
        &self,
        server: &str,
        command: &str,
        id: &QuickConnectId,
    ) -> Result<Answer, DsmError> {
        // The server's name comes from an earlier answer: the ID only goes to Synology.
        let synology = [".quickconnect.to", ".quickconnect.cn"];
        if !synology.iter().any(|domain| server.ends_with(domain)) {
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

fn direct_candidates(answer: &Answer) -> Vec<Candidate> {
    let (names, service) = (&answer.smartdns, &answer.service);
    let outside = match service.ext_port {
        0 => service.port,
        port => port,
    };
    let mut found = Vec::new();
    let mut add = |kind, host: &str, port| {
        if known(host) && port != 0 {
            let host = host.to_owned();
            found.push(Candidate { kind, host, port });
        }
    };
    for host in &names.lan {
        add(Kind::Lan, host, service.port);
    }
    add(Kind::External, &names.external, outside);
    add(Kind::ExternalV6, &names.externalv6, outside);
    add(Kind::Host, &names.host, outside);
    add(Kind::Ddns, &answer.server.ddns, outside);
    add(Kind::Ddns, &answer.server.fqdn, outside);
    found
}

fn relay_candidates(tunnel: &Answer, id: &QuickConnectId) -> Vec<Candidate> {
    let mut found = Vec::new();
    if known(&tunnel.service.relay_dn) && tunnel.service.relay_port != 0 {
        found.push(Candidate {
            kind: Kind::RelayPort,
            host: tunnel.service.relay_dn.clone(),
            port: tunnel.service.relay_port,
        });
    }
    if known(&tunnel.env.relay_region) {
        found.push(Candidate {
            kind: Kind::RelayPortal,
            host: format!(
                "{}.{}.quickconnect.to",
                id.as_str(),
                tunnel.env.relay_region
            ),
            port: 443,
        });
    }
    found
}
