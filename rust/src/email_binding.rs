//! Email bindings (kind `email`, opngw ADR-0108 §8): send mail from code, structured or as a
//! whole MIME message, like Cloudflare's `send_email` binding.
//!
//! The binding's policy (allowed senders and recipients) lives in the manifest; the bindings
//! proxy holds the credential. Received mail is [`email`](crate::email).
//!
//! ```no_run
//! # async fn demo(env: opngw::Env) -> opngw::Result<()> {
//! use opngw::email_binding::{OutgoingAttachment, OutgoingEmail};
//!
//! let mail = env.email("mail")?;
//! let sent = mail
//!     .send(
//!         OutgoingEmail::new("noreply@example.com", ["ada@example.org"], "Your receipt")
//!             .text("Thanks for your order.")
//!             .attachment(OutgoingAttachment::new("receipt.pdf", b"%PDF".to_vec()))
//!             .idempotency_key("order-7"),
//!     )
//!     .await?;
//! let status = mail.status(&sent.id).await?; // status.status: "queued", "sent", …
//! # Ok(()) }
//! ```

use std::collections::BTreeMap;
use std::fmt;
use std::sync::Arc;

use http::Method;
use serde_json::{Map, Value as Json, json};

use crate::env::{BindingConfig, Env};
use crate::error::{Error, Result};
use crate::rpc::{Call, decode_json, send_ok};
use crate::util;

const MAX_IDEMPOTENCY_KEY: usize = 255;
const REPLAYED_HEADER: &str = "idempotent-replayed";

/// An attachment of an [`OutgoingEmail`]; its content is sent base64-encoded.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct OutgoingAttachment {
    /// The file name the recipient sees.
    pub filename: String,
    /// The bytes (a `String` or `&str` converts as UTF-8).
    pub content: Vec<u8>,
    /// The media type; default `application/octet-stream`.
    pub content_type: Option<String>,
    /// `attachment` (the default) or `inline`.
    pub disposition: Option<String>,
    /// The `Content-ID` an inline part is referenced by (`cid:…` in the HTML).
    pub content_id: Option<String>,
}

impl OutgoingAttachment {
    /// An attachment with that file name and content.
    pub fn new(filename: impl Into<String>, content: impl Into<Vec<u8>>) -> Self {
        Self {
            filename: filename.into(),
            content: content.into(),
            ..Self::default()
        }
    }

    /// The same with a media type.
    pub fn content_type(mut self, content_type: impl Into<String>) -> Self {
        self.content_type = Some(content_type.into());
        self
    }

    /// The same as an inline part with that `Content-ID`.
    pub fn inline(mut self, content_id: impl Into<String>) -> Self {
        self.disposition = Some("inline".into());
        self.content_id = Some(content_id.into());
        self
    }
}

/// A structured message: opngw builds, signs and sends the MIME message.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct OutgoingEmail {
    /// The sender (`noreply@example.com` or `Shop <noreply@example.com>`).
    pub from: String,
    /// The recipients.
    pub to: Vec<String>,
    /// Copy recipients.
    pub cc: Vec<String>,
    /// Blind copy recipients.
    pub bcc: Vec<String>,
    /// The `Reply-To` address.
    pub reply_to: Option<String>,
    /// The subject.
    pub subject: String,
    /// The plain text body; `text`, `html` or both.
    pub text: Option<String>,
    /// The HTML body.
    pub html: Option<String>,
    /// Extra headers (`X-…`, `In-Reply-To`, `References`, …).
    pub headers: BTreeMap<String, String>,
    /// Attachments (at most 20).
    pub attachments: Vec<OutgoingAttachment>,
    /// A one-click unsubscribe link (RFC 8058) for a message with exactly one recipient.
    pub unsubscribe: bool,
    /// Sends the message at most once per key (1–255 characters): a retry with the same key
    /// and body answers the first message ([`EmailSendResult::replayed`]).
    pub idempotency_key: Option<String>,
}

impl OutgoingEmail {
    /// A message from `from` to `to` with that subject.
    pub fn new<I, S>(from: impl Into<String>, to: I, subject: impl Into<String>) -> Self
    where
        I: IntoIterator<Item = S>,
        S: Into<String>,
    {
        Self {
            from: from.into(),
            to: to.into_iter().map(Into::into).collect(),
            subject: subject.into(),
            ..Self::default()
        }
    }

    /// The same with a plain text body.
    pub fn text(mut self, text: impl Into<String>) -> Self {
        self.text = Some(text.into());
        self
    }

    /// The same with an HTML body.
    pub fn html(mut self, html: impl Into<String>) -> Self {
        self.html = Some(html.into());
        self
    }

    /// The same with a copy recipient more.
    pub fn cc(mut self, address: impl Into<String>) -> Self {
        self.cc.push(address.into());
        self
    }

    /// The same with a blind copy recipient more.
    pub fn bcc(mut self, address: impl Into<String>) -> Self {
        self.bcc.push(address.into());
        self
    }

    /// The same with a `Reply-To` address.
    pub fn reply_to(mut self, address: impl Into<String>) -> Self {
        self.reply_to = Some(address.into());
        self
    }

    /// The same with a header more.
    pub fn header(mut self, name: impl Into<String>, value: impl Into<String>) -> Self {
        self.headers.insert(name.into(), value.into());
        self
    }

    /// The same with an attachment more.
    pub fn attachment(mut self, attachment: OutgoingAttachment) -> Self {
        self.attachments.push(attachment);
        self
    }

    /// The same with a one-click unsubscribe link.
    pub fn unsubscribe(mut self) -> Self {
        self.unsubscribe = true;
        self
    }

    /// The same with an idempotency key.
    pub fn idempotency_key(mut self, key: impl Into<String>) -> Self {
        self.idempotency_key = Some(key.into());
        self
    }
}

/// A whole MIME message with its envelope, like Cloudflare's `EmailMessage(from, to, raw)`.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct RawEmail {
    /// The envelope sender; equals the address of the message's `From` header.
    pub from: String,
    /// The envelope recipients.
    pub to: Vec<String>,
    /// The message (headers and body).
    pub raw: Vec<u8>,
    /// See [`OutgoingEmail::idempotency_key`].
    pub idempotency_key: Option<String>,
}

impl RawEmail {
    /// A raw message from `from` to `to`.
    pub fn new<I, S>(from: impl Into<String>, to: I, raw: impl Into<Vec<u8>>) -> Self
    where
        I: IntoIterator<Item = S>,
        S: Into<String>,
    {
        Self {
            from: from.into(),
            to: to.into_iter().map(Into::into).collect(),
            raw: raw.into(),
            idempotency_key: None,
        }
    }

    /// The same with an idempotency key.
    pub fn idempotency_key(mut self, key: impl Into<String>) -> Self {
        self.idempotency_key = Some(key.into());
        self
    }
}

/// What [`EmailBinding::send`] takes: a structured or a raw message.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum OutgoingMessage {
    /// A structured message.
    Structured(OutgoingEmail),
    /// A whole MIME message.
    Raw(RawEmail),
}

impl From<OutgoingEmail> for OutgoingMessage {
    fn from(m: OutgoingEmail) -> Self {
        Self::Structured(m)
    }
}

impl From<RawEmail> for OutgoingMessage {
    fn from(m: RawEmail) -> Self {
        Self::Raw(m)
    }
}

/// A delivery event of a message.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct EmailEvent {
    /// The event's id.
    pub id: String,
    /// `queued`, `sent`, `deferred`, `failed`, `delivered`, `bounced`, `complained`,
    /// `suppressed`, `unsubscribed` (the wire's `type`).
    pub kind: String,
    /// The recipient it concerns, where one applies.
    pub recipient: Option<String>,
    /// Status code and diagnostic, never content.
    pub detail: Option<String>,
    /// When it happened (RFC 3339).
    pub created_at: String,
}

/// What [`EmailBinding::send`] returns: the message as opngw keeps it.
#[derive(Debug, Clone, PartialEq)]
pub struct EmailSendResult {
    /// The message's id, for [`EmailBinding::status`].
    pub id: String,
    /// `queued`, `deferred`, `sent` or `failed`.
    pub status: String,
    /// The sender.
    pub from: String,
    /// The envelope recipients (To, Cc and Bcc).
    pub recipients: Vec<String>,
    /// Bytes of the message.
    pub size: u64,
    /// Delivery attempts so far.
    pub attempts: u64,
    /// Why the last attempt failed.
    pub last_error: Option<String>,
    /// When it was accepted (RFC 3339).
    pub created_at: String,
    /// When the relay took it.
    pub sent_at: Option<String>,
    /// Whether the answer is the first message of the same idempotency key.
    pub replayed: bool,
    /// The whole answer, with fields this version does not name.
    pub view: Json,
}

/// What [`EmailBinding::status`] returns: the message and its delivery events.
#[derive(Debug, Clone, PartialEq)]
pub struct EmailStatus {
    /// The message's id.
    pub id: String,
    /// `queued`, `deferred`, `sent` or `failed`.
    pub status: String,
    /// The sender.
    pub from: String,
    /// The envelope recipients (To, Cc and Bcc).
    pub recipients: Vec<String>,
    /// Bytes of the message.
    pub size: u64,
    /// Delivery attempts so far.
    pub attempts: u64,
    /// Why the last attempt failed.
    pub last_error: Option<String>,
    /// When it was accepted (RFC 3339).
    pub created_at: String,
    /// When the relay took it.
    pub sent_at: Option<String>,
    /// Its delivery events, oldest first.
    pub events: Vec<EmailEvent>,
    /// The whole answer, with fields this version does not name.
    pub view: Json,
}

fn text(v: &Json, key: &str) -> String {
    v.get(key)
        .and_then(Json::as_str)
        .unwrap_or_default()
        .to_string()
}

fn optional(v: &Json, key: &str) -> Option<String> {
    v.get(key).and_then(Json::as_str).map(str::to_string)
}

fn number(v: &Json, key: &str) -> u64 {
    v.get(key).and_then(Json::as_u64).unwrap_or_default()
}

fn recipients(v: &Json) -> Vec<String> {
    v.get("recipients")
        .and_then(Json::as_array)
        .map(|r| {
            r.iter()
                .filter_map(Json::as_str)
                .map(str::to_string)
                .collect()
        })
        .unwrap_or_default()
}

/// An email binding. Cheap to clone.
#[derive(Clone)]
pub struct EmailBinding {
    env: Env,
    name: Arc<str>,
    config: Arc<BindingConfig>,
}

impl fmt::Debug for EmailBinding {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "EmailBinding({:?})", self.name)
    }
}

impl EmailBinding {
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

    fn url(&self, rest: &str) -> Result<String> {
        Ok(format!(
            "{}/v1/email/{}/messages{rest}",
            self.env.base_url(self.b(), Some(&self.config))?,
            util::percent_encode(&self.name, &[])
        ))
    }

    fn check(&self, from: &str, to: &[String], key: Option<&str>) -> Result<()> {
        if from.trim().is_empty() {
            return Err(Error::invalid(self.b(), "a message needs a from address"));
        }
        if to.iter().all(|t| t.trim().is_empty()) {
            return Err(Error::invalid(self.b(), "a message needs a recipient"));
        }
        if let Some(key) = key {
            let n = key.chars().count();
            if n == 0 || n > MAX_IDEMPOTENCY_KEY {
                return Err(Error::invalid(
                    self.b(),
                    "an idempotency key has 1–255 characters",
                ));
            }
        }
        Ok(())
    }

    fn body(&self, message: &OutgoingMessage) -> Result<(Json, Option<String>)> {
        match message {
            OutgoingMessage::Raw(m) => {
                self.check(&m.from, &m.to, m.idempotency_key.as_deref())?;
                if m.raw.is_empty() {
                    return Err(Error::invalid(self.b(), "a raw message is empty"));
                }
                let body = json!({
                    "from": m.from,
                    "to": m.to,
                    "raw": util::base64_encode(&m.raw),
                });
                Ok((body, m.idempotency_key.clone()))
            }
            OutgoingMessage::Structured(m) => {
                self.check(&m.from, &m.to, m.idempotency_key.as_deref())?;
                let mut body = Map::new();
                body.insert("from".into(), json!(m.from));
                body.insert("to".into(), json!(m.to));
                if !m.cc.is_empty() {
                    body.insert("cc".into(), json!(m.cc));
                }
                if !m.bcc.is_empty() {
                    body.insert("bcc".into(), json!(m.bcc));
                }
                if let Some(r) = &m.reply_to {
                    body.insert("reply_to".into(), json!(r));
                }
                body.insert("subject".into(), json!(m.subject));
                if let Some(t) = &m.text {
                    body.insert("text".into(), json!(t));
                }
                if let Some(h) = &m.html {
                    body.insert("html".into(), json!(h));
                }
                if !m.headers.is_empty() {
                    body.insert("headers".into(), json!(m.headers));
                }
                if !m.attachments.is_empty() {
                    let list: Vec<Json> = m
                        .attachments
                        .iter()
                        .map(|a| {
                            let mut out = Map::new();
                            out.insert("filename".into(), json!(a.filename));
                            out.insert("content".into(), json!(util::base64_encode(&a.content)));
                            if let Some(t) = &a.content_type {
                                out.insert("content_type".into(), json!(t));
                            }
                            if let Some(d) = &a.disposition {
                                out.insert("disposition".into(), json!(d));
                            }
                            if let Some(c) = &a.content_id {
                                out.insert("content_id".into(), json!(c));
                            }
                            Json::Object(out)
                        })
                        .collect();
                    body.insert("attachments".into(), Json::Array(list));
                }
                if m.unsubscribe {
                    body.insert("unsubscribe".into(), json!(true));
                }
                Ok((Json::Object(body), m.idempotency_key.clone()))
            }
        }
    }

    /// Sends a message: an [`OutgoingEmail`] or a [`RawEmail`].
    ///
    /// Refusals keep their codes: `Rejected` for `from_not_allowed`, `destination_not_allowed`
    /// (the binding's policy), `domain_not_verified` and `recipient_suppressed`; `RateLimited`
    /// for `rate_limited` and `queue_full` (with [`Error::retry_after`]); `TooLarge`,
    /// `Invalid`, `Unavailable`; `idempotency_conflict` when the key was used for another
    /// message.
    pub async fn send(&self, message: impl Into<OutgoingMessage>) -> Result<EmailSendResult> {
        let (body, key) = self.body(&message.into())?;
        let mut call = Call::new(Method::POST, self.url("")?, self.b()).json(&body);
        if let Some(key) = &key {
            call = call.header("idempotency-key", key)?;
        }
        let response = send_ok(self.env.transport(), call).await?;
        let replayed = response.status().as_u16() == 200
            || response
                .headers()
                .get(REPLAYED_HEADER)
                .and_then(|v| v.to_str().ok())
                .is_some_and(|v| v.eq_ignore_ascii_case("true"));
        let view: Json = decode_json(response, self.b()).await?;
        let id = text(&view, "id");
        if id.is_empty() {
            return Err(Error::unavailable(
                self.b(),
                "the proxy returned no message id",
            ));
        }
        Ok(EmailSendResult {
            id,
            status: text(&view, "status"),
            from: text(&view, "from"),
            recipients: recipients(&view),
            size: number(&view, "size"),
            attempts: number(&view, "attempts"),
            last_error: optional(&view, "last_error"),
            created_at: text(&view, "created_at"),
            sent_at: optional(&view, "sent_at"),
            replayed,
            view,
        })
    }

    /// Sends a whole MIME message from `from` to `to` (a [`RawEmail`] without idempotency key).
    pub async fn send_raw<I, S>(
        &self,
        from: &str,
        to: I,
        raw: impl Into<Vec<u8>>,
    ) -> Result<EmailSendResult>
    where
        I: IntoIterator<Item = S>,
        S: Into<String>,
    {
        self.send(RawEmail::new(from, to, raw)).await
    }

    /// The message of that id, sent through this binding, with its delivery events; a missing
    /// one is `MessageNotFound`.
    pub async fn status(&self, id: &str) -> Result<EmailStatus> {
        if id.is_empty() {
            return Err(Error::invalid(self.b(), "a message id is not empty"));
        }
        let url = self.url(&format!("/{}", util::percent_encode(id, &[])))?;
        let response = send_ok(self.env.transport(), Call::new(Method::GET, url, self.b())).await?;
        let view: Json = decode_json(response, self.b()).await?;
        let events = view
            .get("events")
            .and_then(Json::as_array)
            .map(|list| {
                list.iter()
                    .map(|e| EmailEvent {
                        id: text(e, "id"),
                        kind: text(e, "type"),
                        recipient: optional(e, "recipient"),
                        detail: optional(e, "detail"),
                        created_at: text(e, "created_at"),
                    })
                    .collect()
            })
            .unwrap_or_default();
        Ok(EmailStatus {
            id: text(&view, "id"),
            status: text(&view, "status"),
            from: text(&view, "from"),
            recipients: recipients(&view),
            size: number(&view, "size"),
            attempts: number(&view, "attempts"),
            last_error: optional(&view, "last_error"),
            created_at: text(&view, "created_at"),
            sent_at: optional(&view, "sent_at"),
            events,
            view,
        })
    }
}
