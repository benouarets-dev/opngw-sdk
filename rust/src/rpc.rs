//! HTTP/1.1 for the bindings RPC on hyper's pooled client.
//!
//! The proxy sits in the environment's network (`http://opngw-bindings`): no HTTP proxy from the
//! environment applies (hyper never reads `HTTP_PROXY`), bodies are not decompressed (objects
//! stored with `content-encoding` come back as stored), and idle connections are pooled.

use std::pin::Pin;
use std::sync::{Arc, Mutex};
use std::task::{Context, Poll};
use std::time::Duration;

use bytes::Bytes;
use http::header::{HeaderMap, HeaderName, HeaderValue};
use http::{Method, Request, Response, StatusCode};
use http_body::Frame;
use http_body_util::BodyExt;
use hyper::body::Incoming;
use hyper_util::client::legacy::Client;
use hyper_util::client::legacy::connect::HttpConnector;
use hyper_util::rt::TokioExecutor;
use tokio::sync::oneshot;

use crate::body::{Body, RequestBody, WireBody};
use crate::error::{BoxError, Error, ErrorKind, Result};

/// The header that carries an answer's error code, which is all a `HEAD` answer has.
pub(crate) const ERROR_HEADER: &str = "x-opngw-error";
const MAX_ERROR_BODY: usize = 64 << 10;
/// How long a request with `Expect: 100-continue` waits for "100 Continue" (or the final
/// answer) before it sends its body anyway.
const EXPECT_CONTINUE_TIMEOUT: Duration = Duration::from_secs(1);

#[cfg(not(feature = "rustls"))]
pub(crate) type Connector = HttpConnector;
#[cfg(feature = "rustls")]
pub(crate) type Connector = hyper_rustls::HttpsConnector<HttpConnector>;

/// One request of the bindings RPC (or a direct call of a local target).
pub(crate) struct Call {
    pub method: Method,
    pub url: String,
    pub binding: Option<String>,
    pub headers: HeaderMap,
    pub body: RequestBody,
    /// A SQLite call: unknown codes are SQLite errors.
    pub sqlite: bool,
    /// A call on a bucket object (GET/HEAD): a bare 404 is the object.
    pub object: bool,
    /// A call on a KV key: a bare 404 is the key.
    pub key: bool,
    /// Send the body only after "100 Continue" (conditional uploads, which the proxy may
    /// answer early with 412 and then close the connection).
    pub expect_continue: bool,
}

impl Call {
    pub fn new(method: Method, url: String, binding: Option<&str>) -> Self {
        Self {
            method,
            url,
            binding: binding.map(str::to_string),
            headers: HeaderMap::new(),
            body: RequestBody::empty(),
            sqlite: false,
            object: false,
            key: false,
            expect_continue: false,
        }
    }

    pub fn header(mut self, name: &'static str, value: &str) -> Result<Self> {
        let value = HeaderValue::from_str(value).map_err(|_| {
            Error::invalid(
                self.binding.as_deref(),
                format!("the value of {name} is not valid"),
            )
        })?;
        self.headers.append(HeaderName::from_static(name), value);
        Ok(self)
    }

    pub fn json(mut self, value: &serde_json::Value) -> Self {
        self.headers.insert(
            http::header::CONTENT_TYPE,
            HeaderValue::from_static("application/json"),
        );
        self.body = Bytes::from(serde_json::to_vec(value).unwrap_or_default()).into();
        self
    }

    /// What the error mapping needs after the request is gone.
    pub fn info(&self) -> CallInfo {
        CallInfo {
            method: self.method.clone(),
            binding: self.binding.clone(),
            sqlite: self.sqlite,
            object: self.object,
            key: self.key,
        }
    }
}

#[derive(Clone)]
pub(crate) struct CallInfo {
    pub method: Method,
    pub binding: Option<String>,
    pub sqlite: bool,
    pub object: bool,
    pub key: bool,
}

/// The connector of every HTTP client of the crate: plain HTTP, and HTTPS with the feature
/// `rustls`.
pub(crate) fn connector() -> Connector {
    let mut http = HttpConnector::new();
    http.set_nodelay(true);
    #[cfg(feature = "rustls")]
    let connector = {
        http.enforce_http(false);
        hyper_rustls::HttpsConnectorBuilder::new()
            .with_webpki_roots()
            .https_or_http()
            .enable_http1()
            .wrap_connector(http)
    };
    #[cfg(not(feature = "rustls"))]
    let connector = http;
    connector
}

/// The shared HTTP client of an [`Env`](crate::Env): safe for concurrent use.
#[derive(Clone)]
pub(crate) struct Transport {
    client: Client<Connector, WireBody>,
    timeout: Option<Duration>,
}

impl Transport {
    pub fn new(timeout: Option<Duration>) -> Self {
        let connector = connector();
        let client = Client::builder(TokioExecutor::new())
            .pool_max_idle_per_host(64)
            .pool_idle_timeout(Duration::from_secs(30))
            .build(connector);
        Self { client, timeout }
    }

    /// Sends the call and returns the answer, whatever its status; network failures are errors.
    pub async fn send(&self, call: Call) -> Result<Response<Incoming>> {
        let binding = call.binding.clone();
        let b = binding.as_deref();
        let uri: http::Uri = call
            .url
            .parse()
            .map_err(|_| Error::unavailable(b, format!("not a valid URL: {}", call.url)))?;
        match uri.scheme_str() {
            Some("http") => {}
            #[cfg(feature = "rustls")]
            Some("https") => {}
            #[cfg(not(feature = "rustls"))]
            Some("https") => {
                return Err(Error::configuration(
                    b,
                    "unsupported",
                    "https:// needs the crate feature `rustls` (the bindings proxy is plain HTTP)",
                ));
            }
            _ => {
                return Err(Error::unavailable(
                    b,
                    format!("not an http(s) URL: {}", call.url),
                ));
            }
        }
        let mut headers = call.headers;
        let length = call.body.length();
        let empty = call.body.is_empty();
        if let Some(n) = length {
            if !(empty && matches!(call.method, Method::GET | Method::HEAD | Method::DELETE)) {
                headers.insert(http::header::CONTENT_LENGTH, HeaderValue::from(n));
            }
        }
        let mut body = call.body.into_wire();
        let mut gate = None;
        if call.expect_continue && !empty {
            // A failed condition is answered before the body is read, and the proxy then closes
            // the connection: wait for "100 Continue" (or the answer, or a second) before
            // sending the body, and never reuse the connection.
            headers.insert(
                http::header::EXPECT,
                HeaderValue::from_static("100-continue"),
            );
            headers.insert(http::header::CONNECTION, HeaderValue::from_static("close"));
            let (tx, rx) = oneshot::channel();
            gate = Some(Arc::new(Mutex::new(Some(tx))));
            body = Gated {
                inner: body,
                open: rx,
                timer: Box::pin(tokio::time::sleep(EXPECT_CONTINUE_TIMEOUT)),
                opened: false,
            }
            .boxed_unsync();
        }
        let mut request = Request::builder()
            .method(call.method)
            .uri(uri)
            .body(body)
            .map_err(|e| Error::invalid(b, format!("cannot build the request: {e}")))?;
        *request.headers_mut() = headers;
        if let Some(gate) = gate {
            hyper::ext::on_informational(&mut request, move |res| {
                if res.status() == StatusCode::CONTINUE {
                    if let Some(tx) = gate.lock().ok().and_then(|mut g| g.take()) {
                        let _ = tx.send(());
                    }
                }
            });
        }
        let pending = self.client.request(request);
        let result = match self.timeout {
            Some(t) => tokio::time::timeout(t, pending).await.map_err(|_| {
                Error::new(
                    ErrorKind::Timeout,
                    "timeout",
                    format!("the call took longer than {t:?}"),
                )
                .with_binding(b)
            })?,
            None => pending.await,
        };
        result.map_err(|e| client_error(b, e))
    }
}

/// A request body that waits for "100 Continue" (or a timeout) before its first frame.
struct Gated {
    inner: WireBody,
    open: oneshot::Receiver<()>,
    timer: Pin<Box<tokio::time::Sleep>>,
    opened: bool,
}

impl http_body::Body for Gated {
    type Data = Bytes;
    type Error = BoxError;

    fn poll_frame(
        mut self: Pin<&mut Self>,
        cx: &mut Context<'_>,
    ) -> Poll<Option<Result<Frame<Bytes>, BoxError>>> {
        if !self.opened {
            let signalled = Pin::new(&mut self.open).poll(cx).is_ready();
            if !signalled && self.timer.as_mut().poll(cx).is_pending() {
                return Poll::Pending;
            }
            self.opened = true;
        }
        Pin::new(&mut self.inner).poll_frame(cx)
    }

    fn size_hint(&self) -> http_body::SizeHint {
        self.inner.size_hint()
    }
}

use std::future::Future;

fn client_error(binding: Option<&str>, error: hyper_util::client::legacy::Error) -> Error {
    let mut text = error.to_string();
    let mut source: Option<&(dyn std::error::Error + 'static)> = std::error::Error::source(&error);
    let mut timed_out = false;
    while let Some(s) = source {
        text.push_str(": ");
        text.push_str(&s.to_string());
        if let Some(io) = s.downcast_ref::<std::io::Error>() {
            timed_out |= io.kind() == std::io::ErrorKind::TimedOut;
        }
        if let Some(h) = s.downcast_ref::<hyper::Error>() {
            timed_out |= h.is_timeout();
        }
        source = s.source();
    }
    let kind = if timed_out {
        ErrorKind::Timeout
    } else {
        ErrorKind::Unavailable
    };
    let code = if timed_out { "timeout" } else { "unavailable" };
    Error::new(
        kind,
        code,
        format!("the bindings proxy was not reached: {text}"),
    )
    .with_binding(binding)
    .with_source(error)
}

/// The error of a failed read of an answer body.
pub(crate) fn network_error(binding: Option<&str>, error: &hyper::Error) -> Error {
    if error.is_timeout() {
        return Error::new(
            ErrorKind::Timeout,
            "timeout",
            format!("the call timed out: {error}"),
        )
        .with_binding(binding);
    }
    Error::unavailable(binding, format!("the answer broke off: {error}"))
}

/// The code of an answer that names none (a `HEAD` answer).
fn code_of_status(status: u16, call: &CallInfo) -> String {
    match status {
        304 => "not_modified",
        400 if call.sqlite => "sql",
        400 => "invalid",
        404 if call.object => "object_not_found",
        404 if call.key => "key_not_found",
        404 => "binding_not_found",
        405 => "method_not_allowed",
        409 => "wrong_kind",
        412 => "precondition_failed",
        413 => "too_large",
        507 => "full",
        416 => "range_not_satisfiable",
        429 => "rate_limited",
        502 | 503 => "unavailable",
        504 | 408 => "timeout",
        _ => return format!("http_{status}"),
    }
    .to_string()
}

/// A `Retry-After` value: seconds, or an HTTP date (as the time from now).
fn retry_after(value: &str) -> Option<Duration> {
    let value = value.trim();
    if let Ok(secs) = value.parse::<f64>() {
        return (secs.is_finite() && secs >= 0.0).then(|| Duration::from_secs_f64(secs));
    }
    let at = crate::util::parse_http_date(value)?;
    Some(
        at.duration_since(std::time::SystemTime::now())
            .unwrap_or_default(),
    )
}

fn status_text(status: u16) -> String {
    StatusCode::from_u16(status)
        .ok()
        .and_then(|s| s.canonical_reason())
        .map_or_else(|| format!("HTTP {status}"), str::to_string)
}

/// Turns an answer that is not a success into its error.
pub(crate) async fn response_error(response: Response<Incoming>, call: &CallInfo) -> Error {
    let (parts, body) = response.into_parts();
    let mut data = Bytes::new();
    if call.method != Method::HEAD {
        if let Ok(collected) = http_body_util::Limited::new(body, MAX_ERROR_BODY)
            .collect()
            .await
        {
            data = collected.to_bytes();
        }
    }
    error_of_answer(parts.status.as_u16(), &parts.headers, &data, call)
}

/// The error of an answer that is not a success, from its status, headers and (read) body.
pub(crate) fn error_of_answer(
    status: u16,
    headers: &HeaderMap,
    data: &[u8],
    call: &CallInfo,
) -> Error {
    let (mut code, mut message) = (String::new(), String::new());
    if let Ok(v) = serde_json::from_slice::<serde_json::Value>(data) {
        if let Some(e) = v.get("error").and_then(|e| e.as_object()) {
            code = e
                .get("code")
                .and_then(|c| c.as_str())
                .unwrap_or_default()
                .to_string();
            message = e
                .get("message")
                .and_then(|c| c.as_str())
                .unwrap_or_default()
                .to_string();
        }
    }
    let header = |name: &str| {
        headers
            .get(name)
            .and_then(|v| v.to_str().ok())
            .map(str::to_string)
    };
    if code.is_empty() {
        code = header(ERROR_HEADER)
            .filter(|c| !c.is_empty())
            .unwrap_or_else(|| code_of_status(status, call));
    }
    if message.is_empty() {
        message = status_text(status);
    }
    let mut kind = ErrorKind::of_code(&code, call.sqlite);
    if code == "not_found" {
        // Proxies before the codes of ADR-0083 answered not_found for a missing binding and a
        // missing object alike; only object calls have objects.
        kind = if call.object && !message.to_lowercase().contains("binding") {
            ErrorKind::ObjectNotFound
        } else {
            ErrorKind::BindingNotFound
        };
    }
    let mut error = Error::new(kind, code, message)
        .with_status(status)
        .with_binding(call.binding.as_deref());
    if kind == ErrorKind::RangeNotSatisfiable {
        if let Some(size) = header("content-range")
            .and_then(|r| r.strip_prefix("bytes */").and_then(|n| n.parse().ok()))
        {
            error.set_size(size);
        }
    }
    if kind == ErrorKind::MethodNotAllowed {
        if let Some(allow) = header("allow") {
            error.set_allow(allow);
        }
    }
    if let Some(after) = header("retry-after").and_then(|v| retry_after(&v)) {
        error.set_retry_after(after);
    }
    error
}

/// The category of an answer's HTTP status alone (for answers whose codes are not the RPC's).
pub(crate) fn kind_of_status(status: u16) -> ErrorKind {
    let info = CallInfo {
        method: Method::GET,
        binding: None,
        sqlite: false,
        object: false,
        key: false,
    };
    ErrorKind::of_code(&code_of_status(status, &info), false)
}

/// The `Retry-After` of an answer's headers.
pub(crate) fn retry_after_of(headers: &HeaderMap) -> Option<Duration> {
    headers
        .get("retry-after")
        .and_then(|v| v.to_str().ok())
        .and_then(retry_after)
}

/// Sends a call and fails unless the answer's status is a success (2xx).
pub(crate) async fn send_ok(transport: &Transport, call: Call) -> Result<Response<Incoming>> {
    let info = call.info();
    let response = transport.send(call).await?;
    if !response.status().is_success() {
        return Err(response_error(response, &info).await);
    }
    Ok(response)
}

/// Reads a whole answer body.
pub(crate) async fn read_body(
    response: Response<Incoming>,
    binding: Option<&str>,
) -> Result<Bytes> {
    Body::new(response.into_body(), binding).bytes().await
}

/// Reads a JSON answer.
pub(crate) async fn decode_json<T: serde::de::DeserializeOwned>(
    response: Response<Incoming>,
    binding: Option<&str>,
) -> Result<T> {
    let status = response.status().as_u16();
    let data = read_body(response, binding).await?;
    serde_json::from_slice(&data).map_err(|e| {
        Error::unavailable(binding, format!("the answer is not the expected JSON: {e}"))
            .with_status(status)
            .with_source(e)
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn codes_of_statuses() {
        let info = |sqlite, object, key| CallInfo {
            method: Method::HEAD,
            binding: None,
            sqlite,
            object,
            key,
        };
        assert_eq!(
            code_of_status(404, &info(false, true, false)),
            "object_not_found"
        );
        assert_eq!(
            code_of_status(404, &info(false, false, true)),
            "key_not_found"
        );
        assert_eq!(
            code_of_status(404, &info(false, false, false)),
            "binding_not_found"
        );
        assert_eq!(code_of_status(400, &info(true, false, false)), "sql");
        assert_eq!(code_of_status(418, &info(false, false, false)), "http_418");
        assert_eq!(
            code_of_status(429, &info(false, false, false)),
            "rate_limited"
        );
        assert_eq!(retry_after("30"), Some(Duration::from_secs(30)));
        assert_eq!(retry_after("soon"), None);
        assert_eq!(status_text(412), "Precondition Failed");
    }
}
