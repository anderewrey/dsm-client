//! HTTP client bound to one NAS endpoint.

use std::collections::HashMap;
use std::sync::{Arc, RwLock};
use std::time::Duration;

use serde::de::DeserializeOwned;
use url::Url;

use crate::DsmError;
use crate::auth::{self, Credentials, LoginData, Secret};
use crate::discovery::{ApiInfo, ApiRegistry};
use crate::envelope;
use crate::log::{LogLevel, Logger};

const CONNECT_TIMEOUT: Duration = Duration::from_secs(10);
const REQUEST_TIMEOUT: Duration = Duration::from_secs(30);

/// A client for one NAS endpoint (base URL such as `https://nas.example.com:5001`).
pub struct Client {
    http: reqwest::Client,
    webapi: Url,
    logger: Option<Arc<dyn Logger>>,
    registry: RwLock<Option<Arc<ApiRegistry>>>,
    sid: RwLock<Option<Secret>>,
}

impl Client {
    /// Creates a client. No network access happens here. Only `https://` is accepted.
    pub fn new(base_url: &str, logger: Option<Arc<dyn Logger>>) -> Result<Self, DsmError> {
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
        Ok(Self {
            http,
            webapi,
            logger,
            registry: RwLock::new(None),
            sid: RwLock::new(None),
        })
    }

    pub(crate) fn log(&self, level: LogLevel, message: impl FnOnce() -> String) {
        if let Some(logger) = &self.logger {
            logger.log(level, &message());
        }
    }

    /// Lists the APIs of the NAS with `SYNO.API.Info` on `query.cgi` (unauthenticated).
    pub async fn discover(&self) -> Result<Arc<ApiRegistry>, DsmError> {
        const API: &str = "SYNO.API.Info";
        let url = self.endpoint("query.cgi")?;
        self.log(LogLevel::Debug, || format!("discover: GET {url}"));
        let request = self.http.get(url).query(&[
            ("api", API),
            ("version", "1"),
            ("method", "query"),
            ("query", "all"),
        ]);
        let apis: HashMap<String, ApiInfo> = self.send(API, request).await?;
        self.log(LogLevel::Info, || format!("discover: {} APIs", apis.len()));
        let registry = Arc::new(ApiRegistry::new(apis));
        *self.registry.write().unwrap() = Some(registry.clone());
        Ok(registry)
    }

    /// Opens the session used by every later call. Returns the device token DSM issued, if any:
    /// store it to skip the OTP next time. One request, never retried.
    pub async fn login(&self, credentials: &Credentials) -> Result<Option<Secret>, DsmError> {
        let registry = self.registry().await?;
        let version = registry.version_for(auth::API, auth::VERSION)?.to_string();
        let url = self.endpoint(&registry.require(auth::API)?.path)?;
        self.log(LogLevel::Debug, || format!("login: POST {url}"));
        let request = self
            .http
            .post(url)
            .header("Content-Type", "application/x-www-form-urlencoded")
            .body(encode(credentials.form(&version)));
        let data: LoginData = self
            .send(auth::API, request)
            .await
            .map_err(auth::login_error)
            .inspect_err(|e| self.log(LogLevel::Warn, || format!("login: {e}")))?;
        *self.sid.write().unwrap() = Some(Secret::new(data.sid));
        self.log(LogLevel::Info, || "login: session opened".to_owned());
        Ok(data.did.map(Secret::new))
    }

    /// Calls a method of a DSM API with the current session. `supported` is the highest version of
    /// the API the caller implements.
    pub async fn call<T: DeserializeOwned>(
        &self,
        api: &str,
        supported: u32,
        method: &str,
        params: &[(&str, &str)],
    ) -> Result<T, DsmError> {
        let url = self.authenticated_url(api, supported, method, params)?;
        self.log(LogLevel::Debug, || format!("call: {api} {method}"));
        let result = self.send(api, self.http.get(url)).await;
        if let Err(DsmError::Api {
            code: 106 | 107 | 119,
            ..
        }) = result
        {
            *self.sid.write().unwrap() = None;
            self.log(LogLevel::Info, || format!("call: {api}: session ended"));
            return Err(DsmError::LoginRequired);
        }
        result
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
        let sid = self.sid.read().unwrap().clone();
        let registry = self.registry.read().unwrap().clone();
        let (Some(sid), Some(registry)) = (sid, registry) else {
            return Err(DsmError::LoginRequired);
        };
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

    async fn registry(&self) -> Result<Arc<ApiRegistry>, DsmError> {
        let known = self.registry.read().unwrap().clone();
        match known {
            Some(registry) => Ok(registry),
            None => self.discover().await,
        }
    }

    fn endpoint(&self, path: &str) -> Result<Url, DsmError> {
        let url = self
            .webapi
            .join(path)
            .map_err(|e| DsmError::InvalidUrl(e.to_string()))?;
        // Paths come from the NAS: an absolute one must not send a session elsewhere.
        if url.origin() != self.webapi.origin() {
            return Err(DsmError::Decode("API path on another host".to_owned()));
        }
        Ok(url)
    }

    async fn send<T: DeserializeOwned>(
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
fn encode<'a>(params: impl IntoIterator<Item = (&'a str, &'a str)>) -> String {
    url::form_urlencoded::Serializer::new(String::new())
        .extend_pairs(params)
        .finish()
        // A literal `+` is already `%2B` here.
        .replace('+', "%20")
}
