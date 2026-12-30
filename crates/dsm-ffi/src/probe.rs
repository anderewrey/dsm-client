// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

//! Debug only (feature `probe`), for step 3a of `docs/plan.md`: tries every address QuickConnect
//! gives for a NAS and reports what works, in a form that can be shared. Not part of the API.

use std::net::{IpAddr, ToSocketAddrs};
use std::time::{Duration, Instant};

use dsm_quickconnect::{Candidate, Directory, Kind, QuickConnectId};

use crate::{DsmError, runtime};

const DNS_TIMEOUT: Duration = Duration::from_secs(10);

/// One address, tried.
#[derive(Debug, Clone, uniffi::Record)]
pub struct ProbedAddress {
    pub kind: String,
    /// What happened, without the ID, the names nor the IPs of the NAS. Can be shared.
    pub report: String,
    /// The address itself, to try it with another HTTP client. **Do not log it.**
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
        let mask = Mask::new(&id, &found.candidates);
        let tried = found.candidates.into_iter().map(|candidate| {
            let (mask, lan_ips) = (mask.clone(), found.lan_ips.clone());
            let ping_path = (candidate.kind == Kind::RelayPortal).then(|| found.ping_path.clone());
            // Together: an address that does not answer must not delay the others.
            tokio::spawn(async move {
                ProbedAddress {
                    kind: format!("{:?}", candidate.kind),
                    report: try_address(&candidate, &lan_ips, &mask).await,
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

async fn try_address(candidate: &Candidate, lan_ips: &[IpAddr], mask: &Mask) -> String {
    let name = mask.host(&candidate.host);
    let dns = dns(candidate, lan_ips).await;
    let outcome = match discover_twice(&candidate.url()).await {
        Ok((apis, first, second)) => format!("OK, {apis} APIs, {first} ms then {second} ms"),
        Err((e, ms)) => format!("FAILED after {ms} ms: {}", mask.text(&e.to_string())),
    };
    format!("{name}:{}, DNS: {dns}, {outcome}", candidate.port)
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
    let mut kinds: Vec<_> = found
        .iter()
        .map(|a| match a.ip() {
            ip if lan_ips.contains(&ip) => "the NAS's LAN address",
            ip if is_private(ip) => "another private address",
            IpAddr::V4(_) => "public IPv4",
            IpAddr::V6(_) => "public IPv6",
        })
        .collect();
    kinds.sort_unstable();
    kinds.dedup();
    match kinds.as_slice() {
        [] => "empty".to_owned(),
        kinds => kinds.join(" + "),
    }
}

fn is_private(ip: IpAddr) -> bool {
    match ip {
        IpAddr::V4(ip) => {
            let shared = ip.octets()[0] == 100 && (64..128).contains(&ip.octets()[1]);
            ip.is_private() || ip.is_loopback() || ip.is_link_local() || shared
        }
        IpAddr::V6(ip) => ip.is_loopback() || ip.is_unique_local() || ip.is_unicast_link_local(),
    }
}

/// Hides what identifies a NAS and keeps the shape of the names, which is what we want to learn.
#[derive(Clone)]
struct Mask {
    /// Labels to hide, lowercase, with what to write instead.
    labels: Vec<(String, &'static str)>,
}

/// The ends of names that say nothing of whose NAS it is.
const PUBLIC_ENDS: [&str; 4] = [
    "direct.quickconnect.to",
    "direct.quickconnect.cn",
    "quickconnect.to",
    "quickconnect.cn",
];

impl Mask {
    fn new(id: &QuickConnectId, candidates: &[Candidate]) -> Self {
        let mut labels = vec![(id.as_str().to_owned(), "<id>")];
        for candidate in candidates.iter().filter(|c| c.kind == Kind::Ddns) {
            let host = candidate.host.to_ascii_lowercase();
            if let Some(name) = host.split('.').next() {
                labels.push((name.to_owned(), "<name>"));
            }
        }
        Self { labels }
    }

    fn host(&self, host: &str) -> String {
        let host = host.to_ascii_lowercase();
        let end = PUBLIC_ENDS
            .iter()
            .find(|end| host.ends_with(&format!(".{end}")));
        match end {
            Some(end) => {
                let start = &host[..host.len() - end.len() - 1];
                let labels: Vec<_> = start.split('.').map(|l| self.label(l)).collect();
                format!("{}.{end}", labels.join("."))
            }
            // A DDNS name: even its domain may be the user's own.
            None => {
                let labels: Vec<_> = host.split('.').collect();
                let synology = host.ends_with(".synology.me").then_some("synology.me");
                match synology {
                    Some(end) => format!("<name>.{end}"),
                    None => format!("<name, {} labels>", labels.len()),
                }
            }
        }
    }

    /// `syn4-abcdefgh-203-0-113-7` becomes `syn4-<8 chars>-<ip>`.
    fn label(&self, label: &str) -> String {
        if label == "*" {
            return label.to_owned();
        }
        if let Some((_, instead)) = self.labels.iter().find(|(l, _)| l == label) {
            return (*instead).to_owned();
        }
        let mut parts: Vec<&str> = label.split('-').collect();
        let numbers = parts.iter().rev().take(4);
        let ip = numbers.clone().count() == 4 && numbers.clone().all(|p| p.parse::<u8>().is_ok());
        if ip {
            parts.truncate(parts.len() - 4);
        }
        let mut shown: Vec<String> = parts
            .iter()
            .map(|part| {
                let technical = part.starts_with("syn") && part.len() <= 5;
                let letters = part.trim_end_matches(|c: char| c.is_ascii_digit());
                let region = part.len() <= 4
                    && (2..=3).contains(&letters.len())
                    && letters.chars().all(|c| c.is_ascii_lowercase());
                match technical || region {
                    true => (*part).to_owned(),
                    false => format!("<{} chars>", part.len()),
                }
            })
            .collect();
        if ip {
            shown.push("<ip>".to_owned());
        }
        shown.join("-")
    }

    /// An error message: every name and IP in it is masked, the words are kept.
    fn text(&self, text: &str) -> String {
        let in_name = |c: char| c.is_ascii_alphanumeric() || "-.:*[]".contains(c);
        let mut out = String::new();
        let mut rest = text;
        while !rest.is_empty() {
            let end = rest.find(|c| !in_name(c)).unwrap_or(rest.len());
            if end == 0 {
                let next = rest.chars().next().map_or(1, char::len_utf8);
                out.push_str(&rest[..next]);
                rest = &rest[next..];
                continue;
            }
            out.push_str(&self.word(&rest[..end]));
            rest = &rest[end..];
        }
        out
    }

    fn word(&self, word: &str) -> String {
        // Punctuation of the sentence, not of the name.
        let name = word.trim_end_matches([':', '.']);
        let punctuation = &word[name.len()..];
        let (host, port) = match name.rsplit_once(':') {
            Some((host, port)) if port.parse::<u16>().is_ok() && !host.contains(':') => {
                (host, format!(":{port}"))
            }
            _ => (name, String::new()),
        };
        let bare = host.trim_matches(['[', ']']);
        let masked = if bare.parse::<IpAddr>().is_ok() {
            "<ip>".to_owned()
        } else if bare.contains('.') && !bare.contains(':') && !bare.starts_with("SYNO.") {
            self.host(bare)
        } else if self
            .labels
            .iter()
            .any(|(l, _)| l.eq_ignore_ascii_case(bare))
        {
            self.label(&bare.to_ascii_lowercase())
        } else {
            return word.to_owned();
        };
        format!("{masked}{port}{punctuation}")
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn mask() -> Mask {
        let id = QuickConnectId::parse("bob-nas").unwrap();
        let ddns = |host: &str| Candidate {
            kind: Kind::Ddns,
            host: host.to_owned(),
            port: 5001,
        };
        Mask::new(
            &id,
            &[ddns("bob-home.synology.me"), ddns("nas.bobsmith.org")],
        )
    }

    #[test]
    fn names_keep_their_shape_only() {
        for (host, shown) in [
            (
                "syn4-abcdefgh-203-0-113-7.bob-nas.direct.quickconnect.to",
                "syn4-<8 chars>-<ip>.<id>.direct.quickconnect.to",
            ),
            (
                "192-168-1-20.Bob-NAS.direct.quickconnect.to",
                "<ip>.<id>.direct.quickconnect.to",
            ),
            (
                "synr-us5.bob-nas.direct.quickconnect.to",
                "synr-us5.<id>.direct.quickconnect.to",
            ),
            ("bob-nas.us5.quickconnect.to", "<id>.us5.quickconnect.to"),
            ("bob-home.synology.me", "<name>.synology.me"),
            ("nas.bobsmith.org", "<name, 3 labels>"),
        ] {
            assert_eq!(mask().host(host), shown);
        }
    }

    #[test]
    fn errors_keep_their_words_only() {
        let text = "network error: certificate not valid for name \"192.168.1.20\"; certificate is \
                    only valid for DnsName(\"*.bob-nas.direct.quickconnect.to\") or \
                    DnsName(\"bob-home.synology.me\"), at 203.0.113.7:8192 and [2001:db8::1]: bob-nas.";
        let shown = mask().text(text);
        assert_eq!(
            shown,
            "network error: certificate not valid for name \"<ip>\"; certificate is only valid for \
             DnsName(\"*.<id>.direct.quickconnect.to\") or DnsName(\"<name>.synology.me\"), at \
             <ip>:8192 and <ip>: <id>."
        );
        let same = "tcp connect error: Connection refused (os error 111)";
        assert_eq!(mask().text(same), same);
        let same = "SYNO.API.Info: not a DSM envelope: expected value at line 1 column 1";
        assert_eq!(mask().text(same), same);
    }

    #[test]
    fn private_addresses() {
        for ip in [
            "10.1.2.3",
            "192.168.0.1",
            "172.16.0.1",
            "100.64.0.1",
            "fd00::1",
            "fe80::1",
        ] {
            assert!(is_private(ip.parse().unwrap()), "{ip}");
        }
        for ip in ["8.8.8.8", "172.32.0.1", "100.128.0.1", "2001:4860::1"] {
            assert!(!is_private(ip.parse().unwrap()), "{ip}");
        }
    }
}
