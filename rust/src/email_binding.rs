//! Email bindings (kind `email`, opngw ADR-0117 §4): Cloudflare's `send_email` binding.
//!
//! [`EmailBinding::send`] takes Cloudflare's message builder ([`EmailMessageBuilder`]) or a raw
//! MIME message ([`RawEmail`], Cloudflare's `EmailMessage(from, to, raw)`) and answers the
//! message's `Message-ID`. The email service's refusals are an [`Error`] of
//! [`ErrorKind::Email`] whose [`code`](Error::code) is Cloudflare's
//! `E_*` code; a message that does not match the interface (no recipient, an attachment without
//! a file name or type) is [`ErrorKind::Invalid`] before any request.
//! The binding's policy (allowed senders and recipients) lives in the manifest; the bindings
//! proxy holds the credential. Received mail is [`email`](crate::email).
//!
//! ```no_run
//! # async fn demo(env: opngw::Env) -> opngw::Result<()> {
//! use opngw::email_binding::{Attachment, EmailAddress, EmailMessageBuilder};
//!
//! let mail = env.email("mail")?;
//! let sent = mail
//!     .send(
//!         EmailMessageBuilder::new(EmailAddress::named("noreply@example.com", "Shop"), "Your receipt")
//!             .to("ada@example.org")
//!             .text("Thanks for your order.")
//!             .attachment(Attachment::new(b"%PDF".to_vec(), "receipt.pdf", "application/pdf"))
//!             .idempotency_key("order-7"),
//!     )
//!     .await;
//! match sent {
//!     Ok(sent) => println!("{}", sent.message_id), // "<…@example.com>"
//!     Err(e) if e.code() == "E_RECIPIENT_SUPPRESSED" => {}
//!     Err(e) => return Err(e),
//! }
//! # Ok(()) }
//! ```

#![allow(deprecated)] // ADR-0108's OutgoingEmail and OutgoingAttachment stay until 0.3.0.

use std::collections::BTreeMap;
use std::fmt;
use std::sync::Arc;

use http::Method;
use serde_json::{Map, Value as Json, json};

use crate::env::{BindingConfig, Env};
use crate::error::{Error, ErrorKind, Result};
use crate::rpc::{Call, decode_json, send_ok};
use crate::util;

const MAX_IDEMPOTENCY_KEY: usize = 255;

/// An address, like Cloudflare's `EmailAddress`. Without a name it is sent as the address alone,
/// which may then also be `Shop <noreply@example.com>`.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct EmailAddress {
    /// The address.
    pub email: String,
    /// The display name.
    pub name: Option<String>,
}

impl EmailAddress {
    /// An address without a display name.
    pub fn new(email: impl Into<String>) -> Self {
        Self {
            email: email.into(),
            name: None,
        }
    }

    /// An address with a display name.
    pub fn named(email: impl Into<String>, name: impl Into<String>) -> Self {
        Self {
            email: email.into(),
            name: Some(name.into()),
        }
    }
}

impl From<&str> for EmailAddress {
    fn from(email: &str) -> Self {
        Self::new(email)
    }
}

impl From<String> for EmailAddress {
    fn from(email: String) -> Self {
        Self::new(email)
    }
}

/// How an [`Attachment`] is shown.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub enum Disposition {
    /// A file to download (`attachment`).
    #[default]
    Attachment,
    /// A part the HTML references as `cid:` (`inline`, with a content id).
    Inline,
}

impl Disposition {
    fn as_str(self) -> &'static str {
        match self {
            Self::Attachment => "attachment",
            Self::Inline => "inline",
        }
    }
}

/// A file attached to an [`EmailMessageBuilder`], like Cloudflare's; its content is sent
/// base64-encoded.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct Attachment {
    /// The bytes.
    pub content: Vec<u8>,
    /// The file name the recipient sees.
    pub filename: String,
    /// The media type (Cloudflare's `type`).
    pub content_type: String,
    /// `attachment` (the default) or `inline`.
    pub disposition: Disposition,
    /// The `Content-ID` an inline part is referenced by (`cid:…` in the HTML).
    pub content_id: Option<String>,
}

impl Attachment {
    /// An attachment with that content, file name and media type.
    pub fn new(
        content: impl Into<Vec<u8>>,
        filename: impl Into<String>,
        content_type: impl Into<String>,
    ) -> Self {
        Self {
            content: content.into(),
            filename: filename.into(),
            content_type: content_type.into(),
            ..Self::default()
        }
    }

    /// The same as an inline part with that `Content-ID`.
    pub fn inline(mut self, content_id: impl Into<String>) -> Self {
        self.disposition = Disposition::Inline;
        self.content_id = Some(content_id.into());
        self
    }
}

/// Cloudflare's message builder: opngw builds, signs and sends the MIME message. At least one
/// recipient in `to`, `cc` or `bcc` (together at most 50), `text`, `html` or both, at most 32
/// attachments, custom headers by Cloudflare's rules (opngw ADR-0117 §5).
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct EmailMessageBuilder {
    /// The sender.
    pub from: EmailAddress,
    /// The recipients.
    pub to: Vec<EmailAddress>,
    /// Copy recipients.
    pub cc: Vec<EmailAddress>,
    /// Blind copy recipients.
    pub bcc: Vec<EmailAddress>,
    /// The `Reply-To` address.
    pub reply_to: Option<EmailAddress>,
    /// The subject.
    pub subject: String,
    /// The plain text body.
    pub text: Option<String>,
    /// The HTML body.
    pub html: Option<String>,
    /// Custom headers (`X-…`, `In-Reply-To`, `References`, `List-Unsubscribe`, …).
    pub headers: BTreeMap<String, String>,
    /// Attachments.
    pub attachments: Vec<Attachment>,
    /// opngw: a one-click unsubscribe link (RFC 8058) for a message with exactly one recipient.
    pub unsubscribe: bool,
    /// opngw: sends the message at most once per key (1–255 characters) within 24 hours.
    pub idempotency_key: Option<String>,
}

impl EmailMessageBuilder {
    /// A message from `from` with that subject; add recipients with [`to`](Self::to),
    /// [`cc`](Self::cc) or [`bcc`](Self::bcc).
    pub fn new(from: impl Into<EmailAddress>, subject: impl Into<String>) -> Self {
        Self {
            from: from.into(),
            subject: subject.into(),
            ..Self::default()
        }
    }

    /// The same with a recipient more.
    pub fn to(mut self, address: impl Into<EmailAddress>) -> Self {
        self.to.push(address.into());
        self
    }

    /// The same with a copy recipient more.
    pub fn cc(mut self, address: impl Into<EmailAddress>) -> Self {
        self.cc.push(address.into());
        self
    }

    /// The same with a blind copy recipient more.
    pub fn bcc(mut self, address: impl Into<EmailAddress>) -> Self {
        self.bcc.push(address.into());
        self
    }

    /// The same with a `Reply-To` address.
    pub fn reply_to(mut self, address: impl Into<EmailAddress>) -> Self {
        self.reply_to = Some(address.into());
        self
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

    /// The same with a header more.
    pub fn header(mut self, name: impl Into<String>, value: impl Into<String>) -> Self {
        self.headers.insert(name.into(), value.into());
        self
    }

    /// The same with an attachment more.
    pub fn attachment(mut self, attachment: Attachment) -> Self {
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

/// ADR-0108's attachment; the media type defaults to `application/octet-stream`.
#[deprecated(since = "0.2.0", note = "use Attachment; removed in 0.3.0")]
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct OutgoingAttachment {
    /// The file name the recipient sees.
    pub filename: String,
    /// The bytes.
    pub content: Vec<u8>,
    /// The media type.
    pub content_type: Option<String>,
    /// `attachment` (the default) or `inline`.
    pub disposition: Option<String>,
    /// The `Content-ID` of an inline part.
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

/// ADR-0108's structured message.
#[deprecated(since = "0.2.0", note = "use EmailMessageBuilder; removed in 0.3.0")]
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct OutgoingEmail {
    /// The sender.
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
    /// The plain text body.
    pub text: Option<String>,
    /// The HTML body.
    pub html: Option<String>,
    /// Extra headers.
    pub headers: BTreeMap<String, String>,
    /// Attachments.
    pub attachments: Vec<OutgoingAttachment>,
    /// A one-click unsubscribe link.
    pub unsubscribe: bool,
    /// An idempotency key.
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

    /// The same with an attachment more.
    pub fn attachment(mut self, attachment: OutgoingAttachment) -> Self {
        self.attachments.push(attachment);
        self
    }

    /// The same with an idempotency key.
    pub fn idempotency_key(mut self, key: impl Into<String>) -> Self {
        self.idempotency_key = Some(key.into());
        self
    }
}

impl From<OutgoingEmail> for EmailMessageBuilder {
    fn from(m: OutgoingEmail) -> Self {
        Self {
            from: m.from.into(),
            to: m.to.into_iter().map(Into::into).collect(),
            cc: m.cc.into_iter().map(Into::into).collect(),
            bcc: m.bcc.into_iter().map(Into::into).collect(),
            reply_to: m.reply_to.map(Into::into),
            subject: m.subject,
            text: m.text,
            html: m.html,
            headers: m.headers,
            attachments: m
                .attachments
                .into_iter()
                .map(|a| Attachment {
                    content: a.content,
                    filename: a.filename,
                    content_type: a
                        .content_type
                        .unwrap_or_else(|| "application/octet-stream".into()),
                    disposition: if a.disposition.as_deref() == Some("inline") {
                        Disposition::Inline
                    } else {
                        Disposition::Attachment
                    },
                    content_id: a.content_id,
                })
                .collect(),
            unsubscribe: m.unsubscribe,
            idempotency_key: m.idempotency_key,
        }
    }
}

/// A whole MIME message with its envelope, like Cloudflare's `EmailMessage(from, to, raw)`.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct RawEmail {
    /// The envelope sender; equals the address of the message's `From` header.
    pub from: String,
    /// The envelope recipients.
    pub to: Vec<String>,
    /// The message (headers and body), sent as text.
    pub raw: Vec<u8>,
    /// opngw: an idempotency key.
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

/// What [`EmailBinding::send`] takes: Cloudflare's builder or a raw message.
#[derive(Debug, Clone, PartialEq, Eq)]
#[allow(clippy::large_enum_variant)] // built once per send and moved, never stored
pub enum OutgoingMessage {
    /// Cloudflare's message builder.
    Builder(EmailMessageBuilder),
    /// A whole MIME message.
    Raw(RawEmail),
}

impl From<EmailMessageBuilder> for OutgoingMessage {
    fn from(m: EmailMessageBuilder) -> Self {
        Self::Builder(m)
    }
}

impl From<OutgoingEmail> for OutgoingMessage {
    fn from(m: OutgoingEmail) -> Self {
        Self::Builder(m.into())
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

/// What [`EmailBinding::send`] returns, like Cloudflare's `EmailSendResult`.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct EmailSendResult {
    /// The message's `Message-ID` header (`<…@domain>`); [`EmailBinding::status`] takes it.
    pub message_id: String,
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

/// The uuid of a `Message-ID` of opngw's form, `<{uuid without dashes}@domain>`.
fn opngw_uuid(id: &str) -> Option<String> {
    let inner = id.strip_prefix('<').unwrap_or(id);
    let inner = inner.strip_suffix('>').unwrap_or(inner);
    let (local, domain) = inner.split_once('@')?;
    let ok = local.len() == 32
        && local.bytes().all(|b| b.is_ascii_hexdigit())
        && !domain.is_empty()
        && !domain.contains(['@', '<', '>'])
        && !domain.chars().any(char::is_whitespace);
    ok.then(|| local.to_ascii_lowercase())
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
            "{}/v1/email/{}/{rest}",
            self.env.base_url(self.b(), Some(&self.config))?,
            util::percent_encode(&self.name, &[])
        ))
    }

    fn key(&self, key: Option<&str>) -> Result<()> {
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

    /// One address as the RPC takes it: a string, or `{address, name}`.
    fn address(&self, a: &EmailAddress, field: &str) -> Result<Json> {
        if a.email.trim().is_empty() {
            return Err(Error::invalid(
                self.b(),
                format!("{field} needs an email address"),
            ));
        }
        Ok(match &a.name {
            None => json!(a.email),
            Some(name) => json!({"address": a.email, "name": name}),
        })
    }

    /// The call and its body: `send` with Cloudflare's builder (snake case), or `send_raw`.
    fn body(&self, message: &OutgoingMessage) -> Result<(&'static str, Json, Option<String>)> {
        match message {
            OutgoingMessage::Raw(m) => {
                if m.from.trim().is_empty() {
                    return Err(Error::invalid(self.b(), "a message needs a from address"));
                }
                if m.to.is_empty() || m.to.iter().any(|t| t.trim().is_empty()) {
                    return Err(Error::invalid(self.b(), "a message needs a recipient"));
                }
                self.key(m.idempotency_key.as_deref())?;
                if m.raw.is_empty() {
                    return Err(Error::invalid(self.b(), "a raw message is empty"));
                }
                let body = json!({
                    "from": m.from,
                    "recipients": m.to,
                    "mime_message": String::from_utf8_lossy(&m.raw),
                });
                Ok(("send_raw", body, m.idempotency_key.clone()))
            }
            OutgoingMessage::Builder(m) => {
                self.key(m.idempotency_key.as_deref())?;
                let mut body = Map::new();
                body.insert("from".into(), self.address(&m.from, "from")?);
                let mut count = 0;
                for (field, list) in [("to", &m.to), ("cc", &m.cc), ("bcc", &m.bcc)] {
                    if list.is_empty() {
                        continue;
                    }
                    let wire = list
                        .iter()
                        .map(|a| self.address(a, field))
                        .collect::<Result<Vec<_>>>()?;
                    count += wire.len();
                    body.insert(field.into(), Json::Array(wire));
                }
                if count == 0 {
                    return Err(Error::invalid(
                        self.b(),
                        "a message needs at least one recipient in to, cc or bcc",
                    ));
                }
                if let Some(r) = &m.reply_to {
                    body.insert("reply_to".into(), self.address(r, "reply_to")?);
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
                    let mut list = Vec::new();
                    for (i, a) in m.attachments.iter().enumerate() {
                        if a.filename.is_empty() {
                            return Err(Error::invalid(
                                self.b(),
                                format!("attachment {i} needs a file name"),
                            ));
                        }
                        if a.content_type.is_empty() {
                            return Err(Error::invalid(
                                self.b(),
                                format!("attachment {i} needs a media type"),
                            ));
                        }
                        let mut out = Map::new();
                        out.insert("content".into(), json!(util::base64_encode(&a.content)));
                        out.insert("filename".into(), json!(a.filename));
                        out.insert("type".into(), json!(a.content_type));
                        out.insert("disposition".into(), json!(a.disposition.as_str()));
                        match (&a.content_id, a.disposition) {
                            (Some(c), _) => {
                                out.insert("content_id".into(), json!(c));
                            }
                            (None, Disposition::Inline) => {
                                return Err(Error::invalid(
                                    self.b(),
                                    format!("attachment {i}: an inline part needs a content id"),
                                ));
                            }
                            (None, Disposition::Attachment) => {}
                        }
                        list.push(Json::Object(out));
                    }
                    body.insert("attachments".into(), Json::Array(list));
                }
                if m.unsubscribe {
                    body.insert("unsubscribe".into(), json!(true));
                }
                Ok(("send", Json::Object(body), m.idempotency_key.clone()))
            }
        }
    }

    /// Sends Cloudflare's message builder ([`EmailMessageBuilder`]) or a raw message
    /// ([`RawEmail`]) and answers once opngw has queued it.
    ///
    /// The email service's refusals are [`ErrorKind::Email`] with Cloudflare's `E_*` code in
    /// [`Error::code`] (`E_RATE_LIMIT_EXCEEDED` with [`Error::retry_after`]); a message that does
    /// not match the interface is [`ErrorKind::Invalid`] before any request.
    pub async fn send(&self, message: impl Into<OutgoingMessage>) -> Result<EmailSendResult> {
        let (call, body, key) = self.body(&message.into())?;
        let mut request = Call::new(Method::POST, self.url(call)?, self.b()).json(&body);
        if let Some(key) = &key {
            request = request.header("idempotency-key", key)?;
        }
        let response = match send_ok(self.env.transport(), request).await {
            Ok(r) => r,
            // The proxy's own size limit, before the email service saw the message.
            Err(e) if e.kind() == ErrorKind::TooLarge => {
                return Err(Error::new(
                    ErrorKind::Email,
                    "E_CONTENT_TOO_LARGE",
                    e.message().to_string(),
                )
                .with_binding(self.b())
                .with_status(e.status()));
            }
            Err(e) => return Err(e),
        };
        let answer: Json = decode_json(response, self.b()).await?;
        let message_id = text(&answer, "message_id");
        if message_id.is_empty() {
            return Err(Error::unavailable(self.b(), "the answer has no message_id"));
        }
        Ok(EmailSendResult { message_id })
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

    /// opngw's: the message (by its `message_id` or opngw's id), sent through this binding, with
    /// its delivery events; a missing one is `MessageNotFound`.
    pub async fn status(&self, id: &str) -> Result<EmailStatus> {
        if id.is_empty() {
            return Err(Error::invalid(self.b(), "a message id is not empty"));
        }
        let id = opngw_uuid(id).unwrap_or_else(|| id.to_string());
        let url = self.url(&format!("messages/{}", util::percent_encode(&id, &[])))?;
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
