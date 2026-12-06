//! The dev runtime: bindings, queues, workflows and cron behind a bindings RPC server.

use std::collections::{BTreeMap, HashMap};
use std::fmt;
use std::future::Future;
use std::path::PathBuf;
use std::pin::Pin;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, Weak};
use std::time::{Duration, SystemTime};

use bytes::Bytes;
use http::{HeaderMap, HeaderValue, Method};
use serde_json::{Value as Json, json};
use tokio::sync::{Notify, oneshot};

use super::cron::Cron;
use super::email::Outbox;
use super::queue::{QueueRetry, QueueSettings};
use super::sqlite::SqliteDb;
use super::state::State;
use super::workflows::{Clock, WorkflowEngine, WorkflowEngineOptions, WorkflowStatus};
use super::{Fail, Res, server};
use crate::env::{BindingConfig, Env};
use crate::error::{Error, ErrorKind, Result};
use crate::invocations::{Invocations, QUEUE_PATH, SCHEDULED_PATH, TOKEN_VARIABLE, WORKFLOW_PATH};
use crate::rpc::{Call, Transport, read_body};
use crate::util;

/// What a service binding of the dev runtime reaches in this process: a request (path and
/// query in its URI, the body read) in, a response out.
pub type ServiceHandler = Arc<
    dyn Fn(http::Request<Bytes>) -> Pin<Box<dyn Future<Output = http::Response<Bytes>> + Send>>
        + Send
        + Sync,
>;

/// One binding of the dev runtime.
#[derive(Clone, Default)]
pub struct Binding {
    /// `sqlite`, `bucket`, `kv`, `queue`, `workflow`, `service`, `postgres`, `email`,
    /// `vectorize`, `images`, `analytics_engine`, or `browser`, `stream`, `media` and
    /// `realtime` (listed; their calls answer 501 `unsupported_in_dev`).
    pub kind: String,
    /// SQLite: the database file; default `<dir>/<name>.sqlite`, or memory without `dir`.
    pub file: Option<PathBuf>,
    /// Bucket: keep every version of the objects (opngw ADR-0107, "Enabled").
    pub versioning: bool,
    /// Queue: delivers the messages to the runtime's invocations target in batches, as opngw's
    /// dispatcher does; without it the queue is pulled. Its retries, retry delay and
    /// dead-letter queue apply to pulled messages too.
    pub consumer: Option<Consumer>,
    /// Queue: delays every message that names no delay of its own.
    pub delivery_delay: Duration,
    /// Workflow: the workflow's name in each call; default the binding's name.
    pub workflow: Option<String>,
    /// Workflow: the component's `workflow.retries`; default 3.
    pub retries: Option<u32>,
    /// Service: the URL the binding reaches (`http://localhost:8081`) …
    pub target: Option<String>,
    /// … or a handler in this process (wins over `target`).
    pub handler: Option<ServiceHandler>,
    /// PostgreSQL: what `GET /v1/postgres/{name}` answers …
    pub connection_string: Option<String>,
    /// … and for `role=owner`.
    pub owner_connection_string: Option<String>,
    /// Email: the senders allowed (addresses, or bare domains for any address there); empty
    /// allows any (the manifest's `allowed_sender_addresses`).
    pub allowed_sender_addresses: Vec<String>,
    /// Email: the one recipient every message must go to (`destination_address`).
    pub destination_address: Option<String>,
    /// Email: the recipients allowed (`allowed_destination_addresses`); excludes
    /// `destination_address`.
    pub allowed_destination_addresses: Vec<String>,
    /// Vector index (opngw ADR-0126): 1–1536 dimensions, or `None` to let the first write fix
    /// them.
    pub dimensions: Option<usize>,
    /// Vector index: `cosine` (the default), `euclidean` or `dot-product`.
    pub metric: Option<String>,
    /// Vector index: the manifest's metadata indexes, property (a dot path) to type (`string`,
    /// `number` or `boolean`): what `ReturnMetadata::Indexed` returns.
    pub metadata_indexes: BTreeMap<String, String>,
    /// Analytics Engine (opngw ADR-0140): the dataset the points go to; default the binding's
    /// name. Rows are kept in `state.sqlite`, table `data_points`.
    pub dataset: Option<String>,
}

impl fmt::Debug for Binding {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("Binding")
            .field("kind", &self.kind)
            .field("file", &self.file)
            .field("versioning", &self.versioning)
            .field("consumer", &self.consumer)
            .field("workflow", &self.workflow)
            .field("target", &self.target)
            .field("handler", &self.handler.is_some())
            .field("dimensions", &self.dimensions)
            .field("metric", &self.metric)
            .field("dataset", &self.dataset)
            .finish_non_exhaustive()
    }
}

impl Binding {
    /// A binding of that kind with the defaults.
    pub fn new(kind: impl Into<String>) -> Self {
        Self {
            kind: kind.into(),
            ..Self::default()
        }
    }

    /// A service binding answered by `handler` in this process.
    pub fn service_handler<F, Fut>(handler: F) -> Self
    where
        F: Fn(http::Request<Bytes>) -> Fut + Send + Sync + 'static,
        Fut: Future<Output = http::Response<Bytes>> + Send + 'static,
    {
        Self {
            handler: Some(Arc::new(move |request| Box::pin(handler(request)))),
            ..Self::new("service")
        }
    }
}

/// A queue's consumer (the manifest's `triggers.queues` entry).
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct Consumer {
    /// 1–100 messages per batch; 0 means 10.
    pub batch_size: u32,
    /// How often a message is retried before it is dead; default 3.
    pub retries: Option<u32>,
    /// Delays a retried message that names no delay of its own.
    pub retry_delay: Duration,
    /// The queue dead messages move to; without it they are deleted.
    pub dead_letter: Option<String>,
}

/// Options of [`Runtime::start`].
#[derive(Debug, Clone, Default)]
pub struct Options {
    /// Keeps the state (`state.sqlite` for buckets, KV, queues and vectors; `<name>.sqlite` per
    /// SQLite binding) across runs; `None` keeps everything in memory. Workflow instances always
    /// live in memory.
    pub dir: Option<PathBuf>,
    /// The bindings by name.
    pub bindings: BTreeMap<String, Binding>,
    /// Cron expressions (five fields, UTC) fired at the invocations target.
    pub crons: Vec<String>,
    /// The component in this process that cron fires, queue batches and workflow calls reach;
    /// its workflows run on the runtime's clock.
    pub invocations: Option<Invocations>,
    /// A component's URL (a container's `http://localhost:8080`) that answers
    /// `POST /.opngw/v1/{scheduled,queue,workflow}`, when `invocations` is `None`.
    pub target: Option<String>,
    /// The invocation token sent as a bearer; default `OPNGW_INVOCATION_TOKEN`, else the token
    /// of `invocations`, else a random one (which `invocations` then gets when it has none).
    pub token: Option<String>,
    /// The runtime's time; default the real clock. A virtual clock ([`Clock::new`]) lets tests
    /// move time with [`Clock::advance`] and [`Runtime::drain`].
    pub clock: Option<Clock>,
    /// Where the bindings RPC listens; default `127.0.0.1:0` (a free loopback port). Use
    /// `0.0.0.0:<port>` to serve containers on another network.
    pub addr: Option<String>,
}

/// What one queue batch came to.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct Delivery {
    /// The messages of the batch.
    pub messages: usize,
    /// How many were acknowledged.
    pub acked: usize,
    /// How many were retried (or moved to the dead-letter queue).
    pub retried: usize,
    /// The handler's error, or why the call failed.
    pub error: Option<String>,
}

pub(crate) struct Bound {
    pub name: String,
    pub config: Binding,
    pub sqlite: Option<SqliteDb>,
    pub engine: Option<WorkflowEngine>,
    pub settings: QueueSettings,
    pub email: Option<Outbox>,
}

pub(crate) struct Inner {
    pub clock: Clock,
    pub state: State,
    pub token: String,
    pub url: String,
    pub bindings: BTreeMap<String, Bound>,
    /// Forwards service calls (used by the server's thread only).
    pub service_transport: Transport,
    crons: Vec<Cron>,
    invocations: Option<Invocations>,
    target: Option<String>,
    transport: Transport,
    fired: Mutex<HashMap<String, i64>>,
    pub kick: Notify,
    closed: AtomicBool,
    shutdown: Mutex<Option<oneshot::Sender<()>>>,
    thread: Mutex<Option<std::thread::JoinHandle<()>>>,
}

impl Drop for Inner {
    fn drop(&mut self) {
        if let Some(stop) = self
            .shutdown
            .get_mut()
            .unwrap_or_else(std::sync::PoisonError::into_inner)
            .take()
        {
            let _ = stop.send(());
        }
    }
}

/// A local opngw for development and tests: see the [module](crate::dev). Cheap to clone;
/// clones share the runtime. Dropping the last clone stops the server; [`close`](Runtime::close)
/// also closes the databases.
#[derive(Clone)]
pub struct Runtime(pub(crate) Arc<Inner>);

impl fmt::Debug for Runtime {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("Runtime")
            .field("url", &self.0.url)
            .field("bindings", &self.0.bindings.keys().collect::<Vec<_>>())
            .finish_non_exhaustive()
    }
}

fn config_error(message: impl Into<String>) -> Error {
    Error::configuration(None, "invalid", message)
}

impl From<Fail> for Error {
    fn from(f: Fail) -> Self {
        Error::new(ErrorKind::of_code(&f.code, false), f.code, f.message).with_status(f.status)
    }
}

fn floor_minute(ms: i64) -> i64 {
    ms.div_euclid(60_000) * 60_000
}

impl Runtime {
    /// Opens the runtime's state and serves its bindings RPC (on a thread of its own, so it
    /// needs no async runtime).
    pub fn start(options: Options) -> Result<Self> {
        let clock = options.clock.clone().unwrap_or_else(Clock::real);
        let crons = options
            .crons
            .iter()
            .map(|c| Cron::parse(c))
            .collect::<Result<Vec<_>>>()?;
        let from_env = std::env::var(TOKEN_VARIABLE).ok().filter(|t| !t.is_empty());
        let mut invocations = options.invocations.clone();
        let token = options
            .token
            .clone()
            .filter(|t| !t.is_empty())
            .or_else(|| from_env.clone())
            .or_else(|| {
                invocations
                    .as_ref()
                    .and_then(|i| i.token_value().map(str::to_string))
            })
            .unwrap_or_else(|| {
                let (a, b) = (util::random16(), util::random16());
                util::hex(&[&a[..], &b[..8]].concat())
            });
        if let Some(inv) = invocations.take() {
            invocations = Some(
                if inv.token_value().is_none() && from_env.as_deref() != Some(token.as_str()) {
                    inv.token(token.clone())
                } else {
                    inv
                },
            );
        }
        let state = State::open(options.dir.as_deref(), clock.clone())
            .map_err(|e| config_error(format!("dev: state: {e}")))?;
        let mut opened = Vec::new();
        for (name, b) in &options.bindings {
            if name.is_empty() {
                return Err(config_error("dev: a binding needs a name"));
            }
            let mut sqlite = None;
            match b.kind.as_str() {
                "sqlite" => {
                    let file = b.file.clone().or_else(|| {
                        options
                            .dir
                            .as_ref()
                            .map(|d| d.join(format!("{name}.sqlite")))
                    });
                    sqlite = Some(
                        SqliteDb::open(file.as_deref())
                            .map_err(|e| config_error(format!("dev: binding {name}: {e}")))?,
                    );
                }
                "email" => {
                    if b.destination_address.is_some()
                        && !b.allowed_destination_addresses.is_empty()
                    {
                        return Err(config_error(format!(
                            "dev: binding {name}: destination_address and allowed_destination_addresses exclude each other"
                        )));
                    }
                }
                "vectorize" => {
                    super::vectorize::check_binding(name, b).map_err(config_error)?;
                }
                // browser, stream, media: listed for discovery; their calls answer 501
                // unsupported_in_dev.
                "workflow" | "bucket" | "kv" | "queue" | "service" | "postgres" | "images"
                | "browser" | "stream" | "media" | "realtime" | "analytics_engine" => {}
                other => {
                    return Err(config_error(format!(
                        "dev: binding {name}: kind {other:?} is not served by the dev runtime"
                    )));
                }
            }
            if b.consumer.is_some() && b.kind != "queue" {
                return Err(config_error(format!(
                    "dev: binding {name}: only a queue has a consumer"
                )));
            }
            let c = b.consumer.clone().unwrap_or_default();
            let settings = QueueSettings {
                retries: c.retries.unwrap_or(3),
                retry_delay: c.retry_delay,
                dead_letter: c.dead_letter.filter(|d| !d.is_empty()),
                delivery_delay: b.delivery_delay,
            };
            let outbox = (b.kind == "email").then(|| {
                Outbox::new(
                    name,
                    options.dir.as_ref().map(|d| d.join("email").join(name)),
                )
            });
            opened.push((name.clone(), b.clone(), sqlite, settings, outbox));
        }
        let addr = options.addr.as_deref().unwrap_or("127.0.0.1:0");
        let listener = std::net::TcpListener::bind(addr)
            .map_err(|e| config_error(format!("dev: listen {addr}: {e}")))?;
        let local = listener
            .local_addr()
            .map_err(|e| config_error(format!("dev: listen {addr}: {e}")))?;
        let url = if local.ip().is_unspecified() {
            format!("http://127.0.0.1:{}", local.port())
        } else {
            format!("http://{local}")
        };
        listener
            .set_nonblocking(true)
            .map_err(|e| config_error(format!("dev: listen {addr}: {e}")))?;
        let (stop, stopped) = oneshot::channel();
        let inner = Arc::new_cyclic(|weak: &Weak<Inner>| {
            let bindings = opened
                .into_iter()
                .map(|(name, config, sqlite, settings, email)| {
                    let engine = (config.kind == "workflow")
                        .then(|| engine(weak, &name, &config, &clock, invocations.as_ref()));
                    let bound = Bound {
                        name: name.clone(),
                        config,
                        sqlite,
                        engine,
                        settings,
                        email,
                    };
                    (name, bound)
                })
                .collect();
            Inner {
                clock: clock.clone(),
                state,
                token,
                url,
                bindings,
                service_transport: Transport::new(None),
                crons,
                invocations,
                target: options.target.clone().filter(|t| !t.is_empty()),
                transport: Transport::new(None),
                fired: Mutex::new(HashMap::new()),
                kick: Notify::new(),
                closed: AtomicBool::new(false),
                shutdown: Mutex::new(Some(stop)),
                thread: Mutex::new(None),
            }
        });
        let weak = Arc::downgrade(&inner);
        let thread = std::thread::Builder::new()
            .name("opngw-dev".into())
            .spawn(move || server::serve(weak, listener, stopped))
            .map_err(|e| config_error(format!("dev: server thread: {e}")))?;
        *inner
            .thread
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner) = Some(thread);
        Ok(Self(inner))
    }

    pub(crate) fn lookup(&self, name: &str, kind: &str) -> Res<&Bound> {
        let Some(b) = self.0.bindings.get(name) else {
            return Err(Fail::new(
                404,
                "binding_not_found",
                format!("no binding {name}"),
            ));
        };
        if b.config.kind != kind {
            return Err(Fail::new(
                409,
                "wrong_kind",
                format!("{name} is a {} binding", b.config.kind),
            ));
        }
        Ok(b)
    }

    pub(crate) fn discovery(&self) -> Json {
        let mut out = serde_json::Map::new();
        for (name, b) in &self.0.bindings {
            let mut entry = json!({ "kind": b.config.kind });
            if let Some(e) = &b.engine {
                entry["workflow"] = json!(e.name());
            }
            if b.config.kind == "vectorize" {
                entry["dimensions"] = json!(b.config.dimensions);
                entry["metric"] = json!(b.config.metric.as_deref().unwrap_or("cosine"));
            }
            if b.config.kind == "analytics_engine" {
                entry["dataset"] = json!(super::analytics_engine::dataset(name, &b.config));
            }
            out.insert(name.clone(), entry);
        }
        Json::Object(out)
    }

    pub(crate) fn wake(&self) {
        self.0.kick.notify_one();
    }

    /// The bindings RPC endpoint (`OPNGW_BINDINGS_URL`).
    pub fn url(&self) -> &str {
        &self.0.url
    }

    /// The invocation token the runtime sends (`OPNGW_INVOCATION_TOKEN` of the target).
    pub fn token(&self) -> &str {
        &self.0.token
    }

    /// The runtime's clock.
    pub fn clock(&self) -> &Clock {
        &self.0.clock
    }

    /// The value for `OPNGW_BINDINGS`.
    pub fn bindings_json(&self) -> String {
        self.discovery().to_string()
    }

    /// The variables a component (a container, another process) needs to use the runtime:
    /// `OPNGW_BINDINGS_URL`, `OPNGW_BINDINGS` and `OPNGW_INVOCATION_TOKEN` (e.g. for
    /// [`EnvBuilder::vars`](crate::EnvBuilder::vars)). A container reaches a runtime on the host
    /// through `host.docker.internal`: start it with `addr` `0.0.0.0:<port>` and replace the
    /// host of the URL.
    pub fn environ(&self) -> Vec<(String, String)> {
        vec![
            ("OPNGW_BINDINGS_URL".into(), self.0.url.clone()),
            ("OPNGW_BINDINGS".into(), self.bindings_json()),
            (TOKEN_VARIABLE.into(), self.0.token.clone()),
        ]
    }

    /// An SDK environment whose bindings are the runtime's.
    pub fn env(&self) -> Result<Env> {
        let mut builder = Env::builder()
            .url(self.0.url.clone())
            .vars(std::iter::empty::<(String, String)>());
        for (name, b) in &self.0.bindings {
            let mut c = BindingConfig::new(b.config.kind.clone());
            if b.config.kind == "postgres" {
                c.connection_string = b.config.connection_string.clone();
            }
            builder = builder.binding(name.clone(), c);
        }
        builder.build()
    }

    /// The engine of a workflow binding.
    pub fn workflow(&self, name: &str) -> Option<WorkflowEngine> {
        self.lookup(name, "workflow").ok()?.engine.clone()
    }

    /// Sends an invocation to the target: the `Invocations` in this process or `target`'s URL.
    pub(crate) async fn invoke(
        &self,
        path: &str,
        body: Vec<u8>,
    ) -> std::result::Result<(u16, Vec<u8>), String> {
        let mut headers = HeaderMap::new();
        headers.insert(
            http::header::CONTENT_TYPE,
            HeaderValue::from_static("application/json"),
        );
        headers.insert(
            http::header::AUTHORIZATION,
            HeaderValue::from_str(&format!("Bearer {}", self.0.token))
                .map_err(|e| e.to_string())?,
        );
        if let Some(inv) = &self.0.invocations {
            return match inv.handle(&Method::POST, path, &headers, &body).await {
                Some(r) => Ok((r.status, r.body.to_vec())),
                None => Err(format!("{path} is not an invocation")),
            };
        }
        let Some(target) = &self.0.target else {
            return Err(
                "dev: no invocations target (Options::invocations or Options::target)".into(),
            );
        };
        let mut call = Call::new(
            Method::POST,
            format!("{}{path}", target.trim_end_matches('/')),
            None,
        );
        call.headers = headers;
        call.body = body.into();
        let response = self
            .0
            .transport
            .send(call)
            .await
            .map_err(|e| e.to_string())?;
        let status = response.status().as_u16();
        let data = read_body(response, None).await.map_err(|e| e.to_string())?;
        Ok((status, data.to_vec()))
    }

    /// Fires a cron trigger now, as opngw's scheduler does (`POST /.opngw/v1/scheduled`).
    pub async fn scheduled(&self, cron: &str) -> Result<()> {
        let at = floor_minute(util::unix_millis(self.0.clock.now()));
        self.fire(cron, at)
            .await
            .map_err(|m| Error::new(ErrorKind::Other, "failed", m))
    }

    async fn fire(&self, cron: &str, at_ms: i64) -> std::result::Result<(), String> {
        let body = serde_json::to_vec(&json!({ "cron": cron, "scheduled_time": at_ms }))
            .unwrap_or_default();
        match self.invoke(SCHEDULED_PATH, body).await {
            Err(e) => Err(format!("dev: cron {cron:?}: {e}")),
            Ok((200, _)) => Ok(()),
            Ok((status, reply)) => Err(format!(
                "dev: cron {cron:?}: status {status}: {}",
                String::from_utf8_lossy(&reply)
            )),
        }
    }

    /// Hands one batch of a queue with a consumer to the invocations target, with opngw's
    /// semantics: ids in neither ack nor retry are acknowledged, any answer but 200 retries the
    /// whole batch, a message retried after its last allowed attempt moves to the dead-letter
    /// queue. Without visible messages it returns an empty `Delivery`.
    pub async fn deliver_queue(&self, name: &str) -> Result<Delivery> {
        let b = self.lookup(name, "queue")?;
        let Some(consumer) = &b.config.consumer else {
            return Err(config_error(format!("dev: queue {name} has no consumer")));
        };
        let size = match consumer.batch_size {
            0 => 10,
            n => n.min(100) as usize,
        };
        let messages =
            self.0
                .state
                .queue_pull(name, size, Duration::from_secs(15 * 60), &b.settings)?;
        if messages.is_empty() {
            return Ok(Delivery::default());
        }
        let wire: Vec<Json> = messages.iter().map(|m| m.to_json(false)).collect();
        let body = serde_json::to_vec(&json!({ "version": 1, "queue": name, "messages": wire }))
            .unwrap_or_default();
        let mut delivery = Delivery {
            messages: messages.len(),
            ..Delivery::default()
        };
        let answer = match self.invoke(QUEUE_PATH, body).await {
            Err(e) => Err(e),
            Ok((200, reply)) => match serde_json::from_slice::<Json>(&reply) {
                Ok(a @ Json::Object(_)) => Ok(a),
                _ => Err("the answer is not a queue answer".to_string()),
            },
            Ok((status, reply)) => Err(format!(
                "status {status}: {}",
                String::from_utf8_lossy(&reply)
            )),
        };
        let (mut acks, mut retries) = (Vec::new(), Vec::new());
        match answer {
            Err(e) => {
                delivery.error = Some(e);
                retries = messages
                    .iter()
                    .map(|m| QueueRetry {
                        lease_id: m.lease_id.clone(),
                        delay_seconds: None,
                    })
                    .collect();
            }
            Ok(answer) => {
                delivery.error = answer
                    .get("error")
                    .and_then(Json::as_str)
                    .filter(|e| !e.is_empty())
                    .map(str::to_string);
                let mut retried = Vec::new();
                for r in answer
                    .get("retry")
                    .and_then(Json::as_array)
                    .into_iter()
                    .flatten()
                {
                    let id = r.get("id").and_then(Json::as_str).unwrap_or_default();
                    let Some(m) = messages.iter().find(|m| m.id == id) else {
                        continue;
                    };
                    if retried.contains(&id) {
                        continue;
                    }
                    retried.push(id);
                    retries.push(QueueRetry {
                        lease_id: m.lease_id.clone(),
                        delay_seconds: r.get("delay_seconds").and_then(Json::as_i64),
                    });
                }
                acks = messages
                    .iter()
                    .filter(|m| !retried.contains(&m.id.as_str()))
                    .map(|m| m.lease_id.clone())
                    .collect();
            }
        }
        let (acked, retried) = self.0.state.queue_ack(name, &acks, &retries, &b.settings)?;
        delivery.acked = acked;
        delivery.retried = retried;
        Ok(delivery)
    }

    /// Does the work that is due at the runtime's time, once: cron fires of the current minute,
    /// one batch per queue with a consumer and visible messages, and one call of every due
    /// workflow instance. It returns whether it did anything; a failed fire or batch does not
    /// stop the others, and their errors come back together.
    pub async fn tick(&self) -> Result<bool> {
        let (did, errors) = self.tick_inner().await;
        if errors.is_empty() {
            Ok(did)
        } else {
            Err(Error::new(ErrorKind::Other, "failed", errors.join("; ")))
        }
    }

    async fn tick_inner(&self) -> (bool, Vec<String>) {
        let mut errors = Vec::new();
        let mut did = false;
        let minute = floor_minute(util::unix_millis(self.0.clock.now()));
        for cron in &self.0.crons {
            let last = self
                .0
                .fired
                .lock()
                .unwrap_or_else(std::sync::PoisonError::into_inner)
                .insert(cron.expr().to_string(), minute);
            // The first tick only notes the minute: a fire is due at the start of its minute.
            let Some(last) = last else { continue };
            let mut t = last + 60_000;
            while t <= minute {
                // opngw catches up fires of the last five minutes only.
                if minute - t <= 5 * 60_000 && cron.matches(util::from_unix_millis(t)) {
                    did = true;
                    if let Err(e) = self.fire(cron.expr(), t).await {
                        errors.push(e);
                    }
                }
                t += 60_000;
            }
        }
        for (name, b) in &self.0.bindings {
            if b.config.consumer.is_none() {
                continue;
            }
            match self.deliver_queue(name).await {
                Ok(d) => did |= d.messages > 0,
                Err(e) => errors.push(e.to_string()),
            }
        }
        for b in self.0.bindings.values() {
            if let Some(engine) = &b.engine {
                did |= engine.run_due().await > 0;
            }
        }
        (did, errors)
    }

    /// The earliest time something becomes due (delayed or retried messages of queues with a
    /// consumer, sleeping or retrying workflow instances).
    fn next_due(&self) -> Option<SystemTime> {
        let mut next: Option<SystemTime> = None;
        let mut consider = |t: SystemTime| {
            if next.is_none_or(|n| t < n) {
                next = Some(t);
            }
        };
        for (name, b) in &self.0.bindings {
            if b.config.consumer.is_some() {
                if let Ok(Some(ms)) = self.0.state.queue_next(name) {
                    consider(util::from_unix_millis(ms));
                }
            }
            if let Some(engine) = &b.engine {
                for instance in engine.instances() {
                    let status = instance.status();
                    if status.is_ended()
                        || matches!(status, WorkflowStatus::Paused | WorkflowStatus::Waiting)
                    {
                        continue;
                    }
                    if let Some(t) = instance.next_at() {
                        consider(t);
                    }
                }
            }
        }
        next
    }

    /// Does all work until nothing is left but waits for events and future cron fires: it
    /// ticks, and on a virtual clock moves the clock to the next delayed message, retry or
    /// sleep. On the real clock it stops when nothing is due now. `max_ticks` bounds the loop
    /// (0 means 10,000).
    pub async fn drain(&self, max_ticks: usize) -> Result<()> {
        let max_ticks = if max_ticks == 0 { 10_000 } else { max_ticks };
        let mut errors = Vec::new();
        let fail =
            |errors: Vec<String>| Err(Error::new(ErrorKind::Other, "failed", errors.join("; ")));
        for _ in 0..max_ticks {
            let (did, errs) = self.tick_inner().await;
            errors.extend(errs);
            if did {
                continue;
            }
            let now = self.0.clock.now();
            match self.next_due() {
                Some(next) if self.0.clock.is_virtual() && next > now => self.0.clock.set(next),
                _ => {
                    return if errors.is_empty() {
                        Ok(())
                    } else {
                        fail(errors)
                    };
                }
            }
        }
        errors.push(format!(
            "dev: drain did not settle within {max_ticks} ticks"
        ));
        fail(errors)
    }

    /// Ticks every 250 ms (and at once after a send, a new instance or an event) until the
    /// runtime is closed: what opngw's control plane and runners do, in this process.
    pub async fn run(&self) {
        while !self.0.closed.load(Ordering::SeqCst) {
            if let Err(e) = self.tick().await {
                eprintln!("opngw dev: {e}");
            }
            let _ = tokio::time::timeout(Duration::from_millis(250), self.0.kick.notified()).await;
        }
    }

    /// Runs [`run`](Runtime::run) in a task of the current tokio runtime; it ends with
    /// [`close`](Runtime::close).
    pub fn spawn(&self) -> tokio::task::JoinHandle<()> {
        let runtime = self.clone();
        tokio::spawn(async move { runtime.run().await })
    }

    /// Stops the server and the loop of [`run`](Runtime::run) and closes the databases.
    pub fn close(&self) -> Result<()> {
        if self.0.closed.swap(true, Ordering::SeqCst) {
            return Ok(());
        }
        self.0.kick.notify_one();
        if let Some(stop) = self
            .0
            .shutdown
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner)
            .take()
        {
            let _ = stop.send(());
        }
        let thread = self
            .0
            .thread
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner)
            .take();
        if let Some(thread) = thread {
            if thread.thread().id() != std::thread::current().id() {
                let _ = thread.join();
            }
        }
        for b in self.0.bindings.values() {
            if let Some(db) = &b.sqlite {
                db.db.close();
            }
        }
        self.0.state.db.close();
        Ok(())
    }
}

fn engine(
    weak: &Weak<Inner>,
    name: &str,
    b: &Binding,
    clock: &Clock,
    invocations: Option<&Invocations>,
) -> WorkflowEngine {
    let workflow = b
        .workflow
        .clone()
        .filter(|w| !w.is_empty())
        .unwrap_or_else(|| name.to_string());
    let options = WorkflowEngineOptions {
        name: Some(workflow.clone()),
        retries: b.retries,
        clock: Some(clock.clone()),
    };
    if let Some(wf) = invocations.and_then(|i| i.workflow_for(&workflow)) {
        return WorkflowEngine::new(wf, options);
    }
    let weak = weak.clone();
    WorkflowEngine::with_caller(
        move |body| {
            let weak = weak.clone();
            async move {
                let Some(inner) = weak.upgrade() else {
                    return Err("the dev runtime is closed".to_string());
                };
                Runtime(inner).invoke(WORKFLOW_PATH, body).await
            }
        },
        options,
    )
}
