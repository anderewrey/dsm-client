// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

//! API discovery through `SYNO.API.Info`.

use std::collections::HashMap;

use serde::Deserialize;

use crate::DsmError;

/// One API as listed by `SYNO.API.Info`.
#[derive(Debug, Clone, PartialEq, Eq, Deserialize)]
pub struct ApiInfo {
    /// Path relative to `/webapi/`, e.g. `entry.cgi` or `AudioStation/album.cgi`.
    pub path: String,
    #[serde(rename = "minVersion")]
    pub min_version: u32,
    #[serde(rename = "maxVersion")]
    pub max_version: u32,
    /// `Some("JSON")` when parameter values must be JSON-encoded.
    #[serde(rename = "requestFormat", default)]
    pub request_format: Option<String>,
}

impl ApiInfo {
    pub fn json_request_format(&self) -> bool {
        self.request_format
            .as_deref()
            .is_some_and(|f| f.eq_ignore_ascii_case("json"))
    }
}

/// The APIs a NAS offers, as returned by discovery.
#[derive(Debug, Clone, Default)]
pub struct ApiRegistry {
    apis: HashMap<String, ApiInfo>,
}

impl ApiRegistry {
    pub(crate) fn new(apis: HashMap<String, ApiInfo>) -> Self {
        Self { apis }
    }

    pub fn len(&self) -> usize {
        self.apis.len()
    }

    pub fn is_empty(&self) -> bool {
        self.apis.is_empty()
    }

    pub fn get(&self, api: &str) -> Option<&ApiInfo> {
        self.apis.get(api)
    }

    /// Like [`get`](Self::get), as an error when the API is missing.
    pub(crate) fn require(&self, api: &str) -> Result<&ApiInfo, DsmError> {
        self.get(api).ok_or_else(|| DsmError::ApiNotFound {
            api: api.to_owned(),
        })
    }

    /// Names of the APIs starting with `prefix`, sorted.
    pub fn names_with_prefix(&self, prefix: &str) -> Vec<&str> {
        let mut names: Vec<&str> = self
            .apis
            .keys()
            .filter(|k| k.starts_with(prefix))
            .map(String::as_str)
            .collect();
        names.sort_unstable();
        names
    }

    /// The version to call: the highest version both the NAS and the library support.
    /// `supported` is the highest version the library implements.
    pub fn version_for(&self, api: &str, supported: u32) -> Result<u32, DsmError> {
        let info = self.require(api)?;
        if supported < info.min_version {
            return Err(DsmError::Unsupported {
                api: api.to_owned(),
                min: info.min_version,
                max: info.max_version,
                wanted: supported,
            });
        }
        Ok(supported.min(info.max_version))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn registry() -> ApiRegistry {
        let mut apis = HashMap::new();
        apis.insert(
            "SYNO.API.Auth".to_owned(),
            ApiInfo {
                path: "entry.cgi".into(),
                min_version: 1,
                max_version: 7,
                request_format: None,
            },
        );
        apis.insert(
            "SYNO.X".to_owned(),
            ApiInfo {
                path: "x.cgi".into(),
                min_version: 3,
                max_version: 4,
                request_format: Some("JSON".into()),
            },
        );
        ApiRegistry::new(apis)
    }

    #[test]
    fn clamps_to_the_nas_maximum() {
        assert_eq!(registry().version_for("SYNO.API.Auth", 9).unwrap(), 7);
        assert_eq!(registry().version_for("SYNO.API.Auth", 6).unwrap(), 6);
    }

    #[test]
    fn library_too_old() {
        let err = registry().version_for("SYNO.X", 2).unwrap_err();
        assert!(matches!(err, DsmError::Unsupported { min: 3, .. }));
    }

    #[test]
    fn missing_api() {
        let err = registry().version_for("SYNO.Nope", 1).unwrap_err();
        assert!(matches!(err, DsmError::ApiNotFound { .. }));
    }

    #[test]
    fn request_format() {
        assert!(registry().get("SYNO.X").unwrap().json_request_format());
        assert!(
            !registry()
                .get("SYNO.API.Auth")
                .unwrap()
                .json_request_format()
        );
    }
}
