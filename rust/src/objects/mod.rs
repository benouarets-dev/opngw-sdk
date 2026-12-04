//! Durable Object classes in Rust, run in a class host (opngw ADR-0121; feature `objects`).
//!
//! The class host is the component's program, run once more by the runner with
//! `OPNGW_OBJECT_HOST=1`; it serves the object protocol (ADR-0121 §4) where the application
//! answers invocations:
//!
//! ```no_run
//! use opngw::objects::{DurableObject, Response, State};
//! use serde_json::{Value, json};
//!
//! struct Counter {
//!     ctx: State,
//! }
//!
//! impl DurableObject for Counter {
//!     fn new(ctx: State, _env: opngw::Env) -> Self {
//!         Self { ctx }
//!     }
//!
//!     async fn rpc(&self, method: &str, args: Vec<Value>) -> Result<Value, opngw::BoxError> {
//!         match method {
//!             "increment" => {
//!                 let by = args.first().and_then(Value::as_i64).unwrap_or(1);
//!                 let n = self.ctx.storage().get::<i64>("count")?.unwrap_or(0) + by;
//!                 self.ctx.storage().put("count", &n)?;
//!                 Ok(json!(n))
//!             }
//!             _ => Err(opngw::Error::object("TypeError", format!("no method {method}")).into()),
//!         }
//!     }
//! }
//!
//! let invocations = opngw::Invocations::new().object::<Counter>("Counter");
//! ```
//!
//! Storage is synchronous: one SQLite file per object in workerd's layout (rusqlite with SQLite
//! bundled) under `OPNGW_OBJECTS_DIR` or `/var/lib/opngw-objects`. WebSockets use hibernation
//! only: [`State::accept_web_socket`] in `fetch`; the sockets live in the bindings proxy and their
//! calls go to it.

mod storage;

use std::collections::{HashMap, HashSet};
use std::future::Future;
use std::path::PathBuf;
use std::pin::Pin;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex, MutexGuard, Weak};
use std::time::{Duration, SystemTime};

use bytes::Bytes;
use http::{HeaderMap, HeaderName, HeaderValue, Method};
use serde::Serialize;
use serde::de::DeserializeOwned;
use serde_json::{Value, json};

pub use self::storage::{Cursor, ListOptions, Sql, Storage, check_statement};
use crate::durable_object::{
    DurableObjectId, DurableObjectNamespace, decode_value, encode_value, with_object_chain,
};
use crate::env::Env;
use crate::error::{BoxError, Error, ErrorKind, Result};
use crate::invocations::InvocationResponse;
use crate::rpc::{Call, read_body, send_ok};
use crate::util;

/// Where the runner mounts the environment's objects directory.
pub const DEFAULT_OBJECTS_DIR: &str = "/var/lib/opngw-objects";
/// The root of the object protocol.
pub const OBJECTS_PATH: &str = "/.opngw/v1/objects";

static EVICT_AFTER_MS: AtomicU64 = AtomicU64::new(10_000);
static BLOCK_TIMEOUT_MS: AtomicU64 = AtomicU64::new(30_000);

/// Changes how long an idle object stays in memory (10 s, as workerd) — for tests.
#[doc(hidden)]
pub fn set_evict_after(after: Duration) {
    EVICT_AFTER_MS.store(after.as_millis() as u64, Ordering::SeqCst);
}

/// Whether this process is a class host (`OPNGW_OBJECT_HOST=1`).
pub fn is_object_host() -> bool {
    std::env::var("OPNGW_OBJECT_HOST").is_ok_and(|v| v == "1")
}

/// The request of a fetch event: the caller's method, URI, headers and body.
pub type Request = http::Request<Bytes>;

/// The answer of a fetch event; after an accepted WebSocket it is ignored.
#[derive(Debug, Clone)]
pub struct Response {
    /// The status.
    pub status: u16,
    /// The headers.
    pub headers: HeaderMap,
    /// The body.
    pub body: Bytes,
}

impl Response {
    /// `200` with a body.
    pub fn new(status: u16, body: impl Into<Bytes>) -> Self {
        Self {
            status,
            headers: HeaderMap::new(),
            body: body.into(),
        }
    }

    /// `200` without a body.
    pub fn empty() -> Self {
        Self::new(200, Bytes::new())
    }

    /// `200` with text.
    pub fn text(text: impl Into<String>) -> Self {
        let mut r = Self::new(200, text.into());
        r.headers.insert(
            http::header::CONTENT_TYPE,
            HeaderValue::from_static("text/plain; charset=utf-8"),
        );
        r
    }

    /// `200` with JSON.
    pub fn json<T: Serialize + ?Sized>(value: &T) -> Self {
        let mut r = Self::new(200, serde_json::to_vec(value).unwrap_or_default());
        r.headers.insert(
            http::header::CONTENT_TYPE,
            HeaderValue::from_static("application/json"),
        );
        r
    }

    /// The same answer with another status.
    pub fn with_status(mut self, status: u16) -> Self {
        self.status = status;
        self
    }
}

/// The alarm handler's argument.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct AlarmInfo {
    /// How often this alarm was retried before.
    pub retry_count: u32,
    /// Whether this is a retry after `alarm()` failed.
    pub is_retry: bool,
}

/// A WebSocket message: text or binary.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Message {
    /// A text message.
    Text(String),
    /// A binary message.
    Binary(Vec<u8>),
}

impl From<&str> for Message {
    fn from(t: &str) -> Self {
        Self::Text(t.to_string())
    }
}

impl From<String> for Message {
    fn from(t: String) -> Self {
        Self::Text(t)
    }
}

impl From<Vec<u8>> for Message {
    fn from(b: Vec<u8>) -> Self {
        Self::Binary(b)
    }
}

/// A Durable Object class. The handlers have defaults: `fetch` and `rpc` fail as workerd does
/// for a missing handler or method, the others do nothing. Methods take `&self`: state that
/// changes lives in [`Storage`] or behind the class's own locks (a re-entrant call may run while
/// another event of the object waits for it, ADR-0121 §3).
pub trait DurableObject: Send + Sync + Sized + 'static {
    /// Builds the instance on the object's first event.
    fn new(ctx: State, env: Env) -> Self;

    /// Answers a fetch event.
    fn fetch(
        &self,
        request: Request,
    ) -> impl Future<Output = std::result::Result<Response, BoxError>> + Send {
        let _ = request;
        async { Err(Error::object("TypeError", "the object has no fetch() handler").into()) }
    }

    /// Answers an RPC call: `args` and the result are plain JSON (see
    /// [`decode_value`]); an error is the exception the
    /// caller gets ([`Error::object`] keeps its name, other errors are `Error`).
    fn rpc(
        &self,
        method: &str,
        args: Vec<Value>,
    ) -> impl Future<Output = std::result::Result<Value, BoxError>> + Send {
        let _ = args;
        let message = format!("The RPC receiver does not implement the method \"{method}\".");
        async move { Err(Error::object("TypeError", message).into()) }
    }

    /// Runs the alarm; an error leaves it in place and the proxy retries it.
    fn alarm(
        &self,
        info: AlarmInfo,
    ) -> impl Future<Output = std::result::Result<(), BoxError>> + Send {
        let _ = info;
        async { Ok(()) }
    }

    /// A message of one of the object's WebSockets.
    fn web_socket_message(
        &self,
        ws: WebSocket,
        message: Message,
    ) -> impl Future<Output = std::result::Result<(), BoxError>> + Send {
        let _ = (ws, message);
        async { Ok(()) }
    }

    /// A client closed one of the object's WebSockets.
    fn web_socket_close(
        &self,
        ws: WebSocket,
        code: u16,
        reason: String,
        was_clean: bool,
    ) -> impl Future<Output = std::result::Result<(), BoxError>> + Send {
        let _ = (ws, code, reason, was_clean);
        async { Ok(()) }
    }

    /// One of the object's WebSockets failed.
    fn web_socket_error(
        &self,
        ws: WebSocket,
        error: String,
    ) -> impl Future<Output = std::result::Result<(), BoxError>> + Send {
        let _ = (ws, error);
        async { Ok(()) }
    }
}

type BoxFuture<T> = Pin<Box<dyn Future<Output = T> + Send + 'static>>;
type Outcome<T> = std::result::Result<T, BoxError>;

/// A class with its handlers boxed, so the host keeps classes of different types.
pub(crate) trait Erased: Send + Sync {
    fn erased_fetch(self: Arc<Self>, request: Request) -> BoxFuture<Outcome<Response>>;
    fn erased_rpc(self: Arc<Self>, method: String, args: Vec<Value>) -> BoxFuture<Outcome<Value>>;
    fn erased_alarm(self: Arc<Self>, info: AlarmInfo) -> BoxFuture<Outcome<()>>;
    fn erased_message(self: Arc<Self>, ws: WebSocket, m: Message) -> BoxFuture<Outcome<()>>;
    fn erased_close(
        self: Arc<Self>,
        ws: WebSocket,
        code: u16,
        reason: String,
        clean: bool,
    ) -> BoxFuture<Outcome<()>>;
    fn erased_error(self: Arc<Self>, ws: WebSocket, error: String) -> BoxFuture<Outcome<()>>;
}

impl<T: DurableObject> Erased for T {
    fn erased_fetch(self: Arc<Self>, request: Request) -> BoxFuture<Outcome<Response>> {
        Box::pin(async move { self.fetch(request).await })
    }
    fn erased_rpc(self: Arc<Self>, method: String, args: Vec<Value>) -> BoxFuture<Outcome<Value>> {
        Box::pin(async move { self.rpc(&method, args).await })
    }
    fn erased_alarm(self: Arc<Self>, info: AlarmInfo) -> BoxFuture<Outcome<()>> {
        Box::pin(async move { self.alarm(info).await })
    }
    fn erased_message(self: Arc<Self>, ws: WebSocket, m: Message) -> BoxFuture<Outcome<()>> {
        Box::pin(async move { self.web_socket_message(ws, m).await })
    }
    fn erased_close(
        self: Arc<Self>,
        ws: WebSocket,
        code: u16,
        reason: String,
        clean: bool,
    ) -> BoxFuture<Outcome<()>> {
        Box::pin(async move { self.web_socket_close(ws, code, reason, clean).await })
    }
    fn erased_error(self: Arc<Self>, ws: WebSocket, error: String) -> BoxFuture<Outcome<()>> {
        Box::pin(async move { self.web_socket_error(ws, error).await })
    }
}

pub(crate) type Constructor = Arc<dyn Fn(State, Env) -> Arc<dyn Erased> + Send + Sync>;

pub(crate) fn constructor<T: DurableObject>() -> Constructor {
    Arc::new(|state, env| Arc::new(T::new(state, env)) as Arc<dyn Erased>)
}

/// (name, message) of an error a handler returned.
fn exception_of(error: &BoxError) -> (String, String) {
    if let Some(e) = error.downcast_ref::<Error>() {
        if let (Some(n), Some(m)) = (e.object_name(), e.object_message()) {
            return (n.to_string(), m.to_string());
        }
        return ("Error".to_string(), e.message().to_string());
    }
    ("Error".to_string(), error.to_string())
}

fn exception_json(name: &str, message: &str) -> Value {
    json!({ "exception": { "name": name, "message": message } })
}

fn lock<T>(m: &Mutex<T>) -> MutexGuard<'_, T> {
    m.lock().unwrap_or_else(std::sync::PoisonError::into_inner)
}

// --- state -------------------------------------------------------------------------------------

#[derive(Default)]
struct Flags {
    active: u32,
    busy: u32,
    dead: bool,
    failed: Option<(String, String)>,
    idle_generation: u64,
}

struct Shared {
    key: String,
    host: Weak<HostInner>,
    flags: Mutex<Flags>,
    /// How many blockConcurrencyWhile calls hold the object.
    gate: tokio::sync::watch::Sender<u32>,
}

impl Shared {
    fn reset(&self) {
        lock(&self.flags).dead = true;
        if let Some(host) = self.host.upgrade() {
            host.drop_key(&self.key, self);
        }
    }
}

struct StateInner {
    id: DurableObjectId,
    storage: Storage,
    binding: Option<DurableObjectNamespace>,
    shared: Arc<Shared>,
}

/// An object's `ctx`: id, storage, block_concurrency_while, wait_until and the WebSocket calls.
/// Cheap to clone.
#[derive(Clone)]
pub struct State {
    inner: Arc<StateInner>,
}

impl std::fmt::Debug for State {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("State").field("id", &self.inner.id).finish()
    }
}

/// The slot of a fetch event's WebSocket, kept in the request's extensions.
#[derive(Clone)]
struct AcceptSlot {
    id: String,
    accepted: Arc<Mutex<Option<WebSocket>>>,
}

impl State {
    /// The object's id; `name()` is set for ids made by name.
    pub fn id(&self) -> &DurableObjectId {
        &self.inner.id
    }

    /// The object's storage.
    pub fn storage(&self) -> &Storage {
        &self.inner.storage
    }

    /// Runs `future` (at once, in a task of its own) and delivers no other event to the object
    /// until it ends, re-entrant calls included. When it fails or runs longer than 30 s the
    /// object is reset and the event fails. Called in [`DurableObject::new`], it holds the
    /// object's first event without being awaited.
    pub fn block_concurrency_while<F, T>(
        &self,
        future: F,
    ) -> impl Future<Output = Result<T>> + Send + use<F, T>
    where
        F: Future<Output = std::result::Result<T, BoxError>> + Send + 'static,
        T: Send + 'static,
    {
        let shared = self.inner.shared.clone();
        shared.gate.send_modify(|n| *n += 1);
        let (tx, rx) = tokio::sync::oneshot::channel();
        tokio::spawn(async move {
            let limit = Duration::from_millis(BLOCK_TIMEOUT_MS.load(Ordering::SeqCst));
            let outcome = match tokio::time::timeout(limit, tokio::spawn(future)).await {
                Ok(Ok(Ok(v))) => Ok(v),
                Ok(Ok(Err(e))) => Err(exception_of(&e)),
                Ok(Err(_)) => Err((
                    "Error".to_string(),
                    "blockConcurrencyWhile() panicked".to_string(),
                )),
                Err(_) => Err((
                    "Error".to_string(),
                    "blockConcurrencyWhile() did not finish within 30 s; the object was reset"
                        .to_string(),
                )),
            };
            if let Err(e) = &outcome {
                lock(&shared.flags).failed = Some(e.clone());
                shared.reset();
            }
            shared.gate.send_modify(|n| *n -= 1);
            let _ = tx.send(outcome.map_err(|(n, m)| Error::object(n, m)));
        });
        async move {
            rx.await.unwrap_or_else(|_| {
                Err(Error::object(
                    "Error",
                    "blockConcurrencyWhile() was dropped",
                ))
            })
        }
    }

    /// Runs `future` in the background; the object is not evicted before it ends.
    pub fn wait_until<F: Future<Output = ()> + Send + 'static>(&self, future: F) {
        let shared = self.inner.shared.clone();
        lock(&shared.flags).busy += 1;
        tokio::spawn(async move {
            future.await;
            lock(&shared.flags).busy -= 1;
            idle(&shared);
        });
    }

    /// Accepts the WebSocket of a fetch event's upgrade request with tags (at most 10 of 256
    /// characters). The event then answers 101; what `fetch` returns afterwards is ignored.
    pub fn accept_web_socket(&self, request: &Request, tags: &[&str]) -> Result<WebSocket> {
        let slot = request.extensions().get::<AcceptSlot>().filter(|_| {
            request
                .headers()
                .get(http::header::UPGRADE)
                .is_some_and(|v| v.as_bytes().eq_ignore_ascii_case(b"websocket"))
        });
        let Some(slot) = slot else {
            return Err(Error::object(
                "TypeError",
                "accept_web_socket needs the fetch event's WebSocket upgrade request",
            ));
        };
        if tags.len() > 10 {
            return Err(Error::object("Error", "a WebSocket has at most 10 tags"));
        }
        if tags.iter().any(|t| t.chars().count() > 256) {
            return Err(Error::object(
                "Error",
                "a WebSocket tag has at most 256 characters",
            ));
        }
        let mut accepted = lock(&slot.accepted);
        if accepted.is_some() {
            return Err(Error::object("Error", "the WebSocket was accepted already"));
        }
        let ws = WebSocket::new(
            self.clone(),
            &slot.id,
            tags.iter().map(|t| t.to_string()).collect(),
            None,
            true,
        );
        *accepted = Some(ws.clone());
        Ok(ws)
    }

    /// The tags of a socket.
    pub fn get_tags(&self, ws: &WebSocket) -> Vec<String> {
        ws.tags().to_vec()
    }

    async fn callback(
        &self,
        method: Method,
        rest: &str,
        body: Option<(Vec<u8>, &'static str)>,
    ) -> Result<Bytes> {
        let Some(ns) = &self.inner.binding else {
            return Err(Error::object(
                "Error",
                "no binding of OPNGW_BINDINGS names this object's namespace; its WebSockets cannot be reached",
            ));
        };
        let b = Some(ns.name());
        let mut call = Call::new(method, format!("{}{rest}", ns.endpoint(&self.inner.id)?), b);
        if let Some((data, content_type)) = body {
            call.headers.insert(
                http::header::CONTENT_TYPE,
                HeaderValue::from_static(content_type),
            );
            call.body = Bytes::from(data).into();
        }
        let response = send_ok(ns.env().transport(), call).await?;
        read_body(response, b).await
    }

    /// The object's open sockets, those with `tag` when given.
    pub async fn get_web_sockets(&self, tag: Option<&str>) -> Result<Vec<WebSocket>> {
        let rest = match tag {
            Some(t) => format!("/websockets?tag={}", util::percent_encode(t, &[])),
            None => "/websockets".to_string(),
        };
        let body = self.callback(Method::GET, &rest, None).await?;
        let listed: Value = serde_json::from_slice(&body).unwrap_or_default();
        Ok(listed
            .get("websockets")
            .and_then(Value::as_array)
            .map(|list| {
                list.iter()
                    .map(|w| {
                        WebSocket::new(
                            self.clone(),
                            w.get("id").and_then(Value::as_str).unwrap_or_default(),
                            w.get("tags")
                                .and_then(Value::as_array)
                                .map(|t| {
                                    t.iter()
                                        .filter_map(|x| x.as_str().map(str::to_string))
                                        .collect()
                                })
                                .unwrap_or_default(),
                            w.get("attachment").filter(|a| !a.is_null()).cloned(),
                            false,
                        )
                    })
                    .collect()
            })
            .unwrap_or_default())
    }

    /// Sets the automatic answer `(request, response)` the proxy gives without waking the
    /// object, or removes it with `None`.
    pub async fn set_web_socket_auto_response(&self, pair: Option<(&str, &str)>) -> Result<()> {
        match pair {
            None => self
                .callback(Method::DELETE, "/auto-response", None)
                .await
                .map(drop),
            Some((request, response)) => {
                let body = serde_json::to_vec(&json!({ "request": request, "response": response }))
                    .unwrap_or_default();
                self.callback(
                    Method::PUT,
                    "/auto-response",
                    Some((body, "application/json")),
                )
                .await
                .map(drop)
            }
        }
    }

    /// When the proxy last answered `ws` automatically, or `None`.
    pub async fn get_web_socket_auto_response_timestamp(
        &self,
        ws: &WebSocket,
    ) -> Result<Option<SystemTime>> {
        let rest = format!(
            "/websockets/{}/auto-response-timestamp",
            util::percent_encode(ws.id(), &[])
        );
        let body = self.callback(Method::GET, &rest, None).await?;
        let answer: Value = serde_json::from_slice(&body).unwrap_or_default();
        Ok(answer
            .get("time")
            .and_then(Value::as_i64)
            .map(util::from_unix_millis))
    }
}

// --- WebSockets --------------------------------------------------------------------------------

struct SocketInner {
    state: State,
    id: String,
    tags: Vec<String>,
    attachment: Mutex<Option<Value>>,
    pending: Mutex<bool>,
}

/// A hibernatable WebSocket the object accepted (ADR-0121 §7). The socket lives in the bindings
/// proxy; [`send`](WebSocket::send), [`close`](WebSocket::close) and
/// [`serialize_attachment`](WebSocket::serialize_attachment) call it. Cheap to clone.
#[derive(Clone)]
pub struct WebSocket {
    inner: Arc<SocketInner>,
}

impl std::fmt::Debug for WebSocket {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("WebSocket")
            .field("id", &self.inner.id)
            .field("tags", &self.inner.tags)
            .finish()
    }
}

impl WebSocket {
    fn new(
        state: State,
        id: &str,
        tags: Vec<String>,
        attachment: Option<Value>,
        pending: bool,
    ) -> Self {
        Self {
            inner: Arc::new(SocketInner {
                state,
                id: id.to_string(),
                tags,
                attachment: Mutex::new(attachment),
                pending: Mutex::new(pending),
            }),
        }
    }

    /// The socket's id, assigned by the proxy.
    pub fn id(&self) -> &str {
        &self.inner.id
    }

    /// The tags the socket was accepted with.
    pub fn tags(&self) -> &[String] {
        &self.inner.tags
    }

    fn rest(&self, what: &str) -> String {
        format!(
            "/websockets/{}/{what}",
            util::percent_encode(&self.inner.id, &[])
        )
    }

    /// Sends a text or binary message.
    pub async fn send(&self, message: impl Into<Message>) -> Result<()> {
        let body = match message.into() {
            Message::Text(t) => (t.into_bytes(), "text/plain; charset=utf-8"),
            Message::Binary(b) => (b, "application/octet-stream"),
        };
        self.inner
            .state
            .callback(Method::POST, &self.rest("send"), Some(body))
            .await
            .map(drop)
    }

    /// Closes the socket with a code and reason.
    pub async fn close(&self, code: u16, reason: &str) -> Result<()> {
        let body =
            serde_json::to_vec(&json!({ "code": code, "reason": reason })).unwrap_or_default();
        self.inner
            .state
            .callback(
                Method::POST,
                &self.rest("close"),
                Some((body, "application/json")),
            )
            .await
            .map(drop)
    }

    /// Keeps a value (at most 2 KiB of ADR-0121 §4's JSON) with the socket, across evictions.
    pub async fn serialize_attachment<V: Serialize + ?Sized>(&self, value: &V) -> Result<()> {
        let value = serde_json::to_value(value)
            .map_err(|e| Error::new(ErrorKind::Unsupported, "unsupported_value", e.to_string()))?;
        let wire = encode_value(&value);
        let data = serde_json::to_vec(&wire).unwrap_or_default();
        if data.len() > 2048 {
            return Err(Error::object(
                "Error",
                "a WebSocket attachment has at most 2 KiB",
            ));
        }
        *lock(&self.inner.attachment) = Some(wire);
        if *lock(&self.inner.pending) {
            return Ok(());
        }
        self.inner
            .state
            .callback(
                Method::PUT,
                &self.rest("attachment"),
                Some((data, "application/json")),
            )
            .await
            .map(drop)
    }

    /// The socket's attachment deserialized into `T`, or `None`.
    pub fn deserialize_attachment<T: DeserializeOwned>(&self) -> Result<Option<T>> {
        let wire = lock(&self.inner.attachment).clone();
        wire.map(|w| {
            let plain = decode_value(w)?;
            serde_json::from_value(plain).map_err(|e| {
                Error::invalid(None, format!("the attachment does not deserialize: {e}"))
            })
        })
        .transpose()
    }
}

// --- the host ----------------------------------------------------------------------------------

struct Live {
    shared: Arc<Shared>,
    state: State,
    object: Arc<dyn Erased>,
}

pub(crate) struct HostInner {
    classes: HashMap<String, Constructor>,
    env: Env,
    dir: PathBuf,
    live: Mutex<HashMap<String, Arc<Live>>>,
    metas: Mutex<HashMap<String, Arc<Mutex<rusqlite::Connection>>>>,
    seen: Mutex<HashSet<String>>,
}

impl HostInner {
    fn drop_key(&self, key: &str, shared: &Shared) {
        let mut live = lock(&self.live);
        if live
            .get(key)
            .is_some_and(|l| std::ptr::eq(Arc::as_ptr(&l.shared), shared))
        {
            live.remove(key);
        }
    }
}

fn idle(shared: &Arc<Shared>) {
    let generation = {
        let mut flags = lock(&shared.flags);
        if flags.active > 0 || flags.busy > 0 || flags.dead {
            return;
        }
        flags.idle_generation += 1;
        flags.idle_generation
    };
    let shared = shared.clone();
    tokio::spawn(async move {
        tokio::time::sleep(Duration::from_millis(EVICT_AFTER_MS.load(Ordering::SeqCst))).await;
        {
            let mut flags = lock(&shared.flags);
            if flags.active > 0
                || flags.busy > 0
                || flags.dead
                || flags.idle_generation != generation
            {
                return;
            }
            flags.dead = true;
        }
        if let Some(host) = shared.host.upgrade() {
            host.drop_key(&shared.key, &shared);
        }
    });
}

/// The classes a class host serves and their live objects: the object protocol of ADR-0121 §4.
/// [`Invocations`](crate::Invocations) builds one from its [`object`](crate::Invocations::object)
/// registrations. Cheap to clone.
#[derive(Clone)]
pub struct ObjectHost {
    inner: Arc<HostInner>,
}

impl std::fmt::Debug for ObjectHost {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("ObjectHost")
            .field("classes", &self.class_names())
            .finish()
    }
}

struct Event {
    class: String,
    unique_key: String,
    binding: Option<DurableObjectNamespace>,
    id: String,
    name: Option<String>,
}

impl ObjectHost {
    pub(crate) fn new(
        classes: HashMap<String, Constructor>,
        env: Env,
        dir: Option<PathBuf>,
    ) -> Self {
        let dir = dir.unwrap_or_else(|| {
            PathBuf::from(
                std::env::var("OPNGW_OBJECTS_DIR")
                    .unwrap_or_else(|_| DEFAULT_OBJECTS_DIR.to_string()),
            )
        });
        Self {
            inner: Arc::new(HostInner {
                classes,
                env,
                dir,
                live: Mutex::default(),
                metas: Mutex::default(),
                seen: Mutex::default(),
            }),
        }
    }

    /// The registered class names, sorted.
    pub fn class_names(&self) -> Vec<String> {
        let mut names: Vec<String> = self.inner.classes.keys().cloned().collect();
        names.sort();
        names
    }

    /// How many objects are in memory.
    pub fn live_objects(&self) -> usize {
        lock(&self.inner.live).len()
    }

    fn namespaces(&self) -> Vec<DurableObjectNamespace> {
        let env = &self.inner.env;
        env.names()
            .into_iter()
            .filter(|n| env.kind(n).as_deref() == Some("durable_object"))
            .filter_map(|n| env.durable_object(&n).ok())
            .collect()
    }

    fn namespace_of(
        &self,
        class: &str,
        unique_key: Option<&str>,
    ) -> Result<(String, Option<DurableObjectNamespace>)> {
        let component = std::env::var("OPNGW_COMPONENT")
            .ok()
            .filter(|c| !c.is_empty());
        let mut by_class = None;
        for ns in self.namespaces() {
            if unique_key.is_some_and(|k| k == ns.unique_key()) {
                return Ok((ns.unique_key().to_string(), Some(ns)));
            }
            if ns.class_name() == Some(class)
                && ns.runtime() == Some("container")
                && component
                    .as_deref()
                    .is_none_or(|c| ns.component() == Some(c))
            {
                by_class = Some(ns);
            }
        }
        let key = unique_key
            .map(str::to_string)
            .or_else(|| by_class.as_ref().map(|n| n.unique_key().to_string()))
            .unwrap_or_default();
        if key.is_empty() || key == "." || key == ".." || key.contains(['/', '\\', '\0']) {
            return Err(Error::invalid(
                None,
                "the event names no valid namespace (x-opngw-object-namespace)",
            ));
        }
        Ok((key, by_class))
    }

    fn meta(&self, unique_key: &str) -> Result<Arc<Mutex<rusqlite::Connection>>> {
        let mut metas = lock(&self.inner.metas);
        if let Some(db) = metas.get(unique_key) {
            return Ok(db.clone());
        }
        let dir = self.inner.dir.join(unique_key);
        std::fs::create_dir_all(&dir)
            .map_err(|e| Error::new(ErrorKind::Sqlite, "sql", e.to_string()))?;
        let db = storage::open(&dir.join("metadata.sqlite"))?;
        db.execute_batch(
            "CREATE TABLE IF NOT EXISTS _cf_ALARM (actor_id TEXT PRIMARY KEY, scheduled_time INTEGER, actor_name TEXT) WITHOUT ROWID",
        )
        .map_err(storage::sql_error)?;
        let db = Arc::new(Mutex::new(db));
        metas.insert(unique_key.to_string(), db.clone());
        Ok(db)
    }

    /// An object's storage (for tests and tools).
    pub fn open_storage(
        &self,
        unique_key: &str,
        id: &str,
        name: Option<String>,
    ) -> Result<Storage> {
        let meta = self.meta(unique_key)?;
        let db = storage::open(&self.inner.dir.join(unique_key).join(format!("{id}.sqlite")))?;
        Storage::new(db, meta, id, name)
    }

    async fn acquire(&self, ev: &Event) -> std::result::Result<Arc<Live>, (String, String)> {
        let key = format!("{}/{}", ev.unique_key, ev.id);
        loop {
            lock(&self.inner.seen).insert(ev.unique_key.clone());
            let mut built = false;
            let live = {
                let mut map = lock(&self.inner.live);
                match map.get(&key) {
                    Some(l) => l.clone(),
                    None => {
                        let ctor = self.inner.classes.get(&ev.class).cloned().ok_or_else(|| {
                            (
                                "Error".to_string(),
                                "the class is not registered".to_string(),
                            )
                        })?;
                        let storage = self
                            .open_storage(&ev.unique_key, &ev.id, ev.name.clone())
                            .map_err(|e| ("Error".to_string(), e.message().to_string()))?;
                        let shared = Arc::new(Shared {
                            key: key.clone(),
                            host: Arc::downgrade(&self.inner),
                            flags: Mutex::default(),
                            gate: tokio::sync::watch::Sender::new(0),
                        });
                        let state = State {
                            inner: Arc::new(StateInner {
                                id: DurableObjectId::new(ev.id.clone(), ev.name.clone()),
                                storage,
                                binding: ev.binding.clone(),
                                shared: shared.clone(),
                            }),
                        };
                        let env = self.inner.env.clone();
                        let made = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
                            ctor(state.clone(), env)
                        }));
                        let Ok(object) = made else {
                            return Err((
                                "Error".to_string(),
                                "the constructor panicked".to_string(),
                            ));
                        };
                        let live = Arc::new(Live {
                            shared,
                            state,
                            object,
                        });
                        map.insert(key.clone(), live.clone());
                        built = true;
                        live
                    }
                }
            };
            let mut gate = live.shared.gate.subscribe();
            let _ = gate.wait_for(|n| *n == 0).await;
            let mut flags = lock(&live.shared.flags);
            if flags.dead {
                if let Some(failed) = flags.failed.clone().filter(|_| built) {
                    return Err(failed);
                }
                continue;
            }
            flags.active += 1;
            flags.idle_generation += 1;
            drop(flags);
            return Ok(live);
        }
    }

    fn release(live: &Live) {
        lock(&live.shared.flags).active -= 1;
        idle(&live.shared);
    }

    /// Answers a request of the object protocol; its token is checked by the caller.
    pub async fn handle(
        &self,
        method: &Method,
        path: &str,
        headers: &HeaderMap,
        body: Bytes,
    ) -> InvocationResponse {
        let path = path.split('?').next().unwrap_or_default();
        let rest = path.strip_prefix(OBJECTS_PATH).unwrap_or_default();
        let get = method == Method::GET;
        if rest.is_empty() || rest == "/" {
            if !get {
                return InvocationResponse::problem(405, "method_not_allowed", "GET only");
            }
            return InvocationResponse::json(
                200,
                &json!({ "sdk": { "language": "rust", "version": crate::VERSION }, "classes": self.class_names() }),
            );
        }
        if rest == "/alarms" {
            if !get {
                return InvocationResponse::problem(405, "method_not_allowed", "GET only");
            }
            return match self.alarms() {
                Ok(alarms) => InvocationResponse::json(200, &json!({ "alarms": alarms })),
                Err(e) => InvocationResponse::problem(500, "failed", e.message()),
            };
        }
        let parts: Vec<&str> = rest[1..].split('/').collect();
        if !(3..=4).contains(&parts.len()) {
            return InvocationResponse::problem(404, "unknown_call", "not an object protocol path");
        }
        let class = util::percent_decode(parts[0]).unwrap_or_default();
        let (id, kind) = (parts[1], parts[2]);
        let name_of = parts
            .get(3)
            .and_then(|m| util::percent_decode(m))
            .unwrap_or_default();
        if !self.inner.classes.contains_key(&class) {
            return InvocationResponse::problem(
                404,
                "class_not_found",
                &format!(
                    "class {class} is not registered (registered: {})",
                    self.class_names().join(", ")
                ),
            );
        }
        if id.len() != 64
            || !id
                .bytes()
                .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
        {
            return InvocationResponse::problem(
                400,
                "invalid",
                "an object id is 64 lowercase hex digits",
            );
        }
        let post = method == Method::POST;
        let known = match kind {
            "fetch" => name_of.is_empty(),
            "rpc" => !name_of.is_empty() && post,
            "alarm" => name_of.is_empty() && post,
            "websocket" => post && matches!(name_of.as_str(), "message" | "close" | "error"),
            _ => false,
        };
        if !known {
            return InvocationResponse::problem(404, "unknown_call", "not an object protocol path");
        }
        let header = |n: &str| {
            headers
                .get(n)
                .and_then(|v| v.to_str().ok())
                .map(str::to_string)
        };
        let (unique_key, binding) =
            match self.namespace_of(&class, header("x-opngw-object-namespace").as_deref()) {
                Ok(found) => found,
                Err(e) => return InvocationResponse::problem(400, "invalid", e.message()),
            };
        let ev = Event {
            class,
            unique_key,
            binding,
            id: id.to_string(),
            name: header("x-opngw-object-name").and_then(|n| util::percent_decode(&n)),
        };
        let chain = header("x-opngw-object-chain").filter(|c| !c.is_empty());
        let live = match self.acquire(&ev).await {
            Ok(live) => live,
            Err((n, m)) => return InvocationResponse::json(500, &exception_json(&n, &m)),
        };
        let answer = self
            .deliver(&live, kind, &name_of, method, headers, body, chain)
            .await;
        Self::release(&live);
        answer
    }

    #[allow(clippy::too_many_arguments)]
    async fn deliver(
        &self,
        live: &Arc<Live>,
        kind: &str,
        name: &str,
        method: &Method,
        headers: &HeaderMap,
        body: Bytes,
        chain: Option<String>,
    ) -> InvocationResponse {
        let state = live.state.clone();
        let object = live.object.clone();
        let alarm_header = |s: &State| {
            s.storage()
                .alarm_nanos()
                .map_or_else(|| "none".to_string(), |ns| (ns / 1_000_000).to_string())
        };
        let failed = |live: &Live| lock(&live.shared.flags).failed.clone();
        let finish = |mut answer: InvocationResponse, live: &Live| {
            if let Some((n, m)) = failed(live) {
                answer = InvocationResponse::json(500, &exception_json(&n, &m));
            }
            if let Ok(v) = HeaderValue::from_str(&alarm_header(&live.state)) {
                answer.headers.insert("x-opngw-alarm", v);
            }
            answer
        };
        if kind == "fetch" {
            return self.fetch(live, method, headers, body, chain).await;
        }
        let fields: Value = serde_json::from_slice(&body).unwrap_or_else(|_| json!({}));
        let outcome: std::result::Result<InvocationResponse, (String, String)> = match kind {
            "rpc" => {
                let args: Vec<Value> =
                    match fields.get("args").cloned().unwrap_or_else(|| json!([])) {
                        Value::Array(a) => {
                            match a.into_iter().map(decode_value).collect::<Result<Vec<_>>>() {
                                Ok(args) => args,
                                Err(e) => {
                                    return finish(
                                        InvocationResponse::json(
                                            200,
                                            &exception_json("TypeError", e.message()),
                                        ),
                                        live,
                                    );
                                }
                            }
                        }
                        _ => Vec::new(),
                    };
                let method = name.to_string();
                match run(chain, object.erased_rpc(method, args)).await {
                    Ok(result) => Ok(InvocationResponse::json(
                        200,
                        &json!({ "result": encode_value(&result) }),
                    )),
                    Err((n, m)) => Ok(InvocationResponse::json(200, &exception_json(&n, &m))),
                }
            }
            "alarm" => {
                let before = state.storage().alarm_nanos();
                let info = AlarmInfo {
                    retry_count: fields
                        .get("retry_count")
                        .and_then(Value::as_u64)
                        .unwrap_or(0) as u32,
                    is_retry: fields
                        .get("is_retry")
                        .and_then(Value::as_bool)
                        .unwrap_or(false),
                };
                match run(chain, object.erased_alarm(info)).await {
                    Ok(()) => {
                        let after = state.storage().alarm_nanos();
                        if after.is_some() && after == before {
                            let _ = state.storage().delete_alarm();
                        }
                        Ok(InvocationResponse::empty(204))
                    }
                    Err(e) => Err(e),
                }
            }
            _ => {
                let Some(described) = fields.get("websocket").filter(|w| w.get("id").is_some())
                else {
                    return InvocationResponse::problem(
                        400,
                        "invalid",
                        "the body names no websocket",
                    );
                };
                let ws = WebSocket::new(
                    state.clone(),
                    described
                        .get("id")
                        .and_then(Value::as_str)
                        .unwrap_or_default(),
                    described
                        .get("tags")
                        .and_then(Value::as_array)
                        .map(|t| {
                            t.iter()
                                .filter_map(|x| x.as_str().map(str::to_string))
                                .collect()
                        })
                        .unwrap_or_default(),
                    described
                        .get("attachment")
                        .filter(|a| !a.is_null())
                        .cloned(),
                    false,
                );
                let future = match name {
                    "message" => {
                        let message = match fields.get("message") {
                            Some(Value::String(t)) => Message::Text(t.clone()),
                            Some(tagged) => match decode_value(tagged.clone()) {
                                Ok(Value::Array(bytes)) => Message::Binary(
                                    bytes
                                        .iter()
                                        .map(|b| b.as_u64().unwrap_or(0) as u8)
                                        .collect(),
                                ),
                                _ => {
                                    return finish(
                                        InvocationResponse::json(
                                            500,
                                            &exception_json(
                                                "TypeError",
                                                "a WebSocket message is text or bytes",
                                            ),
                                        ),
                                        live,
                                    );
                                }
                            },
                            None => Message::Text(String::new()),
                        };
                        object.erased_message(ws, message)
                    }
                    "close" => object.erased_close(
                        ws,
                        fields.get("code").and_then(Value::as_u64).unwrap_or(1005) as u16,
                        fields
                            .get("reason")
                            .and_then(Value::as_str)
                            .unwrap_or_default()
                            .to_string(),
                        fields
                            .get("was_clean")
                            .and_then(Value::as_bool)
                            .unwrap_or(false),
                    ),
                    _ => object.erased_error(
                        ws,
                        fields
                            .get("error")
                            .and_then(Value::as_str)
                            .unwrap_or_default()
                            .to_string(),
                    ),
                };
                run(chain, future)
                    .await
                    .map(|()| InvocationResponse::empty(204))
            }
        };
        match outcome {
            Ok(answer) => finish(answer, live),
            Err((n, m)) => finish(InvocationResponse::json(500, &exception_json(&n, &m)), live),
        }
    }

    async fn fetch(
        &self,
        live: &Arc<Live>,
        method: &Method,
        headers: &HeaderMap,
        body: Bytes,
        chain: Option<String>,
    ) -> InvocationResponse {
        let state = live.state.clone();
        let url = headers
            .get("x-opngw-object-url")
            .and_then(|v| v.to_str().ok())
            .and_then(|u| u.parse::<http::Uri>().ok())
            .unwrap_or_else(|| http::Uri::from_static("http://object/"));
        let mut request = http::Request::new(body);
        *request.method_mut() = method.clone();
        *request.uri_mut() = url;
        for (k, v) in headers {
            if k == http::header::AUTHORIZATION || k.as_str().starts_with("x-opngw-") {
                continue;
            }
            request.headers_mut().append(k.clone(), v.clone());
        }
        if let Some(a) = headers.get("x-opngw-object-authorization") {
            request
                .headers_mut()
                .insert(http::header::AUTHORIZATION, a.clone());
        }
        let slot = headers
            .get("x-opngw-websocket-id")
            .and_then(|v| v.to_str().ok())
            .map(|id| AcceptSlot {
                id: id.to_string(),
                accepted: Arc::default(),
            });
        if let Some(slot) = &slot {
            request.extensions_mut().insert(slot.clone());
        }
        let outcome = run(chain, live.object.clone().erased_fetch(request)).await;
        let failed = lock(&live.shared.flags).failed.clone();
        let alarm = state
            .storage()
            .alarm_nanos()
            .map_or_else(|| "none".to_string(), |ns| (ns / 1_000_000).to_string());
        let mut answer = match (outcome, failed) {
            (_, Some((n, m))) | (Err((n, m)), None) => {
                InvocationResponse::json(500, &exception_json(&n, &m))
            }
            (Ok(response), None) => {
                let accepted = slot.and_then(|s| lock(&s.accepted).take());
                match accepted {
                    Some(ws) => {
                        *lock(&ws.inner.pending) = false;
                        let accept = json!({ "tags": ws.tags(), "attachment": lock(&ws.inner.attachment).clone() });
                        let mut a = InvocationResponse::empty(200);
                        if let Ok(v) = HeaderValue::from_str(&accept.to_string()) {
                            a.headers.insert("x-opngw-websocket-accept", v);
                        }
                        a
                    }
                    None => InvocationResponse {
                        status: response.status,
                        body: response.body,
                        headers: response.headers,
                    },
                }
            }
        };
        if let Ok(v) = HeaderValue::from_str(&alarm) {
            answer
                .headers
                .insert(HeaderName::from_static("x-opngw-alarm"), v);
        }
        answer
    }

    fn alarms(&self) -> Result<Vec<Value>> {
        let component = std::env::var("OPNGW_COMPONENT")
            .ok()
            .filter(|c| !c.is_empty());
        let mut keys: Vec<String> = lock(&self.inner.seen).iter().cloned().collect();
        for ns in self.namespaces() {
            if ns.runtime() == Some("container")
                && ns
                    .class_name()
                    .is_some_and(|c| self.inner.classes.contains_key(c))
                && component
                    .as_deref()
                    .is_none_or(|c| ns.component() == Some(c))
            {
                keys.push(ns.unique_key().to_string());
            }
        }
        keys.sort();
        keys.dedup();
        let mut out = Vec::new();
        for key in keys {
            if !self.inner.dir.join(&key).join("metadata.sqlite").exists() {
                continue;
            }
            let db = self.meta(&key)?;
            let db = lock(&db);
            let mut statement = db
                .prepare(
                    "SELECT actor_id, scheduled_time, actor_name FROM _cf_ALARM ORDER BY actor_id",
                )
                .map_err(storage::sql_error)?;
            let rows = statement
                .query_map([], |r| {
                    Ok((
                        r.get::<_, String>(0)?,
                        r.get::<_, i64>(1)?,
                        r.get::<_, Option<String>>(2)?,
                    ))
                })
                .map_err(storage::sql_error)?;
            for row in rows {
                let (id, ns, name) = row.map_err(storage::sql_error)?;
                out.push(
                    json!({ "namespace": key, "id": id, "name": name, "time": ns / 1_000_000 }),
                );
            }
        }
        Ok(out)
    }
}

/// Runs a handler in a task of its own with the event's chain: a panic is an exception.
async fn run<T: Send + 'static>(
    chain: Option<String>,
    future: BoxFuture<Outcome<T>>,
) -> std::result::Result<T, (String, String)> {
    match tokio::spawn(with_object_chain(chain, future)).await {
        Ok(Ok(v)) => Ok(v),
        Ok(Err(e)) => Err(exception_of(&e)),
        Err(_) => Err(("Error".to_string(), "the handler panicked".to_string())),
    }
}
