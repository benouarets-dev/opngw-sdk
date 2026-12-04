//! An object's storage (opngw ADR-0121 §5): one SQLite file in workerd's layout.

use std::collections::BTreeMap;
use std::path::Path;
use std::sync::atomic::{AtomicU32, Ordering};
use std::sync::{Arc, Mutex, MutexGuard};
use std::time::SystemTime;

use rusqlite::types::{Value as SqlValue, ValueRef};
use rusqlite::{Connection, params_from_iter};
use serde::Serialize;
use serde::de::DeserializeOwned;
use serde_json::Value;

use crate::durable_object::{decode_value, encode_value};
use crate::error::{Error, ErrorKind, Result};
use crate::sqlite::{Row, Value as Cell};
use crate::util;

const MAX_KEY: usize = 2048;
const MAX_VALUE: usize = 2 << 20;

pub(crate) fn sql_error(e: rusqlite::Error) -> Error {
    Error::new(ErrorKind::Sqlite, "sql", e.to_string())
}

/// Opens a database file in WAL mode with `synchronous = NORMAL` and `busy_timeout` 5 s.
pub(crate) fn open(path: &Path) -> Result<Connection> {
    let db = Connection::open(path).map_err(sql_error)?;
    db.busy_timeout(std::time::Duration::from_secs(5))
        .map_err(sql_error)?;
    db.query_row("PRAGMA journal_mode = WAL", [], |_| Ok(()))
        .map_err(sql_error)?;
    db.execute_batch("PRAGMA synchronous = NORMAL")
        .map_err(sql_error)?;
    Ok(db)
}

fn lock(db: &Mutex<Connection>) -> MutexGuard<'_, Connection> {
    db.lock().unwrap_or_else(std::sync::PoisonError::into_inner)
}

fn check_key(key: &str) -> Result<()> {
    if key.len() > MAX_KEY {
        return Err(Error::new(
            ErrorKind::TooLarge,
            "too_large",
            "a key has at most 2048 bytes",
        ));
    }
    Ok(())
}

fn decode_stored(data: &[u8]) -> Result<Value> {
    let wire: Value = serde_json::from_slice(data).map_err(|_| {
        Error::new(
            ErrorKind::Unsupported,
            "unsupported_value",
            "the stored value is not the JSON of ADR-0121 §4 (written by another runtime?)",
        )
    })?;
    decode_value(wire)
}

/// Which entries [`Storage::list`] returns: keys from `start` (inclusive) or after
/// `start_after`, before `end`, with `prefix`; `reverse` orders them descending; `limit` bounds
/// them.
#[derive(Debug, Clone, Default)]
pub struct ListOptions {
    /// The first key (inclusive).
    pub start: Option<String>,
    /// The key after which to start.
    pub start_after: Option<String>,
    /// The key before which to stop.
    pub end: Option<String>,
    /// The keys' prefix.
    pub prefix: Option<String>,
    /// Descending order.
    pub reverse: bool,
    /// At most this many entries.
    pub limit: Option<usize>,
}

/// An object's storage: the key-value API in `_cf_KV`, [`sql`](Storage::sql), transactions and
/// the alarm. Every call is synchronous and committed when it returns (the output gate).
pub struct Storage {
    db: Mutex<Connection>,
    meta: Arc<Mutex<Connection>>,
    id: String,
    name: Option<String>,
    depth: AtomicU32,
}

impl std::fmt::Debug for Storage {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("Storage").field("id", &self.id).finish()
    }
}

impl Storage {
    pub(crate) fn new(
        db: Connection,
        meta: Arc<Mutex<Connection>>,
        id: &str,
        name: Option<String>,
    ) -> Result<Self> {
        db.execute_batch(
            "CREATE TABLE IF NOT EXISTS _cf_KV (key TEXT PRIMARY KEY, value BLOB) WITHOUT ROWID",
        )
        .map_err(sql_error)?;
        Ok(Self {
            db: Mutex::new(db),
            meta,
            id: id.to_string(),
            name,
            depth: AtomicU32::new(0),
        })
    }

    /// The value of `key` as plain JSON, or `None`.
    pub fn get_value(&self, key: &str) -> Result<Option<Value>> {
        check_key(key)?;
        let data: Option<Vec<u8>> = {
            let db = lock(&self.db);
            let mut statement = db
                .prepare_cached("SELECT value FROM _cf_KV WHERE key = ?1")
                .map_err(sql_error)?;
            let mut rows = statement.query([key]).map_err(sql_error)?;
            match rows.next().map_err(sql_error)? {
                Some(row) => Some(match row.get_ref(0).map_err(sql_error)? {
                    ValueRef::Blob(b) | ValueRef::Text(b) => b.to_vec(),
                    _ => Vec::new(),
                }),
                None => None,
            }
        };
        data.map(|d| decode_stored(&d)).transpose()
    }

    /// The value of `key` deserialized into `T`, or `None`.
    pub fn get<T: DeserializeOwned>(&self, key: &str) -> Result<Option<T>> {
        self.get_value(key)?
            .map(|v| {
                serde_json::from_value(v).map_err(|e| {
                    Error::invalid(None, format!("the value does not deserialize: {e}"))
                })
            })
            .transpose()
    }

    /// The values of the keys that exist (at most 128).
    pub fn get_many(&self, keys: &[&str]) -> Result<BTreeMap<String, Value>> {
        if keys.len() > 128 {
            return Err(Error::invalid(None, "at most 128 keys"));
        }
        let mut out = BTreeMap::new();
        for k in keys {
            if let Some(v) = self.get_value(k)? {
                out.insert((*k).to_string(), v);
            }
        }
        Ok(out)
    }

    /// Stores `value` (at most 2 MiB of ADR-0121 §4's JSON) under `key` (at most 2 KiB).
    pub fn put<V: Serialize + ?Sized>(&self, key: &str, value: &V) -> Result<()> {
        check_key(key)?;
        let value = serde_json::to_value(value)
            .map_err(|e| Error::new(ErrorKind::Unsupported, "unsupported_value", e.to_string()))?;
        let data = serde_json::to_vec(&encode_value(&value)).unwrap_or_default();
        if data.len() > MAX_VALUE {
            return Err(Error::new(
                ErrorKind::TooLarge,
                "too_large",
                "a value has at most 2 MiB",
            ));
        }
        lock(&self.db)
            .prepare_cached("INSERT OR REPLACE INTO _cf_KV (key, value) VALUES (?1, ?2)")
            .and_then(|mut s| s.execute(rusqlite::params![key, data]))
            .map_err(sql_error)?;
        Ok(())
    }

    /// Stores every entry, all or none (at most 128).
    pub fn put_many<V: Serialize>(&self, entries: &[(&str, V)]) -> Result<()> {
        if entries.len() > 128 {
            return Err(Error::invalid(None, "at most 128 entries"));
        }
        self.transaction(|s| {
            for (k, v) in entries {
                s.put(k, v)?;
            }
            Ok(())
        })
    }

    /// Removes `key`; whether it existed.
    pub fn delete(&self, key: &str) -> Result<bool> {
        check_key(key)?;
        let n = lock(&self.db)
            .execute("DELETE FROM _cf_KV WHERE key = ?1", [key])
            .map_err(sql_error)?;
        Ok(n > 0)
    }

    /// Removes the keys (at most 128); how many existed.
    pub fn delete_many(&self, keys: &[&str]) -> Result<usize> {
        if keys.len() > 128 {
            return Err(Error::invalid(None, "at most 128 keys"));
        }
        self.transaction(|s| {
            let mut n = 0;
            for k in keys {
                n += usize::from(s.delete(k)?);
            }
            Ok(n)
        })
    }

    /// Removes every key and every table of the object's own; the alarm stays.
    pub fn delete_all(&self) -> Result<()> {
        self.transaction(|s| {
            let db = lock(&s.db);
            let drops: Vec<(String, String)> = {
                let mut statement = db
                    .prepare(
                        "SELECT type, name FROM sqlite_master WHERE name NOT LIKE '\\_cf\\_%' ESCAPE '\\' \
                         AND name NOT LIKE 'sqlite\\_%' ESCAPE '\\' AND type IN ('table', 'view', 'trigger')",
                    )
                    .map_err(sql_error)?;
                statement
                    .query_map([], |r| Ok((r.get(0)?, r.get(1)?)))
                    .map_err(sql_error)?
                    .collect::<rusqlite::Result<_>>()
                    .map_err(sql_error)?
            };
            for (kind, name) in drops {
                db.execute_batch(&format!(
                    "DROP {} IF EXISTS \"{}\"",
                    kind.to_uppercase(),
                    name.replace('"', "\"\"")
                ))
                .map_err(sql_error)?;
            }
            db.execute_batch("DELETE FROM _cf_KV").map_err(sql_error)?;
            Ok(())
        })
    }

    /// The entries in key order (bytes of UTF-8, as workerd).
    pub fn list(&self, options: &ListOptions) -> Result<Vec<(String, Value)>> {
        let mut clauses = Vec::new();
        let mut args: Vec<String> = Vec::new();
        if let Some(s) = &options.start {
            clauses.push("key >= ?");
            args.push(s.clone());
        }
        if let Some(s) = &options.start_after {
            clauses.push("key > ?");
            args.push(s.clone());
        }
        if let Some(s) = &options.end {
            clauses.push("key < ?");
            args.push(s.clone());
        }
        if let Some(p) = options.prefix.as_ref().filter(|p| !p.is_empty()) {
            clauses.push("substr(key, 1, length(?)) = ?");
            args.push(p.clone());
            args.push(p.clone());
        }
        let mut query = "SELECT key, value FROM _cf_KV".to_string();
        if !clauses.is_empty() {
            query += &format!(" WHERE {}", clauses.join(" AND "));
        }
        query += if options.reverse {
            " ORDER BY key DESC"
        } else {
            " ORDER BY key"
        };
        if let Some(limit) = options.limit.filter(|l| *l > 0) {
            query += &format!(" LIMIT {limit}");
        }
        let rows: Vec<(String, Vec<u8>)> = {
            let db = lock(&self.db);
            let mut statement = db.prepare(&query).map_err(sql_error)?;
            statement
                .query_map(params_from_iter(args.iter()), |r| {
                    let data = match r.get_ref(1)? {
                        ValueRef::Blob(b) | ValueRef::Text(b) => b.to_vec(),
                        _ => Vec::new(),
                    };
                    Ok((r.get(0)?, data))
                })
                .map_err(sql_error)?
                .collect::<rusqlite::Result<_>>()
                .map_err(sql_error)?
        };
        rows.into_iter()
            .map(|(k, d)| Ok((k, decode_stored(&d)?)))
            .collect()
    }

    /// Runs `f` in a transaction: committed when it returns `Ok`, rolled back when it returns
    /// `Err` or panics. Transactions nest (savepoints).
    pub fn transaction<T, E: From<Error>>(
        &self,
        f: impl FnOnce(&Storage) -> std::result::Result<T, E>,
    ) -> std::result::Result<T, E> {
        let depth = self.depth.fetch_add(1, Ordering::SeqCst) + 1;
        let name = format!("opngw_tx_{depth}");
        let done = |sql: String| lock(&self.db).execute_batch(&sql).map_err(sql_error);
        if let Err(e) = done(format!("SAVEPOINT {name}")) {
            self.depth.fetch_sub(1, Ordering::SeqCst);
            return Err(e.into());
        }
        let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| f(self)));
        let out = match result {
            Ok(Ok(v)) => done(format!("RELEASE {name}")).map(|()| v).map_err(E::from),
            Ok(Err(e)) => {
                let _ = done(format!("ROLLBACK TO {name}; RELEASE {name}"));
                Err(e)
            }
            Err(panic) => {
                let _ = done(format!("ROLLBACK TO {name}; RELEASE {name}"));
                self.depth.fetch_sub(1, Ordering::SeqCst);
                std::panic::resume_unwind(panic);
            }
        };
        self.depth.fetch_sub(1, Ordering::SeqCst);
        out
    }

    /// Returns at once: writes are committed when they return.
    pub fn sync(&self) -> Result<()> {
        Ok(())
    }

    /// The object's own SQLite database.
    pub fn sql(&self) -> Sql<'_> {
        Sql { storage: self }
    }

    // --- alarms ----------------------------------------------------------------------------------

    pub(crate) fn alarm_nanos(&self) -> Option<i64> {
        lock(&self.meta)
            .query_row(
                "SELECT scheduled_time FROM _cf_ALARM WHERE actor_id = ?1",
                [&self.id],
                |r| r.get(0),
            )
            .ok()
    }

    /// The object's alarm, or `None`.
    pub fn get_alarm(&self) -> Result<Option<SystemTime>> {
        Ok(self
            .alarm_nanos()
            .map(|ns| util::from_unix_millis(ns / 1_000_000)))
    }

    /// Sets the object's alarm (one per object, millisecond precision).
    pub fn set_alarm(&self, time: SystemTime) -> Result<()> {
        lock(&self.meta)
            .execute(
                "INSERT OR REPLACE INTO _cf_ALARM (actor_id, scheduled_time, actor_name) VALUES (?1, ?2, ?3)",
                rusqlite::params![self.id, util::unix_millis(time) * 1_000_000, self.name],
            )
            .map_err(sql_error)?;
        Ok(())
    }

    /// Removes the object's alarm.
    pub fn delete_alarm(&self) -> Result<()> {
        lock(&self.meta)
            .execute("DELETE FROM _cf_ALARM WHERE actor_id = ?1", [&self.id])
            .map_err(sql_error)?;
        Ok(())
    }
}

/// Refuses what `sql.exec` does not run (ADR-0121 §5): a second statement, and names of the
/// SDK's own tables (`_cf_…`, SQLITE_AUTH as workerd). Strings, comments and quoted names are
/// read as SQLite reads them; every SDK does the same.
pub fn check_statement(query: &str) -> Result<()> {
    let q: Vec<char> = query.chars().collect();
    let n = q.len();
    let check_name = |name: &str| -> Result<()> {
        if name.to_lowercase().starts_with("_cf_") {
            return Err(Error::object(
                "Error",
                format!("not authorized: access to {name} is prohibited: SQLITE_AUTH"),
            ));
        }
        Ok(())
    };
    let skip_quoted = |start: usize, closer: char| -> usize {
        let mut j = start + 1;
        while j < n {
            if q[j] == closer {
                if closer != ']' && j + 1 < n && q[j + 1] == closer {
                    j += 2;
                    continue;
                }
                return j + 1;
            }
            j += 1;
        }
        j
    };
    let is_start = |c: char| c == '_' || c.is_ascii_alphabetic() || !c.is_ascii();
    let is_part = |c: char| is_start(c) || c.is_ascii_digit() || c == '$';
    let mut i = 0;
    let mut ended = false;
    while i < n {
        let c = q[i];
        if c.is_whitespace() {
            i += 1;
            continue;
        }
        if c == '-' && i + 1 < n && q[i + 1] == '-' {
            while i < n && q[i] != '\n' {
                i += 1;
            }
            continue;
        }
        if c == '/' && i + 1 < n && q[i + 1] == '*' {
            let mut j = i + 2;
            while j + 1 < n && !(q[j] == '*' && q[j + 1] == '/') {
                j += 1;
            }
            i = if j + 1 < n { j + 2 } else { n };
            continue;
        }
        if ended {
            if c == ';' {
                i += 1;
                continue;
            }
            return Err(Error::object(
                "Error",
                "sql.exec runs one statement per call",
            ));
        }
        if c == ';' {
            ended = true;
            i += 1;
        } else if c == '\'' {
            i = skip_quoted(i, '\'');
        } else if c == '"' || c == '`' || c == '[' {
            let closer = if c == '[' { ']' } else { c };
            let end = skip_quoted(i, closer);
            let inner: String = q[i + 1..(end - 1).max(i + 1)].iter().collect();
            let doubled: String = [closer, closer].iter().collect();
            check_name(&inner.replace(&doubled, &closer.to_string()))?;
            i = end;
        } else if is_start(c) {
            let start = i;
            while i < n && is_part(q[i]) {
                i += 1;
            }
            let name: String = q[start..i].iter().collect();
            check_name(&name)?;
        } else {
            i += 1;
        }
    }
    Ok(())
}

/// The object's own SQLite database (workerd's `ctx.storage.sql`).
#[derive(Debug)]
pub struct Sql<'a> {
    storage: &'a Storage,
}

fn cell_of(v: SqlValue) -> Cell {
    match v {
        SqlValue::Null => Cell::Null,
        SqlValue::Integer(i) => Cell::Integer(i),
        SqlValue::Real(f) => Cell::Real(f),
        SqlValue::Text(t) => Cell::Text(t),
        SqlValue::Blob(b) => Cell::Blob(b),
    }
}

fn sql_of(v: &Cell) -> SqlValue {
    match v {
        Cell::Null => SqlValue::Null,
        Cell::Integer(i) => SqlValue::Integer(*i),
        Cell::Real(f) => SqlValue::Real(*f),
        Cell::Text(t) => SqlValue::Text(t.clone()),
        Cell::Blob(b) => SqlValue::Blob(b.clone()),
    }
}

impl Sql<'_> {
    /// Runs one statement with its bindings (`&[1.into(), "x".into()]`) and returns its cursor;
    /// the rows are read at once. `_cf_` tables are refused.
    pub fn exec(&self, query: &str, bindings: &[Cell]) -> Result<Cursor> {
        check_statement(query)?;
        let db = lock(&self.storage.db);
        let before = db.total_changes();
        let mut statement = db.prepare(query).map_err(sql_error)?;
        let columns: Arc<[String]> = statement
            .column_names()
            .into_iter()
            .map(str::to_string)
            .collect::<Vec<_>>()
            .into();
        let width = columns.len();
        let rows: Vec<Vec<Cell>> = statement
            .query_map(params_from_iter(bindings.iter().map(sql_of)), |r| {
                (0..width)
                    .map(|i| r.get::<_, SqlValue>(i).map(cell_of))
                    .collect()
            })
            .map_err(sql_error)?
            .collect::<rusqlite::Result<_>>()
            .map_err(sql_error)?;
        drop(statement);
        let written = db.total_changes() - before;
        Ok(Cursor {
            read: rows.len() as u64,
            written,
            columns,
            rows: rows.into_iter(),
        })
    }

    /// The database's size in bytes.
    pub fn database_size(&self) -> Result<u64> {
        let db = lock(&self.storage.db);
        let pages: i64 = db
            .query_row("PRAGMA page_count", [], |r| r.get(0))
            .map_err(sql_error)?;
        let size: i64 = db
            .query_row("PRAGMA page_size", [], |r| r.get(0))
            .map_err(sql_error)?;
        Ok((pages * size) as u64)
    }
}

/// The rows of one statement, read at once; [`to_array`](Cursor::to_array),
/// [`raw`](Cursor::raw) and iteration consume what is left.
#[derive(Debug)]
pub struct Cursor {
    columns: Arc<[String]>,
    rows: std::vec::IntoIter<Vec<Cell>>,
    read: u64,
    written: u64,
}

impl Cursor {
    /// The statement's column names.
    pub fn column_names(&self) -> &[String] {
        &self.columns
    }

    /// How many rows the statement returned.
    pub fn rows_read(&self) -> u64 {
        self.read
    }

    /// How many rows the statement changed.
    pub fn rows_written(&self) -> u64 {
        self.written
    }

    /// The rows not read yet.
    pub fn to_array(&mut self) -> Vec<Row> {
        self.by_ref().collect()
    }

    /// The only row; fails unless the statement returned exactly one.
    pub fn one(&mut self) -> Result<Row> {
        let mut rest = self.to_array();
        match rest.len() {
            1 => Ok(rest.remove(0)),
            0 => Err(Error::object(
                "Error",
                "Expected exactly one result from SQL query, but got no results.",
            )),
            _ => Err(Error::object(
                "Error",
                "Expected exactly one result from SQL query, but got multiple results.",
            )),
        }
    }

    /// The rows not read yet as values in column order.
    pub fn raw(&mut self) -> Vec<Vec<Cell>> {
        self.rows.by_ref().collect()
    }
}

impl Iterator for Cursor {
    type Item = Row;

    fn next(&mut self) -> Option<Row> {
        self.rows
            .next()
            .map(|values| Row::new(self.columns.clone(), values))
    }
}
