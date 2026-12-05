//! PostgreSQL bindings (kind `postgres`), like Hyperdrive (opngw ADR-0083).
//!
//! The binding hands your driver the connection through the pooling bindings proxy; no driver is
//! bundled:
//!
//! ```ignore
//! let info = env.postgres("db")?.info(Role::App).await?;
//! // tokio-postgres
//! let (client, conn) = tokio_postgres::connect(&info.connection_string, tokio_postgres::NoTls).await?;
//! // sqlx
//! let pool = sqlx::PgPool::connect(&info.connection_string).await?;
//! ```
//!
//! The proxy pools by transaction: session state (`SET` without `LOCAL`, `LISTEN`, advisory locks
//! across transactions, temporary tables) does not survive between transactions, and a client
//! that prepares named statements keeps its server connection for the rest of its session.
//! tokio-postgres' `query_typed` and `simple_query`, and sqlx with
//! `PgConnectOptions::statement_cache_capacity(0)` plus `.persistent(false)` queries, stay
//! pooled.

use std::fmt;
use std::sync::Arc;

use http::Method;
use serde_json::Value as Json;

use crate::env::{BindingConfig, Env, password_variable};
use crate::error::{Error, Result};
use crate::rpc::{Call, decode_json, send_ok};
use crate::util;

/// Which role a connection uses.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq, Hash)]
pub enum Role {
    /// The application role (row-level security applies).
    #[default]
    App,
    /// The owner role, for migrations.
    Owner,
}

impl Role {
    fn as_str(self) -> &'static str {
        match self {
            Role::App => "app",
            Role::Owner => "owner",
        }
    }
}

/// Everything a PostgreSQL driver needs.
#[derive(Clone, PartialEq, Eq)]
pub struct ConnInfo {
    /// A `postgres://` URL, which tokio-postgres (`Config::from_str`) and sqlx
    /// (`PgConnectOptions::from_str`, `PgPool::connect`) take as it is.
    pub connection_string: String,
    /// The host.
    pub host: String,
    /// The port.
    pub port: u16,
    /// The database.
    pub database: String,
    /// The role.
    pub user: String,
    /// Its password.
    pub password: String,
}

impl fmt::Debug for ConnInfo {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("ConnInfo")
            .field("host", &self.host)
            .field("port", &self.port)
            .field("database", &self.database)
            .field("user", &self.user)
            .finish_non_exhaustive()
    }
}

impl ConnInfo {
    /// The values in libpq's key/value form (`host=… port=… dbname=… user=… password=…
    /// sslmode=disable`), quoted where needed; tokio-postgres reads this form too.
    pub fn key_value(&self) -> String {
        let q = |v: &str| {
            if !v.is_empty() && !v.contains([' ', '\'', '\\']) {
                v.to_string()
            } else {
                format!("'{}'", v.replace('\\', "\\\\").replace('\'', "\\'"))
            }
        };
        format!(
            "host={} port={} dbname={} user={} password={} sslmode=disable",
            q(&self.host),
            self.port,
            q(&self.database),
            q(&self.user),
            q(&self.password)
        )
    }
}

/// Reads a `postgres://` (or `postgresql://`) URL into its parts.
pub fn parse_connection_string(connection_string: &str) -> Result<ConnInfo> {
    let bad = || {
        Error::invalid(
            None,
            "not a PostgreSQL connection string (postgres://user:password@host:port/database)",
        )
    };
    let rest = connection_string
        .strip_prefix("postgres://")
        .or_else(|| connection_string.strip_prefix("postgresql://"))
        .ok_or_else(bad)?;
    let end = rest.find(['/', '?', '#']).unwrap_or(rest.len());
    let (authority, tail) = rest.split_at(end);
    let (userinfo, hostport) = match authority.rfind('@') {
        Some(i) => (&authority[..i], &authority[i + 1..]),
        None => ("", authority),
    };
    let (user, password) = userinfo.split_once(':').unwrap_or((userinfo, ""));
    let (host, port) = if let Some(h) = hostport.strip_prefix('[') {
        let (h, p) = h.split_once(']').ok_or_else(bad)?;
        (h, p.strip_prefix(':'))
    } else {
        match hostport.rsplit_once(':') {
            Some((h, p)) => (h, Some(p)),
            None => (hostport, None),
        }
    };
    if host.is_empty() {
        return Err(bad());
    }
    let port = match port {
        None | Some("") => 5432,
        Some(p) => p.parse().map_err(|_| {
            Error::invalid(None, "the port of the connection string is not a number")
        })?,
    };
    let path = tail.strip_prefix('/').unwrap_or("");
    let database = path.split(['?', '#']).next().unwrap_or("");
    let decode = |s: &str| util::percent_decode(s).ok_or_else(bad);
    Ok(ConnInfo {
        connection_string: connection_string.to_string(),
        host: host.to_string(),
        port,
        database: decode(database)?,
        user: decode(user)?,
        password: decode(password)?,
    })
}

/// Keeps the proxy's connection string when it reads back to the same values (it may carry
/// parameters of its own); builds a correctly escaped one otherwise.
fn conn_info(
    host: &str,
    port: u16,
    database: &str,
    user: &str,
    password: &str,
    given: Option<&str>,
) -> ConnInfo {
    if let Some(given) = given {
        if let Ok(p) = parse_connection_string(given) {
            if (
                p.host.as_str(),
                p.database.as_str(),
                p.user.as_str(),
                p.password.as_str(),
            ) == (host, database, user, password)
            {
                return ConnInfo { port, ..p };
            }
        }
    }
    let netloc = if host.contains(':') {
        format!("[{host}]")
    } else {
        host.to_string()
    };
    // The environment's network is private; the proxy answers SSLRequest with N.
    let url = format!(
        "postgres://{}:{}@{netloc}:{port}/{}?sslmode=disable",
        util::percent_encode(user, &[]),
        util::percent_encode(password, &[]),
        util::percent_encode(database, &[])
    );
    ConnInfo {
        connection_string: url,
        host: host.to_string(),
        port,
        database: database.to_string(),
        user: user.to_string(),
        password: password.to_string(),
    }
}

/// A PostgreSQL binding. Cheap to clone; answers are kept per role for the [`Env`].
#[derive(Clone)]
pub struct Postgres {
    env: Env,
    name: Arc<str>,
    config: Arc<BindingConfig>,
    password: Option<String>,
    local: Option<ConnInfo>,
}

impl fmt::Debug for Postgres {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "Postgres({:?})", self.name)
    }
}

impl Postgres {
    pub(crate) fn new(env: Env, name: &str, config: BindingConfig) -> Result<Self> {
        let local = match &config.connection_string {
            Some(c) => Some(parse_connection_string(c).map_err(|e| {
                Error::configuration(Some(name), "invalid", e.message().to_string())
            })?),
            None => None,
        };
        let password = config
            .password
            .clone()
            .or_else(|| env.var(&password_variable(name)))
            .filter(|p| !p.is_empty());
        Ok(Self {
            env,
            name: name.into(),
            config: Arc::new(config),
            password,
            local,
        })
    }

    /// The binding's name.
    pub fn name(&self) -> &str {
        &self.name
    }

    /// The role's connection string.
    pub async fn connection_string(&self, role: Role) -> Result<String> {
        Ok(self.info(role).await?.connection_string)
    }

    /// The connection values of a role.
    ///
    /// For the application role they come from the environment without a call when
    /// `OPNGW_BINDINGS` describes the entry and `OPNGW_BINDING_<NAME>_PASSWORD` is set (always so
    /// for an application's own instance); otherwise, and for the owner role, from the proxy
    /// (`GET /v1/postgres/{name}?role=`). Answers are kept; errors are not.
    pub async fn info(&self, role: Role) -> Result<ConnInfo> {
        if let Some(local) = &self.local {
            return Ok(local.clone());
        }
        let key = (self.name.to_string(), role.as_str());
        if let Some(found) = self
            .env
            .inner
            .postgres
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner)
            .get(&key)
        {
            return Ok(found.clone());
        }
        let c = &self.config;
        let info = match (role, &c.host, &c.database, &c.user, &self.password) {
            (Role::App, Some(h), Some(d), Some(u), Some(p)) => {
                conn_info(h, c.port.unwrap_or(5432), d, u, p, None)
            }
            _ => self.fetch(role).await?,
        };
        self.env
            .inner
            .postgres
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner)
            .insert(key, info.clone());
        Ok(info)
    }

    async fn fetch(&self, role: Role) -> Result<ConnInfo> {
        let b = Some(&*self.name);
        let url = format!(
            "{}/v1/postgres/{}?role={}",
            self.env.base_url(b, Some(&self.config))?,
            util::percent_encode(&self.name, &[]),
            role.as_str()
        );
        let response = send_ok(self.env.transport(), Call::new(Method::GET, url, b)).await?;
        let body: Json = decode_json(response, b).await?;
        let text = |k: &str| body.get(k).and_then(Json::as_str).filter(|s| !s.is_empty());
        let given = text("connection_string");
        match (text("host"), text("database"), text("user")) {
            (Some(h), Some(d), Some(u)) => {
                let port = match body.get("port") {
                    Some(Json::Number(n)) => n.as_u64().and_then(|p| u16::try_from(p).ok()),
                    Some(Json::String(s)) => s.parse().ok(),
                    _ => None,
                }
                .unwrap_or(5432);
                Ok(conn_info(
                    h,
                    port,
                    d,
                    u,
                    text("password").unwrap_or_default(),
                    given,
                ))
            }
            _ => parse_connection_string(given.unwrap_or_default()).map_err(|_| {
                Error::unavailable(b, "the proxy's answer has no usable connection values")
            }),
        }
    }
}

// --- claims for row-level security (opngw ADR-0129) ----------------------------------------------

/// The setting that carries the claims: `auth.uid()`, `auth.role()` and `auth.jwt()` read it.
pub const CLAIMS_SETTING: &str = "request.jwt.claims";

/// The claims of an identity [`verify_identity`](crate::identity::verify_identity) returned:
/// `sub`, `role: "authenticated"`, `auth_method`, `scopes`, `permissions`, and `iss`, `tenant`,
/// `organization`, `key_id` and `client_id` when the identity has them. Never build claims from
/// the unverified header.
#[cfg(feature = "identity")]
pub fn identity_claims(identity: &crate::identity::Identity) -> serde_json::Map<String, Json> {
    fn put(claims: &mut serde_json::Map<String, Json>, name: &str, value: Option<&str>) {
        if let Some(v) = value.filter(|v| !v.is_empty()) {
            claims.insert(name.into(), v.into());
        }
    }
    let mut claims = serde_json::Map::new();
    claims.insert("sub".into(), identity.subject.as_str().into());
    claims.insert("role".into(), "authenticated".into());
    put(&mut claims, "iss", identity.issuer.as_deref());
    claims.insert("auth_method".into(), identity.auth_method.as_str().into());
    put(&mut claims, "tenant", identity.tenant.as_deref());
    put(
        &mut claims,
        "organization",
        identity.organization.as_deref(),
    );
    claims.insert("scopes".into(), identity.scopes.clone().into());
    claims.insert("permissions".into(), identity.permissions.clone().into());
    put(&mut claims, "key_id", identity.key_id.as_deref());
    put(&mut claims, "client_id", identity.client_id.as_deref());
    claims
}

/// `SELECT set_config('request.jwt.claims', $1, true)` and its parameter, the claims as JSON
/// text: run it first in a transaction, then its queries see the claims (local to the
/// transaction, safe with the proxy's pool).
///
/// ```ignore
/// let mut tx = pool.begin().await?; // sqlx
/// let (sql, params) = opngw::postgres::claims_statement(&identity_claims(&identity));
/// sqlx::query(&sql).bind(&params[0]).execute(&mut *tx).await?;
/// ```
pub fn claims_statement(claims: &serde_json::Map<String, Json>) -> (String, Vec<String>) {
    (
        format!("SELECT set_config('{CLAIMS_SETTING}', $1, true)"),
        vec![Json::Object(claims.clone()).to_string()],
    )
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn connection_strings() {
        let p = parse_connection_string(
            "postgres://shop_app:app%20p%40ss%2Fword@db:5433/shop?sslmode=disable",
        )
        .unwrap();
        assert_eq!(
            (p.host.as_str(), p.port, p.database.as_str()),
            ("db", 5433, "shop")
        );
        assert_eq!(
            (p.user.as_str(), p.password.as_str()),
            ("shop_app", "app p@ss/word")
        );
        let v6 = parse_connection_string("postgresql://u@[::1]/d").unwrap();
        assert_eq!(
            (v6.host.as_str(), v6.port, v6.password.as_str()),
            ("::1", 5432, "")
        );
        assert!(parse_connection_string("mysql://x@y/z").is_err());
        assert!(parse_connection_string("postgres://u@h:x/d").is_err());

        // The proxy's string with an unescaped password does not read back: rebuilt escaped.
        let info = conn_info(
            "db",
            5432,
            "shop",
            "shop_app",
            "app p@ss/word",
            Some("postgres://shop_app:app p@ss/word@db:5432/shop"),
        );
        assert_eq!(
            info.connection_string,
            "postgres://shop_app:app%20p%40ss%2Fword@db:5432/shop?sslmode=disable"
        );
        let kept = conn_info(
            "db",
            5432,
            "shop",
            "u",
            "pw",
            Some("postgres://u:pw@db:5432/shop?application_name=x"),
        );
        assert_eq!(
            kept.connection_string,
            "postgres://u:pw@db:5432/shop?application_name=x"
        );
        let v6 = conn_info("::1", 5432, "d", "u", "p", None);
        assert!(v6.connection_string.contains("@[::1]:5432/"));
        assert_eq!(
            info.key_value(),
            "host=db port=5432 dbname=shop user=shop_app password='app p@ss/word' sslmode=disable"
        );
        assert!(!format!("{info:?}").contains("p@ss"));
    }

    #[tokio::test]
    async fn app_role_from_the_environment() {
        let env = Env::builder()
            .vars([
                ("OPNGW_BINDINGS", r#"{"db":{"kind":"postgres","host":"db","port":5432,"database":"shop","user":"shop_app"}}"#),
                ("OPNGW_BINDING_DB_PASSWORD", "s3cret"),
            ])
            .build()
            .unwrap();
        let info = env.postgres("db").unwrap().info(Role::App).await.unwrap();
        assert_eq!(
            info.connection_string,
            "postgres://shop_app:s3cret@db:5432/shop?sslmode=disable"
        );
        // The owner role needs the proxy, which is not configured.
        let owner = env
            .postgres("db")
            .unwrap()
            .info(Role::Owner)
            .await
            .unwrap_err();
        assert_eq!(owner.code(), "not_configured");
        let local = Env::builder()
            .vars([("X", "y")])
            .binding(
                "db",
                BindingConfig {
                    connection_string: Some("postgres://u:p@localhost/app".into()),
                    ..BindingConfig::new("postgres")
                },
            )
            .build()
            .unwrap();
        assert_eq!(
            local
                .postgres("db")
                .unwrap()
                .info(Role::Owner)
                .await
                .unwrap()
                .user,
            "u"
        );
    }

    #[test]
    fn claims_statement_shape() {
        assert_eq!(CLAIMS_SETTING, "request.jwt.claims");
        let mut claims = serde_json::Map::new();
        claims.insert("sub".into(), "u-1".into());
        claims.insert("role".into(), "authenticated".into());
        let (sql, params) = claims_statement(&claims);
        assert_eq!(sql, "SELECT set_config('request.jwt.claims', $1, true)");
        assert_eq!(params.len(), 1);
        let back: serde_json::Value = serde_json::from_str(&params[0]).unwrap();
        assert_eq!(
            back,
            serde_json::json!({ "sub": "u-1", "role": "authenticated" })
        );
    }

    #[cfg(feature = "identity")]
    #[test]
    fn claims_of_an_identity() {
        use crate::identity::Identity;
        let identity = Identity {
            subject: "u-1".into(),
            auth_method: "oauth".into(),
            issuer: Some("https://login.example".into()),
            tenant: Some("acme".into()),
            organization: Some("org-1".into()),
            client_id: Some("web".into()),
            scopes: vec!["orders:read".into()],
            permissions: vec!["admin".into()],
            token_id: Some("jti-1".into()),
            ..Default::default()
        };
        assert_eq!(
            Json::Object(identity_claims(&identity)),
            serde_json::json!({
                "sub": "u-1",
                "role": "authenticated",
                "iss": "https://login.example",
                "auth_method": "oauth",
                "tenant": "acme",
                "organization": "org-1",
                "scopes": ["orders:read"],
                "permissions": ["admin"],
                "client_id": "web"
            })
        );
        let key = Identity {
            subject: "key:k1".into(),
            auth_method: "api_key".into(),
            key_id: Some("k1".into()),
            ..Default::default()
        };
        assert_eq!(
            Json::Object(identity_claims(&key)),
            serde_json::json!({
                "sub": "key:k1",
                "role": "authenticated",
                "auth_method": "api_key",
                "scopes": [],
                "permissions": [],
                "key_id": "k1"
            })
        );
    }
}
