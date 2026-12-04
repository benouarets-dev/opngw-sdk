//! Received mail for a component's email handler (opngw ADR-0111 §6).
//!
//! Like Cloudflare Email Workers: a routing rule with `action: worker` sends a message to a
//! component that declares `triggers.email: true`, and the control plane calls
//! `POST /.opngw/v1/email` with it. The handler rejects it, forwards it to verified destinations
//! or replies to its sender; the calls are collected and carried out by the control plane after
//! the handler returns. [`Invocations::email`](crate::Invocations::email) answers the call:
//!
//! ```no_run
//! let invocations = opngw::Invocations::new().email(|message: opngw::EmailMessage| async move {
//!     if message.auth.dmarc == "fail" {
//!         message.set_reject("DMARC failed");
//!         return Ok(());
//!     }
//!     message.forward("support@example.net", [("X-Ticket", "42")])?;
//!     message.reply(opngw::EmailReply::text(format!("Re: {}", message.subject.as_deref().unwrap_or("")), "Thanks, got it."))?;
//!     Ok::<_, opngw::BoxError>(())
//! });
//! ```

use std::collections::BTreeMap;
use std::fmt;
use std::sync::{Arc, Mutex, PoisonError};
use std::time::SystemTime;

use serde_json::{Map, Value as Json, json};

use crate::error::{Error, Result};
use crate::util;

/// The path of received mail.
pub const EMAIL_PATH: &str = "/.opngw/v1/email";

/// SPF, DKIM and DMARC of a received message, as the edge checked them.
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct EmailAuth {
    /// `pass`, `fail`, `softfail`, `neutral`, `none`, `temperror` or `permerror`.
    pub spf: String,
    /// `pass`, `fail` or `none`.
    pub dkim: String,
    /// `pass`, `fail` or `none`.
    pub dmarc: String,
    /// The From domain's DMARC policy (`none`, `quarantine`, `reject`), when it has one.
    pub dmarc_policy: Option<String>,
}

/// An attachment of a received message (its content is in `raw`).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct EmailAttachment {
    /// Its file name, when it has one.
    pub filename: Option<String>,
    /// Its content type.
    pub content_type: String,
    /// Its decoded size in bytes.
    pub size: u64,
}

/// A reply to a received message's envelope sender: a whole MIME message (whose From is the
/// original recipient) or the structured fields, from which opngw writes the message.
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct EmailReply {
    /// The subject.
    pub subject: Option<String>,
    /// The text body.
    pub text: Option<String>,
    /// The HTML body.
    pub html: Option<String>,
    /// Extra headers.
    pub headers: BTreeMap<String, String>,
    /// A whole MIME message instead of the fields above.
    pub raw: Option<Vec<u8>>,
}

impl EmailReply {
    /// A text reply with a subject.
    pub fn text(subject: impl Into<String>, text: impl Into<String>) -> Self {
        Self {
            subject: Some(subject.into()),
            text: Some(text.into()),
            ..Self::default()
        }
    }

    /// A whole MIME message.
    pub fn raw(raw: impl Into<Vec<u8>>) -> Self {
        Self {
            raw: Some(raw.into()),
            ..Self::default()
        }
    }

    fn to_json(&self) -> Json {
        if let Some(raw) = &self.raw {
            return json!({ "raw": util::base64_encode(raw) });
        }
        let mut out = Map::new();
        for (key, value) in [
            ("subject", &self.subject),
            ("text", &self.text),
            ("html", &self.html),
        ] {
            if let Some(v) = value {
                out.insert(key.into(), json!(v));
            }
        }
        if !self.headers.is_empty() {
            out.insert("headers".into(), json!(self.headers));
        }
        Json::Object(out)
    }
}

#[derive(Debug, Default)]
struct Calls {
    reject: Option<String>,
    forward: Vec<Json>,
    reply: Option<Json>,
}

/// A received message, like `ForwardableEmailMessage` on Workers. Cheap to clone; clones
/// share what the handler decided.
#[derive(Clone)]
pub struct EmailMessage {
    /// The message's id in opngw's activity log.
    pub id: String,
    /// The envelope sender (empty for a bounce).
    pub from: String,
    /// The one recipient this call is for.
    pub to: String,
    /// The routing domain the message came in for.
    pub domain: String,
    /// When the edge received it.
    pub received_at: Option<SystemTime>,
    /// The header fields in order, as name and value.
    pub headers: Vec<(String, String)>,
    /// The subject.
    pub subject: Option<String>,
    /// The `Message-ID` header, with its angle brackets.
    pub message_id: Option<String>,
    /// The text body; `None` when the message had none or was `truncated`.
    pub text: Option<String>,
    /// The HTML body; `None` when the message had none or was `truncated`.
    pub html: Option<String>,
    /// The attachments (their content is in `raw`).
    pub attachments: Vec<EmailAttachment>,
    /// The whole message as received.
    pub raw: Arc<[u8]>,
    /// The size of `raw` in bytes.
    pub raw_size: u64,
    /// `text` and `html` were left out to keep the call within 1 MiB; `raw` is complete.
    pub truncated: bool,
    /// SPF, DKIM and DMARC.
    pub auth: EmailAuth,
    calls: Arc<Mutex<Calls>>,
}

impl fmt::Debug for EmailMessage {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("EmailMessage")
            .field("id", &self.id)
            .field("from", &self.from)
            .field("to", &self.to)
            .field("subject", &self.subject)
            .field("raw_size", &self.raw_size)
            .finish_non_exhaustive()
    }
}

fn string(value: Option<&Json>) -> Option<String> {
    value.and_then(Json::as_str).map(str::to_string)
}

fn valid_header(name: &str, value: &str) -> bool {
    !name.is_empty() && !name.contains([' ', ':', '\r', '\n']) && !value.contains(['\r', '\n'])
}

impl EmailMessage {
    /// Reads the body of `POST /.opngw/v1/email`.
    pub fn from_json(body: &Json) -> Result<Self> {
        let bad = || Error::invalid(None, "the body is not a received message");
        let obj = body.as_object().ok_or_else(bad)?;
        let raw = util::base64_decode(obj.get("raw").and_then(Json::as_str).unwrap_or_default())
            .ok_or_else(bad)?;
        let headers = obj
            .get("headers")
            .and_then(Json::as_array)
            .map(|pairs| {
                pairs
                    .iter()
                    .filter_map(|p| match p.as_array().map(Vec::as_slice) {
                        Some([Json::String(n), Json::String(v)]) => Some((n.clone(), v.clone())),
                        _ => None,
                    })
                    .collect()
            })
            .unwrap_or_default();
        let attachments = obj
            .get("attachments")
            .and_then(Json::as_array)
            .map(|list| {
                list.iter()
                    .filter(|a| a.is_object())
                    .map(|a| EmailAttachment {
                        filename: string(a.get("filename")),
                        content_type: string(a.get("content_type"))
                            .unwrap_or_else(|| "application/octet-stream".into()),
                        size: a.get("size").and_then(Json::as_u64).unwrap_or(0),
                    })
                    .collect()
            })
            .unwrap_or_default();
        let auth = obj.get("auth");
        let auth_field =
            |name: &str| string(auth.and_then(|a| a.get(name))).unwrap_or_else(|| "none".into());
        Ok(Self {
            id: string(obj.get("id")).unwrap_or_default(),
            from: string(obj.get("from")).unwrap_or_default(),
            to: string(obj.get("to")).unwrap_or_default(),
            domain: string(obj.get("domain")).unwrap_or_default(),
            received_at: obj
                .get("received_at")
                .and_then(Json::as_str)
                .and_then(util::parse_iso),
            headers,
            subject: string(obj.get("subject")),
            message_id: string(obj.get("message_id")),
            text: string(obj.get("text")),
            html: string(obj.get("html")),
            attachments,
            raw_size: obj
                .get("raw_size")
                .and_then(Json::as_u64)
                .unwrap_or(raw.len() as u64),
            raw: raw.into(),
            truncated: obj.get("truncated") == Some(&Json::Bool(true)),
            auth: EmailAuth {
                spf: auth_field("spf"),
                dkim: auth_field("dkim"),
                dmarc: auth_field("dmarc"),
                dmarc_policy: string(auth.and_then(|a| a.get("dmarc_policy"))),
            },
            calls: Arc::default(),
        })
    }

    fn calls(&self) -> std::sync::MutexGuard<'_, Calls> {
        self.calls.lock().unwrap_or_else(PoisonError::into_inner)
    }

    /// The first value of the header field `name` (case-insensitive).
    pub fn header(&self, name: &str) -> Option<&str> {
        self.headers
            .iter()
            .find(|(n, _)| n.eq_ignore_ascii_case(name))
            .map(|(_, v)| v.as_str())
    }

    /// Rejects the message: the sender gets `550 5.7.1 <reason>`; forwards and the reply are
    /// dropped.
    pub fn set_reject(&self, reason: impl Into<String>) {
        self.calls().reject = Some(reason.into());
    }

    /// Forwards the message to `rcpt_to`, a verified destination of the tenant, with extra `X-`
    /// headers (not `X-Opngw-`); carried out after the handler returns.
    pub fn forward<K, V>(
        &self,
        rcpt_to: impl Into<String>,
        headers: impl IntoIterator<Item = (K, V)>,
    ) -> Result<()>
    where
        K: Into<String>,
        V: Into<String>,
    {
        let mut extra = BTreeMap::new();
        for (name, value) in headers {
            let (name, value): (String, String) = (name.into(), value.into());
            let lower = name.to_ascii_lowercase();
            if !lower.starts_with("x-") || lower.starts_with("x-opngw-") {
                return Err(Error::invalid(
                    None,
                    format!("forward takes only X- headers, not {name}"),
                ));
            }
            if !valid_header(&name, &value) {
                return Err(Error::invalid(None, format!("header {name} is not valid")));
            }
            extra.insert(name, value);
        }
        self.calls()
            .forward
            .push(json!({ "to": rcpt_to.into(), "headers": extra }));
        Ok(())
    }

    /// Replies to the envelope sender, at most once (an error otherwise), through opngw's send
    /// queue after the handler returns (never to a bounce, an automatic message or a sender
    /// that failed DMARC).
    pub fn reply(&self, reply: EmailReply) -> Result<()> {
        if let Some((name, _)) = reply.headers.iter().find(|(n, v)| !valid_header(n, v)) {
            return Err(Error::invalid(None, format!("header {name} is not valid")));
        }
        let mut calls = self.calls();
        if calls.reply.is_some() {
            return Err(Error::invalid(None, "reply can be called once"));
        }
        calls.reply = Some(reply.to_json());
        Ok(())
    }

    /// The answer the calls make (`{}` for nothing); a reject wins over everything else.
    pub fn answer(&self) -> Json {
        let calls = self.calls();
        if let Some(reason) = &calls.reject {
            return json!({ "reject": reason });
        }
        let mut out = Map::new();
        if !calls.forward.is_empty() {
            out.insert("forward".into(), Json::Array(calls.forward.clone()));
        }
        if let Some(reply) = &calls.reply {
            out.insert("reply".into(), json!([reply]));
        }
        Json::Object(out)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn reads_and_answers() {
        let body = json!({
            "version": 1, "id": "m1", "from": "alice@example.org", "to": "orders+42@example.com",
            "domain": "example.com", "received_at": "2026-12-04T10:00:00Z",
            "headers": [["Subject", "Order 42"], ["bad"]], "subject": "Order 42",
            "message_id": "<abc@example.org>", "text": "hello",
            "attachments": [{"filename": "a.pdf", "content_type": "application/pdf", "size": 3}],
            "raw": "U3ViamVjdDogT3JkZXIgNDINCg0KaGVsbG8=", "raw_size": 26, "truncated": false,
            "auth": {"spf": "pass", "dkim": "pass", "dmarc": "pass", "dmarc_policy": "none"}
        });
        let m = EmailMessage::from_json(&body).unwrap();
        assert_eq!(m.header("subject"), Some("Order 42"));
        assert_eq!(m.headers.len(), 1);
        assert_eq!(&m.raw[..], b"Subject: Order 42\r\n\r\nhello");
        assert_eq!(m.raw_size, 26);
        assert_eq!(m.attachments[0].filename.as_deref(), Some("a.pdf"));
        assert_eq!(m.auth.dmarc_policy.as_deref(), Some("none"));
        assert!(m.received_at.is_some());
        assert_eq!(m.answer(), json!({}));
        m.forward("me@example.net", [("X-Ticket", "26")]).unwrap();
        assert!(m.forward("x@example.net", [("Subject", "no")]).is_err());
        assert!(
            m.forward("x@example.net", [("X-Opngw-Tenant", "no")])
                .is_err()
        );
        m.reply(EmailReply::text("Re: Order 42", "thanks")).unwrap();
        assert!(m.reply(EmailReply::raw("x")).is_err());
        assert_eq!(
            m.answer(),
            json!({
                "forward": [{"to": "me@example.net", "headers": {"X-Ticket": "26"}}],
                "reply": [{"subject": "Re: Order 42", "text": "thanks"}]
            })
        );
        m.clone().set_reject("no spam");
        assert_eq!(m.answer(), json!({"reject": "no spam"}));
        let raw = EmailMessage::from_json(&json!({"raw": ""})).unwrap();
        raw.reply(EmailReply::raw(&b"Subject: x\r\n\r\nhi"[..]))
            .unwrap();
        assert_eq!(
            raw.answer(),
            json!({"reply": [{"raw": "U3ViamVjdDogeA0KDQpoaQ=="}]})
        );
        assert!(EmailMessage::from_json(&json!({"raw": "not base64!"})).is_err());
        assert!(EmailMessage::from_json(&json!([])).is_err());
    }
}
