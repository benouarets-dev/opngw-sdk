//! Queues: sends, pulls with leases, acknowledgements, retries and dead-letter queues.

use std::time::Duration;

use rusqlite::{OptionalExtension, Transaction, params};
use serde_json::{Value as Json, json};

use super::state::State;
use super::{Fail, Res, invalid, random_id, uuid4};
use crate::util;

/// Queue limits of the bindings RPC (opngw ADR-0090).
const QUEUE_MAX_MESSAGE: usize = 128 << 10;
const QUEUE_MAX_BATCH: usize = 100;
const QUEUE_MAX_BYTES: usize = 256 << 10;
const QUEUE_MAX_DELAY: i64 = 43_200;

/// A queue's consumer settings that apply to every delivery, pushed or pulled.
#[derive(Clone, Default)]
pub(crate) struct QueueSettings {
    pub retries: u32,
    pub retry_delay: Duration,
    pub dead_letter: Option<String>,
    pub delivery_delay: Duration,
}

/// A leased message as the RPC and the queue invocation carry it.
pub(crate) struct Pulled {
    pub id: String,
    pub lease_id: String,
    pub timestamp: i64,
    pub attempts: i64,
    pub content_type: String,
    pub body: Json,
}

impl Pulled {
    pub fn to_json(&self, lease: bool) -> Json {
        let mut out = json!({
            "id": self.id,
            "timestamp": self.timestamp,
            "attempts": self.attempts,
            "content_type": self.content_type,
            "body": self.body,
        });
        if lease {
            out["lease_id"] = json!(self.lease_id);
        }
        out
    }
}

/// A retry of a lease, with its own delay in seconds.
pub(crate) struct QueueRetry {
    pub lease_id: String,
    pub delay_seconds: Option<i64>,
}

fn encode_body(message: &Json) -> Res<(Vec<u8>, String)> {
    let content_type = message
        .get("content_type")
        .and_then(Json::as_str)
        .filter(|c| !c.is_empty())
        .unwrap_or("json");
    let body = message.get("body");
    let text = || body.and_then(Json::as_str);
    let bytes = match content_type {
        "json" => match body {
            None => b"null".to_vec(),
            Some(b) => serde_json::to_vec(b).unwrap_or_default(),
        },
        "text" => text()
            .ok_or_else(|| invalid("a text message has a string body"))?
            .as_bytes()
            .to_vec(),
        "bytes" => text()
            .and_then(util::base64_decode)
            .ok_or_else(|| invalid("a bytes message has a base64 body"))?,
        _ => return Err(invalid("content_type is json, text or bytes")),
    };
    Ok((bytes, content_type.to_string()))
}

fn decode_body(content_type: &str, body: &[u8]) -> Json {
    match content_type {
        "text" => Json::String(String::from_utf8_lossy(body).into_owned()),
        "bytes" => Json::String(util::base64_encode(body)),
        _ => serde_json::from_slice(body).unwrap_or(Json::Null),
    }
}

impl State {
    pub fn queue_send(
        &self,
        queue: &str,
        messages: &[Json],
        settings: &QueueSettings,
    ) -> Res<Vec<String>> {
        if messages.is_empty() || messages.len() > QUEUE_MAX_BATCH {
            return Err(invalid("1 to 100 messages"));
        }
        let mut encoded = Vec::with_capacity(messages.len());
        let mut total = 0;
        for m in messages {
            let (body, content_type) = encode_body(m)?;
            if body.len() > QUEUE_MAX_MESSAGE {
                return Err(Fail::new(413, "too_large", "a message has at most 128 KiB"));
            }
            let delay = match m.get("delay_seconds") {
                None | Some(Json::Null) => None,
                Some(d) => match d.as_i64() {
                    Some(d) if (0..=QUEUE_MAX_DELAY).contains(&d) => Some(d),
                    _ => return Err(invalid("delay_seconds is 0 to 43200")),
                },
            };
            total += body.len();
            encoded.push((body, content_type, delay));
        }
        if total > QUEUE_MAX_BYTES {
            return Err(Fail::new(413, "too_large", "a batch has at most 256 KiB"));
        }
        let mut conn = self.db.lock()?;
        let now = self.ms();
        let tx = conn.transaction()?;
        let mut ids = Vec::with_capacity(encoded.len());
        for (body, content_type, delay) in encoded {
            let delay = delay.map_or(settings.delivery_delay.as_millis() as i64, |d| d * 1000);
            let id = uuid4();
            tx.execute(
                "INSERT INTO messages (queue, id, body, content_type, attempts, enqueued_at, visible_at) VALUES (?, ?, ?, ?, 0, ?, ?)",
                params![queue, id, body, content_type, now, now + delay],
            )?;
            ids.push(id);
        }
        tx.commit()?;
        Ok(ids)
    }

    /// Moves dead messages (whose lease ran out after their last allowed attempt) to the
    /// dead-letter queue or deletes them, and frees the other expired leases.
    fn settle(tx: &Transaction<'_>, queue: &str, settings: &QueueSettings, now: i64) -> Res<()> {
        let expired: Vec<(String, i64)> = {
            let mut stmt = tx.prepare(
                "SELECT id, attempts FROM messages WHERE queue = ? AND lease IS NOT NULL AND lease_until <= ?",
            )?;
            stmt.query_map(params![queue, now], |r| Ok((r.get(0)?, r.get(1)?)))?
                .collect::<rusqlite::Result<_>>()?
        };
        for (id, attempts) in expired {
            if attempts > i64::from(settings.retries) {
                Self::bury(tx, &id, settings, now)?;
            } else {
                tx.execute(
                    "UPDATE messages SET lease = NULL, lease_until = NULL WHERE id = ?",
                    params![id],
                )?;
            }
        }
        Ok(())
    }

    /// Moves a dead message to the dead-letter queue (same id, attempts reset) or deletes it.
    fn bury(tx: &Transaction<'_>, id: &str, settings: &QueueSettings, now: i64) -> Res<()> {
        match &settings.dead_letter {
            None => tx.execute("DELETE FROM messages WHERE id = ?", params![id])?,
            Some(dlq) => tx.execute(
                "UPDATE messages SET queue = ?, attempts = 0, visible_at = ?, lease = NULL, lease_until = NULL WHERE id = ?",
                params![dlq, now, id],
            )?,
        };
        Ok(())
    }

    pub fn queue_pull(
        &self,
        queue: &str,
        batch_size: usize,
        visibility: Duration,
        settings: &QueueSettings,
    ) -> Res<Vec<Pulled>> {
        let mut conn = self.db.lock()?;
        let now = self.ms();
        let tx = conn.transaction()?;
        Self::settle(&tx, queue, settings, now)?;
        let mut out = Vec::new();
        {
            let mut stmt = tx.prepare(
                "SELECT id, body, content_type, attempts, enqueued_at FROM messages WHERE queue = ? AND lease IS NULL AND visible_at <= ? ORDER BY seq LIMIT ?",
            )?;
            let mut rows = stmt.query(params![queue, now, batch_size as i64])?;
            let mut bodies = 0;
            while let Some(row) = rows.next()? {
                let body: Vec<u8> = row.get(1)?;
                if !out.is_empty() && bodies + body.len() > 640 << 10 {
                    break;
                }
                bodies += body.len();
                let content_type: String = row.get(2)?;
                out.push(Pulled {
                    id: row.get(0)?,
                    lease_id: random_id(),
                    timestamp: row.get(4)?,
                    attempts: row.get::<_, i64>(3)? + 1,
                    body: decode_body(&content_type, &body),
                    content_type,
                });
            }
        }
        let until = now + visibility.as_millis() as i64;
        for p in &out {
            tx.execute(
                "UPDATE messages SET attempts = ?, lease = ?, lease_until = ? WHERE id = ?",
                params![p.attempts, p.lease_id, until, p.id],
            )?;
        }
        tx.commit()?;
        Ok(out)
    }

    /// Settles leases: acknowledged messages are deleted, retried ones become visible after
    /// their delay, or are dead after their last allowed attempt. A lease that ran out settles
    /// nothing.
    pub fn queue_ack(
        &self,
        queue: &str,
        acks: &[String],
        retries: &[QueueRetry],
        settings: &QueueSettings,
    ) -> Res<(usize, usize)> {
        let mut conn = self.db.lock()?;
        let now = self.ms();
        let tx = conn.transaction()?;
        let (mut acked, mut retried) = (0, 0);
        for lease in acks {
            acked += tx.execute(
                "DELETE FROM messages WHERE queue = ? AND lease = ? AND lease_until > ?",
                params![queue, lease, now],
            )?;
        }
        for r in retries {
            let found: Option<(String, i64)> = tx
                .query_row(
                    "SELECT id, attempts FROM messages WHERE queue = ? AND lease = ? AND lease_until > ?",
                    params![queue, r.lease_id, now],
                    |row| Ok((row.get(0)?, row.get(1)?)),
                )
                .optional()?;
            let Some((id, attempts)) = found else {
                continue;
            };
            retried += 1;
            if attempts > i64::from(settings.retries) {
                Self::bury(&tx, &id, settings, now)?;
                continue;
            }
            let delay = r
                .delay_seconds
                .map_or(settings.retry_delay.as_millis() as i64, |d| d * 1000);
            tx.execute(
                "UPDATE messages SET lease = NULL, lease_until = NULL, visible_at = ? WHERE id = ?",
                params![now + delay, id],
            )?;
        }
        tx.commit()?;
        Ok((acked, retried))
    }

    /// When the next message of a queue becomes visible or its lease runs out (milliseconds).
    pub fn queue_next(&self, queue: &str) -> Res<Option<i64>> {
        let conn = self.db.lock()?;
        Ok(conn.query_row(
            "SELECT min(CASE WHEN lease IS NULL THEN visible_at ELSE lease_until END) FROM messages WHERE queue = ?",
            params![queue],
            |r| r.get(0),
        )?)
    }
}
