//! Router-wide auth + response hardening (ADR-0105).
//!
//! Every request — including `/mcp` — passes through exactly three
//! gates before a handler runs:
//!
//! 1. **Origin guard** (DNS-rebinding protection): any request that
//!    carries an `Origin` header is a browser context; the API is for
//!    local clients only, so it is refused with `403 forbidden_origin`.
//! 2. **Constant-time Bearer check**: the supplied token's BLAKE3
//!    digest is compared against the precomputed expected digest with
//!    [`subtle::ConstantTimeEq`]. The plaintext token is never stored,
//!    logged, or echoed in errors.
//! 3. **Hardening headers**: `X-Content-Type-Options: nosniff` always,
//!    and `Cache-Control: no-store` unless the handler set its own
//!    (immutable blob caching opts out explicitly).

use http::{HeaderValue, StatusCode, header};
use http_body_util::Full;
use hyper::body::Bytes;
use subtle::ConstantTimeEq;

/// Bearer tokens shorter than this are rejected at startup: the token
/// is the only thing standing between a local process and the vault.
pub const MIN_TOKEN_LEN: usize = 16;

/// Maximum request body: 256 KiB. JSON-RPC calls and REST queries are
/// tiny; anything larger is refused before parsing (`413`).
pub const MAX_BODY_BYTES: usize = 256 * 1024;

/// Realm advertised in the `WWW-Authenticate` header on `401`.
const AUTH_REALM: &str = "essencia-local-api";

/// Precomputed BLAKE3 digest of the configured bearer token. Stored
/// hashed so a memory/core-dump of the server never yields the token.
#[derive(Clone)]
pub struct BearerGuard {
    expected_hash: String,
}

impl BearerGuard {
    /// Hashes `token` once; tokens shorter than [`MIN_TOKEN_LEN`] are
    /// rejected by `LocalApiServer::start` with
    /// [`crate::LocalApiError::InvalidToken`] before this runs.
    pub fn new(token: &str) -> Self {
        Self {
            expected_hash: essencia_core::crypto::content_hash(token.as_bytes()),
        }
    }

    /// Constant-time verdict for one `Authorization` header value.
    /// `None` means "no usable Bearer credential was presented".
    pub fn check(&self, authorization: Option<&HeaderValue>) -> bool {
        let Some(raw) = authorization.and_then(|value| value.to_str().ok()) else {
            return false;
        };
        let Some(token) = raw.strip_prefix("Bearer ") else {
            return false;
        };
        let presented = essencia_core::crypto::content_hash(token.as_bytes());
        presented
            .as_bytes()
            .ct_eq(self.expected_hash.as_bytes())
            .into()
    }
}

/// `401` with the Bearer challenge; no body content beyond the safe
/// JSON error shape.
pub fn unauthorized() -> hyper::Response<Full<Bytes>> {
    let mut response = json_response(
        StatusCode::UNAUTHORIZED,
        &serde_json::json!({
            "error": "unauthorized",
            "message": "missing or invalid bearer token",
        })
        .to_string(),
    );
    response.headers_mut().insert(
        header::WWW_AUTHENTICATE,
        HeaderValue::from_str(&format!("Bearer realm=\"{AUTH_REALM}\""))
            .expect("realm is a static ASCII constant"),
    );
    response
}

/// `403` for browser `Origin` headers (DNS-rebinding guard).
pub fn forbidden_origin() -> hyper::Response<Full<Bytes>> {
    json_response(
        StatusCode::FORBIDDEN,
        &serde_json::json!({
            "error": "forbidden_origin",
            "message": "browser Origin headers are not permitted",
        })
        .to_string(),
    )
}

/// `413` for bodies over [`MAX_BODY_BYTES`].
pub fn payload_too_large() -> hyper::Response<Full<Bytes>> {
    json_response(
        StatusCode::PAYLOAD_TOO_LARGE,
        &serde_json::json!({
            "error": "payload_too_large",
            "message": "request body exceeds the 256 KiB limit",
        })
        .to_string(),
    )
}

/// JSON response with the mandatory hardening headers applied.
pub fn json_response(status: StatusCode, body: &str) -> hyper::Response<Full<Bytes>> {
    let mut response = hyper::Response::builder()
        .status(status)
        .body(Full::new(Bytes::from(body.to_string())))
        .expect("static status is always valid");
    response.headers_mut().insert(
        header::CONTENT_TYPE,
        HeaderValue::from_static("application/json"),
    );
    harden(response)
}

/// Plain-bytes response (blobs): sniffed MIME, explicit length, and
/// hardening headers; the caller owns `Cache-Control`.
pub fn bytes_response(
    status: StatusCode,
    mime: &str,
    body: Bytes,
    cache_control: &str,
) -> hyper::Response<Full<Bytes>> {
    let len = body.len();
    let mut response = hyper::Response::builder()
        .status(status)
        .body(Full::new(body))
        .expect("static status is always valid");
    response.headers_mut().insert(
        header::CONTENT_TYPE,
        HeaderValue::from_str(mime)
            .unwrap_or_else(|_| HeaderValue::from_static("application/octet-stream")),
    );
    response
        .headers_mut()
        .insert(header::CONTENT_LENGTH, HeaderValue::from(len));
    response.headers_mut().insert(
        header::CACHE_CONTROL,
        HeaderValue::from_str(cache_control)
            .unwrap_or_else(|_| HeaderValue::from_static("no-store")),
    );
    harden(response)
}

/// `202 Accepted` with an empty body: MCP notifications.
pub fn accepted() -> hyper::Response<Full<Bytes>> {
    harden(
        hyper::Response::builder()
            .status(StatusCode::ACCEPTED)
            .body(Full::new(Bytes::new()))
            .expect("static status is always valid"),
    )
}

/// `405` with the mandatory `Allow` header; the JSON message names the
/// allowed method dynamically so it never contradicts the header.
pub fn method_not_allowed(allow: &str) -> hyper::Response<Full<Bytes>> {
    let mut response = json_response(
        StatusCode::METHOD_NOT_ALLOWED,
        &serde_json::json!({
            "error": "method_not_allowed",
            "message": format!("this endpoint accepts {allow} only"),
        })
        .to_string(),
    );
    response.headers_mut().insert(
        header::ALLOW,
        HeaderValue::from_str(allow).expect("static ASCII"),
    );
    response
}

/// Applies `nosniff` always and `no-store` when no caching policy was
/// set by the handler.
fn harden(mut response: hyper::Response<Full<Bytes>>) -> hyper::Response<Full<Bytes>> {
    response.headers_mut().insert(
        header::X_CONTENT_TYPE_OPTIONS,
        HeaderValue::from_static("nosniff"),
    );
    if !response.headers().contains_key(header::CACHE_CONTROL) {
        response
            .headers_mut()
            .insert(header::CACHE_CONTROL, HeaderValue::from_static("no-store"));
    }
    response
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn bearer_check_is_exact_and_constant_time() {
        let guard = BearerGuard::new("correct-horse-battery");
        let header = |token: &str| HeaderValue::from_str(&format!("Bearer {token}")).unwrap();
        assert!(guard.check(Some(&header("correct-horse-battery"))));
        assert!(!guard.check(Some(&header("correct-horse-batter"))));
        assert!(!guard.check(Some(&header("xcorrect-horse-battery"))));
        assert!(!guard.check(None));
        assert!(!guard.check(Some(&HeaderValue::from_static("Basic abc"))));
        assert!(!guard.check(Some(&HeaderValue::from_static("Bearer"))));
    }

    #[test]
    fn hardening_headers_are_always_present() {
        let response = json_response(StatusCode::OK, "{}");
        assert_eq!(
            response.headers()[header::X_CONTENT_TYPE_OPTIONS],
            "nosniff"
        );
        assert_eq!(response.headers()[header::CACHE_CONTROL], "no-store");
        let blob = bytes_response(
            StatusCode::OK,
            "image/png",
            Bytes::from_static(b"x"),
            "private, max-age=31536000, immutable",
        );
        assert_eq!(
            blob.headers()[header::CACHE_CONTROL],
            "private, max-age=31536000, immutable"
        );
        assert_eq!(blob.headers()[header::CONTENT_TYPE], "image/png");
    }
}
