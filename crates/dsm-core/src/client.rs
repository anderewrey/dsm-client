// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

//! HTTP client of one NAS.

use std::collections::HashMap;
use std::sync::atomic::Ordering;
use std::sync::{Arc, Mutex, RwLock};
use std::time::Duration;

use serde::de::DeserializeOwned;
use tokio::sync::watch;
use url::Url;

use crate::DsmError;
use crate::auth::Secret;
use crate::discovery::{ApiInfo, ApiRegistry};
use crate::envelope;
use crate::log::{LogLevel, Logger};
use crate::nas::{Address, Connection, Locator, Nas, Route, Search};
use crate::session::{self, Renewal, SessionKeeper};

const CONNECT_TIMEOUT: Duration = Duration::from_secs(10);
const REQUEST_TIMEOUT: Duration = Duration::from_secs(30);

/// A client for one NAS. Clones share the same session.
#[derive(Clone)]
pub struct Client(pub(crate) Arc<Inner>);

pub(crate) struct Inner {
    http: RwLock<reqwest::Client>,
    /// Counts the changes of network the app told.
    pub network: watch::Sender<u32>,
    logger: Option<Arc<dyn Logger>>,
    /// The APIs to ask the NAS about; all of them if empty.
    apis: Vec<&'static str>,
    pub locator: Option<Arc<dyn Locator>>,
    /// Where the NAS is. Only `None` with a locator, until it finds an address.
    pub nas: RwLock<Option<Arc<Connection>>>,
    pub search: Mutex<Search>,
    pub keeper: Option<Arc<dyn SessionKeeper>>,
    pub sid: RwLock<Option<Secret>>,
    pub renewal: Mutex<Renewal>,
}

impl Client {
    /// Creates a client. No network access happens here. Only `https://` is accepted.
    ///
    /// `apis`: the APIs the caller uses, so that the NAS does not list its thousand others; empty
    /// for all of them. Without a `keeper`, a session that ends is not renewed: calls answer
    /// `LoginRequired`.
    pub fn new(
        nas: impl Into<Nas>,
        apis: &[&'static str],
        keeper: Option<Arc<dyn SessionKeeper>>,
        logger: Option<Arc<dyn Logger>>,
    ) -> Result<Self, DsmError> {
        let (nas, locator) = match nas.into() {
            Nas::At(url) => {
                let route = Route::Direct;
                (Some(Connection::new(&Address { route, url })?), None)
            }
            Nas::Find(locator) => (None, Some(locator)),
        };
        let mut apis = apis.to_vec();
        if !apis.is_empty() {
            apis.extend(session::APIS);
        }
        Ok(Self(Arc::new(Inner {
            http: RwLock::new(new_http()?),
            network: watch::Sender::new(0),
            logger,
            apis,
            locator,
            nas: RwLock::new(nas.map(Arc::new)),
            search: Mutex::default(),
            keeper,
            sid: RwLock::new(None),
            renewal: Mutex::default(),
        })))
    }

    /// To be called when the device changes network: the next call, and those under way, look for
    /// the NAS at once instead of waiting for an address that no longer answers. Costs nothing if
    /// no call follows.
    pub fn network_changed(&self) {
        // The connections kept open belong to the old network.
        match new_http() {
            Ok(http) => *self.0.http.write().unwrap() = http,
            Err(e) => self.log(LogLevel::Warn, || format!("network changed: {e}")),
        }
        if let Some(nas) = self.current() {
            nas.doubtful.store(true, Ordering::SeqCst);
        }
        self.0.network.send_modify(|n| *n += 1);
        self.log(LogLevel::Debug, || {
            "the app says the network changed".to_owned()
        });
    }

    pub(crate) fn http(&self) -> reqwest::Client {
        self.0.http.read().unwrap().clone()
    }

    pub(crate) fn log(&self, level: LogLevel, message: impl FnOnce() -> String) {
        if let Some(logger) = &self.0.logger {
            logger.log(level, &message());
        }
    }

    /// Lists all the APIs of the NAS (unauthenticated).
    pub async fn discover(&self) -> Result<Arc<ApiRegistry>, DsmError> {
        let nas = self.connection().await?;
        match self.list_apis(&nas, "all").await {
            Err(e) if e.is_network() => match self.elsewhere(&nas, &e).await? {
                Some(nas) => self.list_apis(&nas, "all").await,
                None => Err(e),
            },
            result => result,
        }
    }

    /// The APIs found at `nas`, asked for once per address.
    pub(crate) async fn registry(&self, nas: &Connection) -> Result<Arc<ApiRegistry>, DsmError> {
        if let Some(registry) = nas.known_registry() {
            return Ok(registry);
        }
        if !self.0.apis.is_empty() {
            let registry = self.list_apis(nas, &self.0.apis.join(",")).await?;
            // One missing: not installed, or the short question was not understood.
            if self.0.apis.iter().all(|api| registry.get(api).is_some()) {
                return Ok(registry);
            }
        }
        self.list_apis(nas, "all").await
    }

    /// `SYNO.API.Info` on `query.cgi`. `names`: separated by commas, or `all`.
    async fn list_apis(&self, nas: &Connection, names: &str) -> Result<Arc<ApiRegistry>, DsmError> {
        const API: &str = "SYNO.API.Info";
        let url = nas.endpoint("query.cgi")?;
        self.log(LogLevel::Debug, || format!("discover: GET {url}"));
        let request = self.http().get(url).query(&[
            ("api", API),
            ("version", "1"),
            ("method", "query"),
            ("query", names),
        ]);
        let apis: HashMap<String, ApiInfo> = self.send(API, request).await?;
        self.log(LogLevel::Info, || format!("discover: {} APIs", apis.len()));
        let registry = Arc::new(ApiRegistry::new(apis));
        *nas.registry.write().unwrap() = Some(registry.clone());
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
        let sid = self.sid().ok_or(DsmError::LoginRequired)?;
        let nas = self.current().ok_or_else(|| {
            DsmError::Unreachable("the NAS is lost: make any call to find it again".to_owned())
        })?;
        let registry = nas.known_registry().ok_or(DsmError::LoginRequired)?;
        self.url_with(&nas, &registry, &sid, api, supported, method, params)
    }

    #[allow(clippy::too_many_arguments)]
    pub(crate) fn url_with(
        &self,
        nas: &Connection,
        registry: &ApiRegistry,
        sid: &Secret,
        api: &str,
        supported: u32,
        method: &str,
        params: &[(&str, &str)],
    ) -> Result<Url, DsmError> {
        let version = registry.version_for(api, supported)?;
        let mut url = nas.endpoint(&registry.require(api)?.path)?;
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

fn new_http() -> Result<reqwest::Client, DsmError> {
    let client = reqwest::Client::builder()
        .https_only(true)
        // DSM has no reason to redirect its API, and following one could hand the password or
        // the session id to another host.
        .redirect(reqwest::redirect::Policy::none())
        .connect_timeout(CONNECT_TIMEOUT)
        .timeout(REQUEST_TIMEOUT)
        .user_agent(concat!("dsm-client/", env!("CARGO_PKG_VERSION")))
        .build()?;
    Ok(client)
}
