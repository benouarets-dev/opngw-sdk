//! SQLite bindings with the query API's semantics (D1-like).

use std::path::Path;
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::Instant;

use rusqlite::params_from_iter;
use rusqlite::types::{Value as SqlValue, ValueRef};
use serde_json::{Value as Json, json};

use super::state::Db;
use super::{Fail, Res};
use crate::util;

/// The largest integer JSON numbers carry exactly in JavaScript (2^53 − 1).
const MAX_SAFE: i64 = (1 << 53) - 1;

/// A SQLite binding's database: one call is one transaction, integers beyond ±(2^53 − 1) come
/// back as decimal strings, blobs as `{"blob": base64}`.
pub(crate) struct SqliteDb {
    pub db: Db,
    /// Committed batches: the bookmark is `0000000000000000-<commits>` (a dev runtime is always
    /// the primary, opngw ADR-0125).
    commits: AtomicU64,
}

fn sql_fail(message: impl Into<String>) -> Fail {
    Fail::new(400, "sql", message)
}

fn exact_int(v: i64) -> Json {
    if !(-MAX_SAFE..=MAX_SAFE).contains(&v) {
        Json::String(v.to_string())
    } else {
        json!(v)
    }
}

fn param(v: &Json) -> Option<SqlValue> {
    Some(match v {
        Json::Null => SqlValue::Null,
        Json::Bool(b) => SqlValue::Integer(i64::from(*b)),
        Json::Number(n) => match n.as_i64() {
            Some(i) => SqlValue::Integer(i),
            None => SqlValue::Real(n.as_f64()?),
        },
        Json::String(s) => SqlValue::Text(s.clone()),
        Json::Object(o) => SqlValue::Blob(util::base64_decode(o.get("blob")?.as_str()?)?),
        Json::Array(_) => return None,
    })
}

fn wire(v: ValueRef<'_>) -> Json {
    match v {
        ValueRef::Null => Json::Null,
        ValueRef::Integer(i) => exact_int(i),
        ValueRef::Real(f) => serde_json::Number::from_f64(f).map_or(Json::Null, Json::Number),
        ValueRef::Text(t) => Json::String(String::from_utf8_lossy(t).into_owned()),
        ValueRef::Blob(b) => json!({ "blob": util::base64_encode(b) }),
    }
}

impl SqliteDb {
    pub fn open(file: Option<&Path>) -> rusqlite::Result<Self> {
        Ok(Self {
            db: Db::open(file)?,
            commits: AtomicU64::new(0),
        })
    }

    /// Runs statements (`sql`, `params`) in one transaction and returns their results and the
    /// bookmark after it.
    pub fn query(&self, statements: &[(String, Vec<Json>)]) -> Res<(Vec<Json>, String)> {
        let mut conn = self.db.lock()?;
        let tx = conn.transaction()?;
        let mut results = Vec::with_capacity(statements.len());
        for (sql, params) in statements {
            let started = Instant::now();
            let before: i64 = tx.query_row("SELECT total_changes()", [], |r| r.get(0))?;
            let mut values = Vec::with_capacity(params.len());
            for (i, p) in params.iter().enumerate() {
                values.push(param(p).ok_or_else(|| {
                    sql_fail(format!(
                        "parameter {}: a parameter is null, a number, a string, a boolean or {{\"blob\": base64}}",
                        i + 1
                    ))
                })?);
            }
            let mut stmt = tx.prepare(sql).map_err(|e| sql_fail(e.to_string()))?;
            let columns: Vec<String> = stmt.column_names().into_iter().map(String::from).collect();
            let mut rows = stmt
                .query(params_from_iter(values.iter()))
                .map_err(|e| sql_fail(e.to_string()))?;
            let mut out = Vec::new();
            while let Some(row) = rows.next().map_err(|e| sql_fail(e.to_string()))? {
                let mut values = Vec::with_capacity(columns.len());
                for i in 0..columns.len() {
                    values.push(wire(row.get_ref(i).map_err(|e| sql_fail(e.to_string()))?));
                }
                out.push(Json::Array(values));
            }
            drop(rows);
            drop(stmt);
            let (after, last): (i64, i64) =
                tx.query_row("SELECT total_changes(), last_insert_rowid()", [], |r| {
                    Ok((r.get(0)?, r.get(1)?))
                })?;
            results.push(json!({
                "columns": columns,
                "rows": out,
                "meta": {
                    "changes": after - before,
                    "last_row_id": exact_int(last),
                    "duration_ms": started.elapsed().as_micros() as f64 / 1000.0,
                    "served_by_primary": true,
                },
            }));
        }
        tx.commit().map_err(|e| sql_fail(e.to_string()))?;
        // Still under the connection's lock: commits and bookmarks keep the same order.
        let commits = self.commits.fetch_add(1, Ordering::SeqCst) + 1;
        drop(conn);
        Ok((results, format!("{:016x}-{commits:016x}", 0)))
    }
}
