//! Analytics Engine bindings (opngw ADR-0140): data points written into a dataset of the tenant,
//! like Cloudflare Workers Analytics Engine's `analytics_engine_datasets`. Data is read with the
//! control plane's SQL API, never through the binding.
//!
//! `write_data_point` is fire-and-forget: it checks the point with Cloudflare's limits, then
//! sends it in the background together with the other points written meanwhile (at most 250 per
//! request). Failed sends are logged to standard error, never returned. [`flush`] waits for
//! everything written so far. The background sends run on the current Tokio runtime (or, outside
//! one, on a thread of their own).
//!
//! ```no_run
//! # async fn demo(env: opngw::Env) -> opngw::Result<()> {
//! use opngw::DataPoint;
//! let events = env.analytics_engine("events")?;
//! events.write_data_point(DataPoint::new().index("user-1").blob("GET").double(12.5))?;
//! events.flush().await;
//! # Ok(())
//! # }
//! ```
//!
//! [`flush`]: AnalyticsEngineDataset::flush

use std::fmt;
use std::sync::{Arc, Mutex, PoisonError};

use http::Method;
use serde_json::{Map, Value as Json, json};
use tokio::sync::Notify;

use crate::env::{BindingConfig, Env};
use crate::error::{Error, Result};
use crate::rpc::{Call, send_ok};
use crate::util;

/// Cloudflare's limits.
const MAX_BLOBS: usize = 20;
const MAX_DOUBLES: usize = 20;
const MAX_INDEXES: usize = 1;
const MAX_INDEX_BYTES: usize = 96;
const MAX_BLOB_BYTES: usize = 16_000;
/// Data points of one request.
const MAX_POINTS: usize = 250;

/// A blob or an index: text, bytes or nothing (stored as `""`).
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub enum Blob {
    /// A string.
    Text(String),
    /// Binary data, stored as its UTF-8 decoding with replacement characters.
    Bytes(Vec<u8>),
    /// `null`.
    #[default]
    Null,
}

impl Blob {
    /// The size that counts against the limits: UTF-8 bytes or the binary length.
    fn size(&self) -> usize {
        match self {
            Blob::Text(s) => s.len(),
            Blob::Bytes(b) => b.len(),
            Blob::Null => 0,
        }
    }

    fn wire(&self) -> Json {
        match self {
            Blob::Text(s) => json!(s),
            Blob::Bytes(b) => json!({ "base64": util::base64_encode(b) }),
            Blob::Null => Json::Null,
        }
    }
}

impl From<&str> for Blob {
    fn from(value: &str) -> Self {
        Blob::Text(value.to_owned())
    }
}

impl From<String> for Blob {
    fn from(value: String) -> Self {
        Blob::Text(value)
    }
}

impl From<Vec<u8>> for Blob {
    fn from(value: Vec<u8>) -> Self {
        Blob::Bytes(value)
    }
}

impl From<&[u8]> for Blob {
    fn from(value: &[u8]) -> Self {
        Blob::Bytes(value.to_vec())
    }
}

impl<T: Into<Blob>> From<Option<T>> for Blob {
    fn from(value: Option<T>) -> Self {
        value.map_or(Blob::Null, Into::into)
    }
}

/// One data point, like Cloudflare's `AnalyticsEngineDataPoint`: up to 20 blobs (16,000 bytes
/// together), 20 doubles and one index (96 bytes).
#[derive(Clone, Debug, Default, PartialEq)]
pub struct DataPoint {
    /// `blob1`…`blob20`.
    pub blobs: Option<Vec<Blob>>,
    /// `double1`…`double20`; finite numbers.
    pub doubles: Option<Vec<f64>>,
    /// `index1`, the sampling key.
    pub indexes: Option<Vec<Blob>>,
}

impl DataPoint {
    /// An empty data point.
    pub fn new() -> Self {
        Self::default()
    }

    /// Adds a blob.
    pub fn blob(mut self, value: impl Into<Blob>) -> Self {
        self.blobs.get_or_insert_with(Vec::new).push(value.into());
        self
    }

    /// Adds a double.
    pub fn double(mut self, value: f64) -> Self {
        self.doubles.get_or_insert_with(Vec::new).push(value);
        self
    }

    /// Adds an index.
    pub fn index(mut self, value: impl Into<Blob>) -> Self {
        self.indexes.get_or_insert_with(Vec::new).push(value.into());
        self
    }
}

/// Checks a point with Cloudflare's limits and messages; its JSON for the bindings RPC.
fn check(point: &DataPoint) -> std::result::Result<Json, String> {
    let blobs = point.blobs.as_deref().unwrap_or_default();
    let doubles = point.doubles.as_deref().unwrap_or_default();
    let indexes = point.indexes.as_deref().unwrap_or_default();
    if doubles.len() > MAX_DOUBLES {
        return Err(format!(
            "writeDataPoint(): Maximum of {MAX_DOUBLES} doubles supported."
        ));
    }
    if blobs.len() > MAX_BLOBS {
        return Err(format!(
            "writeDataPoint(): Maximum of {MAX_BLOBS} blobs supported."
        ));
    }
    if indexes.len() > MAX_INDEXES {
        return Err(format!(
            "writeDataPoint(): Maximum of {MAX_INDEXES} indexes supported."
        ));
    }
    if blobs.iter().map(Blob::size).sum::<usize>() > MAX_BLOB_BYTES {
        return Err(format!(
            "writeDataPoint(): Cumulative size of blobs exceeds {MAX_BLOB_BYTES} bytes)."
        ));
    }
    if indexes.first().is_some_and(|i| i.size() > MAX_INDEX_BYTES) {
        return Err(format!(
            "writeDataPoint(): Size of indexes[0] exceeds {MAX_INDEX_BYTES} bytes)."
        ));
    }
    if doubles.iter().any(|d| !d.is_finite()) {
        return Err("writeDataPoint(): doubles are finite numbers".to_owned());
    }
    let mut out = Map::new();
    if let Some(b) = &point.blobs {
        out.insert("blobs".into(), b.iter().map(Blob::wire).collect());
    }
    if let Some(d) = &point.doubles {
        out.insert("doubles".into(), json!(d));
    }
    if let Some(i) = &point.indexes {
        out.insert("indexes".into(), i.iter().map(Blob::wire).collect());
    }
    Ok(Json::Object(out))
}

#[derive(Default)]
struct Pending {
    points: Vec<Json>,
    /// A drain is scheduled or sending.
    running: bool,
}

struct Shared {
    env: Env,
    name: Arc<str>,
    config: BindingConfig,
    pending: Mutex<Pending>,
    idle: Notify,
}

impl Shared {
    async fn send(&self, points: Vec<Json>) -> Result<()> {
        let b = Some(&*self.name);
        let url = format!(
            "{}/v1/analytics_engine/{}/write",
            self.env.base_url(b, Some(&self.config))?,
            util::percent_encode(&self.name, &[])
        );
        let call = Call::new(Method::POST, url, b).json(&json!({ "data_points": points }));
        send_ok(self.env.transport(), call).await.map(drop)
    }

    async fn drain(self: Arc<Self>) {
        // Let the rest of the caller's turn write its points first.
        tokio::task::yield_now().await;
        loop {
            let batch: Vec<Json> = {
                let mut p = self.pending.lock().unwrap_or_else(PoisonError::into_inner);
                if p.points.is_empty() {
                    p.running = false;
                    self.idle.notify_waiters();
                    return;
                }
                let n = p.points.len().min(MAX_POINTS);
                p.points.drain(..n).collect()
            };
            let n = batch.len();
            if let Err(e) = self.send(batch).await {
                eprintln!(
                    "opngw: analytics engine {}: {n} data points not written: {e}",
                    self.name
                );
            }
        }
    }
}

/// An Analytics Engine dataset. Cheap to clone; clones share the points not yet sent.
#[derive(Clone)]
pub struct AnalyticsEngineDataset {
    shared: Arc<Shared>,
}

impl fmt::Debug for AnalyticsEngineDataset {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "AnalyticsEngineDataset({:?})", self.shared.name)
    }
}

impl AnalyticsEngineDataset {
    pub(crate) fn new(env: Env, name: &str, config: BindingConfig) -> Self {
        Self {
            shared: Arc::new(Shared {
                env,
                name: name.into(),
                config,
                pending: Mutex::new(Pending::default()),
                idle: Notify::new(),
            }),
        }
    }

    /// The binding's name.
    pub fn name(&self) -> &str {
        &self.shared.name
    }

    /// Checks the point (an [`ErrorKind::Invalid`](crate::ErrorKind::Invalid) error with
    /// Cloudflare's message) and sends it in the background; failed sends are logged.
    pub fn write_data_point(&self, point: DataPoint) -> Result<()> {
        let wire = check(&point).map_err(|m| Error::invalid(Some(&self.shared.name), m))?;
        let start = {
            let mut p = self
                .shared
                .pending
                .lock()
                .unwrap_or_else(PoisonError::into_inner);
            p.points.push(wire);
            !std::mem::replace(&mut p.running, true)
        };
        if start {
            let shared = Arc::clone(&self.shared);
            match tokio::runtime::Handle::try_current() {
                Ok(handle) => {
                    handle.spawn(shared.drain());
                }
                Err(_) => {
                    std::thread::spawn(move || match tokio::runtime::Builder::new_current_thread()
                        .enable_all()
                        .build()
                    {
                        Ok(rt) => rt.block_on(shared.drain()),
                        Err(e) => {
                            eprintln!("opngw: analytics engine {}: cannot send: {e}", shared.name);
                            let mut p = shared
                                .pending
                                .lock()
                                .unwrap_or_else(PoisonError::into_inner);
                            p.points.clear();
                            p.running = false;
                            shared.idle.notify_waiters();
                        }
                    });
                }
            }
        }
        Ok(())
    }

    /// Waits until every point written so far is sent (or its failure logged).
    pub async fn flush(&self) {
        loop {
            let mut notified = std::pin::pin!(self.shared.idle.notified());
            notified.as_mut().enable();
            if !self
                .shared
                .pending
                .lock()
                .unwrap_or_else(PoisonError::into_inner)
                .running
            {
                return;
            }
            notified.await;
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn wire_encoding() {
        let p = DataPoint::new()
            .blob("a")
            .blob(Blob::Null)
            .blob(b"hi".to_vec())
            .double(1.5)
            .index(None::<String>);
        assert_eq!(
            check(&p).unwrap(),
            json!({"blobs": ["a", null, {"base64": "aGk="}], "doubles": [1.5], "indexes": [null]})
        );
        assert_eq!(check(&DataPoint::new()).unwrap(), json!({}));
    }
}
