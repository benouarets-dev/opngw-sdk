//! The environment's bindings: `OPNGW_BINDINGS_URL` and `OPNGW_BINDINGS` (opngw ADR-0083).

use std::collections::{BTreeMap, HashMap};
use std::fmt;
use std::sync::{Arc, Mutex, RwLock};
use std::time::Duration;

use http::Method;
use serde_json::Value as Json;

use crate::browser::Browser;
use crate::bucket::Bucket;
use crate::durable_object::DurableObjectNamespace;
use crate::email_binding::EmailBinding;
use crate::error::{Error, ErrorKind, Result};
use crate::images::ImagesBinding;
use crate::kv::Kv;
use crate::media::MediaBinding;
use crate::postgres::{ConnInfo, Postgres};
use crate::queue::Queue;
use crate::rpc::{Call, Transport, decode_json, send_ok};
use crate::service::Service;
use crate::sqlite::Sqlite;
use crate::stream::StreamBinding;
use crate::vectorize::VectorizeIndex;
use crate::workflow_binding::WorkflowBinding;

/// The kinds of bindings this SDK knows; a newer runner may send others.
pub const KINDS: [&str; 16] = [
    "sqlite",
    "bucket",
    "postgres",
    "service",
    "kv",
    "queue",
    "workflow",
    "durable_object",
    "email",
    "vectorize",
    "images",
    "browser",
    "stream",
    "media",
    "realtime",
    "analytics_engine",
];

/// How one binding is reached: an entry of `OPNGW_BINDINGS`.
///
/// `kind` alone uses the bindings RPC, which is what the runner injects. The other fields are for
/// local development and tests; their JSON names are those of the other SDKs, so one local
/// configuration serves all of them.
#[derive(Clone, Default, PartialEq, Eq)]
pub struct BindingConfig {
    /// `sqlite`, `bucket`, `postgres`, `service`, `kv`, `queue`, `workflow`, `durable_object`,
    /// `email`, `vectorize`, `images`, `browser`, `stream`, `media`.
    pub kind: String,
    /// Overrides the bindings RPC endpoint (`OPNGW_BINDINGS_URL`) for this binding.
    pub url: Option<String>,
    /// PostgreSQL: the application role's host, which `OPNGW_BINDINGS` carries.
    pub host: Option<String>,
    /// PostgreSQL: the application role's port.
    pub port: Option<u16>,
    /// PostgreSQL: the database.
    pub database: Option<String>,
    /// PostgreSQL: the application role.
    pub user: Option<String>,
    /// PostgreSQL: the application role's password (else `OPNGW_BINDING_<NAME>_PASSWORD`).
    pub password: Option<String>,
    /// A PostgreSQL server reached directly (`postgres://user:password@host:port/database`).
    pub connection_string: Option<String>,
    /// A database node's SQLite query API reached directly (ADR-0064) …
    pub query_url: Option<String>,
    /// … with its bearer token.
    pub token: Option<String>,
    /// A service binding to a server reached directly (`http://localhost:8081`).
    pub target: Option<String>,
    /// A Durable Object namespace: its class …
    pub class_name: Option<String>,
    /// … the component whose class it is …
    pub component: Option<String>,
    /// … where it runs (`isolate` or `container`) …
    pub runtime: Option<String>,
    /// … and its storage key, from which ids are computed (ADR-0121 §6).
    pub unique_key: Option<String>,
    /// The workflow component a workflow binding starts instances of.
    pub workflow: Option<String>,
    /// The dataset an Analytics Engine binding writes into (opngw ADR-0140).
    pub dataset: Option<String>,
    /// A SQLite binding on a local file (`:memory:` for an in-memory database), for development
    /// and tests. Served by the dev runtime (feature `dev`); refused without it.
    pub file: Option<String>,
    /// An in-memory bucket, KV namespace or queue, for development and tests. Served by the dev
    /// runtime (feature `dev`); refused without it.
    pub memory: bool,
}

impl BindingConfig {
    /// A configuration of that kind that uses the bindings RPC.
    pub fn new(kind: impl Into<String>) -> Self {
        Self {
            kind: kind.into(),
            ..Self::default()
        }
    }

    /// Reads one entry of `OPNGW_BINDINGS` (or of `GET /v1/bindings`).
    pub fn from_json(name: &str, value: &Json) -> Result<Self> {
        let obj = value
            .as_object()
            .filter(|o| o.get("kind").is_some_and(Json::is_string));
        let Some(v) = obj else {
            return Err(Error::configuration(
                Some(name),
                "invalid",
                "OPNGW_BINDINGS: the entry has no kind or is not valid",
            ));
        };
        let text = |key: &str| {
            v.get(key)
                .and_then(Json::as_str)
                .filter(|s| !s.is_empty())
                .map(str::to_string)
        };
        Ok(Self {
            kind: text("kind").unwrap_or_default(),
            url: text("url"),
            host: text("host"),
            port: v
                .get("port")
                .and_then(Json::as_u64)
                .and_then(|p| u16::try_from(p).ok()),
            database: text("database"),
            user: text("user"),
            password: None,
            connection_string: text("connectionString"),
            query_url: text("queryUrl"),
            token: text("token"),
            target: text("target"),
            class_name: text("class_name"),
            component: text("component"),
            runtime: text("runtime"),
            unique_key: text("unique_key"),
            workflow: text("workflow"),
            dataset: text("dataset"),
            file: text("file"),
            memory: v.get("memory") == Some(&Json::Bool(true)),
        })
    }
}

impl fmt::Debug for BindingConfig {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        let mut d = f.debug_struct("BindingConfig");
        d.field("kind", &self.kind);
        for (k, v) in [
            ("url", &self.url),
            ("host", &self.host),
            ("database", &self.database),
            ("user", &self.user),
            ("query_url", &self.query_url),
            ("target", &self.target),
            ("class_name", &self.class_name),
            ("component", &self.component),
            ("runtime", &self.runtime),
            ("unique_key", &self.unique_key),
            ("workflow", &self.workflow),
            ("dataset", &self.dataset),
            ("file", &self.file),
        ] {
            if let Some(v) = v {
                d.field(k, v);
            }
        }
        if let Some(p) = self.port {
            d.field("port", &p);
        }
        for (k, set) in [
            ("password", self.password.is_some()),
            ("connection_string", self.connection_string.is_some()),
            ("token", self.token.is_some()),
        ] {
            if set {
                d.field(k, &"<redacted>");
            }
        }
        d.finish()
    }
}

/// Parses the value of `OPNGW_BINDINGS`: `{"<name>": {"kind": …}, …}`.
pub fn parse_bindings(text: &str) -> Result<BTreeMap<String, BindingConfig>> {
    let raw: Json = serde_json::from_str(text).unwrap_or(Json::Null);
    let Some(map) = raw.as_object() else {
        return Err(Error::configuration(
            None,
            "invalid",
            "OPNGW_BINDINGS is not a JSON object",
        ));
    };
    map.iter()
        .map(|(name, v)| Ok((name.clone(), BindingConfig::from_json(name, v)?)))
        .collect()
}

/// The variable of a PostgreSQL entry's password: `OPNGW_BINDING_<NAME>_PASSWORD`.
pub fn password_variable(name: &str) -> String {
    format!(
        "OPNGW_BINDING_{}_PASSWORD",
        name.replace(['-', '.'], "_").to_uppercase()
    )
}

/// The bindings of an environment. Cheap to clone and safe for concurrent use; every clone
/// shares one connection pool.
///
/// ```no_run
/// # async fn demo() -> opngw::Result<()> {
/// let env = opngw::Env::from_env()?; // OPNGW_BINDINGS_URL, OPNGW_BINDINGS
/// let rows = env.sqlite("cache")?.prepare("select 1 as n").all().await?;
/// # Ok(()) }
/// ```
#[derive(Clone)]
pub struct Env {
    pub(crate) inner: Arc<Inner>,
}

pub(crate) struct Inner {
    url: Option<String>,
    vars: Option<HashMap<String, String>>,
    configs: RwLock<BTreeMap<String, BindingConfig>>,
    pub(crate) transport: Transport,
    pub(crate) postgres: Mutex<HashMap<(String, &'static str), ConnInfo>>,
}

/// Builds an [`Env`] with settings of its own; see [`Env::builder`].
#[derive(Default)]
pub struct EnvBuilder {
    url: Option<String>,
    vars: Option<HashMap<String, String>>,
    bindings: Vec<(String, BindingConfig)>,
    timeout: Option<Duration>,
}

impl EnvBuilder {
    /// Overrides `OPNGW_BINDINGS_URL`.
    pub fn url(mut self, url: impl Into<String>) -> Self {
        self.url = Some(url.into());
        self
    }

    /// Reads `OPNGW_BINDINGS_URL`, `OPNGW_BINDINGS` and the password variables from these
    /// variables instead of the process environment.
    pub fn vars<I, K, V>(mut self, vars: I) -> Self
    where
        I: IntoIterator<Item = (K, V)>,
        K: Into<String>,
        V: Into<String>,
    {
        self.vars = Some(
            vars.into_iter()
                .map(|(k, v)| (k.into(), v.into()))
                .collect(),
        );
        self
    }

    /// Adds (or overrides) a binding of `OPNGW_BINDINGS`.
    pub fn binding(mut self, name: impl Into<String>, config: BindingConfig) -> Self {
        self.bindings.push((name.into(), config));
        self
    }

    /// Bounds how long a call waits for the answer's head (default: no limit; bodies stream).
    pub fn timeout(mut self, timeout: Duration) -> Self {
        self.timeout = Some(timeout);
        self
    }

    /// Builds the environment; it makes no call. Fails only when `OPNGW_BINDINGS` is not valid.
    pub fn build(self) -> Result<Env> {
        let var = |name: &str| match &self.vars {
            Some(vars) => vars.get(name).cloned(),
            None => std::env::var(name).ok(),
        };
        let url = self
            .url
            .clone()
            .or_else(|| var("OPNGW_BINDINGS_URL"))
            .filter(|u| !u.is_empty());
        let mut configs = BTreeMap::new();
        if let Some(text) = var("OPNGW_BINDINGS").filter(|t| !t.trim().is_empty()) {
            configs = parse_bindings(&text)?;
        }
        for (name, config) in self.bindings {
            configs.insert(name, config);
        }
        Ok(Env {
            inner: Arc::new(Inner {
                url,
                vars: self.vars,
                configs: RwLock::new(configs),
                transport: Transport::new(self.timeout),
                postgres: Mutex::new(HashMap::new()),
            }),
        })
    }
}

impl Env {
    /// The environment's bindings from `OPNGW_BINDINGS_URL` and `OPNGW_BINDINGS`.
    ///
    /// It makes no call; a binding that is not there fails when it is asked for.
    pub fn from_env() -> Result<Self> {
        EnvBuilder::default().build()
    }

    /// An environment with settings of its own (URL, bindings, variables, timeout).
    pub fn builder() -> EnvBuilder {
        EnvBuilder::default()
    }

    /// The bindings RPC endpoint.
    pub fn url(&self) -> Option<&str> {
        self.inner.url.as_deref()
    }

    /// The names of the configured bindings, sorted.
    pub fn names(&self) -> Vec<String> {
        self.configs().keys().cloned().collect()
    }

    /// The configuration of a binding.
    pub fn config(&self, name: &str) -> Option<BindingConfig> {
        self.configs().get(name).cloned()
    }

    /// The kind of a binding.
    pub fn kind(&self, name: &str) -> Option<String> {
        self.configs().get(name).map(|c| c.kind.clone())
    }

    fn configs(&self) -> std::sync::RwLockReadGuard<'_, BTreeMap<String, BindingConfig>> {
        self.inner
            .configs
            .read()
            .unwrap_or_else(std::sync::PoisonError::into_inner)
    }

    pub(crate) fn var(&self, name: &str) -> Option<String> {
        match &self.inner.vars {
            Some(vars) => vars.get(name).cloned(),
            None => std::env::var(name).ok(),
        }
    }

    pub(crate) fn transport(&self) -> &Transport {
        &self.inner.transport
    }

    /// The RPC endpoint of a binding, without a trailing slash.
    pub(crate) fn base_url(
        &self,
        name: Option<&str>,
        config: Option<&BindingConfig>,
    ) -> Result<String> {
        let url = config
            .and_then(|c| c.url.as_deref())
            .or(self.inner.url.as_deref());
        match url {
            Some(u) => Ok(u.trim_end_matches('/').to_string()),
            None => Err(Error::configuration(
                name,
                "not_configured",
                "OPNGW_BINDINGS_URL is not set; outside opngw, configure the binding locally \
                 (Env::builder() or an OPNGW_BINDINGS entry with connectionString, queryUrl or target)",
            )),
        }
    }

    /// Asks the proxy for its bindings (`GET /v1/bindings`) and adds those not configured yet.
    ///
    /// Useful where `OPNGW_BINDINGS` is missing; an application's own PostgreSQL instance is only
    /// in `OPNGW_BINDINGS`, never in the answer.
    pub async fn discover(&self) -> Result<()> {
        let url = format!("{}/v1/bindings", self.base_url(None, None)?);
        let response = send_ok(self.transport(), Call::new(Method::GET, url, None)).await?;
        let listing: Json = decode_json(response, None).await?;
        let Some(found) = listing.get("bindings").and_then(Json::as_object) else {
            return Ok(());
        };
        let mut parsed = Vec::new();
        for (name, v) in found {
            parsed.push((name.clone(), BindingConfig::from_json(name, v)?));
        }
        let mut configs = self
            .inner
            .configs
            .write()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        for (name, config) in parsed {
            configs.entry(name).or_insert(config);
        }
        Ok(())
    }

    /// The configuration of a binding of that kind, or the error for a missing binding or
    /// another kind.
    pub(crate) fn binding(&self, name: &str, kind: &str) -> Result<BindingConfig> {
        let configs = self.configs();
        let Some(config) = configs.get(name) else {
            let message = if configs.is_empty() {
                "no binding of that name; this environment has no bindings (OPNGW_BINDINGS is not set)"
                    .to_string()
            } else {
                let known: Vec<&str> = configs.keys().map(String::as_str).collect();
                format!(
                    "no binding of that name; this environment has {}",
                    known.join(", ")
                )
            };
            return Err(
                Error::new(ErrorKind::BindingNotFound, "binding_not_found", message)
                    .with_binding(Some(name)),
            );
        };
        if config.kind != kind {
            return Err(Error::new(
                ErrorKind::WrongKind,
                "wrong_kind",
                format!("it is a {} binding, not {kind}", config.kind),
            )
            .with_binding(Some(name)));
        }
        if config.file.is_some() || config.memory {
            drop(configs);
            return self.serve_local(name);
        }
        Ok(config.clone())
    }

    /// Serves a binding configured with `file` or `memory` on a dev runtime of its own (once per
    /// environment) and points the binding at it.
    #[cfg(feature = "dev")]
    fn serve_local(&self, name: &str) -> Result<BindingConfig> {
        let mut configs = self
            .inner
            .configs
            .write()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        let Some(config) = configs.get_mut(name) else {
            return Err(Error::new(
                ErrorKind::BindingNotFound,
                "binding_not_found",
                "no binding of that name",
            )
            .with_binding(Some(name)));
        };
        if config.file.is_some() || config.memory {
            let url = crate::dev::serve_local(name, config)
                .map_err(|m| Error::configuration(Some(name), "unsupported", m))?;
            config.url = Some(url);
            config.file = None;
            config.memory = false;
        }
        Ok(config.clone())
    }

    #[cfg(not(feature = "dev"))]
    fn serve_local(&self, name: &str) -> Result<BindingConfig> {
        Err(Error::configuration(
            Some(name),
            "unsupported",
            "local files and in-memory bindings need the dev runtime: the crate feature `dev` of opngw-sdk",
        ))
    }

    /// The SQLite binding of that name (like D1).
    pub fn sqlite(&self, name: &str) -> Result<Sqlite> {
        Ok(Sqlite::new(
            self.clone(),
            name,
            self.binding(name, "sqlite")?,
        ))
    }

    /// The bucket binding of that name (like R2).
    pub fn bucket(&self, name: &str) -> Result<Bucket> {
        Ok(Bucket::new(
            self.clone(),
            name,
            self.binding(name, "bucket")?,
        ))
    }

    /// The PostgreSQL binding of that name (like Hyperdrive).
    pub fn postgres(&self, name: &str) -> Result<Postgres> {
        Postgres::new(self.clone(), name, self.binding(name, "postgres")?)
    }

    /// The KV namespace of that name (like Workers KV).
    pub fn kv(&self, name: &str) -> Result<Kv> {
        Ok(Kv::new(self.clone(), name, self.binding(name, "kv")?))
    }

    /// The queue of that name (like Cloudflare Queues).
    pub fn queue(&self, name: &str) -> Result<Queue> {
        Ok(Queue::new(self.clone(), name, self.binding(name, "queue")?))
    }

    /// The workflow binding of that name (like a Cloudflare Workflows binding).
    pub fn workflow(&self, name: &str) -> Result<WorkflowBinding> {
        Ok(WorkflowBinding::new(
            self.clone(),
            name,
            self.binding(name, "workflow")?,
        ))
    }

    /// The email binding of that name (opngw ADR-0108 §8, like Cloudflare's `send_email`).
    pub fn email(&self, name: &str) -> Result<EmailBinding> {
        Ok(EmailBinding::new(
            self.clone(),
            name,
            self.binding(name, "email")?,
        ))
    }

    /// The images binding of that name (opngw ADR-0131, like Cloudflare's `images` binding).
    pub fn images(&self, name: &str) -> Result<ImagesBinding> {
        Ok(ImagesBinding::new(
            self.clone(),
            name,
            self.binding(name, "images")?,
        ))
    }

    /// The vector index of that name (opngw ADR-0126, like a Cloudflare Vectorize binding).
    pub fn vectorize(&self, name: &str) -> Result<VectorizeIndex> {
        Ok(VectorizeIndex::new(
            self.clone(),
            name,
            self.binding(name, "vectorize")?,
        ))
    }

    /// The headless browser of that name (opngw ADR-0130, like Cloudflare's browser binding).
    pub fn browser(&self, name: &str) -> Result<Browser> {
        Ok(Browser::new(
            self.clone(),
            name,
            self.binding(name, "browser")?,
        ))
    }

    /// The stream binding of that name (opngw ADR-0131 §7, like Cloudflare's `stream` binding).
    pub fn stream(&self, name: &str) -> Result<StreamBinding> {
        Ok(StreamBinding::new(
            self.clone(),
            name,
            self.binding(name, "stream")?,
        ))
    }

    /// The media binding of that name (opngw ADR-0131 §7, like Cloudflare's `media` binding).
    pub fn media(&self, name: &str) -> Result<MediaBinding> {
        Ok(MediaBinding::new(
            self.clone(),
            name,
            self.binding(name, "media")?,
        ))
    }

    /// The realtime binding of that name (opngw ADR-0156 §4): TURN credentials, SFU calls and
    /// meetings.
    pub fn realtime(&self, name: &str) -> Result<crate::realtime::RealtimeBinding> {
        Ok(crate::realtime::RealtimeBinding::new(
            self.clone(),
            name,
            self.binding(name, "realtime")?,
        ))
    }

    /// The Analytics Engine dataset of that name (opngw ADR-0140): `write_data_point` and
    /// `flush`. Each call returns a dataset with its own points not yet sent; keep one.
    pub fn analytics_engine(
        &self,
        name: &str,
    ) -> Result<crate::analytics_engine::AnalyticsEngineDataset> {
        Ok(crate::analytics_engine::AnalyticsEngineDataset::new(
            self.clone(),
            name,
            self.binding(name, "analytics_engine")?,
        ))
    }

    /// The service binding of that name (like a Workers service binding).
    pub fn service(&self, name: &str) -> Result<Service> {
        Service::new(self.clone(), name, self.binding(name, "service")?)
    }

    /// The Durable Object namespace of that name (opngw ADR-0091, ADR-0121), whether its class
    /// runs in an isolate or in a class host (see [`durable_object`](crate::durable_object)).
    /// A missing binding is [`ErrorKind::BindingNotFound`], another kind
    /// [`ErrorKind::WrongKind`], one without `unique_key` [`ErrorKind::Configuration`].
    pub fn durable_object(&self, name: &str) -> Result<DurableObjectNamespace> {
        DurableObjectNamespace::new(self.clone(), name, self.binding(name, "durable_object")?)
    }
}

impl fmt::Debug for Env {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("Env")
            .field("url", &self.inner.url)
            .field("bindings", &self.names())
            .finish()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn bindings_from_variables() {
        let env = Env::builder()
            .vars([
                ("OPNGW_BINDINGS_URL", "http://opngw-bindings/"),
                (
                    "OPNGW_BINDINGS",
                    r#"{"cache":{"kind":"sqlite"},"db":{"kind":"postgres","host":"db","port":5432,"database":"shop","user":"shop_app"},"rooms":{"kind":"durable_object","class_name":"Room","component":"chat"},"local":{"kind":"sqlite","file":":memory:"}}"#,
                ),
            ])
            .binding("extra", BindingConfig::new("kv"))
            .build()
            .unwrap();
        assert_eq!(env.url(), Some("http://opngw-bindings/"));
        assert_eq!(env.names(), ["cache", "db", "extra", "local", "rooms"]);
        assert_eq!(env.config("db").unwrap().port, Some(5432));
        assert!(env.sqlite("cache").is_ok());
        assert_eq!(
            env.bucket("cache").unwrap_err().kind(),
            ErrorKind::WrongKind
        );
        let missing = env.kv("nope").unwrap_err();
        assert_eq!(missing.kind(), ErrorKind::BindingNotFound);
        assert!(missing.message().contains("cache, db, extra"));
        // No unique_key: a runner before agent 0.1.6.
        let e = env.durable_object("rooms").unwrap_err();
        assert_eq!(
            (e.kind(), e.code()),
            (ErrorKind::Configuration, "not_configured")
        );
        assert_eq!(
            env.durable_object("cache").unwrap_err().kind(),
            ErrorKind::WrongKind
        );
        // A local target: served by the dev runtime (feature `dev`), refused without it.
        if cfg!(feature = "dev") {
            assert!(env.sqlite("local").is_ok());
            assert!(env.config("local").unwrap().url.is_some());
        } else {
            assert_eq!(
                env.sqlite("local").unwrap_err().kind(),
                ErrorKind::Configuration
            );
        }
        assert_eq!(env.base_url(None, None).unwrap(), "http://opngw-bindings");
        assert_eq!(
            password_variable("my-db.x"),
            "OPNGW_BINDING_MY_DB_X_PASSWORD"
        );
    }

    #[test]
    fn invalid_configuration() {
        let bad = Env::builder()
            .vars([("OPNGW_BINDINGS", "[1]")])
            .build()
            .unwrap_err();
        assert_eq!(bad.kind(), ErrorKind::Configuration);
        let bad = Env::builder()
            .vars([("OPNGW_BINDINGS", r#"{"x":{}}"#)])
            .build()
            .unwrap_err();
        assert_eq!(bad.binding(), Some("x"));
        let env = Env::builder().vars([("A", "b")]).build().unwrap();
        assert!(env.names().is_empty());
        assert_eq!(
            env.base_url(Some("x"), None).unwrap_err().code(),
            "not_configured"
        );
        let redacted = format!(
            "{:?}",
            BindingConfig {
                token: Some("secret".into()),
                ..BindingConfig::new("sqlite")
            }
        );
        assert!(!redacted.contains("secret"));
    }
}
