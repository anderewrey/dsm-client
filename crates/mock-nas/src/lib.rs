// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

//! A mock DSM NAS for tests. It only speaks HTTPS, like dsm-client.
//!
//! It creates a throwaway certificate authority per process and makes the platform trust it
//! through `SSL_CERT_FILE`, the standard way to add a CA on Linux. dsm-client is therefore tested
//! with the certificate verification it ships with: no test hook, no disabled check.

mod fake_dsm;
mod music;

use std::collections::HashMap;
use std::net::SocketAddr;
use std::path::PathBuf;
use std::sync::{Arc, OnceLock};
use std::time::Duration;

use http_body_util::{BodyExt, Full};
use hyper::body::{Bytes, Incoming};
use hyper::service::service_fn;
use hyper_util::rt::TokioIo;
use rcgen::{
    BasicConstraints, CertificateParams, CertifiedIssuer, DnType, ExtendedKeyUsagePurpose, IsCa,
    KeyPair, KeyUsagePurpose,
};
use tokio::net::TcpListener;
use tokio_rustls::TlsAcceptor;
use tokio_rustls::rustls::ServerConfig;
use tokio_rustls::rustls::crypto::aws_lc_rs;
use tokio_rustls::rustls::pki_types::PrivatePkcs8KeyDer;

pub use fake_dsm::FakeDsm;
pub use music::Music;

/// Fixtures of the author's NAS.
pub const DSM_741: &str = "dsm-7.4.1-90080-Update-2";

/// The certificate the mock presents. Its base URL is always `https://localhost:<port>`.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Cert {
    /// Issued for `localhost` by the trusted test CA.
    Trusted,
    /// Issued by the trusted test CA, for another name.
    WrongName,
    /// Issued for `localhost` by the trusted test CA, but expired.
    Expired,
    /// Self-signed: no trusted CA vouches for it.
    SelfSigned,
}

/// One HTTP request, as the mock received it.
#[derive(Debug, Clone, Default)]
pub struct Request {
    pub method: String,
    pub path: String,
    /// The query string as sent.
    pub raw_query: String,
    /// Parameters of the query string.
    pub query: HashMap<String, String>,
    /// Parameters of a form body.
    pub form: HashMap<String, String>,
    pub body: Vec<u8>,
    /// The first and last byte asked for by a `Range` header.
    pub range: Option<(u64, u64)>,
}

impl Request {
    /// A parameter, wherever it was sent.
    pub fn param(&self, name: &str) -> &str {
        self.form
            .get(name)
            .or_else(|| self.query.get(name))
            .map_or("", String::as_str)
    }
}

/// Decodes parameters without treating `+` as a space, as DSM seems to (see `spec/sources.md`):
/// a client must send spaces as `%20`.
fn params(encoded: &[u8]) -> HashMap<String, String> {
    let strict = String::from_utf8_lossy(encoded).replace('+', "%2B");
    url::form_urlencoded::parse(strict.as_bytes())
        .into_owned()
        .collect()
}

/// One HTTP answer.
#[derive(Debug, Clone)]
pub struct Reply {
    pub status: u16,
    pub content_type: String,
    pub body: Vec<u8>,
    pub delay: Duration,
    /// `Location` header, for redirects.
    pub location: String,
    /// `Content-Range` header, for a part of a file.
    pub content_range: String,
    cut: bool,
}

impl Reply {
    /// A body as DSM usually sends it: HTTP 200, JSON labelled `text/plain`.
    pub fn json(body: &str) -> Self {
        Self {
            status: 200,
            content_type: "text/plain; charset=\"UTF-8\"".to_owned(),
            body: body.as_bytes().to_vec(),
            delay: Duration::ZERO,
            location: String::new(),
            content_range: String::new(),
            cut: false,
        }
    }

    pub fn status(status: u16) -> Self {
        Self {
            status,
            ..Self::json("")
        }
    }

    /// Status, content type and body of a captured fixture.
    pub fn fixture(dsm: &str, name: &str) -> Self {
        let file: PathBuf = [env!("CARGO_MANIFEST_DIR"), "..", "..", "fixtures", dsm]
            .iter()
            .collect::<PathBuf>()
            .join(format!("{name}.json"));
        let text =
            std::fs::read_to_string(&file).unwrap_or_else(|e| panic!("{}: {e}", file.display()));
        let record: serde_json::Value = serde_json::from_str(&text).unwrap();
        let response = &record["response"];
        let content_type = response["headers"]
            .as_array()
            .unwrap()
            .iter()
            .find(|h| h[0].as_str().unwrap().eq_ignore_ascii_case("content-type"))
            .map(|h| h[1].as_str().unwrap().to_owned())
            .expect("fixture without a content type");
        Self {
            status: response["status"].as_u64().unwrap() as u16,
            content_type,
            body: serde_json::to_vec(&response["body"]).unwrap(),
            delay: Duration::ZERO,
            location: String::new(),
            content_range: String::new(),
            cut: false,
        }
    }

    pub fn after(mut self, delay: Duration) -> Self {
        self.delay = delay;
        self
    }

    /// The connection is closed instead of an answer.
    pub fn cut(mut self) -> Self {
        self.cut = true;
        self
    }

    pub fn is_cut(&self) -> bool {
        self.cut
    }
}

/// Of a `Range` header such as `bytes=0-99`.
fn range(header: &str) -> Option<(u64, u64)> {
    let (first, last) = header.strip_prefix("bytes=")?.split_once('-')?;
    Some((first.parse().ok()?, last.parse().unwrap_or(u64::MAX)))
}

/// A running mock NAS; it stops when dropped.
pub struct MockNas {
    addr: SocketAddr,
    server: tokio::task::JoinHandle<()>,
}

impl Drop for MockNas {
    fn drop(&mut self) {
        self.server.abort();
    }
}

impl MockNas {
    /// Starts a mock whose `handler` maps a request to a reply.
    pub async fn start<F>(cert: Cert, handler: F) -> Self
    where
        F: Fn(&Request) -> Reply + Send + Sync + 'static,
    {
        let acceptor = TlsAcceptor::from(Arc::new(server_config(cert)));
        let listener = TcpListener::bind(("127.0.0.1", 0)).await.unwrap();
        let addr = listener.local_addr().unwrap();
        let handler = Arc::new(handler);
        let server = tokio::spawn(async move {
            // Dropped with the mock: a NAS that is gone does not keep its connections open.
            let mut connections = tokio::task::JoinSet::new();
            while let Ok((tcp, _)) = listener.accept().await {
                let (acceptor, handler) = (acceptor.clone(), handler.clone());
                connections.spawn(async move {
                    // A client that rejects the certificate ends the handshake: nothing to serve.
                    let Ok(tls) = acceptor.accept(tcp).await else {
                        return;
                    };
                    let service = service_fn(move |request: hyper::Request<Incoming>| {
                        let handler = handler.clone();
                        async move {
                            let (head, body) = request.into_parts();
                            let body = body.collect().await.map(|b| b.to_bytes().to_vec());
                            let body = body.unwrap_or_default();
                            let raw_query = head.uri.query().unwrap_or("").to_owned();
                            let reply = handler(&Request {
                                method: head.method.to_string(),
                                path: head.uri.path().to_owned(),
                                query: params(raw_query.as_bytes()),
                                form: params(&body),
                                body,
                                raw_query,
                                range: head
                                    .headers
                                    .get("range")
                                    .and_then(|h| range(h.to_str().ok()?)),
                            });
                            tokio::time::sleep(reply.delay).await;
                            if reply.cut {
                                return Err(std::io::Error::other("cut"));
                            }
                            Ok(hyper::Response::builder()
                                .status(reply.status)
                                .header("Content-Type", reply.content_type)
                                .header("Location", reply.location)
                                .header("Content-Range", reply.content_range)
                                .body(Full::new(Bytes::from(reply.body)))
                                .unwrap())
                        }
                    });
                    let _ = hyper::server::conn::http1::Builder::new()
                        .serve_connection(TokioIo::new(tls), service)
                        .await;
                });
            }
        });
        Self { addr, server }
    }

    /// A trusted mock that gives the same reply to every request.
    pub async fn always(reply: Reply) -> Self {
        Self::start(Cert::Trusted, move |_| reply.clone()).await
    }

    pub fn url(&self) -> String {
        format!("https://localhost:{}", self.addr.port())
    }

    /// The same mock reached by IP address, which its certificate does not cover: what happens
    /// with a NAS on the LAN whose certificate is issued for its DDNS name.
    pub fn url_by_ip(&self) -> String {
        format!("https://{}", self.addr)
    }
}

/// The test certificate authority, as a PEM file. Creating it also makes this process trust it.
pub fn trusted_ca_file() -> PathBuf {
    ca().1.clone()
}

fn ca() -> &'static (CertifiedIssuer<'static, KeyPair>, PathBuf) {
    static CA: OnceLock<(CertifiedIssuer<'static, KeyPair>, PathBuf)> = OnceLock::new();
    CA.get_or_init(|| {
        let mut params = CertificateParams::default();
        set_validity(&mut params);
        params
            .distinguished_name
            .push(DnType::CommonName, "mock-nas test CA");
        params.is_ca = IsCa::Ca(BasicConstraints::Unconstrained);
        params.key_usages = vec![KeyUsagePurpose::KeyCertSign, KeyUsagePurpose::CrlSign];
        let ca = CertifiedIssuer::self_signed(params, KeyPair::generate().unwrap()).unwrap();
        let file = std::env::temp_dir().join(format!("mock-nas-ca-{}.pem", std::process::id()));
        std::fs::write(&file, ca.pem()).unwrap();
        // SAFETY: runs once, before the first mock exists, and every test starts its mock before
        // creating a client, so nothing in the process reads the variable at the same time.
        unsafe { std::env::set_var("SSL_CERT_FILE", &file) };
        (ca, file)
    })
}

/// Two years around today: Apple platforms refuse server certificates valid for more than 825 days.
fn set_validity(params: &mut CertificateParams) {
    let now = std::time::UNIX_EPOCH.elapsed().unwrap().as_secs();
    let year = 1970 + (now / 31_556_952) as i32;
    params.not_before = rcgen::date_time_ymd(year - 1, 7, 1);
    params.not_after = rcgen::date_time_ymd(year + 1, 7, 1);
}

fn server_config(cert: Cert) -> ServerConfig {
    let (ca, _) = ca();
    let name = if cert == Cert::WrongName {
        "nas.example.com"
    } else {
        "localhost"
    };
    let mut params = CertificateParams::new(vec![name.to_owned()]).unwrap();
    set_validity(&mut params);
    params.extended_key_usages = vec![ExtendedKeyUsagePurpose::ServerAuth];
    if cert == Cert::Expired {
        params.not_before = rcgen::date_time_ymd(2020, 1, 1);
        params.not_after = rcgen::date_time_ymd(2021, 1, 1);
    }
    let key = KeyPair::generate().unwrap();
    let signed = if cert == Cert::SelfSigned {
        params.self_signed(&key)
    } else {
        params.signed_by(&key, ca)
    }
    .unwrap();
    ServerConfig::builder_with_provider(Arc::new(aws_lc_rs::default_provider()))
        .with_safe_default_protocol_versions()
        .unwrap()
        .with_no_client_auth()
        .with_single_cert(
            vec![signed.der().clone()],
            PrivatePkcs8KeyDer::from(key.serialize_der()).into(),
        )
        .unwrap()
}
