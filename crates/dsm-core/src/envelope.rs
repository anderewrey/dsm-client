// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

//! The JSON envelope every DSM Web API call answers with.
//!
//! `{"success": true, "data": …}` or `{"success": false, "error": {"code": n, "errors": …}}`.
//! DSM often sends it with `Content-Type: text/plain` (verified, see `spec/sources.md` §0), so the
//! body is decoded whatever the content type. `errors` may be an array, an object or absent.

use serde::Deserialize;
use serde::de::DeserializeOwned;

use crate::DsmError;

#[derive(Debug, Deserialize)]
struct Envelope {
    success: bool,
    #[serde(default)]
    data: Option<serde_json::Value>,
    #[serde(default)]
    error: Option<ErrorBody>,
}

#[derive(Debug, Deserialize)]
struct ErrorBody {
    code: i64,
}

/// Decodes a DSM response body into `T`, or the DSM error it carries.
pub(crate) fn decode<T: DeserializeOwned>(api: &str, body: &[u8]) -> Result<T, DsmError> {
    let envelope: Envelope = serde_json::from_slice(body)
        .map_err(|e| DsmError::Decode(format!("{api}: not a DSM envelope: {e}")))?;
    if !envelope.success {
        let code = envelope.error.map(|e| e.code).unwrap_or(100);
        return Err(DsmError::Api {
            api: api.to_owned(),
            code,
        });
    }
    let data = envelope.data.unwrap_or(serde_json::Value::Null);
    serde_json::from_value(data).map_err(|e| DsmError::Decode(format!("{api}: {e}")))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn success_with_data() {
        let n: u32 = decode("X", br#"{"success":true,"data":7}"#).unwrap();
        assert_eq!(n, 7);
    }

    #[test]
    fn error_with_errors_object() {
        // Shape of the OTP challenge (fixture auth_v6_login).
        let body = br#"{"error":{"code":403,"errors":{"token":"T","types":[{"type":"otp"}]}},"success":false}"#;
        let err = decode::<serde_json::Value>("SYNO.API.Auth", body).unwrap_err();
        assert!(matches!(err, DsmError::Api { code: 403, ref api } if api == "SYNO.API.Auth"));
    }

    #[test]
    fn error_without_errors() {
        let body = br#"{"error":{"code":105},"success":false}"#;
        let err = decode::<serde_json::Value>("A", body).unwrap_err();
        assert!(matches!(err, DsmError::Api { code: 105, .. }));
    }

    #[test]
    fn not_json() {
        let err = decode::<serde_json::Value>("A", b"\xff\xd8\xff").unwrap_err();
        assert!(matches!(err, DsmError::Decode(_)));
    }
}
