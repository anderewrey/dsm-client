//! HTTP client bound to one NAS endpoint.

use std::collections::HashMap;
use std::sync::Arc;
use std::time::Duration;

use url::Url;

use crate::DsmError;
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
            // Also refuses a redirect to http://.
            .https_only(true)
            .connect_timeout(CONNECT_TIMEOUT)
            .timeout(REQUEST_TIMEOUT)
            .user_agent(concat!("dsm-client/", env!("CARGO_PKG_VERSION")))
            .build()?;
        Ok(Self {
            http,
            webapi,
            logger,
        })
    }

    pub(crate) fn log(&self, level: LogLevel, message: impl FnOnce() -> String) {
        if let Some(logger) = &self.logger {
            logger.log(level, &message());
        }
    }

    /// Lists the APIs of the NAS with `SYNO.API.Info` on `query.cgi` (unauthenticated).
    pub async fn discover(&self) -> Result<ApiRegistry, DsmError> {
        const API: &str = "SYNO.API.Info";
        let url = self
            .webapi
            .join("query.cgi")
            .map_err(|e| DsmError::InvalidUrl(e.to_string()))?;
        self.log(LogLevel::Debug, || format!("discover: GET {url}"));
        let response = self
            .http
            .get(url)
            .query(&[
                ("api", API),
                ("version", "1"),
                ("method", "query"),
                ("query", "all"),
            ])
            .send()
            .await?;
        let status = response.status();
        if !status.is_success() {
            return Err(DsmError::HttpStatus(status.as_u16()));
        }
        let body = response.bytes().await?;
        let apis: HashMap<String, ApiInfo> = envelope::decode(API, &body)?;
        self.log(LogLevel::Info, || format!("discover: {} APIs", apis.len()));
        Ok(ApiRegistry::new(apis))
    }
}
