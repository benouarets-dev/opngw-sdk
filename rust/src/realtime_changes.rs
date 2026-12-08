//! Realtime database changes (opngw ADR-0170): a client of the control plane's realtime
//! listener. It speaks Phoenix channels as `@supabase/realtime-js` does (`vsn` 1.0.0 JSON objects
//! or 2.0.0 JSON arrays), subscribes to `postgres_changes` of tables, receives each change as
//! ADR-0128's [`DatabaseChange`] after the server checked it against the subscriber's row-level
//! security, and resumes from the last cursor after a reconnect.
//!
//! ```no_run
//! # async fn demo(env: opngw::Env) -> opngw::Result<()> {
//! use opngw::realtime_changes::{
//!     PostgresChangesFilter, RealtimeChannelOptions, RealtimeClient, RealtimeClientOptions,
//! };
//!
//! // The backend mints a changes token for its user (or the subscriber has a directory token).
//! let tok = env.realtime("rtc")?.create_changes_token(&serde_json::json!({ "sub": "u1" }), None).await?;
//!
//! let client = RealtimeClient::new(
//!     "wss://api.example.com/realtime/v1",
//!     &tok.public_key,
//!     RealtimeClientOptions::new().access_token(&tok.token),
//! );
//! let todos = client.channel("todos", RealtimeChannelOptions::database("app"));
//! todos
//!     .on_postgres_changes(PostgresChangesFilter::table("todos"), |change| {
//!         println!("{:?} {:?}", change.change_type, change.record);
//!     })
//!     .on_system(|notice| {
//!         if notice.code == "refetch" { /* reload the data */ }
//!     })
//!     .subscribe(|status, error| println!("{status} {:?}", error.map(|e| e.kind())));
//! # Ok(())
//! # }
//! ```
//!
//! The client runs on tokio: create it inside a runtime. Callbacks run one at a time, in order,
//! on whichever task or thread moved the client along (never concurrently), so they may call the
//! client's and channels' methods; those calls take effect after the callback returns. The
//! server's frames and this client's behaviour are pinned by the shared vectors in
//! `testdata/realtime-changes/` (see its README), which every SDK runs.

use std::collections::VecDeque;
use std::fmt;
use std::future::Future;
use std::pin::Pin;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, MutexGuard};
use std::time::{Duration, SystemTime};

use serde_json::{Map, Value as Json, json};
use tokio::runtime::Handle;
use tokio::task::AbortHandle;

use crate::database_change::{DatabaseChange, DatabaseChangeType, DatabaseEngine};
use crate::error::BoxError;
use crate::util;

/// The Phoenix serializer of a [`RealtimeClient`].
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub enum RealtimeVsn {
    /// `1.0.0`: JSON objects `{join_ref, ref, topic, event, payload}`.
    V1,
    /// `2.0.0` (the default): JSON arrays `[join_ref, ref, topic, event, payload]`.
    #[default]
    V2,
}

impl RealtimeVsn {
    /// `1.0.0` or `2.0.0`.
    pub fn as_str(self) -> &'static str {
        match self {
            Self::V1 => "1.0.0",
            Self::V2 => "2.0.0",
        }
    }
}

/// How a WebSocket closed: its close code (1006 when the connection broke) and reason.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct RealtimeClose {
    /// The close code.
    pub code: u16,
    /// The close reason (may be empty).
    pub reason: String,
}

/// The WebSocket a [`RealtimeClient`] talks over, open when [`RealtimeClientOptions::dial`]
/// returns it. `send` and `close` must not block (queue the frame); `recv` returns the next text
/// frame, or how the socket closed.
pub trait RealtimeSocket: Send + Sync {
    /// Sends one text frame.
    fn send(&self, text: String);
    /// Closes the socket with a close code and reason.
    fn close(&self, code: u16, reason: &str);
    /// The next text frame; `Err` once the socket closed (then no more are asked).
    fn recv(&self) -> Pin<Box<dyn Future<Output = Result<String, RealtimeClose>> + Send + '_>>;
}

/// Timers and clock of a [`RealtimeClient`]; tests replace them.
#[doc(hidden)]
pub trait RealtimeTimers: Send + Sync {
    /// Runs `f` after `delay_ms`; `kind` names the timer (`heartbeat`, `reconnect`, `refresh`,
    /// `rejoin:<channel>`). Returns the timer's cancel function.
    fn set(
        &self,
        kind: &str,
        delay_ms: u64,
        f: Box<dyn FnOnce() + Send>,
    ) -> Box<dyn FnOnce() + Send>;
    /// Milliseconds since the Unix epoch.
    fn now(&self) -> i64;
}

/// An error of a realtime connection or channel. Its kind is `heartbeat_timeout`, `kicked`,
/// `key_rotated`, `slow_consumer`, `join_timeout`, `connection_lost` (socket closes), a join
/// error's reason prefix (`unknown_table`, `rate_limited`, …) or the code of the notice before
/// the server closed a channel.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct RealtimeChangesError {
    kind: String,
    message: String,
    fatal: bool,
    close_code: Option<u16>,
}

impl RealtimeChangesError {
    /// An error of `kind`; a fatal one (from a [`RealtimeClientOptions::dial`]) ends the client's
    /// connecting, a non-fatal one counts as a broken connection (1006) and reconnects.
    pub fn new(kind: impl Into<String>, message: impl Into<String>, fatal: bool) -> Self {
        Self {
            kind: kind.into(),
            message: message.into(),
            fatal,
            close_code: None,
        }
    }

    /// The error's kind (`kicked`, `unknown_table`, `connection_lost`, …).
    pub fn kind(&self) -> &str {
        &self.kind
    }

    /// What happened, in words (a join error's whole reason).
    pub fn message(&self) -> &str {
        &self.message
    }

    /// The client will not reconnect (`kicked`, `key_rotated`).
    pub fn fatal(&self) -> bool {
        self.fatal
    }

    /// The WebSocket close code, if a close caused it.
    pub fn close_code(&self) -> Option<u16> {
        self.close_code
    }
}

impl fmt::Display for RealtimeChangesError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        if self.message.is_empty() {
            write!(f, "realtime changes: {}", self.kind)
        } else {
            write!(f, "realtime changes: {}: {}", self.kind, self.message)
        }
    }
}

impl std::error::Error for RealtimeChangesError {}

/// The state of a subscription, as realtime-js names it.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum RealtimeChannelStatus {
    /// `SUBSCRIBED`: the join succeeded.
    Subscribed,
    /// `CHANNEL_ERROR`: the server refused the join.
    ChannelError,
    /// `CLOSED`: the channel ended (or waits to rejoin).
    Closed,
}

impl RealtimeChannelStatus {
    /// `SUBSCRIBED`, `CHANNEL_ERROR` or `CLOSED`.
    pub fn as_str(self) -> &'static str {
        match self {
            Self::Subscribed => "SUBSCRIBED",
            Self::ChannelError => "CHANNEL_ERROR",
            Self::Closed => "CLOSED",
        }
    }
}

impl fmt::Display for RealtimeChannelStatus {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(self.as_str())
    }
}

/// A `postgres_changes` binding with Supabase's names and filter grammar.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct PostgresChangesFilter {
    /// `INSERT`, `UPDATE`, `DELETE` or `*` (the default).
    pub event: Option<String>,
    /// Default `public` (SQLite's `main`).
    pub schema: Option<String>,
    /// Every realtime table of the database when `None`.
    pub table: Option<String>,
    /// `column=eq.value`, `neq`, `lt`, `lte`, `gt`, `gte`, `in.(a,b)`.
    pub filter: Option<String>,
}

impl PostgresChangesFilter {
    /// Every change of one table.
    pub fn table(table: impl Into<String>) -> Self {
        Self {
            table: Some(table.into()),
            ..Self::default()
        }
    }
}

/// Options of a [`RealtimeChannel`].
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct RealtimeChannelOptions {
    /// The database resource; needed only when the environment has more than one realtime
    /// database.
    pub database: Option<String>,
    /// A cursor to resume after (a [`DatabaseChange::cursor`] of an earlier session).
    pub after: Option<String>,
}

impl RealtimeChannelOptions {
    /// The options of a channel of one database resource.
    pub fn database(database: impl Into<String>) -> Self {
        Self {
            database: Some(database.into()),
            after: None,
        }
    }
}

/// A `system` notice of the server: `subscribed`, `refetch` (`reason`), `token_expired`,
/// `rate_limited` (`dropped`), `checks_behind`, …
#[derive(Debug, Clone, PartialEq)]
pub struct RealtimeSystemNotice {
    /// `ok` or `error`.
    pub status: String,
    /// What happened (`refetch`: reload the data, the cursor is gone).
    pub code: String,
    /// The notice in words.
    pub message: String,
    /// Why (`refetch`: `truncate`, `gap`, …).
    pub reason: Option<String>,
    /// Events dropped (`rate_limited`).
    pub dropped: Option<u64>,
    /// Every field as the server sent it.
    pub payload: Map<String, Json>,
}

type TokenFuture = Pin<Box<dyn Future<Output = Result<Option<String>, BoxError>> + Send>>;
type TokenSource = Arc<dyn Fn() -> TokenFuture + Send + Sync>;
type DialFuture =
    Pin<Box<dyn Future<Output = Result<Box<dyn RealtimeSocket>, RealtimeChangesError>> + Send>>;
type Dial = Arc<dyn Fn(String) -> DialFuture + Send + Sync>;
type ErrorCallback = Arc<dyn Fn(&RealtimeChangesError) + Send + Sync>;
type ChangeCallback = Arc<dyn Fn(DatabaseChange) + Send + Sync>;
type SystemCallback = Arc<dyn Fn(RealtimeSystemNotice) + Send + Sync>;
type StatusCallback =
    Arc<dyn Fn(RealtimeChannelStatus, Option<&RealtimeChangesError>) + Send + Sync>;

/// Options of a [`RealtimeClient`], built with its methods.
#[derive(Clone, Default)]
pub struct RealtimeClientOptions {
    access_token: Option<String>,
    get_access_token: Option<TokenSource>,
    vsn: RealtimeVsn,
    heartbeat_interval: Option<Duration>,
    dial: Option<Dial>,
    on_error: Option<ErrorCallback>,
    timers: Option<Arc<dyn RealtimeTimers>>,
}

impl fmt::Debug for RealtimeClientOptions {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("RealtimeClientOptions")
            .field("access_token", &self.access_token.as_ref().map(|_| "…"))
            .field("get_access_token", &self.get_access_token.is_some())
            .field("vsn", &self.vsn)
            .field("heartbeat_interval", &self.heartbeat_interval)
            .field("dial", &self.dial.is_some())
            .field("on_error", &self.on_error.is_some())
            .finish()
    }
}

impl RealtimeClientOptions {
    /// The defaults: no token, vsn 2.0.0, heartbeats every 25 s, the built-in WebSocket.
    pub fn new() -> Self {
        Self::default()
    }

    /// A directory access token or a changes token
    /// ([`RealtimeBinding::create_changes_token`](crate::RealtimeBinding::create_changes_token)).
    pub fn access_token(mut self, token: impl Into<String>) -> Self {
        self.access_token = Some(token.into());
        self
    }

    /// Asked for a token before every connect, 60 s before the token's `exp` and on a
    /// `token_expired` notice. `Ok(None)`: no token; an error keeps the current token.
    pub fn get_access_token<F, Fut, E>(mut self, source: F) -> Self
    where
        F: Fn() -> Fut + Send + Sync + 'static,
        Fut: Future<Output = Result<Option<String>, E>> + Send + 'static,
        E: Into<BoxError>,
    {
        self.get_access_token = Some(Arc::new(move || {
            let fut = source();
            Box::pin(async move { fut.await.map_err(Into::into) }) as TokenFuture
        }));
        self
    }

    /// The Phoenix serializer (default 2.0.0).
    pub fn vsn(mut self, vsn: RealtimeVsn) -> Self {
        self.vsn = vsn;
        self
    }

    /// How often the client sends a heartbeat (default 25 s).
    pub fn heartbeat_interval(mut self, interval: Duration) -> Self {
        self.heartbeat_interval = Some(interval);
        self
    }

    /// Opens a WebSocket to the URL and returns it once it is open; the default is a small
    /// RFC 6455 client of this crate (`ws://`, and `wss://` with the crate feature `rustls`). A
    /// fatal error stops connecting; any other counts as a broken connection (1006).
    pub fn dial<F, Fut>(mut self, dial: F) -> Self
    where
        F: Fn(String) -> Fut + Send + Sync + 'static,
        Fut:
            Future<Output = Result<Box<dyn RealtimeSocket>, RealtimeChangesError>> + Send + 'static,
    {
        self.dial = Some(Arc::new(move |url| Box::pin(dial(url)) as DialFuture));
        self
    }

    /// Gets the errors of the connection: a close of the socket, a missed heartbeat. Fatal ones
    /// (`kicked`, `key_rotated`) end every channel and nothing reconnects.
    pub fn on_error<F>(mut self, callback: F) -> Self
    where
        F: Fn(&RealtimeChangesError) + Send + Sync + 'static,
    {
        self.on_error = Some(Arc::new(callback));
        self
    }

    /// Tests only: the client's timers and clock.
    #[doc(hidden)]
    pub fn timers(mut self, timers: Arc<dyn RealtimeTimers>) -> Self {
        self.timers = Some(timers);
        self
    }
}

const DELAYS_MS: [u64; 4] = [1000, 2000, 5000, 10000];
const REFRESH_MARGIN_MS: i64 = 60_000;
const DEFAULT_HEARTBEAT: Duration = Duration::from_secs(25);

fn backoff(tries: usize) -> u64 {
    DELAYS_MS[tries.min(DELAYS_MS.len() - 1)]
}

fn close_kind(code: u16) -> &'static str {
    match code {
        4000 => "heartbeat_timeout",
        4001 => "kicked",
        4003 => "key_rotated",
        4008 => "slow_consumer",
        4009 => "join_timeout",
        _ => "connection_lost",
    }
}

fn lock<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(|e| e.into_inner())
}

/// The timers of the real world: tokio sleeps (on the runtime the client was created in when
/// there is none at hand).
struct TokioTimers(Option<Handle>);

impl RealtimeTimers for TokioTimers {
    fn set(
        &self,
        _kind: &str,
        delay_ms: u64,
        f: Box<dyn FnOnce() + Send>,
    ) -> Box<dyn FnOnce() + Send> {
        let Some(handle) = Handle::try_current().ok().or_else(|| self.0.clone()) else {
            return Box::new(|| {});
        };
        let task = handle.spawn(async move {
            tokio::time::sleep(Duration::from_millis(delay_ms)).await;
            f();
        });
        let abort = task.abort_handle();
        Box::new(move || abort.abort())
    }

    fn now(&self) -> i64 {
        util::unix_millis(SystemTime::now())
    }
}

/// A pending timer: once cancelled (or run) its callback is a no-op, also when it already fired
/// and waits in the queue.
struct Timer {
    live: Arc<AtomicBool>,
    cancel: Box<dyn FnOnce() + Send>,
}

fn stop(timer: &mut Option<Timer>) {
    if let Some(t) = timer.take() {
        t.live.store(false, Ordering::SeqCst);
        (t.cancel)();
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum ChannelState {
    Idle,
    Joining,
    Joined,
    Errored,
    Leaving,
    Closed,
}

struct Binding {
    filter: PostgresChangesFilter,
    callback: ChangeCallback,
}

#[derive(Default)]
struct Handlers {
    bindings: Vec<Binding>,
    systems: Vec<SystemCallback>,
}

/// What only the client's loop touches.
struct ChannelLoop {
    state: ChannelState,
    join_ref: Option<String>,
    leave_ref: Option<String>,
    tries: usize,
    last_code: Option<String>,
    rejoin: Option<Timer>,
    status: Option<StatusCallback>,
    ids: Vec<Option<i64>>,
}

struct ChannelInner {
    client: Arc<Shared>,
    name: String,
    topic: String,
    options: RealtimeChannelOptions,
    cursor: Mutex<Option<String>>,
    handlers: Mutex<Handlers>,
    lp: Mutex<ChannelLoop>,
}

impl ChannelInner {
    fn set_cursor(&self, cursor: Option<String>) {
        *lock(&self.cursor) = cursor;
    }

    fn join_payload(&self, token: Option<&str>) -> Json {
        let bindings: Vec<Json> = lock(&self.handlers)
            .bindings
            .iter()
            .map(|b| {
                let f = &b.filter;
                let mut m = Map::new();
                m.insert("event".into(), json!(f.event.as_deref().unwrap_or("*")));
                m.insert(
                    "schema".into(),
                    json!(f.schema.as_deref().unwrap_or("public")),
                );
                if let Some(table) = &f.table {
                    m.insert("table".into(), json!(table));
                }
                if let Some(filter) = &f.filter {
                    m.insert("filter".into(), json!(filter));
                }
                Json::Object(m)
            })
            .collect();
        let mut config = Map::new();
        config.insert("postgres_changes".into(), Json::Array(bindings));
        let mut opngw = Map::new();
        if let Some(database) = &self.options.database {
            opngw.insert("database".into(), json!(database));
        }
        if let Some(after) = lock(&self.cursor).clone() {
            opngw.insert("after".into(), json!(after));
        }
        if !opngw.is_empty() {
            config.insert("opngw".into(), Json::Object(opngw));
        }
        let mut payload = Map::new();
        payload.insert("config".into(), Json::Object(config));
        if let Some(token) = token {
            payload.insert("access_token".into(), json!(token));
        }
        Json::Object(payload)
    }
}

/// A channel `realtime:<name>` of a [`RealtimeClient`]: add bindings with
/// [`on_postgres_changes`](Self::on_postgres_changes) and [`on_system`](Self::on_system), then
/// [`subscribe`](Self::subscribe). Cheap to clone; safe for concurrent use.
#[derive(Clone)]
pub struct RealtimeChannel {
    inner: Arc<ChannelInner>,
}

impl fmt::Debug for RealtimeChannel {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "RealtimeChannel({:?})", self.inner.topic)
    }
}

impl RealtimeChannel {
    /// The channel's name (its topic without `realtime:`).
    pub fn name(&self) -> &str {
        &self.inner.name
    }

    /// The topic, `realtime:<name>`.
    pub fn topic(&self) -> &str {
        &self.inner.topic
    }

    /// Calls `callback` with every change of the binding's tables the subscriber may read.
    pub fn on_postgres_changes<F>(&self, filter: PostgresChangesFilter, callback: F) -> &Self
    where
        F: Fn(DatabaseChange) + Send + Sync + 'static,
    {
        lock(&self.inner.handlers).bindings.push(Binding {
            filter,
            callback: Arc::new(callback),
        });
        self
    }

    /// Calls `callback` with every `system` notice of the channel (`refetch`: reload the data).
    pub fn on_system<F>(&self, callback: F) -> &Self
    where
        F: Fn(RealtimeSystemNotice) + Send + Sync + 'static,
    {
        lock(&self.inner.handlers).systems.push(Arc::new(callback));
        self
    }

    /// Joins the channel, connecting the client when needed; `callback` gets every status
    /// change (with the error for `CHANNEL_ERROR` and a `CLOSED` that has a cause).
    pub fn subscribe<F>(&self, callback: F) -> &Self
    where
        F: Fn(RealtimeChannelStatus, Option<&RealtimeChangesError>) + Send + Sync + 'static,
    {
        let ch = Arc::clone(&self.inner);
        let callback: StatusCallback = Arc::new(callback);
        self.inner.client.post(move |sh, st| {
            lock(&ch.lp).status = Some(callback);
            sh.join(st, &ch);
        });
        self
    }

    /// Leaves the channel: `phx_leave`, then `CLOSED` (at once without an open join).
    pub fn unsubscribe(&self) {
        let ch = Arc::clone(&self.inner);
        self.inner.client.post(move |sh, st| sh.leave(st, &ch));
    }

    /// The last cursor received (or the `after` option); a rejoin resumes after it. `None`:
    /// none (also after a `refetch` notice).
    pub fn cursor(&self) -> Option<String> {
        lock(&self.inner.cursor).clone()
    }
}

/// A connection to the realtime listener of an environment (`wss://<api host>/realtime/v1`)
/// with its public key (`rtpk_…`, from
/// [`create_changes_token`](crate::RealtimeBinding::create_changes_token) or the console). One
/// socket carries every channel; it reconnects with backoff (1, 2, 5, 10 s) and rejoins each
/// channel after its last cursor. Cheap to clone; safe for concurrent use. It lives until
/// [`disconnect`](Self::disconnect).
#[derive(Clone)]
pub struct RealtimeClient {
    shared: Arc<Shared>,
}

impl fmt::Debug for RealtimeClient {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "RealtimeClient({:?})", self.shared.endpoint)
    }
}

impl RealtimeClient {
    /// A client of the realtime listener at `url` (`wss://<api host>/realtime/v1`; `/websocket`
    /// is added) for the environment's public key. It connects when the first channel
    /// subscribes.
    pub fn new(url: &str, api_key: &str, options: RealtimeClientOptions) -> Self {
        let mut base = url.trim_end_matches('/').to_owned();
        if !base.ends_with("/websocket") {
            base.push_str("/websocket");
        }
        let sep = if base.contains('?') { '&' } else { '?' };
        let endpoint = format!(
            "{base}{sep}apikey={}&vsn={}",
            util::percent_encode(api_key, &[]),
            options.vsn.as_str()
        );
        let shared = Arc::new(Shared {
            endpoint,
            api_key: api_key.to_owned(),
            vsn: options.vsn,
            heartbeat_ms: options
                .heartbeat_interval
                .unwrap_or(DEFAULT_HEARTBEAT)
                .as_millis()
                .max(1) as u64,
            get_token: options.get_access_token,
            dial: options.dial.unwrap_or_else(|| {
                Arc::new(|url| Box::pin(crate::realtime_websocket::dial(url)) as DialFuture)
            }),
            on_error: options.on_error,
            timers: options
                .timers
                .unwrap_or_else(|| Arc::new(TokioTimers(Handle::try_current().ok()))),
            handle: Handle::try_current().ok(),
            queue: Mutex::new(Queue::default()),
            state: Mutex::new(State {
                token: options.access_token,
                ..State::default()
            }),
        });
        Self { shared }
    }

    /// The socket URL with `apikey` and `vsn`.
    pub fn endpoint(&self) -> &str {
        &self.shared.endpoint
    }

    /// The public key the client connects with.
    pub fn api_key(&self) -> &str {
        &self.shared.api_key
    }

    /// A channel `realtime:<name>`; add bindings, then subscribe.
    pub fn channel(&self, name: &str, options: RealtimeChannelOptions) -> RealtimeChannel {
        RealtimeChannel {
            inner: Arc::new(ChannelInner {
                client: Arc::clone(&self.shared),
                name: name.to_owned(),
                topic: format!("realtime:{name}"),
                cursor: Mutex::new(options.after.clone()),
                options,
                handlers: Mutex::new(Handlers::default()),
                lp: Mutex::new(ChannelLoop {
                    state: ChannelState::Idle,
                    join_ref: None,
                    leave_ref: None,
                    tries: 0,
                    last_code: None,
                    rejoin: None,
                    status: None,
                    ids: Vec::new(),
                }),
            }),
        }
    }

    /// Replaces the token (`None`: none): it goes to every joined channel (`access_token`) and
    /// to later joins; the same token is not sent again.
    pub fn set_auth(&self, token: Option<&str>) {
        let token = token.map(str::to_owned);
        self.shared.post(move |sh, st| sh.set_auth(st, token));
    }

    /// Closes the socket; every channel ends (`CLOSED`) and nothing reconnects.
    pub fn disconnect(&self) {
        self.shared.post(|sh, st| sh.disconnect(st));
    }
}

type Job = Box<dyn FnOnce(&Arc<Shared>, &mut State) + Send>;

#[derive(Default)]
struct Queue {
    jobs: VecDeque<Job>,
    running: bool,
}

#[derive(Default)]
struct State {
    token: Option<String>,
    channels: Vec<Arc<ChannelInner>>,
    socket: Option<Arc<dyn RealtimeSocket>>,
    reader: Option<AbortHandle>,
    connected: bool,
    connecting: bool,
    generation: u64,
    next_ref: u64,
    tries: usize,
    beat_ref: Option<String>,
    heartbeat: Option<Timer>,
    reconnect: Option<Timer>,
    refresh: Option<Timer>,
    refreshing: bool,
}

struct Shared {
    endpoint: String,
    api_key: String,
    vsn: RealtimeVsn,
    heartbeat_ms: u64,
    get_token: Option<TokenSource>,
    dial: Dial,
    on_error: Option<ErrorCallback>,
    timers: Arc<dyn RealtimeTimers>,
    handle: Option<Handle>,
    queue: Mutex<Queue>,
    state: Mutex<State>,
}

/// Resets the queue's `running` when a callback panics, so the client keeps working.
struct Draining<'a>(&'a Mutex<Queue>);

impl Drop for Draining<'_> {
    fn drop(&mut self) {
        if std::thread::panicking() {
            lock(self.0).running = false;
        }
    }
}

struct Frame {
    join_ref: Option<String>,
    reference: Option<String>,
    topic: String,
    event: String,
    payload: Map<String, Json>,
}

fn frame_ref(value: &Json) -> Option<String> {
    match value {
        Json::String(s) => Some(s.clone()),
        Json::Number(n) => Some(n.to_string()),
        _ => None,
    }
}

/// The `exp` (Unix seconds) of a JWT, if it has one.
fn expiry(token: &str) -> Option<i64> {
    let part = token.split('.').nth(1)?;
    let standard: String = part
        .trim_end_matches('=')
        .chars()
        .map(|c| match c {
            '-' => '+',
            '_' => '/',
            c => c,
        })
        .collect();
    let bytes = util::base64_decode(&standard)?;
    let body: Json = serde_json::from_slice(&bytes).ok()?;
    body.get("exp")?.as_f64().map(|exp| exp as i64)
}

fn text(map: &Map<String, Json>, key: &str) -> String {
    map.get(key)
        .and_then(Json::as_str)
        .unwrap_or_default()
        .to_owned()
}

fn row(map: &Map<String, Json>, key: &str) -> Option<Map<String, Json>> {
    map.get(key).and_then(Json::as_object).cloned()
}

/// The DatabaseChange of a `postgres_changes` frame's `data` (see
/// testdata/realtime-changes/README.md); `None` for a type this SDK does not know.
fn change_of(data: &Map<String, Json>, database: &str) -> Option<DatabaseChange> {
    let cursor = text(data, "cursor");
    let change_type: DatabaseChangeType =
        serde_json::from_value(Json::String(text(data, "type"))).ok()?;
    Some(DatabaseChange {
        id: if database.is_empty() {
            cursor.clone()
        } else {
            format!("{database}:{cursor}")
        },
        engine: if cursor.contains('-') {
            DatabaseEngine::Postgres
        } else {
            DatabaseEngine::Sqlite
        },
        cursor,
        database: database.to_owned(),
        change_type,
        schema: text(data, "schema"),
        table: text(data, "table"),
        commit_timestamp: text(data, "commit_timestamp"),
        primary_key: None,
        record: row(data, "record"),
        old_record: row(data, "old_record"),
        too_large: data.get("too_large") == Some(&Json::Bool(true)),
        webhook: None,
    })
}

fn emit(lp: &ChannelLoop, status: RealtimeChannelStatus, error: Option<&RealtimeChangesError>) {
    if let Some(callback) = &lp.status {
        callback(status, error);
    }
}

impl Shared {
    /// Runs `job` on the client's loop, after everything posted before: at once on this thread
    /// when the loop is idle, else by the thread that runs it.
    fn post(self: &Arc<Self>, job: impl FnOnce(&Arc<Shared>, &mut State) + Send + 'static) {
        {
            let mut queue = lock(&self.queue);
            queue.jobs.push_back(Box::new(job));
            if queue.running {
                return;
            }
            queue.running = true;
        }
        let _draining = Draining(&self.queue);
        loop {
            let job = {
                let mut queue = lock(&self.queue);
                match queue.jobs.pop_front() {
                    Some(job) => job,
                    None => {
                        queue.running = false;
                        return;
                    }
                }
            };
            let mut state = lock(&self.state);
            job(self, &mut state);
        }
    }

    fn spawn(&self, fut: impl Future<Output = ()> + Send + 'static) -> Option<AbortHandle> {
        let handle = Handle::try_current().ok().or_else(|| self.handle.clone());
        match handle {
            Some(h) => Some(h.spawn(fut).abort_handle()),
            None => {
                self.error(&RealtimeChangesError::new(
                    "unsupported",
                    "the realtime client needs a tokio runtime",
                    true,
                ));
                None
            }
        }
    }

    fn set_timer(
        self: &Arc<Self>,
        kind: &str,
        delay_ms: u64,
        job: impl FnOnce(&Arc<Shared>, &mut State) + Send + 'static,
    ) -> Timer {
        let live = Arc::new(AtomicBool::new(true));
        let fired = Arc::clone(&live);
        let sh = Arc::clone(self);
        let cancel = self.timers.set(
            kind,
            delay_ms,
            Box::new(move || {
                sh.post(move |sh, st| {
                    if fired.swap(false, Ordering::SeqCst) {
                        job(sh, st);
                    }
                });
            }),
        );
        Timer { live, cancel }
    }

    fn error(&self, error: &RealtimeChangesError) {
        if let Some(callback) = &self.on_error {
            callback(error);
        }
    }

    fn next_ref(&self, st: &mut State) -> String {
        st.next_ref += 1;
        st.next_ref.to_string()
    }

    fn push(
        &self,
        st: &State,
        join_ref: Option<&str>,
        reference: &str,
        topic: &str,
        event: &str,
        payload: Json,
    ) {
        let Some(socket) = &st.socket else {
            return;
        };
        let frame = match self.vsn {
            RealtimeVsn::V1 => json!({
                "join_ref": join_ref, "ref": reference, "topic": topic, "event": event, "payload": payload,
            }),
            RealtimeVsn::V2 => json!([join_ref, reference, topic, event, payload]),
        };
        socket.send(frame.to_string());
    }

    fn send_join(&self, st: &mut State, ch: &ChannelInner, lp: &mut ChannelLoop) {
        lp.state = ChannelState::Joining;
        let reference = self.next_ref(st);
        lp.join_ref = Some(reference.clone());
        let payload = ch.join_payload(st.token.as_deref());
        self.push(
            st,
            Some(&reference),
            &reference,
            &ch.topic,
            "phx_join",
            payload,
        );
    }

    fn set_auth(&self, st: &mut State, token: Option<String>) {
        if token == st.token {
            return;
        }
        st.token = token.clone();
        let Some(token) = token else {
            return;
        };
        if !st.connected {
            return;
        }
        for ch in st.channels.clone() {
            let lp = lock(&ch.lp);
            if lp.state == ChannelState::Joined {
                let reference = self.next_ref(st);
                self.push(
                    st,
                    lp.join_ref.as_deref(),
                    &reference,
                    &ch.topic,
                    "access_token",
                    json!({ "access_token": token }),
                );
            }
        }
    }

    fn join(self: &Arc<Self>, st: &mut State, ch: &Arc<ChannelInner>) {
        if !st.channels.iter().any(|c| Arc::ptr_eq(c, ch)) {
            st.channels.push(Arc::clone(ch));
        }
        let mut lp = lock(&ch.lp);
        stop(&mut lp.rejoin);
        lp.state = ChannelState::Joining;
        if st.connected {
            self.send_join(st, ch, &mut lp);
        } else {
            drop(lp);
            self.connect(st);
        }
    }

    fn leave(&self, st: &mut State, ch: &Arc<ChannelInner>) {
        let mut lp = lock(&ch.lp);
        stop(&mut lp.rejoin);
        if lp.state == ChannelState::Joined && st.connected {
            lp.state = ChannelState::Leaving;
            let reference = self.next_ref(st);
            lp.leave_ref = Some(reference.clone());
            self.push(
                st,
                lp.join_ref.as_deref(),
                &reference,
                &ch.topic,
                "phx_leave",
                json!({}),
            );
            return;
        }
        end(st, ch, &mut lp, None);
    }

    fn cancel_timers(&self, st: &mut State) {
        stop(&mut st.heartbeat);
        stop(&mut st.reconnect);
        stop(&mut st.refresh);
    }

    /// Forgets the socket: whatever it still reports is ignored.
    fn drop_socket(&self, st: &mut State) -> Option<Arc<dyn RealtimeSocket>> {
        st.generation += 1;
        if let Some(reader) = st.reader.take() {
            reader.abort();
        }
        st.connected = false;
        st.connecting = false;
        st.beat_ref = None;
        stop(&mut st.heartbeat);
        st.socket.take()
    }

    fn disconnect(&self, st: &mut State) {
        self.cancel_timers(st);
        if let Some(socket) = self.drop_socket(st) {
            socket.close(1000, "client disconnect");
        }
        for ch in std::mem::take(&mut st.channels) {
            let mut lp = lock(&ch.lp);
            stop(&mut lp.rejoin);
            lp.state = ChannelState::Closed;
            emit(&lp, RealtimeChannelStatus::Closed, None);
        }
    }

    /// Asks the token source off the loop, then runs `then` with its answer on the loop.
    fn fetch_token(
        self: &Arc<Self>,
        then: impl FnOnce(&Arc<Shared>, &mut State, Result<Option<String>, BoxError>) + Send + 'static,
    ) {
        let Some(source) = self.get_token.clone() else {
            return;
        };
        let sh = Arc::clone(self);
        self.spawn(async move {
            let fut = source();
            let answer = match tokio::time::timeout(Duration::from_secs(30), fut).await {
                Ok(answer) => answer,
                Err(_) => Err("getAccessToken timed out".into()),
            };
            sh.post(move |sh, st| then(sh, st, answer));
        });
    }

    fn schedule_refresh(self: &Arc<Self>, st: &mut State) {
        stop(&mut st.refresh);
        if self.get_token.is_none() {
            return;
        }
        let Some(exp) = st.token.as_deref().and_then(expiry) else {
            return;
        };
        let delay = (exp * 1000 - REFRESH_MARGIN_MS - self.timers.now()).max(0) as u64;
        st.refresh = Some(self.set_timer("refresh", delay, |sh, st| {
            st.refresh = None;
            sh.refresh_token(st);
        }));
    }

    fn refresh_token(self: &Arc<Self>, st: &mut State) {
        if st.refreshing || self.get_token.is_none() {
            return;
        }
        st.refreshing = true;
        self.fetch_token(|sh, st, answer| {
            st.refreshing = false;
            if let Ok(token) = answer {
                sh.set_auth(st, token);
            }
            sh.schedule_refresh(st);
        });
    }

    fn connect(self: &Arc<Self>, st: &mut State) {
        if st.connecting || st.connected {
            return;
        }
        st.connecting = true;
        stop(&mut st.reconnect);
        st.generation += 1;
        let generation = st.generation;
        if self.get_token.is_none() {
            self.dial_socket(generation);
            return;
        }
        self.fetch_token(move |sh, st, answer| {
            if generation != st.generation {
                return;
            }
            if let Ok(token) = answer {
                st.token = token;
            }
            sh.schedule_refresh(st);
            sh.dial_socket(generation);
        });
    }

    fn dial_socket(self: &Arc<Self>, generation: u64) {
        let sh = Arc::clone(self);
        self.spawn(async move {
            let dialed = (sh.dial)(sh.endpoint.clone()).await;
            sh.post(move |sh, st| {
                if generation != st.generation {
                    if let Ok(socket) = dialed {
                        socket.close(1000, "client disconnect");
                    }
                    return;
                }
                match dialed {
                    Err(e) if e.fatal => {
                        st.connecting = false;
                        sh.error(&e);
                    }
                    Err(e) => sh.closed(st, generation, 1006, e.message),
                    Ok(socket) => {
                        let socket: Arc<dyn RealtimeSocket> = Arc::from(socket);
                        st.socket = Some(Arc::clone(&socket));
                        sh.opened(st);
                        let reader = Arc::clone(sh);
                        st.reader = sh.spawn(async move {
                            loop {
                                match socket.recv().await {
                                    Ok(text) => reader.post(move |sh, st| {
                                        if generation == st.generation {
                                            sh.message(st, &text);
                                        }
                                    }),
                                    Err(close) => {
                                        reader.post(move |sh, st| {
                                            sh.closed(st, generation, close.code, close.reason);
                                        });
                                        return;
                                    }
                                }
                            }
                        });
                    }
                }
            });
        });
    }

    fn opened(self: &Arc<Self>, st: &mut State) {
        st.connecting = false;
        st.connected = true;
        st.tries = 0;
        self.arm_heartbeat(st);
        for ch in st.channels.clone() {
            let mut lp = lock(&ch.lp);
            if lp.state == ChannelState::Joining {
                self.send_join(st, &ch, &mut lp);
            }
        }
    }

    fn arm_heartbeat(self: &Arc<Self>, st: &mut State) {
        stop(&mut st.heartbeat);
        st.heartbeat = Some(self.set_timer("heartbeat", self.heartbeat_ms, |sh, st| {
            st.heartbeat = None;
            sh.beat(st);
        }));
    }

    fn beat(self: &Arc<Self>, st: &mut State) {
        if !st.connected {
            return;
        }
        if st.beat_ref.is_some() {
            self.error(&RealtimeChangesError::new(
                "heartbeat_timeout",
                "no reply to the last heartbeat",
                false,
            ));
            if let Some(socket) = self.drop_socket(st) {
                socket.close(1000, "heartbeat_timeout");
            }
            self.lost(st);
            return;
        }
        let reference = self.next_ref(st);
        st.beat_ref = Some(reference.clone());
        self.push(st, None, &reference, "phoenix", "heartbeat", json!({}));
        self.arm_heartbeat(st);
    }

    fn closed(self: &Arc<Self>, st: &mut State, generation: u64, code: u16, reason: String) {
        if generation != st.generation {
            return;
        }
        self.drop_socket(st);
        let kind = close_kind(code);
        let message = if reason.is_empty() {
            format!("the realtime socket closed ({code})")
        } else {
            reason
        };
        let mut error =
            RealtimeChangesError::new(kind, message, kind == "kicked" || kind == "key_rotated");
        error.close_code = Some(code);
        self.error(&error);
        if error.fatal {
            self.cancel_timers(st);
            for ch in std::mem::take(&mut st.channels) {
                let mut lp = lock(&ch.lp);
                stop(&mut lp.rejoin);
                lp.state = ChannelState::Closed;
                emit(&lp, RealtimeChannelStatus::Closed, Some(&error));
            }
            return;
        }
        self.lost(st);
    }

    /// The socket is gone without a fatal reason: everything rejoins on the next one.
    fn lost(self: &Arc<Self>, st: &mut State) {
        for ch in st.channels.clone() {
            let mut lp = lock(&ch.lp);
            if lp.state == ChannelState::Leaving {
                end(st, &ch, &mut lp, None);
                continue;
            }
            stop(&mut lp.rejoin);
            lp.state = ChannelState::Joining;
        }
        if st.channels.is_empty() {
            return;
        }
        let delay = backoff(st.tries);
        st.tries += 1;
        stop(&mut st.reconnect);
        st.reconnect = Some(self.set_timer("reconnect", delay, |sh, st| {
            st.reconnect = None;
            sh.connect(st);
        }));
    }

    fn decode(&self, text: &str) -> Option<Frame> {
        let value: Json = serde_json::from_str(text).ok()?;
        let parts: [Json; 5] = match (self.vsn, value) {
            (RealtimeVsn::V1, Json::Object(mut o)) => [
                o.remove("join_ref").unwrap_or_default(),
                o.remove("ref").unwrap_or_default(),
                o.remove("topic").unwrap_or_default(),
                o.remove("event").unwrap_or_default(),
                o.remove("payload").unwrap_or_default(),
            ],
            (RealtimeVsn::V2, Json::Array(a)) => a.try_into().ok()?,
            _ => return None,
        };
        let [join_ref, reference, topic, event, payload] = parts;
        let (Json::String(topic), Json::String(event)) = (topic, event) else {
            return None;
        };
        Some(Frame {
            join_ref: frame_ref(&join_ref),
            reference: frame_ref(&reference),
            topic,
            event,
            payload: match payload {
                Json::Object(map) => map,
                _ => Map::new(),
            },
        })
    }

    fn message(self: &Arc<Self>, st: &mut State, text: &str) {
        let Some(frame) = self.decode(text) else {
            return;
        };
        if frame.topic == "phoenix" {
            if frame.event == "phx_reply"
                && frame.reference.is_some()
                && frame.reference == st.beat_ref
            {
                st.beat_ref = None;
            }
            return;
        }
        let Some(ch) = st.channels.iter().find(|c| c.topic == frame.topic).cloned() else {
            return;
        };
        let mut lp = lock(&ch.lp);
        if frame.join_ref.is_some() && frame.join_ref != lp.join_ref {
            return;
        }
        match frame.event.as_str() {
            "phx_reply" => self.reply(st, &ch, &mut lp, frame.reference, &frame.payload),
            "postgres_changes" => change(&ch, &lp, &frame.payload),
            "system" => self.notice(st, &ch, &mut lp, frame.payload),
            "phx_close" => self.server_close(st, &ch, &mut lp),
            _ => {}
        }
    }

    fn reply(
        self: &Arc<Self>,
        st: &mut State,
        ch: &Arc<ChannelInner>,
        lp: &mut ChannelLoop,
        reference: Option<String>,
        payload: &Map<String, Json>,
    ) {
        if lp.state == ChannelState::Leaving && reference.is_some() && reference == lp.leave_ref {
            end(st, ch, lp, None);
            return;
        }
        if lp.state != ChannelState::Joining || reference.is_none() || reference != lp.join_ref {
            return;
        }
        let empty = Map::new();
        let response = payload
            .get("response")
            .and_then(Json::as_object)
            .unwrap_or(&empty);
        if payload.get("status").and_then(Json::as_str) == Some("ok") {
            let echoed = response
                .get("postgres_changes")
                .and_then(Json::as_array)
                .map(Vec::as_slice)
                .unwrap_or_default();
            lp.ids = echoed
                .iter()
                .map(|e| e.get("id").and_then(Json::as_i64))
                .collect();
            lp.state = ChannelState::Joined;
            lp.tries = 0;
            lp.last_code = None;
            emit(lp, RealtimeChannelStatus::Subscribed, None);
            return;
        }
        let mut reason = text(response, "reason");
        if reason.is_empty() {
            reason = "join refused".into();
        }
        let kind = reason
            .split(':')
            .next()
            .unwrap_or_default()
            .trim()
            .to_owned();
        let error = RealtimeChangesError::new(&kind, reason, false);
        if kind == "rate_limited" || kind == "unavailable" {
            lp.state = ChannelState::Errored;
            emit(lp, RealtimeChannelStatus::ChannelError, Some(&error));
            self.schedule_rejoin(ch, lp);
            return;
        }
        st.channels.retain(|c| !Arc::ptr_eq(c, ch));
        lp.state = ChannelState::Closed;
        emit(lp, RealtimeChannelStatus::ChannelError, Some(&error));
    }

    fn schedule_rejoin(self: &Arc<Self>, ch: &Arc<ChannelInner>, lp: &mut ChannelLoop) {
        let delay = backoff(lp.tries);
        lp.tries += 1;
        stop(&mut lp.rejoin);
        let target = Arc::clone(ch);
        lp.rejoin = Some(
            self.set_timer(&format!("rejoin:{}", ch.name), delay, move |sh, st| {
                let mut lp = lock(&target.lp);
                lp.rejoin = None;
                if lp.state != ChannelState::Errored {
                    return;
                }
                lp.state = ChannelState::Joining;
                if st.connected {
                    sh.send_join(st, &target, &mut lp);
                } else {
                    drop(lp);
                    sh.connect(st);
                }
            }),
        );
    }

    fn notice(
        self: &Arc<Self>,
        st: &mut State,
        ch: &Arc<ChannelInner>,
        lp: &mut ChannelLoop,
        payload: Map<String, Json>,
    ) {
        let reason = payload
            .get("reason")
            .and_then(Json::as_str)
            .map(str::to_owned);
        let notice = RealtimeSystemNotice {
            status: text(&payload, "status"),
            code: text(&payload, "code"),
            message: text(&payload, "message"),
            dropped: payload.get("dropped").and_then(Json::as_u64),
            reason,
            payload,
        };
        lp.last_code = (!notice.code.is_empty()).then(|| notice.code.clone());
        let systems = lock(&ch.handlers).systems.clone();
        let code = notice.code.clone();
        let truncate = notice.reason.as_deref() == Some("truncate");
        for callback in systems {
            callback(notice.clone());
        }
        if code == "refetch" && !truncate {
            ch.set_cursor(None);
        }
        if code == "token_expired" {
            self.refresh_token(st);
        }
    }

    fn server_close(
        self: &Arc<Self>,
        st: &mut State,
        ch: &Arc<ChannelInner>,
        lp: &mut ChannelLoop,
    ) {
        if lp.state == ChannelState::Leaving {
            end(st, ch, lp, None);
            return;
        }
        let kind = lp.last_code.clone().unwrap_or_else(|| "closed".into());
        let error = RealtimeChangesError::new(
            &kind,
            format!("the server closed {} ({kind})", ch.topic),
            false,
        );
        let rejoin = matches!(
            kind.as_str(),
            "identity_changed" | "checks_behind" | "unavailable"
        ) || (kind == "token_expired" && self.get_token.is_some());
        if !rejoin {
            end(st, ch, lp, Some(&error));
            return;
        }
        lp.state = ChannelState::Errored;
        emit(lp, RealtimeChannelStatus::Closed, Some(&error));
        self.schedule_rejoin(ch, lp);
    }
}

fn end(
    st: &mut State,
    ch: &Arc<ChannelInner>,
    lp: &mut ChannelLoop,
    error: Option<&RealtimeChangesError>,
) {
    st.channels.retain(|c| !Arc::ptr_eq(c, ch));
    lp.state = ChannelState::Closed;
    emit(lp, RealtimeChannelStatus::Closed, error);
}

fn change(ch: &ChannelInner, lp: &ChannelLoop, payload: &Map<String, Json>) {
    if lp.state != ChannelState::Joined {
        return;
    }
    let empty = Map::new();
    let data = payload
        .get("data")
        .and_then(Json::as_object)
        .unwrap_or(&empty);
    if let Some(cursor) = data.get("cursor").and_then(Json::as_str) {
        ch.set_cursor(Some(cursor.to_owned()));
    }
    let ids: Vec<i64> = payload
        .get("ids")
        .and_then(Json::as_array)
        .map(|ids| ids.iter().filter_map(Json::as_i64).collect())
        .unwrap_or_default();
    let matched: Vec<ChangeCallback> = lock(&ch.handlers)
        .bindings
        .iter()
        .enumerate()
        .filter(|(i, _)| matches!(lp.ids.get(*i), Some(Some(id)) if ids.contains(id)))
        .map(|(_, b)| Arc::clone(&b.callback))
        .collect();
    if matched.is_empty() {
        return;
    }
    let Some(change) = change_of(data, ch.options.database.as_deref().unwrap_or_default()) else {
        return;
    };
    for callback in matched {
        callback(change.clone());
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn endpoint() {
        let c = RealtimeClient::new(
            "wss://h/realtime/v1/",
            "rtpk_1",
            RealtimeClientOptions::new(),
        );
        assert_eq!(
            c.endpoint(),
            "wss://h/realtime/v1/websocket?apikey=rtpk_1&vsn=2.0.0"
        );
        let c = RealtimeClient::new(
            "wss://h/realtime/v1/websocket",
            "rtpk_1",
            RealtimeClientOptions::new().vsn(RealtimeVsn::V1),
        );
        assert_eq!(
            c.endpoint(),
            "wss://h/realtime/v1/websocket?apikey=rtpk_1&vsn=1.0.0"
        );
        let c = RealtimeClient::new("ws://h/rt?x=1", "k", RealtimeClientOptions::new());
        assert_eq!(c.endpoint(), "ws://h/rt?x=1/websocket&apikey=k&vsn=2.0.0");
    }

    #[test]
    fn jwt_expiry() {
        let token = "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJhdWQiOiJyZWFsdGltZS1jaGFuZ2VzIiwiZXhwIjoxNzY3MjI1OTAwLCJjbGFpbXMiOnsic3ViIjoidTEifX0.c2ln"; // gitleaks:allow (unsigned test JWT, only exp)
        assert_eq!(expiry(token), Some(1_767_225_900));
        assert_eq!(expiry("opaque"), None);
        assert_eq!(expiry("a.!!.c"), None);
    }
}
