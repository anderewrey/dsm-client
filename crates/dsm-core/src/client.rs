// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

//! HTTP client bound to one NAS endpoint.

use std::collections::HashMap;
use std::sync::{Arc, Mutex, RwLock};
use std::time::Duration;

use serde::de::DeserializeOwned;
use url::Url;

use crate::DsmError;
use crate::auth::Secret;
use crate::discovery::{ApiInfo, ApiRegistry};
use crate::envelope;
use crate::log::{LogLevel, Logger};
use crate::session::{Renewal, SessionKeeper};

const CONNECT_TIMEOUT: Duration = Duration::from_secs(10);
const REQUEST_TIMEOUT: Duration = Duration::from_secs(30);

/// A client for one NAS endpoint (base URL such as `https://nas.example.com:5001`). Clones share the
/// same session.
#[derive(Clone)]
pub struct Client(pub(crate) Arc<Inner>);

pub(crate) struct Inner {
    pub http: reqwest::Client,
    webapi: Url,
    logger: Option<Arc<dyn Logger>>,
    registry: RwLock<Option<Arc<ApiRegistry>>>,
    pub keeper: Option<Arc<dyn SessionKeeper>>,
    pub sid: RwLock<Option<Secret>>,
    pub renewal: Mutex<Renewal>,
}

impl Client {
    /// Creates a client. No network access happens here. Only `https://` is accepted.
    /// Without a `keeper`, a session that ends is not renewed: calls answer `LoginRequired`.
    pub fn new(
        base_url: &str,
        keeper: Option<Arc<dyn SessionKeeper>>,
        logger: Option<Arc<dyn Logger>>,
    ) -> Result<Self, DsmError> {
        let mut base = Url::parse(base_url).map_err(|e| DsmError::InvalidUrl(e.to_string()))?;
        if base.scheme() != "https" || base.host_str().is_none() {
            return Err(DsmError::InvalidUrl(
                "expected https://host[:port]".to_owned(),
            ));
        }
        if !base.path().ends_with('/') {
            let path = format!("{}/", base.path());
            base.set_path(&path);
        }
        let webapi = base
            .join("webapi/")
            .map_err(|e| DsmError::InvalidUrl(e.to_string()))?;
        let http = reqwest::Client::builder()
            .https_only(true)
            // DSM has no reason to redirect its API, and following one could hand the password or
            // the session id to another host.
            .redirect(reqwest::redirect::Policy::none())
            .connect_timeout(CONNECT_TIMEOUT)
            .timeout(REQUEST_TIMEOUT)
            .user_agent(concat!("dsm-client/", env!("CARGO_PKG_VERSION")))
            .build()?;
        Ok(Self(Arc::new(Inner {
            http,
            webapi,
            logger,
            registry: RwLock::new(None),
            keeper,
            sid: RwLock::new(None),
            renewal: Mutex::default(),
        })))
    }

    pub(crate) fn log(&self, level: LogLevel, message: impl FnOnce() -> String) {
        if let Some(logger) = &self.0.logger {
            logger.log(level, &message());
        }
    }

    /// Lists the APIs of the NAS with `SYNO.API.Info` on `query.cgi` (unauthenticated).
    pub async fn discover(&self) -> Result<Arc<ApiRegistry>, DsmError> {
        const API: &str = "SYNO.API.Info";
        let url = self.endpoint("query.cgi")?;
        self.log(LogLevel::Debug, || format!("discover: GET {url}"));
        let request = self.0.http.get(url).query(&[
            ("api", API),
            ("version", "1"),
            ("method", "query"),
            ("query", "all"),
        ]);
        let apis: HashMap<String, ApiInfo> = self.send(API, request).await?;
        self.log(LogLevel::Info, || format!("discover: {} APIs", apis.len()));
        let registry = Arc::new(ApiRegistry::new(apis));
        *self.0.registry.write().unwrap() = Some(registry.clone());
        Ok(registry)
    }

    /// The URL of a call, for content the app fetches by itself. **It contains the session id**:
    /// whoever has the URL has the session.
    pub fn authenticated_url(
        &self,
        api: &str,
        supported: u32,
        method: &str,
        params: &[(&str, &str)],
    ) -> Result<Url, DsmError> {
        let registry = self.0.registry.read().unwrap().clone();
        let (Some(sid), Some(registry)) = (self.sid(), registry) else {
            return Err(DsmError::LoginRequired);
        };
        self.url_with(&registry, &sid, api, supported, method, params)
    }

    pub(crate) fn url_with(
        &self,
        registry: &ApiRegistry,
        sid: &Secret,
        api: &str,
        supported: u32,
        method: &str,
        params: &[(&str, &str)],
    ) -> Result<Url, DsmError> {
        let version = registry.version_for(api, supported)?;
        let mut url = self.endpoint(&registry.require(api)?.path)?;
        let version = version.to_string();
        let common = [("api", api), ("version", &version), ("method", method)];
        let session = [("_sid", sid.expose())];
        url.set_query(Some(&encode(
            common
                .into_iter()
                .chain(params.iter().copied())
                .chain(session),
        )));
        Ok(url)
    }

    pub(crate) async fn registry(&self) -> Result<Arc<ApiRegistry>, DsmError> {
        let known = self.0.registry.read().unwrap().clone();
        match known {
            Some(registry) => Ok(registry),
            None => self.discover().await,
        }
    }

    pub(crate) fn endpoint(&self, path: &str) -> Result<Url, DsmError> {
        let url = self
            .0
            .webapi
            .join(path)
            .map_err(|e| DsmError::InvalidUrl(e.to_string()))?;
        // Paths come from the NAS: an absolute one must not send a session elsewhere.
        if url.origin() != self.0.webapi.origin() {
            return Err(DsmError::Decode("API path on another host".to_owned()));
        }
        Ok(url)
    }

    pub(crate) async fn send<T: DeserializeOwned>(
        &self,
        api: &str,
        request: reqwest::RequestBuilder,
    ) -> Result<T, DsmError> {
        let response = request.send().await?;
        let status = response.status();
        if !status.is_success() {
            return Err(DsmError::HttpStatus(status.as_u16()));
        }
        envelope::decode(api, &response.bytes().await?)
    }
}

/// Encodes parameters for a query or a form, with spaces as `%20`: DSM does not read the usual `+`
/// as a space.
pub(crate) fn encode<'a>(params: impl IntoIterator<Item = (&'a str, &'a str)>) -> String {
    url::form_urlencoded::Serializer::new(String::new())
        .extend_pairs(params)
        .finish()
        // A literal `+` is already `%2B` here.
        .replace('+', "%20")
}
