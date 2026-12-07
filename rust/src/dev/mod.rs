//! A local opngw for development and tests (feature `dev`): SQLite bindings on files or in
//! memory, buckets with conditions, ranges, metadata and versions, KV with expiration, queues
//! with consumers, retries and dead-letter queues, a workflow engine, cron, service and
//! PostgreSQL bindings, email bindings that keep their messages as `.eml` files, vector indexes
//! like Vectorize (exhaustive search), images bindings (low fidelity: headers read, images
//! passed through), browser, stream and media bindings listed (their calls answer 501
//! `unsupported_in_dev`), all behind a bindings RPC server (version 1), so the SDK
//! in this process ([`Runtime::env`]), any other SDK, or a container ([`Runtime::environ`]) uses
//! it unchanged.
//!
//! The state lives in one SQLite database (`<dir>/state.sqlite`, or memory), with the same
//! tables as the dev runtimes of the other SDKs, so one state file serves them all.
//!
//! ```no_run
//! # async fn demo() -> opngw::Result<()> {
//! use std::collections::BTreeMap;
//! use opngw::dev::{Binding, Options, Runtime};
//!
//! let runtime = Runtime::start(Options {
//!     bindings: BTreeMap::from([
//!         ("db".to_string(), Binding::new("sqlite")),
//!         ("files".to_string(), Binding::new("bucket")),
//!     ]),
//!     ..Default::default()
//! })?;
//! let env = runtime.env()?;
//! env.bucket("files")?.put("a.txt", "hello", Default::default()).await?;
//! runtime.drain(0).await?;
//! runtime.close()?;
//! # Ok(()) }
//! ```
//!
//! With the feature on, bindings configured with `file` (SQLite) or `memory` (bucket, KV,
//! queue) are served on a runtime of their own for the life of the process.

mod analytics_engine;
mod bucket;
mod cron;
mod email;
mod email_send;
mod images;
mod kv;
mod local;
mod queue;
mod runtime;
mod server;
mod sqlite;
mod state;
mod vectorize;
mod workflows;

pub use cron::Cron;
pub use runtime::{Binding, Consumer, Delivery, Options, Runtime, ServiceHandler};
pub use workflows::{
    Clock, RunOptions, WorkflowEngine, WorkflowEngineOptions, WorkflowInstance, WorkflowStatus,
    WorkflowStep,
};

pub(crate) use local::serve_local;

use crate::util;

/// An answer of the bindings RPC that is not a success.
#[derive(Debug)]
pub(crate) struct Fail {
    pub status: u16,
    pub code: String,
    pub message: String,
    pub headers: Vec<(&'static str, String)>,
}

impl Fail {
    pub fn new(status: u16, code: &str, message: impl Into<String>) -> Self {
        Self {
            status,
            code: code.to_string(),
            message: message.into(),
            headers: Vec::new(),
        }
    }

    pub fn header(mut self, name: &'static str, value: impl Into<String>) -> Self {
        self.headers.push((name, value.into()));
        self
    }
}

impl From<rusqlite::Error> for Fail {
    fn from(e: rusqlite::Error) -> Self {
        Fail::new(502, "unavailable", e.to_string())
    }
}

pub(crate) type Res<T> = std::result::Result<T, Fail>;

pub(crate) fn invalid(message: impl Into<String>) -> Fail {
    Fail::new(400, "invalid", message)
}

/// 16 random bytes in hex (version and lease ids).
pub(crate) fn random_id() -> String {
    util::hex(&util::random16())
}

/// A random UUID (message and instance ids).
pub(crate) fn uuid4() -> String {
    let mut b = util::random16();
    b[6] = (b[6] & 0x0f) | 0x40;
    b[8] = (b[8] & 0x3f) | 0x80;
    let h = util::hex(&b);
    format!(
        "{}-{}-{}-{}-{}",
        &h[..8],
        &h[8..12],
        &h[12..16],
        &h[16..20],
        &h[20..]
    )
}

/// The entity tag of a body: the first 16 bytes of its SHA-256, in hex (as every SDK's dev
/// runtime computes it).
pub(crate) fn etag_of(body: &[u8]) -> String {
    util::hex(&util::sha256(body)[..16])
}
