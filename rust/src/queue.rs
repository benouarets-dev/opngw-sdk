//! Queues (kind `queue`), like Cloudflare Queues (opngw ADR-0090).
//!
//! A producer binding ([`Queue::send`], [`Queue::send_batch`]), pull consumers ([`Queue::pull`],
//! [`Queue::ack`]) and the [`MessageBatch`] a push consumer gets through
//! [`Invocations`](crate::Invocations).
//!
//! ```no_run
//! # async fn demo(env: opngw::Env) -> opngw::Result<()> {
//! use opngw::queue::QueueMessage;
//!
//! let jobs = env.queue("jobs")?;
//! jobs.send(QueueMessage::json(&serde_json::json!({"order": 7}))?).await?;
//! jobs.send_batch(vec![QueueMessage::text("zwei"), QueueMessage::bytes(vec![0, 1])], None).await?;
//! # Ok(()) }
//! ```

use std::collections::HashMap;
use std::fmt;
use std::sync::{Arc, Mutex};
use std::time::{Duration, SystemTime};

use http::Method;
use serde::Serialize;
use serde::de::DeserializeOwned;
use serde_json::{Value as Json, json};

use crate::env::{BindingConfig, Env};
use crate::error::{Error, Result};
use crate::rpc::{Call, decode_json, send_ok};
use crate::util;

const MAX_MESSAGE: usize = 128 << 10;
const MAX_BATCH: usize = 100;
const MAX_BATCH_BYTES: usize = 256 << 10;
const MAX_DELAY: u64 = 12 * 3600;

/// A message body: what travels and how.
#[derive(Debug, Clone, PartialEq)]
pub enum MessageBody {
    /// A JSON value (content type `json`).
    Json(Json),
    /// Text (content type `text`).
    Text(String),
    /// Bytes (content type `bytes`, base64 on the wire).
    Bytes(Vec<u8>),
}

/// A message to send.
#[derive(Debug, Clone, PartialEq)]
pub struct QueueMessage {
    /// The body.
    pub body: MessageBody,
    /// How long before the message can be delivered, at most 12 hours.
    pub delay: Option<Duration>,
}

impl QueueMessage {
    /// A JSON message from any serializable value.
    pub fn json<T: Serialize + ?Sized>(value: &T) -> Result<Self> {
        let v = serde_json::to_value(value)
            .map_err(|e| Error::invalid(None, format!("the body is not JSON: {e}")))?;
        Ok(Self {
            body: MessageBody::Json(v),
            delay: None,
        })
    }

    /// A text message.
    pub fn text(text: impl Into<String>) -> Self {
        Self {
            body: MessageBody::Text(text.into()),
            delay: None,
        }
    }

    /// A binary message.
    pub fn bytes(bytes: impl Into<Vec<u8>>) -> Self {
        Self {
            body: MessageBody::Bytes(bytes.into()),
            delay: None,
        }
    }

    /// The same message, delivered after `delay`.
    pub fn delay(mut self, delay: Duration) -> Self {
        self.delay = Some(delay);
        self
    }
}

impl From<Json> for QueueMessage {
    fn from(v: Json) -> Self {
        Self {
            body: MessageBody::Json(v),
            delay: None,
        }
    }
}

fn delay_seconds(binding: Option<&str>, delay: Option<Duration>) -> Result<Option<u64>> {
    match delay {
        None => Ok(None),
        Some(d) if d.as_secs() <= MAX_DELAY => Ok(Some(d.as_secs())),
        Some(_) => Err(Error::invalid(binding, "a delay is 0 to 12 hours")),
    }
}

/// A delivered message: pulled (`lease_id` set) or part of a pushed [`MessageBatch`].
#[derive(Clone)]
pub struct Message {
    /// The message's id.
    pub id: String,
    /// When it was sent.
    pub timestamp: SystemTime,
    /// How often it was delivered, this time included.
    pub attempts: u32,
    /// `json`, `text` or `bytes`.
    pub content_type: String,
    /// The body as it travelled: JSON for json, a JSON string for text and bytes (base64).
    pub raw: Json,
    /// The lease of a pulled message, for [`Queue::ack`].
    pub lease_id: Option<String>,
    decisions: Option<Arc<Mutex<HashMap<String, Decision>>>>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum Decision {
    Ack,
    Retry(Option<u64>),
}

impl fmt::Debug for Message {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("Message")
            .field("id", &self.id)
            .field("attempts", &self.attempts)
            .field("content_type", &self.content_type)
            .field("raw", &self.raw)
            .field("lease_id", &self.lease_id)
            .finish_non_exhaustive()
    }
}

impl Message {
    fn from_wire(m: &Json) -> Self {
        Self {
            id: m
                .get("id")
                .and_then(Json::as_str)
                .unwrap_or_default()
                .to_string(),
            timestamp: util::from_unix_millis(
                m.get("timestamp").and_then(Json::as_f64).unwrap_or(0.0) as i64,
            ),
            attempts: m.get("attempts").and_then(Json::as_u64).unwrap_or(0) as u32,
            content_type: m
                .get("content_type")
                .and_then(Json::as_str)
                .unwrap_or("json")
                .to_string(),
            raw: m.get("body").cloned().unwrap_or(Json::Null),
            lease_id: m.get("lease_id").and_then(Json::as_str).map(str::to_string),
            decisions: None,
        }
    }

    /// The body: the JSON value, the text, or the bytes.
    pub fn body(&self) -> MessageBody {
        match (self.content_type.as_str(), &self.raw) {
            ("bytes", Json::String(s)) => {
                MessageBody::Bytes(util::base64_decode(s).unwrap_or_default())
            }
            ("text", Json::String(s)) => MessageBody::Text(s.clone()),
            _ => MessageBody::Json(self.raw.clone()),
        }
    }

    /// The body decoded as `T` (from the JSON value; a text body is a JSON string).
    pub fn json<T: DeserializeOwned>(&self) -> Result<T> {
        serde_json::from_value(self.raw.clone())
            .map_err(|e| Error::invalid(None, format!("the message is not the expected JSON: {e}")))
    }

    /// The body as text (`text` messages; JSON strings).
    pub fn text(&self) -> Option<&str> {
        match self.content_type.as_str() {
            "bytes" => None,
            _ => self.raw.as_str(),
        }
    }

    /// The bytes of a `bytes` message.
    pub fn bytes(&self) -> Option<Vec<u8>> {
        match (self.content_type.as_str(), &self.raw) {
            ("bytes", Json::String(s)) => util::base64_decode(s),
            _ => None,
        }
    }

    fn decide(&self, d: Decision) {
        if let Some(decisions) = &self.decisions {
            decisions
                .lock()
                .unwrap_or_else(std::sync::PoisonError::into_inner)
                .entry(self.id.clone())
                .or_insert(d);
        }
    }

    /// Acknowledges a message of a pushed batch (the first decision wins).
    pub fn ack(&self) {
        self.decide(Decision::Ack);
    }

    /// Returns a message of a pushed batch to the queue (after the consumer's `retry_delay`);
    /// the first decision wins.
    pub fn retry(&self) {
        self.decide(Decision::Retry(None));
    }

    /// Returns a message of a pushed batch to the queue after `delay` (at most 12 hours).
    pub fn retry_after(&self, delay: Duration) {
        self.decide(Decision::Retry(Some(delay.as_secs().min(MAX_DELAY))));
    }
}

/// A batch pushed to a consumer, like Cloudflare's `MessageBatch`.
///
/// Each message is acknowledged or retried once (the first decision wins); `ack_all` and
/// `retry_all` decide the rest. Undecided messages are acknowledged when the handler returns
/// `Ok` and retried when it returns an error.
#[derive(Debug, Clone)]
pub struct MessageBatch {
    /// The queue's name.
    pub queue: String,
    /// The messages, in the order they were sent.
    pub messages: Vec<Message>,
    decisions: Arc<Mutex<HashMap<String, Decision>>>,
}

impl MessageBatch {
    /// Reads the body of `POST /.opngw/v1/queue`.
    pub fn from_json(body: &Json) -> Result<Self> {
        let bad = || Error::invalid(None, "the body is not a queue batch");
        let obj = body.as_object().ok_or_else(bad)?;
        let messages = match obj.get("messages") {
            None => Vec::new(),
            Some(m) => m
                .as_array()
                .ok_or_else(bad)?
                .iter()
                .filter(|m| m.is_object())
                .collect(),
        };
        let decisions = Arc::new(Mutex::new(HashMap::new()));
        Ok(Self {
            queue: obj
                .get("queue")
                .and_then(Json::as_str)
                .unwrap_or_default()
                .to_string(),
            messages: messages
                .into_iter()
                .map(|m| Message {
                    decisions: Some(decisions.clone()),
                    lease_id: None,
                    ..Message::from_wire(m)
                })
                .collect(),
            decisions,
        })
    }

    /// Acknowledges every message not decided yet.
    pub fn ack_all(&self) {
        self.messages.iter().for_each(Message::ack);
    }

    /// Retries every message not decided yet.
    pub fn retry_all(&self) {
        self.messages.iter().for_each(Message::retry);
    }

    /// The consumer's answer after the handler returned `Ok` (`error` `None`) or failed.
    pub fn answer(&self, error: Option<&str>) -> Json {
        let decided = self
            .decisions
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        let (mut ack, mut retry) = (Vec::new(), Vec::new());
        for m in &self.messages {
            let fallback = if error.is_none() {
                Decision::Ack
            } else {
                Decision::Retry(None)
            };
            match decided.get(&m.id).copied().unwrap_or(fallback) {
                Decision::Ack => ack.push(json!(m.id)),
                Decision::Retry(None) => retry.push(json!({ "id": m.id })),
                Decision::Retry(Some(d)) => retry.push(json!({ "id": m.id, "delay_seconds": d })),
            }
        }
        let mut out = json!({ "ack": ack, "retry": retry });
        if let Some(e) = error {
            out["error"] = json!(truncate(e, 4096));
        }
        out
    }
}

pub(crate) fn truncate(text: &str, max: usize) -> String {
    if text.len() <= max {
        return text.to_string();
    }
    let mut end = max;
    while !text.is_char_boundary(end) {
        end -= 1;
    }
    text[..end].to_string()
}

/// Options of [`Queue::pull`].
#[derive(Debug, Clone, Default)]
pub struct PullOptions {
    /// 1–100 messages (default 10).
    pub batch_size: Option<u32>,
    /// How long the messages stay leased (default 30 s, at most 12 hours).
    pub visibility_timeout: Option<Duration>,
}

/// A pulled message to return to the queue after `delay`.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Retry {
    /// The message's lease.
    pub lease_id: String,
    /// Delay before the next delivery.
    pub delay: Option<Duration>,
}

/// A queue binding. Cheap to clone.
#[derive(Clone)]
pub struct Queue {
    env: Env,
    name: Arc<str>,
    config: Arc<BindingConfig>,
}

impl fmt::Debug for Queue {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "Queue({:?})", self.name)
    }
}

impl Queue {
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

    fn wire(&self, m: &QueueMessage, default_delay: Option<Duration>) -> Result<(Json, usize)> {
        let (body, ct, size) = match &m.body {
            MessageBody::Json(v) => (
                v.clone(),
                "json",
                serde_json::to_vec(v).map_or(0, |b| b.len()),
            ),
            MessageBody::Text(t) => (json!(t), "text", t.len()),
            MessageBody::Bytes(b) => (json!(util::base64_encode(b)), "bytes", b.len()),
        };
        if size > MAX_MESSAGE {
            return Err(Error::too_large(self.b(), "a message has at most 128 KiB"));
        }
        let mut wire = json!({ "body": body, "content_type": ct });
        if let Some(d) = delay_seconds(self.b(), m.delay.or(default_delay))? {
            wire["delay_seconds"] = json!(d);
        }
        Ok((wire, size))
    }

    async fn post(&self, path: &str, payload: Json) -> Result<Json> {
        let url = format!(
            "{}/v1/queue/{}/{path}",
            self.env.base_url(self.b(), Some(&self.config))?,
            util::percent_encode(&self.name, &[])
        );
        let call = Call::new(Method::POST, url, self.b()).json(&payload);
        let response = send_ok(self.env.transport(), call).await?;
        decode_json(response, self.b()).await
    }

    /// Sends one message and returns its id; it is stored durably when `send` returns.
    pub async fn send(&self, message: impl Into<QueueMessage>) -> Result<String> {
        let mut ids = self.send_batch(vec![message.into()], None).await?;
        if ids.is_empty() {
            return Err(Error::unavailable(self.b(), "the proxy returned no id"));
        }
        Ok(ids.remove(0))
    }

    /// Sends a JSON message from any serializable value.
    pub async fn send_json<T: Serialize + ?Sized>(&self, value: &T) -> Result<String> {
        self.send(
            QueueMessage::json(value)
                .map_err(|e| Error::invalid(self.b(), e.message().to_string()))?,
        )
        .await
    }

    /// Sends up to 100 messages (256 KiB together), all or none, and returns their ids.
    /// `delay` applies to the messages without one of their own.
    pub async fn send_batch(
        &self,
        messages: Vec<QueueMessage>,
        delay: Option<Duration>,
    ) -> Result<Vec<String>> {
        if messages.is_empty() {
            return Ok(Vec::new());
        }
        if messages.len() > MAX_BATCH {
            return Err(Error::too_large(
                self.b(),
                "a batch has at most 100 messages",
            ));
        }
        let mut wire = Vec::with_capacity(messages.len());
        let mut total = 0;
        for m in &messages {
            let (w, size) = self.wire(m, delay)?;
            wire.push(w);
            total += size;
        }
        if total > MAX_BATCH_BYTES {
            return Err(Error::too_large(self.b(), "a batch has at most 256 KiB"));
        }
        let out = self.post("messages", json!({ "messages": wire })).await?;
        Ok(out
            .get("ids")
            .and_then(Json::as_array)
            .map(|ids| {
                ids.iter()
                    .map(|i| i.as_str().map_or_else(|| i.to_string(), str::to_string))
                    .collect()
            })
            .unwrap_or_default())
    }

    /// Leases messages for a pull consumer; settle them with [`Queue::ack`] before their
    /// visibility timeout ends, or they are delivered again.
    pub async fn pull(&self, options: PullOptions) -> Result<Vec<Message>> {
        let mut payload = json!({});
        if let Some(n) = options.batch_size {
            payload["batch_size"] = json!(n);
        }
        if let Some(t) = options.visibility_timeout {
            payload["visibility_timeout_ms"] = json!(t.as_millis().max(1) as u64);
        }
        let out = self.post("pull", payload).await?;
        Ok(out
            .get("messages")
            .and_then(Json::as_array)
            .map(|m| m.iter().map(Message::from_wire).collect())
            .unwrap_or_default())
    }

    /// Deletes acknowledged pulled messages and returns retried ones to the queue. Leases that
    /// ran out are skipped. Returns how many it acknowledged and retried.
    pub async fn ack(&self, acks: &[&str], retries: &[Retry]) -> Result<(u64, u64)> {
        let mut wire = Vec::with_capacity(retries.len());
        for r in retries {
            let mut entry = json!({ "lease_id": r.lease_id });
            if let Some(d) = delay_seconds(self.b(), r.delay)?.filter(|d| *d > 0) {
                entry["delay_seconds"] = json!(d);
            }
            wire.push(entry);
        }
        let out = self
            .post("ack", json!({ "acks": acks, "retries": wire }))
            .await?;
        Ok((
            out.get("acked").and_then(Json::as_u64).unwrap_or(0),
            out.get("retried").and_then(Json::as_u64).unwrap_or(0),
        ))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn batch_decisions() {
        let body = json!({"version": 1, "queue": "jobs", "messages": [
            {"id": "a", "timestamp": 1000, "attempts": 1, "content_type": "json", "body": {"n": 1}},
            {"id": "b", "timestamp": 1000, "attempts": 2, "content_type": "text", "body": "zwei"},
            {"id": "c", "timestamp": 1000, "attempts": 1, "content_type": "bytes", "body": "AAE="},
        ]});
        let batch = MessageBatch::from_json(&body).unwrap();
        assert_eq!(batch.messages[0].json::<Json>().unwrap(), json!({"n": 1}));
        assert_eq!(batch.messages[1].text(), Some("zwei"));
        assert_eq!(batch.messages[2].bytes(), Some(vec![0, 1]));
        assert_eq!(batch.messages[2].body(), MessageBody::Bytes(vec![0, 1]));
        batch.messages[1].retry_after(Duration::from_secs(60));
        batch.messages[1].ack(); // the first decision wins
        assert_eq!(
            batch.answer(None),
            json!({"ack": ["a", "c"], "retry": [{"id": "b", "delay_seconds": 60}]})
        );
        let failed = batch.answer(Some("boom"));
        assert_eq!(
            failed["retry"],
            json!([{"id": "a"}, {"id": "b", "delay_seconds": 60}, {"id": "c"}])
        );
        assert_eq!(failed["error"], json!("boom"));
        assert!(MessageBatch::from_json(&json!([])).is_err());
        assert_eq!(truncate("ääää", 3), "ä");
    }
}
