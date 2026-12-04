//! Durable Object namespaces (kind `durable_object`, opngw ADR-0091, ADR-0121 §6).
//!
//! The client is the same for classes in isolates and in class hosts: ids are computed from the
//! namespace's `unique_key` as workerd computes them, and a stub's `fetch` and RPC calls go
//! through the bindings proxy (`/v1/objects/{binding}/{id}/…`), which routes them to the
//! object's host.
//!
//! ```no_run
//! # async fn demo(env: opngw::Env) -> opngw::Result<()> {
//! let counters = env.durable_object("counters")?;
//! let stub = counters.get_by_name("lobby");
//! let n: i64 = stub.call_as("increment", (1,)).await?;   // a thrown exception: ErrorKind::Object
//! let response = stub.fetch(http::Request::get("http://counter/").body(()).unwrap()).await?;
//! # Ok(()) }
//! ```
//!
//! RPC arguments and results travel as the tagged JSON of ADR-0121 §4. In Rust they are
//! `serde_json` values: integers beyond ±(2^53 − 1) become bigints by themselves, and
//! [`bytes_value`], [`date_value`], [`bigint_value`] and [`undefined_value`] build the other tags.
//! Results are decoded to plain JSON ([`decode_value`]): bigints as numbers (or decimal text
//! beyond 64 bits), bytes as arrays of numbers (so `Vec<u8>` deserializes), dates as unix
//! milliseconds, maps as objects (or `[key, value]` pairs), sets as arrays, errors as
//! `{"name", "message"}`, `undefined` as `null`.

use std::fmt;
use std::future::Future;
use std::sync::Arc;
use std::time::SystemTime;

use bytes::Bytes;
use http::{HeaderMap, HeaderValue, Method, Request, Response};
use serde::Serialize;
use serde::de::DeserializeOwned;
use serde_json::{Map, Value, json};

use crate::body::{Body, RequestBody};
use crate::env::{BindingConfig, Env};
use crate::error::{Error, ErrorKind, Result};
use crate::rpc::{Call, ERROR_HEADER, read_body, response_error};
use crate::util;

const TAG: &str = "$opngw";
const MAX_SAFE: i64 = (1 << 53) - 1;
const KNOWN_TAGS: [&str; 8] = [
    "bigint",
    "bytes",
    "date",
    "undefined",
    "map",
    "set",
    "error",
    "object",
];

/// Codes only the proxy answers on an object's fetch; every other answer is the object's.
const FAILURES: [&str; 7] = [
    "binding_not_found",
    "wrong_kind",
    "unknown_call",
    "invalid",
    "unavailable",
    "timeout",
    "overloaded",
];

tokio::task_local! {
    static OBJECT_CHAIN: Option<String>;
}

/// Runs `future` with the object chain of an event (`x-opngw-object-chain`, ADR-0121 §3): class
/// hosts do so for every event, and stubs send the chain on every call made inside, so a call
/// back into an object of the chain is delivered at once instead of waiting.
pub async fn with_object_chain<F: Future>(chain: Option<String>, future: F) -> F::Output {
    OBJECT_CHAIN.scope(chain, future).await
}

/// The object chain of the event the current task runs in, if any.
pub fn object_chain() -> Option<String> {
    OBJECT_CHAIN.try_with(Clone::clone).ok().flatten()
}

// --- values (ADR-0121 §4) ------------------------------------------------------------------------

/// A bytes value (`Uint8Array` in JavaScript, `[]byte` in Go, `bytes` in Python).
pub fn bytes_value(data: &[u8]) -> Value {
    json!({ TAG: "bytes", "v": util::base64_encode(data) })
}

/// A date value (`Date` in JavaScript), at millisecond precision.
pub fn date_value(time: SystemTime) -> Value {
    json!({ TAG: "date", "v": util::unix_millis(time) })
}

/// A bigint value from its decimal text (`bigint` in JavaScript).
pub fn bigint_value(decimal: &str) -> Value {
    json!({ TAG: "bigint", "v": decimal })
}

/// JavaScript's `undefined`.
pub fn undefined_value() -> Value {
    json!({ TAG: "undefined" })
}

/// Turns a JSON value into the tagged JSON of ADR-0121 §4: integers beyond ±(2^53 − 1) become
/// bigints, objects with a `$opngw` key are wrapped unless they are one of the tags (as built by
/// [`bytes_value`] and its siblings), everything else stays.
pub fn encode_value(value: &Value) -> Value {
    match value {
        Value::Number(n) => {
            if let Some(i) = n.as_i64() {
                if !(-MAX_SAFE..=MAX_SAFE).contains(&i) {
                    return bigint_value(&i.to_string());
                }
            } else if let Some(u) = n.as_u64() {
                return bigint_value(&u.to_string());
            }
            value.clone()
        }
        Value::Array(items) => Value::Array(items.iter().map(encode_value).collect()),
        Value::Object(map) => {
            if let Some(tag) = map.get(TAG) {
                if tag.as_str().is_some_and(|t| KNOWN_TAGS.contains(&t)) {
                    return value.clone();
                }
                let inner: Map<String, Value> = map
                    .iter()
                    .map(|(k, v)| (k.clone(), encode_value(v)))
                    .collect();
                return json!({ TAG: "object", "v": inner });
            }
            Value::Object(
                map.iter()
                    .map(|(k, v)| (k.clone(), encode_value(v)))
                    .collect(),
            )
        }
        _ => value.clone(),
    }
}

fn unsupported(message: impl Into<String>) -> Error {
    Error::new(
        ErrorKind::Unsupported,
        "unsupported_value",
        format!("{} (opngw ADR-0121 §4)", message.into()),
    )
}

/// Reads the tagged JSON of ADR-0121 §4 into plain JSON (see the [module](self) for the forms).
pub fn decode_value(wire: Value) -> Result<Value> {
    match wire {
        Value::Array(items) => Ok(Value::Array(
            items.into_iter().map(decode_value).collect::<Result<_>>()?,
        )),
        Value::Object(mut map) => {
            let Some(tag) = map.remove(TAG) else {
                return Ok(Value::Object(
                    map.into_iter()
                        .map(|(k, v)| Ok((k, decode_value(v)?)))
                        .collect::<Result<_>>()?,
                ));
            };
            let v = map.remove("v").unwrap_or(Value::Null);
            match tag.as_str() {
                Some("bigint") => {
                    let text = v
                        .as_str()
                        .ok_or_else(|| unsupported("bigint without text"))?;
                    if let Ok(i) = text.parse::<i64>() {
                        Ok(Value::from(i))
                    } else if let Ok(u) = text.parse::<u64>() {
                        Ok(Value::from(u))
                    } else if text
                        .trim_start_matches('-')
                        .bytes()
                        .all(|b| b.is_ascii_digit())
                    {
                        Ok(Value::String(text.to_string()))
                    } else {
                        Err(unsupported(format!("bigint {text}")))
                    }
                }
                Some("bytes") => {
                    let data = v
                        .as_str()
                        .and_then(util::base64_decode)
                        .ok_or_else(|| unsupported("bytes without base64 text"))?;
                    Ok(Value::Array(data.into_iter().map(Value::from).collect()))
                }
                Some("date") => match v.as_f64() {
                    Some(ms) => Ok(Value::from(ms as i64)),
                    None => Err(unsupported("date without a number")),
                },
                Some("undefined") => Ok(Value::Null),
                Some("map") => {
                    let Value::Array(pairs) = v else {
                        return Err(unsupported("map without entries"));
                    };
                    let mut object = Map::new();
                    let mut list = Vec::new();
                    let mut string_keys = true;
                    for pair in pairs {
                        let Value::Array(mut kv) = pair else {
                            return Err(unsupported("a map entry is not a pair"));
                        };
                        if kv.len() != 2 {
                            return Err(unsupported("a map entry is not a pair"));
                        }
                        let value = decode_value(kv.pop().unwrap_or_default())?;
                        let key = decode_value(kv.pop().unwrap_or_default())?;
                        if let Value::String(k) = &key {
                            object.insert(k.clone(), value.clone());
                        } else {
                            string_keys = false;
                        }
                        list.push(Value::Array(vec![key, value]));
                    }
                    Ok(if string_keys {
                        Value::Object(object)
                    } else {
                        Value::Array(list)
                    })
                }
                Some("set") => decode_value(v),
                Some("error") => Ok(json!({
                    "name": map.remove("name").unwrap_or(Value::from("Error")),
                    "message": map.remove("message").unwrap_or(Value::from("")),
                })),
                Some("object") => match v {
                    Value::Object(_) => {
                        let Value::Object(inner) = v else {
                            unreachable!()
                        };
                        Ok(Value::Object(
                            inner
                                .into_iter()
                                .map(|(k, x)| Ok((k, decode_value(x)?)))
                                .collect::<Result<_>>()?,
                        ))
                    }
                    _ => Err(unsupported("object tag without an object")),
                },
                _ => Err(unsupported(format!("unknown tag {tag}"))),
            }
        }
        other => Ok(other),
    }
}

/// The arguments of an RPC call: a tuple, a `Vec` or a JSON array serializes to the list of
/// arguments, `()` to none, anything else to one argument.
fn arguments<A: Serialize>(args: &A) -> Result<Vec<Value>> {
    let value = serde_json::to_value(args).map_err(|e| unsupported(e.to_string()))?;
    Ok(match value {
        Value::Null => Vec::new(),
        Value::Array(items) => items.iter().map(encode_value).collect(),
        other => vec![encode_value(&other)],
    })
}

// --- the client ----------------------------------------------------------------------------------

/// A Durable Object namespace binding. Cheap to clone. Location hints and jurisdictions do not
/// exist here (an environment's objects live on one runner).
#[derive(Clone)]
pub struct DurableObjectNamespace {
    env: Env,
    name: Arc<str>,
    config: Arc<BindingConfig>,
    key: [u8; 32],
}

impl fmt::Debug for DurableObjectNamespace {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("DurableObjectNamespace")
            .field("name", &self.name)
            .field("class_name", &self.config.class_name)
            .field("component", &self.config.component)
            .field("runtime", &self.config.runtime)
            .finish()
    }
}

/// The id of one object: 64 lowercase hex digits (`Display`), and the name it was made from.
#[derive(Debug, Clone, PartialEq, Eq, Hash)]
pub struct DurableObjectId {
    id: String,
    name: Option<String>,
}

impl DurableObjectId {
    /// An id from its hex form and name, unchecked (class hosts use it for delivered ids).
    pub fn new(hex: impl Into<String>, name: Option<String>) -> Self {
        Self {
            id: hex.into(),
            name,
        }
    }

    /// The name the id was made from ([`DurableObjectNamespace::id_from_name`]), if any.
    pub fn name(&self) -> Option<&str> {
        self.name.as_deref()
    }

    /// Whether both are the same object's id.
    pub fn equals(&self, other: &DurableObjectId) -> bool {
        self.id == other.id
    }
}

impl fmt::Display for DurableObjectId {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(&self.id)
    }
}

/// A handle to one object: its calls go to the single instance of that id.
#[derive(Clone)]
pub struct DurableObjectStub {
    namespace: DurableObjectNamespace,
    id: DurableObjectId,
}

impl fmt::Debug for DurableObjectStub {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("DurableObjectStub")
            .field("namespace", &self.namespace.name)
            .field("id", &self.id)
            .finish()
    }
}

impl DurableObjectNamespace {
    pub(crate) fn new(env: Env, name: &str, config: BindingConfig) -> Result<Self> {
        let Some(unique_key) = config.unique_key.as_deref() else {
            return Err(Error::configuration(
                Some(name),
                "not_configured",
                "OPNGW_BINDINGS has no unique_key for this namespace (the runner's agent is older than 0.1.6)",
            ));
        };
        let key = util::sha256(unique_key.as_bytes());
        Ok(Self {
            env,
            name: name.into(),
            config: Arc::new(config),
            key,
        })
    }

    /// The binding's name.
    pub fn name(&self) -> &str {
        &self.name
    }

    /// The class of the objects.
    pub fn class_name(&self) -> Option<&str> {
        self.config.class_name.as_deref()
    }

    /// The component whose class it is.
    pub fn component(&self) -> Option<&str> {
        self.config.component.as_deref()
    }

    /// Where the class runs: `isolate` (workerd) or `container` (a class host).
    pub fn runtime(&self) -> Option<&str> {
        self.config.runtime.as_deref()
    }

    /// The namespace's storage key.
    pub fn unique_key(&self) -> &str {
        self.config.unique_key.as_deref().unwrap_or_default()
    }

    fn mac(&self, data: &[u8]) -> [u8; 16] {
        let full = util::hmac_sha256(&self.key, data);
        let mut out = [0u8; 16];
        out.copy_from_slice(&full[..16]);
        out
    }

    fn id_of(&self, first: [u8; 16], name: Option<String>) -> DurableObjectId {
        let mut raw = first.to_vec();
        raw.extend_from_slice(&self.mac(&first));
        DurableObjectId {
            id: util::hex(&raw),
            name,
        }
    }

    /// The id of the object of that name, the same workerd computes.
    pub fn id_from_name(&self, name: &str) -> DurableObjectId {
        self.id_of(self.mac(name.as_bytes()), Some(name.to_string()))
    }

    /// The id of a new object: 16 random bytes and their check.
    pub fn new_unique_id(&self) -> DurableObjectId {
        self.id_of(util::random16(), None)
    }

    /// An id from its hex form, checked to belong to this namespace ([`ErrorKind::Invalid`]).
    pub fn id_from_string(&self, id: &str) -> Result<DurableObjectId> {
        let text = id.to_ascii_lowercase();
        let bytes = text.as_bytes();
        if bytes.len() != 64 || !bytes.iter().all(u8::is_ascii_hexdigit) {
            return Err(Error::invalid(
                Some(&self.name),
                "an object id is 64 hex digits",
            ));
        }
        let mut first = [0u8; 16];
        for (i, b) in first.iter_mut().enumerate() {
            *b = u8::from_str_radix(&text[i * 2..i * 2 + 2], 16).unwrap_or_default();
        }
        if self.id_of(first, None).id != text {
            return Err(Error::invalid(
                Some(&self.name),
                "the id does not belong to this namespace",
            ));
        }
        Ok(DurableObjectId {
            id: text,
            name: None,
        })
    }

    /// The stub of the object of that id. It makes no call.
    pub fn get(&self, id: &DurableObjectId) -> DurableObjectStub {
        DurableObjectStub {
            namespace: self.clone(),
            id: id.clone(),
        }
    }

    /// The stub of the object of that name (`get(id_from_name(name))`).
    pub fn get_by_name(&self, name: &str) -> DurableObjectStub {
        self.get(&self.id_from_name(name))
    }

    /// The proxy's URL of an object, `/v1/objects/{binding}/{id}`: the root of its routes.
    pub fn endpoint(&self, id: &DurableObjectId) -> Result<String> {
        Ok(format!(
            "{}/v1/objects/{}/{id}",
            self.env.base_url(Some(&self.name), Some(&self.config))?,
            util::percent_encode(&self.name, &[])
        ))
    }

    /// The headers of a call to an object: its name and the current event's chain.
    pub fn headers(&self, id: &DurableObjectId) -> HeaderMap {
        let mut headers = HeaderMap::new();
        if let Some(name) = &id.name {
            if let Ok(v) = HeaderValue::from_str(&util::percent_encode(name, &[])) {
                headers.insert("x-opngw-object-name", v);
            }
        }
        if let Some(chain) = object_chain() {
            if let Ok(v) = HeaderValue::from_str(&chain) {
                headers.insert("x-opngw-object-chain", v);
            }
        }
        headers
    }

    #[cfg_attr(not(feature = "objects"), allow(dead_code))]
    pub(crate) fn env(&self) -> &Env {
        &self.env
    }
}

impl DurableObjectStub {
    /// The object's id.
    pub fn id(&self) -> &DurableObjectId {
        &self.id
    }

    /// The name of an object reached by name.
    pub fn name(&self) -> Option<&str> {
        self.id.name()
    }

    /// The namespace.
    pub fn namespace(&self) -> &DurableObjectNamespace {
        &self.namespace
    }

    /// Calls the object's method with `args` (a tuple, a `Vec` or a JSON array; `()` for none)
    /// and returns its result as plain JSON ([`decode_value`]). A thrown exception is an error
    /// of [`ErrorKind::Object`] with [`Error::object_name`] and [`Error::object_message`].
    pub async fn call<A: Serialize>(&self, method: &str, args: A) -> Result<Value> {
        let ns = &self.namespace;
        let b = Some(&*ns.name);
        let args = arguments(&args).map_err(|e| e.with_binding(b))?;
        let url = format!(
            "{}/rpc/{}",
            ns.endpoint(&self.id)?,
            util::percent_encode(method, &[])
        );
        let mut call = Call::new(Method::POST, url, b).json(&json!({ "args": args }));
        call.headers.extend(ns.headers(&self.id));
        let info = call.info();
        let response = ns.env.transport().send(call).await?;
        if response.status() != http::StatusCode::OK {
            return Err(response_error(response, &info).await);
        }
        let body = read_body(response, b).await?;
        let mut answer: Value = serde_json::from_slice(&body).map_err(|e| {
            Error::unavailable(b, format!("the answer is not the expected JSON: {e}"))
        })?;
        if let Some(exception) = answer.get("exception").filter(|e| e.is_object()) {
            let name = exception
                .get("name")
                .and_then(Value::as_str)
                .filter(|n| !n.is_empty())
                .unwrap_or("Error");
            let message = exception
                .get("message")
                .and_then(Value::as_str)
                .unwrap_or_default();
            return Err(Error::object(name, message).with_binding(b));
        }
        match answer.get_mut("result") {
            Some(result) => decode_value(result.take()),
            None => Ok(Value::Null),
        }
    }

    /// [`call`](Self::call) with the result deserialized into `T`.
    pub async fn call_as<T: DeserializeOwned, A: Serialize>(
        &self,
        method: &str,
        args: A,
    ) -> Result<T> {
        let value = self.call(method, args).await?;
        serde_json::from_value(value).map_err(|e| {
            Error::invalid(
                Some(&self.namespace.name),
                format!("the result does not deserialize: {e}"),
            )
        })
    }

    /// Sends an HTTP request to the object's `fetch` and returns its answer with a streamed body.
    /// The request's path and query route it; its whole URI reaches the object. The object's
    /// answers come back as they are; failures of the call itself are errors.
    pub async fn fetch<B: Into<RequestBody>>(&self, request: Request<B>) -> Result<Response<Body>> {
        let ns = &self.namespace;
        let b = Some(&*ns.name);
        let (parts, body) = request.into_parts();
        let path_and_query = parts.uri.path_and_query().map_or("/", |p| p.as_str());
        let path_and_query = if path_and_query.starts_with('/') {
            path_and_query.to_string()
        } else {
            format!("/{path_and_query}")
        };
        let original = if parts.uri.scheme().is_some() {
            parts.uri.to_string()
        } else {
            format!("http://{}{path_and_query}", ns.name)
        };
        let url = format!("{}/fetch{path_and_query}", ns.endpoint(&self.id)?);
        let mut call = Call::new(parts.method, url, b);
        call.headers = parts.headers;
        call.headers.remove(http::header::HOST);
        if let Ok(v) = HeaderValue::from_str(&original) {
            call.headers.insert("x-opngw-object-url", v);
        }
        call.headers.extend(ns.headers(&self.id));
        call.body = body.into();
        let info = call.info();
        let response = ns.env.transport().send(call).await?;
        let failure = response
            .headers()
            .get(ERROR_HEADER)
            .and_then(|v| v.to_str().ok())
            .is_some_and(|c| FAILURES.contains(&c));
        if failure {
            return Err(response_error(response, &info).await);
        }
        let (parts, incoming) = response.into_parts();
        Ok(Response::from_parts(parts, Body::new(incoming, b)))
    }
}

// --- passing a client's WebSocket to an object (hyper) -------------------------------------------

/// Passes a client's WebSocket upgrade, received by a hyper server, to an object (ADR-0121 §7):
/// the upgrade request goes through the bindings proxy to the object's `fetch`; when the object
/// accepts, the answer is `101` and both connections are joined (in a task of their own) until
/// either closes; otherwise the object's answer is returned. Only plain `http://` proxies (the
/// environment's network) are supported.
///
/// ```no_run
/// # async fn demo(rooms: opngw::DurableObjectNamespace, request: http::Request<hyper::body::Incoming>) {
/// let response = opngw::durable_object::forward_upgrade(&rooms.get_by_name("lobby"), request).await;
/// # }
/// ```
pub async fn forward_upgrade<B: Send + 'static>(
    stub: &DurableObjectStub,
    mut request: Request<B>,
) -> Result<Response<http_body_util::Full<Bytes>>> {
    use tokio::io::{AsyncReadExt, AsyncWriteExt};

    let ns = &stub.namespace;
    let b = Some(&*ns.name);
    let endpoint = ns.endpoint(&stub.id)?;
    let rest = endpoint
        .strip_prefix("http://")
        .ok_or_else(|| Error::invalid(b, "forward_upgrade reaches http:// proxies only"))?;
    let (authority, base_path) = rest.split_at(rest.find('/').unwrap_or(rest.len()));
    let path_and_query = request
        .uri()
        .path_and_query()
        .map_or("/", |p| p.as_str())
        .to_string();
    let host = request
        .headers()
        .get(http::header::HOST)
        .and_then(|v| v.to_str().ok())
        .unwrap_or(&ns.name)
        .to_string();
    let mut head = format!(
        "{} {base_path}/fetch{path_and_query} HTTP/1.1\r\nhost: {authority}\r\nx-opngw-object-url: http://{host}{path_and_query}\r\n",
        request.method()
    );
    for (k, v) in &ns.headers(&stub.id) {
        head.push_str(&format!("{k}: {}\r\n", v.to_str().unwrap_or_default()));
    }
    for (k, v) in request.headers() {
        if k == http::header::HOST {
            continue;
        }
        head.push_str(&format!("{k}: {}\r\n", v.to_str().unwrap_or_default()));
    }
    head.push_str("\r\n");
    // `http://opngw-bindings` has no port: HTTP's.
    let address = if authority
        .rsplit_once(':')
        .is_some_and(|(_, p)| p.parse::<u16>().is_ok())
    {
        authority.to_owned()
    } else {
        format!("{authority}:80")
    };
    let mut upstream = tokio::net::TcpStream::connect(address)
        .await
        .map_err(|e| Error::unavailable(b, format!("the bindings proxy was not reached: {e}")))?;
    upstream
        .write_all(head.as_bytes())
        .await
        .map_err(|e| Error::unavailable(b, e.to_string()))?;
    // Read the answer's head byte by byte (it is short), so nothing after it is consumed.
    let mut answer = Vec::new();
    while !answer.ends_with(b"\r\n\r\n") {
        let mut byte = [0u8; 1];
        let n = upstream
            .read(&mut byte)
            .await
            .map_err(|e| Error::unavailable(b, e.to_string()))?;
        if n == 0 || answer.len() > 64 << 10 {
            return Err(Error::unavailable(b, "the proxy's answer broke off"));
        }
        answer.push(byte[0]);
    }
    let text = String::from_utf8_lossy(&answer).to_string();
    let mut lines = text.split("\r\n");
    let status: u16 = lines
        .next()
        .and_then(|l| l.split(' ').nth(1))
        .and_then(|s| s.parse().ok())
        .unwrap_or(502);
    let mut response = Response::builder().status(status);
    let mut length = 0usize;
    for line in lines.filter(|l| !l.is_empty()) {
        if let Some((k, v)) = line.split_once(':') {
            let (k, v) = (k.trim(), v.trim());
            if k.eq_ignore_ascii_case("content-length") {
                length = v.parse().unwrap_or(0);
            }
            response = response.header(k, v);
        }
    }
    if status == 101 {
        let on_upgrade = hyper::upgrade::on(&mut request);
        tokio::spawn(async move {
            if let Ok(upgraded) = on_upgrade.await {
                let mut client = hyper_util::rt::TokioIo::new(upgraded);
                let _ = tokio::io::copy_bidirectional(&mut client, &mut upstream).await;
            }
        });
        return response
            .body(http_body_util::Full::new(Bytes::new()))
            .map_err(|e| Error::invalid(b, e.to_string()));
    }
    let mut body = vec![0u8; length.min(16 << 20)];
    upstream
        .read_exact(&mut body)
        .await
        .map_err(|e| Error::unavailable(b, e.to_string()))?;
    response
        .body(http_body_util::Full::new(Bytes::from(body)))
        .map_err(|e| Error::invalid(b, e.to_string()))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn values_round_trip() {
        let cases = [
            (json!(42), json!(42), json!(42)),
            (
                json!(1u64 << 60),
                json!({"$opngw": "bigint", "v": (1u64 << 60).to_string()}),
                json!(1u64 << 60),
            ),
            (
                bytes_value(&[1, 2, 255]),
                json!({"$opngw": "bytes", "v": "AQL/"}),
                json!([1, 2, 255]),
            ),
            (
                date_value(util::from_unix_millis(1_800_000_000_123)),
                json!({"$opngw": "date", "v": 1_800_000_000_123i64}),
                json!(1_800_000_000_123i64),
            ),
            (
                undefined_value(),
                json!({"$opngw": "undefined"}),
                Value::Null,
            ),
            (
                bigint_value("123456789012345678901234567890"),
                json!({"$opngw": "bigint", "v": "123456789012345678901234567890"}),
                json!("123456789012345678901234567890"),
            ),
            (
                json!({"$opngw": "x", "a": [1]}),
                json!({"$opngw": "object", "v": {"$opngw": "x", "a": [1]}}),
                json!({"$opngw": "x", "a": [1]}),
            ),
        ];
        for (value, wire, plain) in cases {
            assert_eq!(encode_value(&value), wire);
            assert_eq!(decode_value(wire).unwrap(), plain);
        }
        assert_eq!(
            decode_value(json!({"$opngw": "map", "v": [[1, "a"]]})).unwrap(),
            json!([[1, "a"]])
        );
        assert_eq!(
            decode_value(json!({"$opngw": "map", "v": [["k", {"$opngw": "set", "v": [1]}]]}))
                .unwrap(),
            json!({"k": [1]})
        );
        assert_eq!(
            decode_value(json!({"$opngw": "error", "name": "RangeError", "message": "no"}))
                .unwrap(),
            json!({"name": "RangeError", "message": "no"})
        );
        assert_eq!(
            decode_value(json!({"$opngw": "nope"})).unwrap_err().kind(),
            ErrorKind::Unsupported
        );
        assert_eq!(arguments(&()).unwrap(), Vec::<Value>::new());
        assert_eq!(arguments(&(1, "a")).unwrap(), vec![json!(1), json!("a")]);
        assert_eq!(arguments(&"x").unwrap(), vec![json!("x")]);
    }

    #[test]
    fn sha256_matches_known_digests() {
        assert_eq!(
            util::hex(&util::sha256(b"abc")),
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        );
        assert_eq!(
            util::hex(&util::hmac_sha256(
                b"key",
                b"The quick brown fox jumps over the lazy dog"
            )),
            "f7bc83f430538424b13298e6aa6fb143ef4d59a14946175997479dbc2d1a3cd8"
        );
    }
}
