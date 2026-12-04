//! KV namespaces with expiration on the runtime's clock.

use rusqlite::{OptionalExtension, params};
use serde_json::{Value as Json, json};

use super::state::State;
use super::{Fail, Res, invalid};

/// KV limits of the bindings RPC (opngw ADR-0090).
pub(crate) const KV_MAX_VALUE: usize = 2 << 20;
const KV_MAX_METADATA: usize = 1024;
const KV_MIN_EXPIRY_AHEAD: i64 = 60;

/// A stored value: the bytes, the metadata (JSON text) and the expiration (seconds).
pub(crate) type KvEntry = (Vec<u8>, Option<String>, Option<i64>);

impl State {
    pub fn kv_get(&self, ns: &str, key: &str) -> Res<KvEntry> {
        let conn = self.db.lock()?;
        conn.query_row(
            "SELECT value, metadata, expiration FROM kv WHERE namespace = ? AND key = ? AND (expiration IS NULL OR expiration > ?)",
            params![ns, key, self.seconds()],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
        )
        .optional()?
        .ok_or_else(|| Fail::new(404, "key_not_found", format!("no key {key}")))
    }

    /// Stores a value; `expiration` is absolute (seconds since the epoch), 0 for none.
    pub fn kv_put(
        &self,
        ns: &str,
        key: &str,
        value: &[u8],
        metadata: &str,
        mut expiration: i64,
        ttl: i64,
    ) -> Res<()> {
        if value.len() > KV_MAX_VALUE {
            return Err(Fail::new(413, "too_large", "a value has at most 2 MiB"));
        }
        if metadata.len() > KV_MAX_METADATA {
            return Err(Fail::new(
                413,
                "too_large",
                "metadata has at most 1024 bytes",
            ));
        }
        if !metadata.is_empty() && serde_json::from_str::<Json>(metadata).is_err() {
            return Err(invalid("metadata is not JSON"));
        }
        let now = self.seconds();
        if ttl != 0 {
            if ttl < KV_MIN_EXPIRY_AHEAD {
                return Err(invalid("expiration_ttl is at least 60 seconds"));
            }
            expiration = now + ttl;
        } else if expiration != 0 && expiration < now + KV_MIN_EXPIRY_AHEAD {
            return Err(invalid("expiration is at least 60 seconds ahead"));
        }
        let conn = self.db.lock()?;
        conn.execute(
            "INSERT OR REPLACE INTO kv (namespace, key, value, metadata, expiration) VALUES (?, ?, ?, ?, ?)",
            params![
                ns,
                key,
                value,
                Some(metadata).filter(|m| !m.is_empty()),
                Some(expiration).filter(|e| *e != 0)
            ],
        )?;
        Ok(())
    }

    pub fn kv_delete(&self, ns: &str, key: &str) -> Res<()> {
        let conn = self.db.lock()?;
        conn.execute(
            "DELETE FROM kv WHERE namespace = ? AND key = ?",
            params![ns, key],
        )?;
        Ok(())
    }

    pub fn kv_list(&self, ns: &str, prefix: &str, cursor: &str, limit: usize) -> Res<Json> {
        let conn = self.db.lock()?;
        let mut stmt = conn.prepare(
            "SELECT key, metadata, expiration FROM kv WHERE namespace = ? AND substr(key, 1, length(?)) = ? AND key > ? AND (expiration IS NULL OR expiration > ?) ORDER BY key LIMIT ?",
        )?;
        let mut rows = stmt.query(params![
            ns,
            prefix,
            prefix,
            cursor,
            self.seconds(),
            limit as i64 + 1
        ])?;
        let mut keys: Vec<Json> = Vec::new();
        let mut cursor_out = None;
        while let Some(row) = rows.next()? {
            let name: String = row.get(0)?;
            if keys.len() == limit {
                cursor_out = keys
                    .last()
                    .and_then(|k| k.get("name"))
                    .and_then(Json::as_str)
                    .map(str::to_string);
                break;
            }
            let mut k = json!({ "name": name });
            if let Some(meta) = row.get::<_, Option<String>>(1)? {
                k["metadata"] = serde_json::from_str(&meta).unwrap_or(Json::Null);
            }
            if let Some(exp) = row.get::<_, Option<i64>>(2)? {
                k["expiration"] = json!(exp);
            }
            keys.push(k);
        }
        Ok(json!({
            "keys": keys,
            "list_complete": cursor_out.is_none(),
            "cursor": cursor_out,
        }))
    }
}
