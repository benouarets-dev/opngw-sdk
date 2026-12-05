//! Change events of a database (opngw ADR-0128), with Supabase's Database Webhooks names.
//!
//! Every change of a captured table is one event; a webhook delivers it as a queue message body
//! or a workflow's `params`. There is no binding: parse what the consumer received.
//!
//! ```
//! use opngw::database_change::{DatabaseChange, DatabaseChangeType};
//!
//! let body = serde_json::json!({
//!     "id": "db:0000000000000042", "cursor": "0000000000000042", "database": "db",
//!     "engine": "sqlite", "type": "INSERT", "schema": "main", "table": "orders",
//!     "commit_timestamp": "2026-12-05T10:00:00.123Z", "primary_key": { "id": 42 },
//!     "record": { "id": 42, "status": "new" }, "old_record": null
//! });
//! let change = DatabaseChange::parse(&body)?;
//! assert_eq!(change.change_type, DatabaseChangeType::Insert);
//! // or from the JSON text: let change: DatabaseChange = text.parse()?;
//! # Ok::<(), opngw::Error>(())
//! ```

use std::str::FromStr;

use serde::{Deserialize, Deserializer, Serialize};
use serde_json::{Map, Value as Json};

use crate::error::{Error, Result};

/// The database engine of a stream.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum DatabaseEngine {
    /// A SQLite resource (changes captured by triggers).
    Sqlite,
    /// A PostgreSQL resource (logical decoding).
    Postgres,
}

/// The kind of change.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "UPPERCASE")]
pub enum DatabaseChangeType {
    /// A row was inserted.
    Insert,
    /// A row was updated.
    Update,
    /// A row was deleted.
    Delete,
    /// The table was truncated (PostgreSQL only; the row fields are `None`).
    Truncate,
}

/// One change of a captured table.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct DatabaseChange {
    /// `<resource>:<cursor>`, unique per environment.
    pub id: String,
    /// Orders the events of one stream (compared as strings); treat it as opaque.
    pub cursor: String,
    /// The database resource's name.
    pub database: String,
    /// `sqlite` or `postgres`.
    pub engine: DatabaseEngine,
    /// `INSERT`, `UPDATE`, `DELETE` or `TRUNCATE` (the event's `type`).
    #[serde(rename = "type")]
    pub change_type: DatabaseChangeType,
    /// `main` on SQLite.
    pub schema: String,
    /// The table's name.
    pub table: String,
    /// RFC 3339 time of the commit.
    pub commit_timestamp: String,
    /// The row's primary key columns; `None` for a table without one.
    #[serde(default)]
    pub primary_key: Option<Map<String, Json>>,
    /// The row after the change; `None` for `DELETE`, `TRUNCATE` and a too large event. Values
    /// as the bindings RPC gives them (ADR-0083).
    #[serde(default)]
    pub record: Option<Map<String, Json>>,
    /// The primary key (or, with `REPLICA IDENTITY FULL`, the whole row) before the change.
    #[serde(default)]
    pub old_record: Option<Map<String, Json>>,
    /// The event exceeded 64 KiB: `record` and `old_record` were left out.
    #[serde(
        default,
        deserialize_with = "null_as_false",
        skip_serializing_if = "std::ops::Not::not"
    )]
    pub too_large: bool,
    /// The webhook that delivered the event.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub webhook: Option<String>,
}

fn null_as_false<'de, D: Deserializer<'de>>(
    deserializer: D,
) -> std::result::Result<bool, D::Error> {
    Ok(Option::<bool>::deserialize(deserializer)?.unwrap_or(false))
}

fn malformed(e: serde_json::Error) -> Error {
    Error::invalid(None, format!("database change: {e}")).with_source(e)
}

impl DatabaseChange {
    /// The change event in a queue message body or a workflow's `params`. Fails with
    /// [`ErrorKind::Invalid`](crate::ErrorKind::Invalid) when a field is missing or of another
    /// type; fields the event does not define are ignored.
    pub fn parse(body: &Json) -> Result<Self> {
        Self::deserialize(body).map_err(malformed)
    }
}

/// Parses the event's JSON text (`text.parse::<DatabaseChange>()`).
impl FromStr for DatabaseChange {
    type Err = Error;

    fn from_str(text: &str) -> Result<Self> {
        serde_json::from_str(text).map_err(malformed)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::ErrorKind;
    use serde_json::json;

    // ADR-0128 §2's example.
    fn sqlite() -> Json {
        json!({
            "id": "db:0000000000000042",
            "cursor": "0000000000000042",
            "database": "db",
            "engine": "sqlite",
            "type": "UPDATE",
            "schema": "main",
            "table": "orders",
            "commit_timestamp": "2026-12-05T10:00:00.123Z",
            "primary_key": { "id": 42 },
            "record": { "id": 42, "status": "paid", "total": 1200 },
            "old_record": { "id": 42 }
        })
    }

    #[test]
    fn parses_sqlite() {
        let body = sqlite();
        let change = DatabaseChange::parse(&body).unwrap();
        assert_eq!(change.engine, DatabaseEngine::Sqlite);
        assert_eq!(change.change_type, DatabaseChangeType::Update);
        assert_eq!(
            (change.schema.as_str(), change.table.as_str()),
            ("main", "orders")
        );
        assert_eq!(change.record.as_ref().unwrap()["status"], "paid");
        assert_eq!(change.old_record.as_ref().unwrap()["id"], 42);
        assert!(!change.too_large);
        assert_eq!(change.webhook, None);
        assert_eq!(serde_json::to_value(&change).unwrap(), body);
        let parsed: DatabaseChange = body.to_string().parse().unwrap();
        assert_eq!(parsed, change);
    }

    #[test]
    fn parses_postgres() {
        let change: DatabaseChange = json!({
            "id": "shop:00000000016B3748-00000002",
            "cursor": "00000000016B3748-00000002",
            "database": "shop",
            "engine": "postgres",
            "type": "DELETE",
            "schema": "public",
            "table": "orders",
            "commit_timestamp": "2026-12-05T10:00:01.5Z",
            "primary_key": { "id": "9007199254740993" },
            "record": null,
            "old_record": { "id": "9007199254740993" },
            "too_large": true,
            "webhook": "orders-to-queue"
        })
        .to_string()
        .parse()
        .unwrap();
        assert_eq!(change.engine, DatabaseEngine::Postgres);
        assert_eq!(change.change_type, DatabaseChangeType::Delete);
        assert_eq!(change.record, None);
        assert_eq!(change.primary_key.unwrap()["id"], "9007199254740993");
        assert!(change.too_large);
        assert_eq!(change.webhook.as_deref(), Some("orders-to-queue"));
    }

    #[test]
    fn rejects_malformed() {
        let with = |key: &str, value: Option<Json>| {
            let mut body = sqlite();
            let map = body.as_object_mut().unwrap();
            match value {
                Some(v) => map.insert(key.into(), v),
                None => map.remove(key),
            };
            body
        };
        for body in [
            json!([1]),
            json!("text"),
            with("id", Some(json!(42))),
            with("table", None),
            with("engine", Some(json!("mysql"))),
            with("type", Some(json!("UPSERT"))),
            with("record", Some(json!([1]))),
            with("too_large", Some(json!("yes"))),
            with("webhook", Some(json!(true))),
        ] {
            let e = DatabaseChange::parse(&body).unwrap_err();
            assert_eq!(e.kind(), ErrorKind::Invalid, "{body}");
        }
        let e = "not json".parse::<DatabaseChange>().unwrap_err();
        assert_eq!(e.kind(), ErrorKind::Invalid);
    }
}
