//! The runtime's store of buckets, KV and queues: one SQLite database.

use std::ops::{Deref, DerefMut};
use std::path::{Path, PathBuf};
use std::sync::{Mutex, MutexGuard};
use std::time::Duration;

use rusqlite::Connection;

use super::workflows::Clock;
use super::{Fail, Res};
use crate::util;

/// Buckets (every version of every object), KV namespaces, queues and vector indexes (vectors as
/// little-endian 32-bit floats). The same tables in every SDK's dev runtime, so one state file
/// serves them all.
pub(crate) const STATE_SCHEMA: &str = "
CREATE TABLE IF NOT EXISTS objects (
  seq INTEGER PRIMARY KEY AUTOINCREMENT,
  bucket TEXT NOT NULL, key TEXT NOT NULL, version_id TEXT,
  latest INTEGER NOT NULL, delete_marker INTEGER NOT NULL,
  body BLOB, size INTEGER NOT NULL, etag TEXT NOT NULL, uploaded INTEGER NOT NULL,
  http_metadata TEXT NOT NULL, custom_metadata TEXT NOT NULL);
CREATE INDEX IF NOT EXISTS objects_key ON objects (bucket, key, seq);
CREATE TABLE IF NOT EXISTS kv (
  namespace TEXT NOT NULL, key TEXT NOT NULL, value BLOB NOT NULL, metadata TEXT,
  expiration INTEGER, PRIMARY KEY (namespace, key));
CREATE TABLE IF NOT EXISTS messages (
  seq INTEGER PRIMARY KEY AUTOINCREMENT, queue TEXT NOT NULL, id TEXT NOT NULL UNIQUE,
  body BLOB NOT NULL, content_type TEXT NOT NULL, attempts INTEGER NOT NULL,
  enqueued_at INTEGER NOT NULL, visible_at INTEGER NOT NULL, lease TEXT, lease_until INTEGER);
CREATE INDEX IF NOT EXISTS messages_queue ON messages (queue, visible_at, seq);
CREATE TABLE IF NOT EXISTS vector_indexes (
  name TEXT PRIMARY KEY, dimensions INTEGER, mutation INTEGER NOT NULL DEFAULT 0,
  processed_at INTEGER);
CREATE TABLE IF NOT EXISTS vectors (
  vector_index TEXT NOT NULL, id TEXT NOT NULL, namespace TEXT, vector BLOB NOT NULL,
  metadata TEXT, PRIMARY KEY (vector_index, id));
";

/// One SQLite connection, serialized; closed by [`Db::close`].
pub(crate) struct Db(Mutex<Option<Connection>>);

pub(crate) struct DbGuard<'a>(MutexGuard<'a, Option<Connection>>);

impl Deref for DbGuard<'_> {
    type Target = Connection;
    fn deref(&self) -> &Connection {
        self.0.as_ref().expect("checked when locked")
    }
}

impl DerefMut for DbGuard<'_> {
    fn deref_mut(&mut self) -> &mut Connection {
        self.0.as_mut().expect("checked when locked")
    }
}

impl Db {
    /// Opens a database file (its directory is created), or memory for `None` or `:memory:`.
    pub fn open(file: Option<&Path>) -> rusqlite::Result<Self> {
        let conn = match file.filter(|f| f.as_os_str() != ":memory:") {
            None => Connection::open_in_memory()?,
            Some(f) => {
                if let Some(dir) = f.parent().filter(|d| !d.as_os_str().is_empty()) {
                    std::fs::create_dir_all(dir)
                        .map_err(|e| rusqlite::Error::ToSqlConversionFailure(Box::new(e)))?;
                }
                let conn = Connection::open(f)?;
                conn.busy_timeout(Duration::from_secs(5))?;
                conn.query_row("PRAGMA journal_mode = WAL", [], |_| Ok(()))?;
                conn
            }
        };
        conn.execute_batch("PRAGMA foreign_keys = ON")?;
        Ok(Self(Mutex::new(Some(conn))))
    }

    pub fn lock(&self) -> Res<DbGuard<'_>> {
        let guard = self
            .0
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        if guard.is_none() {
            return Err(Fail::new(502, "unavailable", "the dev runtime is closed"));
        }
        Ok(DbGuard(guard))
    }

    pub fn close(&self) {
        self.0
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner)
            .take();
    }
}

/// Buckets, KV and queues of a runtime.
pub(crate) struct State {
    pub db: Db,
    pub clock: Clock,
}

impl State {
    pub fn open(dir: Option<&Path>, clock: Clock) -> rusqlite::Result<Self> {
        let file: Option<PathBuf> = dir.map(|d| d.join("state.sqlite"));
        let db = Db::open(file.as_deref())?;
        {
            let conn = db
                .lock()
                .map_err(|f| rusqlite::Error::InvalidParameterName(f.message))?;
            conn.execute_batch(STATE_SCHEMA)?;
            conn.execute_batch(super::analytics_engine::SCHEMA)?;
        }
        Ok(Self { db, clock })
    }

    /// The runtime's time in milliseconds since the epoch.
    pub fn ms(&self) -> i64 {
        util::unix_millis(self.clock.now())
    }

    /// The runtime's time in seconds since the epoch.
    pub fn seconds(&self) -> i64 {
        util::unix_secs(self.clock.now())
    }
}
