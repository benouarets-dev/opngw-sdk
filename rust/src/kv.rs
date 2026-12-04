//! KV namespaces (kind `kv`), like Workers KV (opngw ADR-0090).
//!
//! Values by key with metadata and an expiration, listed in the order of their bytes. Reads are
//! strongly consistent on opngw (one database per namespace); `cache_ttl` lets the runner's
//! proxy keep a value that long.
//!
//! ```no_run
//! # async fn demo(env: opngw::Env) -> opngw::Result<()> {
//! use std::time::Duration;
//! use opngw::{OptionalExt, kv::PutOptions};
//!
//! let config = env.kv("config")?;
//! config.put("flags", r#"{"beta":true}"#, PutOptions { expiration_ttl: Some(Duration::from_secs(3600)), ..Default::default() }).await?;
//! let flags: serde_json::Value = config.get("flags", Default::default()).await?.json()?; // KeyNotFound when missing
//! let maybe = config.get("other", Default::default()).await.optional()?;
//! # Ok(()) }
//! ```

use std::fmt;
use std::sync::Arc;
use std::time::{Duration, SystemTime};

use bytes::Bytes;
use http::Method;
use serde_json::Value as Json;

use crate::env::{BindingConfig, Env};
use crate::error::{Error, OptionalExt, Result};
use crate::rpc::{Call, decode_json, read_body, send_ok};
use crate::util;

const MAX_KEY: usize = 512;
const MAX_VALUE: usize = 2 << 20;
const MAX_METADATA: usize = 1024;
const METADATA_HEADER: &str = "x-opngw-kv-metadata";
const EXPIRATION_HEADER: &str = "x-opngw-kv-expiration";

/// A stored value with its metadata.
#[derive(Debug, Clone, PartialEq)]
pub struct KvValue {
    /// The value.
    pub value: Bytes,
    /// The JSON stored with the value; `None` without.
    pub metadata: Option<Json>,
    /// When the key expires; `None` without.
    pub expiration: Option<SystemTime>,
}

impl KvValue {
    /// The value as UTF-8 text.
    pub fn text(&self) -> Result<String> {
        String::from_utf8(self.value.to_vec())
            .map_err(|e| Error::invalid(None, "the value is not UTF-8").with_source(e))
    }

    /// The value as JSON.
    pub fn json<T: serde::de::DeserializeOwned>(&self) -> Result<T> {
        serde_json::from_slice(&self.value).map_err(|e| {
            Error::invalid(None, format!("the value is not the expected JSON: {e}")).with_source(e)
        })
    }
}

/// Options of [`Kv::get`].
#[derive(Debug, Clone, Default)]
pub struct GetOptions {
    /// At least 30 s: the runner's proxy may serve the value (or its absence) from its cache that
    /// long.
    pub cache_ttl: Option<Duration>,
}

/// Options of [`Kv::put`].
#[derive(Debug, Clone, Default)]
pub struct PutOptions {
    /// When the key expires (at least 60 s ahead).
    pub expiration: Option<SystemTime>,
    /// How long the key lives (at least 60 s).
    pub expiration_ttl: Option<Duration>,
    /// Any JSON value, at most 1024 bytes as JSON.
    pub metadata: Option<Json>,
}

/// Options of [`Kv::list`].
#[derive(Debug, Clone, Default)]
pub struct ListOptions {
    /// Only keys with this prefix.
    pub prefix: Option<String>,
    /// Continues a listing.
    pub cursor: Option<String>,
    /// 1–1000 (default 1000).
    pub limit: Option<u32>,
}

/// One key of a list.
#[derive(Debug, Clone, PartialEq)]
pub struct KvKey {
    /// The key.
    pub name: String,
    /// When it expires.
    pub expiration: Option<SystemTime>,
    /// Its metadata.
    pub metadata: Option<Json>,
}

/// A page of keys; `cursor` continues it while not `list_complete`.
#[derive(Debug, Clone, PartialEq)]
pub struct KvList {
    /// The keys, in the order of their bytes.
    pub keys: Vec<KvKey>,
    /// Whether this is the last page.
    pub list_complete: bool,
    /// Continues the listing.
    pub cursor: Option<String>,
}

fn epoch(value: Option<&Json>) -> Option<SystemTime> {
    match value? {
        Json::Number(n) => n
            .as_i64()
            .or_else(|| n.as_f64().map(|f| f as i64))
            .map(util::from_unix_secs),
        Json::String(s) => s.parse().ok().map(util::from_unix_secs),
        _ => None,
    }
}

/// A KV namespace binding. Cheap to clone.
#[derive(Clone)]
pub struct Kv {
    env: Env,
    name: Arc<str>,
    config: Arc<BindingConfig>,
}

impl fmt::Debug for Kv {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "Kv({:?})", self.name)
    }
}

impl Kv {
    pub(crate) fn new(env: Env, name: &str, config: BindingConfig) -> Self {
        Self {
            env,
            name: name.into(),
            config: Arc::new(config),
        }
    }

    /// The binding's name.
    pub fn name(&self) -> &str {
        &self.name
    }

    fn b(&self) -> Option<&str> {
        Some(&self.name)
    }

    fn url(&self, rest: &str, query: &[(&str, Option<String>)]) -> Result<String> {
        Ok(format!(
            "{}/v1/kv/{}/{rest}{}",
            self.env.base_url(self.b(), Some(&self.config))?,
            util::percent_encode(&self.name, &[]),
            util::query(query)
        ))
    }

    fn key_path(&self, key: &str) -> Result<String> {
        if key.is_empty() {
            return Err(Error::invalid(self.b(), "a key is not empty"));
        }
        if key.contains('\0') {
            return Err(Error::invalid(self.b(), "a key has no NUL"));
        }
        if key.len() > MAX_KEY {
            return Err(Error::too_large(self.b(), "a key has at most 512 bytes"));
        }
        Ok(format!("values/{}", util::percent_encode(key, &[])))
    }

    /// Reads a value; a missing or expired key is [`ErrorKind::KeyNotFound`](crate::ErrorKind::KeyNotFound)
    /// (use [`OptionalExt::optional`] for an `Option`).
    pub async fn get(&self, key: &str, options: GetOptions) -> Result<KvValue> {
        let path = self.key_path(key)?;
        let mut query = None;
        if let Some(ttl) = options.cache_ttl {
            if ttl.as_secs() < 30 {
                return Err(Error::invalid(self.b(), "cache_ttl is at least 30 seconds"));
            }
            query = Some(ttl.as_secs().to_string());
        }
        let mut call = Call::new(
            Method::GET,
            self.url(&path, &[("cache_ttl", query)])?,
            self.b(),
        );
        call.key = true;
        let response = send_ok(self.env.transport(), call).await?;
        let header = |name: &str| {
            response
                .headers()
                .get(name)
                .and_then(|v| v.to_str().ok())
                .map(str::to_string)
        };
        let metadata = header(METADATA_HEADER)
            .and_then(|raw| util::percent_decode(&raw))
            .and_then(|text| serde_json::from_str(&text).ok());
        let expiration = header(EXPIRATION_HEADER)
            .and_then(|s| s.parse().ok())
            .map(util::from_unix_secs);
        let value = read_body(response, self.b()).await?;
        Ok(KvValue {
            value,
            metadata,
            expiration,
        })
    }

    /// Reads up to 100 keys at once (Workers KV's `get` with an array of keys), concurrently;
    /// a missing or expired key maps to `None`, any other error fails the call.
    pub async fn get_many(
        &self,
        keys: &[&str],
        options: GetOptions,
    ) -> Result<std::collections::HashMap<String, Option<KvValue>>> {
        if keys.len() > 100 {
            return Err(Error::invalid(self.b(), "get_many takes at most 100 keys"));
        }
        let tasks: Vec<_> = keys
            .iter()
            .map(|key| {
                let (kv, key, options) = (self.clone(), key.to_string(), options.clone());
                tokio::spawn(async move {
                    let value = kv.get(&key, options).await.optional();
                    (key, value)
                })
            })
            .collect();
        let mut out = std::collections::HashMap::with_capacity(keys.len());
        for task in tasks {
            let (key, value) = task
                .await
                .map_err(|e| Error::unavailable(self.b(), format!("a read failed: {e}")))?;
            out.insert(key, value?);
        }
        Ok(out)
    }

    /// Stores `value` (at most 2 MiB) under `key`; the last write wins.
    pub async fn put(&self, key: &str, value: impl Into<Bytes>, options: PutOptions) -> Result<()> {
        let path = self.key_path(key)?;
        let value: Bytes = value.into();
        if value.len() > MAX_VALUE {
            return Err(Error::too_large(self.b(), "a value has at most 2 MiB"));
        }
        let url = self.url(
            &path,
            &[
                (
                    "expiration",
                    options.expiration.map(|t| util::unix_secs(t).to_string()),
                ),
                (
                    "expiration_ttl",
                    options.expiration_ttl.map(|d| d.as_secs().to_string()),
                ),
            ],
        )?;
        let mut call = Call::new(Method::PUT, url, self.b())
            .header("content-type", "application/octet-stream")?;
        if let Some(m) = &options.metadata {
            let text = serde_json::to_string(m).unwrap_or_default();
            if text.len() > MAX_METADATA {
                return Err(Error::too_large(
                    self.b(),
                    "metadata has at most 1024 bytes as JSON",
                ));
            }
            call = call.header(METADATA_HEADER, &util::percent_encode(&text, &[]))?;
        }
        call.body = value.into();
        let response = send_ok(self.env.transport(), call).await?;
        read_body(response, self.b()).await?;
        Ok(())
    }

    /// Removes `key`; a missing key is no error.
    pub async fn delete(&self, key: &str) -> Result<()> {
        let url = self.url(&self.key_path(key)?, &[])?;
        let response = send_ok(
            self.env.transport(),
            Call::new(Method::DELETE, url, self.b()),
        )
        .await?;
        read_body(response, self.b()).await?;
        Ok(())
    }

    /// A page of keys in the order of their bytes.
    pub async fn list(&self, options: &ListOptions) -> Result<KvList> {
        if let Some(l) = options.limit {
            if !(1..=1000).contains(&l) {
                return Err(Error::invalid(self.b(), "limit is 1 to 1000"));
            }
        }
        let url = self.url(
            "keys",
            &[
                ("prefix", options.prefix.clone()),
                ("cursor", options.cursor.clone()),
                ("limit", options.limit.map(|l| l.to_string())),
            ],
        )?;
        let response = send_ok(self.env.transport(), Call::new(Method::GET, url, self.b())).await?;
        let body: Json = decode_json(response, self.b()).await?;
        let keys = body
            .get("keys")
            .and_then(Json::as_array)
            .map(|keys| {
                keys.iter()
                    .map(|k| KvKey {
                        name: k
                            .get("name")
                            .and_then(Json::as_str)
                            .unwrap_or_default()
                            .to_string(),
                        expiration: epoch(k.get("expiration")),
                        metadata: k.get("metadata").filter(|m| !m.is_null()).cloned(),
                    })
                    .collect()
            })
            .unwrap_or_default();
        Ok(KvList {
            keys,
            list_complete: body
                .get("list_complete")
                .and_then(Json::as_bool)
                .unwrap_or(false),
            cursor: body
                .get("cursor")
                .and_then(Json::as_str)
                .filter(|c| !c.is_empty())
                .map(str::to_string),
        })
    }
}
