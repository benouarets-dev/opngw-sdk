//! The bindings RPC, version 1 (opngw ADR-0083 and its additions), for the runtime's bindings.

use std::collections::BTreeMap;
use std::convert::Infallible;
use std::sync::Weak;
use std::time::Duration;

use bytes::Bytes;
use http::request::Parts;
use http::{HeaderMap, HeaderName, HeaderValue, Method, Response};
use http_body_util::{BodyExt, Full, Limited};
use hyper::body::Incoming;
use hyper::server::conn::http1;
use hyper::service::service_fn;
use hyper_util::rt::TokioIo;
use serde_json::{Value as Json, json};
use tokio::sync::oneshot;

use super::bucket::{Conditions, HTTP_METADATA_HEADERS, http_date};
use super::kv::KV_MAX_VALUE;
use super::queue::QueueRetry;
use super::runtime::{Bound, Inner, Runtime};
use super::workflows::WorkflowStatus;
use super::{Fail, Res, invalid};
use crate::error::{Error, ErrorKind};
use crate::rpc::{Call, read_body};
use crate::util;

/// The largest object the dev runtime keeps (it holds bodies in SQLite).
const MAX_OBJECT: usize = 512 << 20;
/// The largest JSON body of a call.
const MAX_JSON: usize = 4 << 20;

pub(crate) type Answer = Response<Full<Bytes>>;

/// Serves the RPC on `listener` until `stop` fires (or its sender is dropped), on a tokio
/// runtime of this thread.
pub(crate) fn serve(
    runtime: Weak<Inner>,
    listener: std::net::TcpListener,
    mut stop: oneshot::Receiver<()>,
) {
    let rt = match tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()
    {
        Ok(rt) => rt,
        Err(e) => {
            eprintln!("opngw dev: {e}");
            return;
        }
    };
    rt.block_on(async move {
        let listener = match tokio::net::TcpListener::from_std(listener) {
            Ok(l) => l,
            Err(e) => {
                eprintln!("opngw dev: {e}");
                return;
            }
        };
        loop {
            tokio::select! {
                _ = &mut stop => break,
                accepted = listener.accept() => {
                    let Ok((stream, _)) = accepted else { continue };
                    let _ = stream.set_nodelay(true);
                    let runtime = runtime.clone();
                    tokio::spawn(async move {
                        let service = service_fn(move |request| {
                            let runtime = runtime.clone();
                            async move { Ok::<_, Infallible>(answer(runtime, request).await) }
                        });
                        let _ = http1::Builder::new()
                            .serve_connection(TokioIo::new(stream), service)
                            .await;
                    });
                }
            }
        }
    });
}

async fn answer(runtime: Weak<Inner>, request: http::Request<Incoming>) -> Answer {
    let head = request.method() == Method::HEAD;
    let Some(inner) = runtime.upgrade() else {
        return failure(
            Fail::new(503, "unavailable", "the dev runtime is closed"),
            head,
        );
    };
    let (parts, body) = request.into_parts();
    let body = match Limited::new(body, MAX_OBJECT + 1).collect().await {
        Ok(b) => b.to_bytes(),
        Err(_) => {
            return failure(
                Fail::new(
                    413,
                    "too_large",
                    "the dev runtime keeps bodies of at most 512 MiB",
                ),
                head,
            );
        }
    };
    match Runtime(inner).serve(&parts, body).await {
        Ok(a) => a,
        Err(f) => failure(f, head),
    }
}

pub(crate) fn respond(status: u16, headers: Vec<(HeaderName, String)>, body: Bytes) -> Answer {
    let mut response = Response::new(Full::new(body));
    *response.status_mut() = http::StatusCode::from_u16(status).unwrap_or_default();
    for (k, v) in headers {
        if let Ok(v) = HeaderValue::from_str(&v) {
            response.headers_mut().append(k, v);
        }
    }
    response
}

pub(crate) fn json_answer(status: u16, value: &Json) -> Answer {
    respond(
        status,
        vec![(http::header::CONTENT_TYPE, "application/json".into())],
        Bytes::from(value.to_string()),
    )
}

pub(crate) fn empty(status: u16, headers: Vec<(HeaderName, String)>) -> Answer {
    respond(status, headers, Bytes::new())
}

fn failure(f: Fail, head: bool) -> Answer {
    let mut headers: Vec<(HeaderName, String)> = f
        .headers
        .into_iter()
        .map(|(k, v)| (HeaderName::from_static(k), v))
        .collect();
    if f.status == 304 {
        return empty(304, headers);
    }
    headers.push((HeaderName::from_static("x-opngw-error"), f.code.clone()));
    if head {
        return empty(f.status, headers);
    }
    headers.push((http::header::CONTENT_TYPE, "application/json".into()));
    let body = json!({ "error": { "code": f.code, "message": f.message } });
    respond(f.status, headers, Bytes::from(body.to_string()))
}

pub(crate) fn method_not_allowed(allow: &str) -> Fail {
    Fail::new(405, "method_not_allowed", format!("use {allow}")).header("allow", allow)
}

pub(crate) fn unknown_call() -> Fail {
    Fail::new(404, "unknown_call", "no such call")
}

fn read_json(body: &[u8]) -> Res<Json> {
    if body.len() > MAX_JSON {
        return Err(Fail::new(413, "too_large", "the body has at most 4 MiB"));
    }
    match serde_json::from_slice::<Json>(body) {
        Ok(v @ Json::Object(_)) => Ok(v),
        _ => Err(invalid("the body is not valid JSON")),
    }
}

/// The query's pairs, decoded (`+` is a space).
fn query(parts: &Parts) -> BTreeMap<String, String> {
    parts
        .uri
        .query()
        .unwrap_or_default()
        .split('&')
        .filter(|p| !p.is_empty())
        .filter_map(|p| {
            let (k, v) = p.split_once('=').unwrap_or((p, ""));
            let decode = |s: &str| util::percent_decode(&s.replace('+', " "));
            Some((decode(k)?, decode(v)?))
        })
        .collect()
}

fn param<'a>(q: &'a BTreeMap<String, String>, name: &str) -> &'a str {
    q.get(name).map_or("", String::as_str)
}

fn limit_param(
    q: &BTreeMap<String, String>,
    name: &str,
    default: usize,
    most: usize,
) -> Res<usize> {
    let text = param(q, name);
    if text.is_empty() {
        return Ok(default);
    }
    match text.parse::<usize>() {
        Ok(n) if (1..=most).contains(&n) => Ok(n),
        _ => Err(invalid(format!("{name} must be 1-{most}"))),
    }
}

fn header<'a>(headers: &'a HeaderMap, name: &str) -> &'a str {
    headers
        .get(name)
        .and_then(|v| v.to_str().ok())
        .unwrap_or_default()
}

/// A workflow instance's error as an answer of the RPC.
fn instance_fail(e: Error) -> Fail {
    let status = match e.kind() {
        ErrorKind::InstanceExists | ErrorKind::InstanceFinished | ErrorKind::Busy => 409,
        ErrorKind::Invalid => 400,
        _ => 500,
    };
    Fail::new(status, e.code(), e.message())
}

fn h(name: &'static str) -> HeaderName {
    HeaderName::from_static(name)
}

impl Runtime {
    async fn serve(&self, parts: &Parts, body: Bytes) -> Res<Answer> {
        let Some(rest) = parts.uri.path().strip_prefix("/v1/") else {
            return Err(unknown_call());
        };
        if rest == "bindings" {
            if parts.method != Method::GET {
                return Err(method_not_allowed("GET"));
            }
            return Ok(json_answer(
                200,
                &json!({ "version": 1, "bindings": self.discovery() }),
            ));
        }
        let (area, rest) = rest.split_once('/').unwrap_or((rest, ""));
        if area == "browser" {
            // Browsers run on opngw runners only (ADR-0130).
            return Err(Fail::new(
                501,
                "unsupported_in_dev",
                "browsers run on opngw runners (ADR-0130); use a deployed environment",
            ));
        }
        if area == "realtime" {
            // TURN, the SFU and meetings run on opngw (ADR-0156).
            return Err(Fail::new(
                501,
                "unsupported_in_dev",
                "realtime bindings run on opngw (ADR-0156); use a deployed environment",
            ));
        }
        if area == "stream" || area == "media" {
            // Videos and media jobs live on opngw's control plane (ADR-0131 §7): low fidelity.
            return Err(Fail::new(
                501,
                "unsupported_in_dev",
                format!(
                    "{area} bindings run on opngw's control plane (ADR-0131); use a deployed environment"
                ),
            ));
        }
        let (escaped, tail) = match rest.split_once('/') {
            Some((n, t)) => (n, Some(t)),
            None => (rest, None),
        };
        let name = util::percent_decode(escaped)
            .ok_or_else(|| invalid("the binding name is not valid"))?;
        let kind = match area {
            "sqlite" => "sqlite",
            "buckets" => "bucket",
            "postgres" => "postgres",
            "service" => "service",
            "kv" => "kv",
            "queue" => "queue",
            "workflow" => "workflow",
            "email" => "email",
            "vectorize" => "vectorize",
            "images" => "images",
            "analytics_engine" => "analytics_engine",
            _ => return Err(unknown_call()),
        };
        let b = self.lookup(&name, kind)?;
        let q = query(parts);
        match kind {
            "sqlite" => self.serve_sqlite(parts, b, tail, &body),
            "bucket" => self.serve_bucket(parts, &q, b, tail, &body),
            "postgres" => self.serve_postgres(parts, &q, b, tail),
            "service" => self.serve_service(parts, b, tail, body).await,
            "kv" => self.serve_kv(parts, &q, b, tail, &body),
            "queue" => self.serve_queue(parts, b, tail, &body),
            "email" => self.serve_email(parts, b, tail, &body),
            "vectorize" => self.serve_vectorize(parts, b, tail, &body),
            "images" => self.serve_images(parts, tail, &body),
            "analytics_engine" => self.serve_analytics_engine(parts, b, tail, &body),
            _ => self.serve_workflow(parts, b, tail, &body),
        }
    }

    fn serve_sqlite(
        &self,
        parts: &Parts,
        b: &Bound,
        tail: Option<&str>,
        body: &[u8],
    ) -> Res<Answer> {
        if tail != Some("query") {
            return Err(unknown_call());
        }
        if parts.method != Method::POST {
            return Err(method_not_allowed("POST"));
        }
        if let Some(session) = parts.headers.get("x-opngw-session") {
            if !session.to_str().is_ok_and(crate::sqlite::valid_session) {
                return Err(invalid(
                    "x-opngw-session is first-primary, first-unconstrained or a bookmark",
                ));
            }
        }
        let body = read_json(body)?;
        let single = [body.clone()];
        let wire: &[Json] = match body.get("batch") {
            Some(Json::Array(batch)) => batch,
            Some(Json::Null) | None => &single,
            Some(_) => return Err(invalid("batch is a list of statements")),
        };
        if wire.is_empty() || wire.len() > 100 {
            return Err(invalid("1 to 100 statements"));
        }
        let mut statements = Vec::with_capacity(wire.len());
        for s in wire {
            let sql = s.get("sql").and_then(Json::as_str).unwrap_or_default();
            if sql.trim().is_empty() {
                return Err(invalid("sql is missing"));
            }
            let params = match s.get("params") {
                Some(Json::Array(p)) => p.clone(),
                Some(Json::Null) | None => Vec::new(),
                Some(_) => return Err(invalid("params is a list")),
            };
            statements.push((sql.to_string(), params));
        }
        let Some(db) = &b.sqlite else {
            return Err(Fail::new(502, "unavailable", "the binding has no database"));
        };
        let (results, bookmark) = db.query(&statements)?;
        Ok(json_answer(
            200,
            &json!({ "results": results, "bookmark": bookmark }),
        ))
    }

    fn serve_bucket(
        &self,
        parts: &Parts,
        q: &BTreeMap<String, String>,
        b: &Bound,
        tail: Option<&str>,
        body: &Bytes,
    ) -> Res<Answer> {
        let state = &self.0.state;
        let Some(tail) = tail else {
            return Err(unknown_call());
        };
        if tail == "objects" || tail == "versions" {
            if parts.method != Method::GET {
                return Err(method_not_allowed("GET"));
            }
            let limit = limit_param(q, "limit", 1000, 1000)?;
            let listing = if tail == "objects" {
                state.bucket_list(
                    &b.name,
                    param(q, "prefix"),
                    param(q, "delimiter"),
                    param(q, "cursor"),
                    limit,
                )?
            } else {
                state.bucket_versions(&b.name, param(q, "prefix"), param(q, "cursor"), limit)?
            };
            return Ok(json_answer(200, &listing));
        }
        let Some(raw) = tail.strip_prefix("objects/") else {
            return Err(unknown_call());
        };
        let key = util::percent_decode(raw)
            .ok_or_else(|| invalid("the key is not valid percent-encoding"))?;
        if key.is_empty() || key.len() > 1024 {
            return Err(invalid("a key has 1 to 1024 bytes"));
        }
        let version = match q.get("version_id") {
            None => None,
            Some(v) if !v.is_empty() && v.len() <= 1024 => Some(v.as_str()),
            Some(_) => return Err(invalid("version_id is 1 to 1024 bytes")),
        };
        let versioned = b.config.versioning;
        let headers = &parts.headers;
        match parts.method {
            Method::GET | Method::HEAD => {
                let range = Some(header(headers, "range")).filter(|r| !r.is_empty());
                let got = state.bucket_get(
                    &b.name,
                    &key,
                    version,
                    range,
                    &Conditions::of(headers),
                    versioned,
                )?;
                let o = &got.object;
                let content = match got.range {
                    Some((start, end)) => &o.body[start as usize..=end as usize],
                    None => &o.body[..],
                };
                let mut out = vec![
                    (h("etag"), format!("\"{}\"", o.etag)),
                    (h("last-modified"), http_date(o.uploaded)),
                    (h("content-length"), content.len().to_string()),
                    (h("accept-ranges"), "bytes".to_string()),
                ];
                for name in HTTP_METADATA_HEADERS {
                    if let Some(v) = o.http.get(name).filter(|v| !v.is_empty()) {
                        out.push((h(name), v.clone()));
                    }
                }
                for (k, v) in &o.custom {
                    if let Ok(name) = HeaderName::from_bytes(format!("x-opngw-meta-{k}").as_bytes())
                    {
                        out.push((name, v.clone()));
                    }
                }
                if got.versioned {
                    out.push((h("x-opngw-version-id"), o.version_id().to_string()));
                }
                let mut status = 200;
                if let Some((start, end)) = got.range {
                    status = 206;
                    out.push((
                        h("content-range"),
                        format!("bytes {start}-{end}/{}", o.size),
                    ));
                }
                let data = if parts.method == Method::GET {
                    Bytes::copy_from_slice(content)
                } else {
                    Bytes::new()
                };
                Ok(respond(status, out, data))
            }
            Method::PUT => {
                let mut http_meta = BTreeMap::new();
                for name in HTTP_METADATA_HEADERS {
                    let v = header(headers, name);
                    if !v.is_empty() {
                        http_meta.insert(name.to_string(), v.to_string());
                    }
                }
                let mut custom = BTreeMap::new();
                let mut size = 0;
                for name in headers.keys() {
                    let Some(meta) = name.as_str().strip_prefix("x-opngw-meta-") else {
                        continue;
                    };
                    let mut values = Vec::new();
                    for v in headers.get_all(name) {
                        let bytes = v.as_bytes();
                        if bytes.iter().any(|&c| c > 0x7e || (c < 0x20 && c != b'\t')) {
                            return Err(invalid("metadata values are ASCII"));
                        }
                        values.push(String::from_utf8_lossy(bytes).into_owned());
                    }
                    let v = values.join(", ");
                    size += meta.len() + v.len();
                    custom.insert(meta.to_string(), v);
                }
                if size > 2048 {
                    return Err(Fail::new(
                        413,
                        "too_large",
                        "custom metadata has at most 2 KiB",
                    ));
                }
                if body.len() > MAX_OBJECT {
                    return Err(Fail::new(
                        413,
                        "too_large",
                        "the dev runtime keeps objects of at most 512 MiB",
                    ));
                }
                let stored = state.bucket_put(
                    &b.name,
                    &key,
                    body,
                    &http_meta,
                    &custom,
                    &Conditions::of(headers),
                    versioned,
                )?;
                let mut out = vec![(http::header::CONTENT_TYPE, "application/json".to_string())];
                if let Some(v) = stored["version_id"].as_str() {
                    out.push((h("x-opngw-version-id"), v.to_string()));
                }
                Ok(respond(200, out, Bytes::from(stored.to_string())))
            }
            Method::DELETE => {
                let (id, marker) = state.bucket_delete(&b.name, &key, version, versioned)?;
                let mut out = Vec::new();
                if let Some(id) = id {
                    out.push((h("x-opngw-version-id"), id));
                }
                if marker {
                    out.push((h("x-opngw-delete-marker"), "true".to_string()));
                }
                Ok(empty(204, out))
            }
            _ => Err(method_not_allowed("GET, HEAD, PUT, DELETE")),
        }
    }

    fn serve_postgres(
        &self,
        parts: &Parts,
        q: &BTreeMap<String, String>,
        b: &Bound,
        tail: Option<&str>,
    ) -> Res<Answer> {
        if tail.is_some() {
            return Err(unknown_call());
        }
        if parts.method != Method::GET {
            return Err(method_not_allowed("GET"));
        }
        let mut text = b.config.connection_string.clone().unwrap_or_default();
        match param(q, "role") {
            "" | "app" => {}
            "owner" => {
                if let Some(owner) = b
                    .config
                    .owner_connection_string
                    .as_ref()
                    .filter(|o| !o.is_empty())
                {
                    text = owner.clone();
                }
            }
            _ => return Err(invalid("role is app or owner")),
        }
        if text.is_empty() {
            return Err(Fail::new(
                502,
                "unavailable",
                "the binding has no connection string",
            ));
        }
        let info = crate::postgres::parse_connection_string(&text)
            .map_err(|_| Fail::new(502, "unavailable", "the connection string is not a URL"))?;
        Ok(json_answer(
            200,
            &json!({
                "connection_string": text, "host": info.host, "port": info.port,
                "database": info.database, "user": info.user, "password": info.password,
            }),
        ))
    }

    async fn serve_service(
        &self,
        parts: &Parts,
        b: &Bound,
        tail: Option<&str>,
        body: Bytes,
    ) -> Res<Answer> {
        let mut target = format!("/{}", tail.unwrap_or_default());
        if let Some(q) = parts.uri.query() {
            target = format!("{target}?{q}");
        }
        let mut headers = parts.headers.clone();
        headers.remove(http::header::HOST);
        headers.insert("x-opngw-caller", HeaderValue::from_static("dev/local"));
        if let Some(handler) = &b.config.handler {
            let mut request = http::Request::new(body);
            *request.method_mut() = parts.method.clone();
            *request.uri_mut() = target
                .parse()
                .map_err(|_| invalid("the path is not valid"))?;
            *request.headers_mut() = headers;
            let (out, data) = handler(request).await.into_parts();
            let mut response = Response::new(Full::new(data));
            *response.status_mut() = out.status;
            *response.headers_mut() = out.headers;
            response.headers_mut().remove(http::header::CONTENT_LENGTH);
            return Ok(response);
        }
        let Some(base) = b.config.target.as_deref().filter(|t| !t.is_empty()) else {
            return Err(Fail::new(
                503,
                "unavailable",
                "the service binding has no target",
            ));
        };
        let mut call = Call::new(
            parts.method.clone(),
            format!("{}{target}", base.trim_end_matches('/')),
            None,
        );
        call.headers = headers;
        call.body = body.into();
        let unavailable = |e: Error| Fail::new(503, "unavailable", e.to_string());
        let res = self
            .0
            .service_transport
            .send(call)
            .await
            .map_err(unavailable)?;
        let (out, incoming) = res.into_parts();
        let data = read_body(http::Response::from_parts(out.clone(), incoming), None)
            .await
            .map_err(unavailable)?;
        let mut response = Response::new(Full::new(data));
        *response.status_mut() = out.status;
        *response.headers_mut() = out.headers;
        for hop in [
            http::header::CONTENT_LENGTH,
            http::header::TRANSFER_ENCODING,
            http::header::CONNECTION,
        ] {
            response.headers_mut().remove(hop);
        }
        Ok(response)
    }

    fn serve_kv(
        &self,
        parts: &Parts,
        q: &BTreeMap<String, String>,
        b: &Bound,
        tail: Option<&str>,
        body: &Bytes,
    ) -> Res<Answer> {
        let state = &self.0.state;
        let tail = tail.unwrap_or_default();
        if tail == "keys" {
            if parts.method != Method::GET {
                return Err(method_not_allowed("GET"));
            }
            let limit = limit_param(q, "limit", 1000, 1000)?;
            let listing = state.kv_list(&b.name, param(q, "prefix"), param(q, "cursor"), limit)?;
            return Ok(json_answer(200, &listing));
        }
        let Some(raw) = tail.strip_prefix("values/") else {
            return Err(unknown_call());
        };
        let key = util::percent_decode(raw)
            .filter(|k| !k.is_empty() && k.len() <= 512 && !k.contains('\0'))
            .ok_or_else(|| invalid("a key has 1 to 512 bytes of UTF-8 and no NUL"))?;
        match parts.method {
            Method::GET => {
                let (value, metadata, expiration) = state.kv_get(&b.name, &key)?;
                let mut out = vec![(
                    http::header::CONTENT_TYPE,
                    "application/octet-stream".to_string(),
                )];
                if let Some(m) = metadata {
                    out.push((h("x-opngw-kv-metadata"), util::percent_encode(&m, &[])));
                }
                if let Some(e) = expiration {
                    out.push((h("x-opngw-kv-expiration"), e.to_string()));
                }
                Ok(respond(200, out, Bytes::from(value)))
            }
            Method::PUT => {
                let number = |name: &str, what: &str| -> Res<i64> {
                    let v = param(q, name);
                    if v.is_empty() {
                        return Ok(0);
                    }
                    v.parse().map_err(|_| invalid(format!("{name} is {what}")))
                };
                let expiration = number("expiration", "seconds since the epoch")?;
                let ttl = number("expiration_ttl", "seconds")?;
                let mut metadata = header(&parts.headers, "x-opngw-kv-metadata").to_string();
                if !metadata.is_empty() {
                    metadata = util::percent_decode(&metadata)
                        .ok_or_else(|| invalid("x-opngw-kv-metadata is percent-encoded JSON"))?;
                }
                if body.len() > KV_MAX_VALUE {
                    return Err(Fail::new(413, "too_large", "a value has at most 2 MiB"));
                }
                state.kv_put(&b.name, &key, body, &metadata, expiration, ttl)?;
                Ok(empty(204, Vec::new()))
            }
            Method::DELETE => {
                state.kv_delete(&b.name, &key)?;
                Ok(empty(204, Vec::new()))
            }
            _ => Err(method_not_allowed("GET, PUT, DELETE")),
        }
    }

    fn serve_queue(
        &self,
        parts: &Parts,
        b: &Bound,
        tail: Option<&str>,
        body: &[u8],
    ) -> Res<Answer> {
        if parts.method != Method::POST {
            return Err(method_not_allowed("POST"));
        }
        let state = &self.0.state;
        match tail.unwrap_or_default() {
            "messages" => {
                let body = read_json(body)?;
                let messages = body
                    .get("messages")
                    .and_then(Json::as_array)
                    .cloned()
                    .unwrap_or_default();
                let ids = state.queue_send(&b.name, &messages, &b.settings)?;
                self.wake();
                Ok(json_answer(200, &json!({ "ids": ids })))
            }
            "pull" => {
                let body = read_json(body)?;
                let size = match body.get("batch_size") {
                    None | Some(Json::Null) => 10,
                    Some(n) => match n.as_u64() {
                        Some(n) if (1..=100).contains(&n) => n as usize,
                        _ => return Err(invalid("batch_size is 1 to 100")),
                    },
                };
                let visibility = match body.get("visibility_timeout_ms") {
                    None | Some(Json::Null) => Duration::from_secs(30),
                    Some(n) => match n.as_u64() {
                        Some(n) if (1..=12 * 3600 * 1000).contains(&n) => Duration::from_millis(n),
                        _ => return Err(invalid("visibility_timeout_ms is at most 12 hours")),
                    },
                };
                let messages = state.queue_pull(&b.name, size, visibility, &b.settings)?;
                let wire: Vec<Json> = messages.iter().map(|m| m.to_json(true)).collect();
                Ok(json_answer(200, &json!({ "messages": wire })))
            }
            "ack" => {
                let body = read_json(body)?;
                let acks: Vec<String> = body
                    .get("acks")
                    .and_then(Json::as_array)
                    .into_iter()
                    .flatten()
                    .filter_map(|a| a.as_str().map(str::to_string))
                    .collect();
                let retries: Vec<QueueRetry> = body
                    .get("retries")
                    .and_then(Json::as_array)
                    .into_iter()
                    .flatten()
                    .map(|r| QueueRetry {
                        lease_id: r
                            .get("lease_id")
                            .and_then(Json::as_str)
                            .unwrap_or_default()
                            .to_string(),
                        delay_seconds: r.get("delay_seconds").and_then(Json::as_i64),
                    })
                    .collect();
                let (acked, retried) = state.queue_ack(&b.name, &acks, &retries, &b.settings)?;
                Ok(json_answer(
                    200,
                    &json!({ "acked": acked, "retried": retried }),
                ))
            }
            _ => Err(unknown_call()),
        }
    }

    fn serve_workflow(
        &self,
        parts: &Parts,
        b: &Bound,
        tail: Option<&str>,
        body: &[u8],
    ) -> Res<Answer> {
        let Some(engine) = &b.engine else {
            return Err(unknown_call());
        };
        let segments: Vec<&str> = tail.unwrap_or_default().split('/').collect();
        if segments[0] != "instances" {
            return Err(unknown_call());
        }
        if segments.len() == 1 {
            if parts.method != Method::POST {
                return Err(method_not_allowed("POST"));
            }
            let body = read_json(body)?;
            let params = body.get("params").cloned().unwrap_or(Json::Null);
            if params.to_string().len() > 1 << 20 {
                return Err(Fail::new(413, "too_large", "params have at most 1 MiB"));
            }
            let id = body.get("id").and_then(Json::as_str);
            let instance = engine.create(id, params).map_err(instance_fail)?;
            self.wake();
            return Ok(json_answer(
                201,
                &json!({ "id": instance.id(), "status": instance.status().wire() }),
            ));
        }
        let id = util::percent_decode(segments[1])
            .ok_or_else(|| invalid("the instance id is not valid"))?;
        let Some(instance) = engine.instance(&id) else {
            return Err(Fail::new(
                404,
                "instance_not_found",
                format!("no instance {id}"),
            ));
        };
        if segments.len() == 2 {
            if parts.method != Method::GET {
                return Err(method_not_allowed("GET"));
            }
            let status = instance.status();
            let mut out = json!({ "id": id, "status": status.wire() });
            match status {
                WorkflowStatus::Complete => {
                    out["output"] = instance.output().unwrap_or(Json::Null);
                }
                WorkflowStatus::Errored => {
                    out["error"] = json!({
                        "name": "Error",
                        "message": instance.error().unwrap_or_default(),
                    });
                }
                _ => {}
            }
            return Ok(json_answer(200, &out));
        }
        if segments.len() != 3 {
            return Err(unknown_call());
        }
        if parts.method != Method::POST {
            return Err(method_not_allowed("POST"));
        }
        let done = match segments[2] {
            "events" => {
                let body = read_json(body)?;
                let kind = body.get("type").and_then(Json::as_str).unwrap_or_default();
                if kind.is_empty() || kind.chars().count() > 256 {
                    return Err(invalid("type has 1 to 256 characters"));
                }
                let payload = body.get("payload").cloned().unwrap_or(Json::Null);
                instance.send_event(kind, payload).map_err(instance_fail)?;
                self.wake();
                return Ok(empty(204, Vec::new()));
            }
            "pause" => instance.pause(),
            "resume" => instance.resume(),
            "terminate" => instance.terminate(),
            "restart" => instance.restart(),
            _ => return Err(unknown_call()),
        };
        done.map_err(instance_fail)?;
        self.wake();
        Ok(json_answer(
            200,
            &json!({ "id": id, "status": instance.status().wire() }),
        ))
    }
}
