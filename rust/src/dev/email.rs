//! Email bindings of the dev runtime: the calls `send` and `send_raw` (opngw ADR-0117,
//! `email_send.rs`) and the deprecated call `messages` (ADR-0108, removed in
//! 0.3.0), the binding's policy as opngw applies it, and every message kept (as
//! `<dir>/email/<binding>/<id>.eml`, or in memory) instead of sent.

use std::collections::HashMap;
use std::path::PathBuf;
use std::sync::Mutex;

use http::HeaderName;
use http::request::Parts;
use serde_json::{Value as Json, json};

use super::runtime::{Bound, Runtime};
use super::server::{Answer, json_answer, method_not_allowed, respond, unknown_call};
use super::{Fail, Res, invalid, uuid4};
use crate::util;

/// The largest JSON body of a send (a message of 25 MiB and more, base64-encoded).
pub(crate) const MAX_SEND_BODY: usize = 52 << 20;

struct Kept {
    view: Json,
    events: Vec<Json>,
}

/// The messages of one email binding.
pub(crate) struct Outbox {
    name: String,
    dir: Option<PathBuf>,
    messages: Mutex<HashMap<String, Kept>>,
    /// Idempotency key → (the request's body, the message's id).
    keys: Mutex<HashMap<String, (Vec<u8>, String)>>,
    /// Idempotency key → (the request's body, the answer) of `send` and `send_raw`.
    pub(crate) sent: Mutex<HashMap<String, (Vec<u8>, Json)>>,
    /// Other names of a message (its id without dashes, its `Message-ID`) → its id.
    pub(crate) aliases: Mutex<HashMap<String, String>>,
}

impl Outbox {
    pub fn new(name: &str, dir: Option<PathBuf>) -> Self {
        Self {
            name: name.to_string(),
            dir,
            messages: Mutex::new(HashMap::new()),
            keys: Mutex::new(HashMap::new()),
            sent: Mutex::new(HashMap::new()),
            aliases: Mutex::new(HashMap::new()),
        }
    }
}

pub(crate) fn lock<T>(m: &Mutex<T>) -> std::sync::MutexGuard<'_, T> {
    m.lock().unwrap_or_else(std::sync::PoisonError::into_inner)
}

/// Addresses of a field that is one address or a list of them.
fn addresses(body: &Json, key: &str) -> Res<Vec<String>> {
    match body.get(key) {
        None | Some(Json::Null) => Ok(Vec::new()),
        Some(Json::String(s)) => Ok(vec![s.clone()]),
        Some(Json::Array(list)) => list
            .iter()
            .map(|v| {
                v.as_str()
                    .map(str::to_string)
                    .ok_or_else(|| invalid(format!("{key} is a list of addresses")))
            })
            .collect(),
        Some(_) => Err(invalid(format!("{key} is an address or a list of them"))),
    }
}

/// The address of `Name <local@domain>` or `local@domain`, lowercased.
fn bare(address: &str) -> String {
    let a = address.trim();
    let a = match (a.rfind('<'), a.rfind('>')) {
        (Some(start), Some(end)) if start < end => &a[start + 1..end],
        _ => a,
    };
    a.trim().to_ascii_lowercase()
}

fn sender_allowed(allowed: &[String], from: &str) -> bool {
    if allowed.is_empty() {
        return true;
    }
    let from = bare(from);
    let domain = from.rsplit_once('@').map_or("", |(_, d)| d);
    allowed.iter().any(|entry| {
        let entry = entry.trim().to_ascii_lowercase();
        if entry.contains('@') {
            entry == from
        } else {
            entry == domain
        }
    })
}

pub(crate) fn base64_lines(data: &[u8]) -> String {
    let text = util::base64_encode(data);
    let mut out = String::with_capacity(text.len() + text.len() / 76 * 2 + 2);
    for chunk in text.as_bytes().chunks(76) {
        out.push_str(std::str::from_utf8(chunk).unwrap_or_default());
        out.push_str("\r\n");
    }
    out
}

/// Normalizes line ends to CRLF.
pub(crate) fn crlf(text: &str) -> String {
    text.replace("\r\n", "\n").replace('\n', "\r\n")
}

struct Part {
    content_type: String,
    disposition: Option<String>,
    content_id: Option<String>,
    body: String,
    base64: bool,
}

/// Builds the MIME message of a structured send.
fn build_mime(id: &str, date: &str, body: &Json, to: &[String], cc: &[String]) -> Res<Vec<u8>> {
    let field = |k: &str| body.get(k).and_then(Json::as_str);
    let mut head = vec![
        format!("From: {}", field("from").unwrap_or_default()),
        format!("To: {}", to.join(", ")),
    ];
    if !cc.is_empty() {
        head.push(format!("Cc: {}", cc.join(", ")));
    }
    if let Some(r) = field("reply_to") {
        head.push(format!("Reply-To: {r}"));
    }
    head.push(format!("Subject: {}", field("subject").unwrap_or_default()));
    head.push(format!("Date: {date}"));
    head.push(format!("Message-ID: <{id}@opngw.dev>"));
    head.push("MIME-Version: 1.0".into());
    match body.get("headers") {
        None | Some(Json::Null) => {}
        Some(Json::Object(h)) => {
            for (k, v) in h {
                let v = v
                    .as_str()
                    .ok_or_else(|| invalid("headers' values are strings"))?;
                head.push(format!("{k}: {v}"));
            }
        }
        Some(_) => return Err(invalid("headers is an object")),
    }
    let mut parts = Vec::new();
    if let Some(t) = field("text") {
        parts.push(Part {
            content_type: "text/plain; charset=utf-8".into(),
            disposition: None,
            content_id: None,
            body: crlf(t),
            base64: false,
        });
    }
    if let Some(h) = field("html") {
        parts.push(Part {
            content_type: "text/html; charset=utf-8".into(),
            disposition: None,
            content_id: None,
            body: crlf(h),
            base64: false,
        });
    }
    let attachments = match body.get("attachments") {
        None | Some(Json::Null) => Vec::new(),
        Some(Json::Array(a)) => a.clone(),
        Some(_) => return Err(invalid("attachments is a list")),
    };
    for a in &attachments {
        let filename = a
            .get("filename")
            .and_then(Json::as_str)
            .filter(|f| !f.is_empty())
            .ok_or_else(|| invalid("an attachment needs a filename"))?;
        let content = a
            .get("content")
            .and_then(Json::as_str)
            .and_then(util::base64_decode)
            .ok_or_else(|| invalid("an attachment's content is base64"))?;
        let disposition = a
            .get("disposition")
            .and_then(Json::as_str)
            .unwrap_or("attachment");
        if disposition != "attachment" && disposition != "inline" {
            return Err(invalid("disposition is attachment or inline"));
        }
        parts.push(Part {
            content_type: a
                .get("content_type")
                .and_then(Json::as_str)
                .unwrap_or("application/octet-stream")
                .to_string(),
            disposition: Some(format!("{disposition}; filename=\"{filename}\"")),
            content_id: a
                .get("content_id")
                .and_then(Json::as_str)
                .map(str::to_string),
            body: base64_lines(&content),
            base64: true,
        });
    }
    let mut out = head.join("\r\n");
    out.push_str("\r\n");
    if parts.len() == 1 && attachments.is_empty() {
        let p = &parts[0];
        out.push_str(&format!(
            "Content-Type: {}\r\nContent-Transfer-Encoding: 8bit\r\n\r\n{}",
            p.content_type, p.body
        ));
        if !out.ends_with("\r\n") {
            out.push_str("\r\n");
        }
        return Ok(out.into_bytes());
    }
    let boundary = format!("opngw-{id}");
    out.push_str(&format!(
        "Content-Type: multipart/mixed; boundary=\"{boundary}\"\r\n\r\n"
    ));
    for p in &parts {
        out.push_str(&format!(
            "--{boundary}\r\nContent-Type: {}\r\n",
            p.content_type
        ));
        if let Some(d) = &p.disposition {
            out.push_str(&format!("Content-Disposition: {d}\r\n"));
        }
        if let Some(c) = &p.content_id {
            out.push_str(&format!("Content-ID: <{c}>\r\n"));
        }
        let encoding = if p.base64 { "base64" } else { "8bit" };
        out.push_str(&format!(
            "Content-Transfer-Encoding: {encoding}\r\n\r\n{}",
            p.body
        ));
        if !out.ends_with("\r\n") {
            out.push_str("\r\n");
        }
    }
    out.push_str(&format!("--{boundary}--\r\n"));
    Ok(out.into_bytes())
}

/// The binding's policy; `cloudflare` picks ADR-0117's codes over ADR-0108's.
pub(crate) fn check_policy(
    b: &Bound,
    from: &str,
    recipients: &[String],
    cloudflare: bool,
) -> Res<()> {
    let config = &b.config;
    if !sender_allowed(&config.allowed_sender_addresses, from) {
        let code = if cloudflare {
            "E_SENDER_NOT_VERIFIED"
        } else {
            "from_not_allowed"
        };
        return Err(Fail::new(
            403,
            code,
            format!("{from} is not an allowed sender of binding {}", b.name),
        ));
    }
    for r in recipients {
        let address = bare(r);
        let allowed = match &config.destination_address {
            Some(d) => bare(d) == address,
            None => {
                config.allowed_destination_addresses.is_empty()
                    || config
                        .allowed_destination_addresses
                        .iter()
                        .any(|a| bare(a) == address)
            }
        };
        if !allowed {
            let code = if cloudflare {
                "E_RECIPIENT_NOT_ALLOWED"
            } else {
                "destination_not_allowed"
            };
            return Err(Fail::new(
                403,
                code,
                format!("{r} is not an allowed recipient of binding {}", b.name),
            ));
        }
    }
    Ok(())
}

/// Records a message: its view and events, the `.eml` file and the log line.
#[allow(clippy::too_many_arguments)]
pub(crate) fn keep(
    outbox: &Outbox,
    id: &str,
    from: &str,
    recipients: &[String],
    message: &[u8],
    key: Option<&str>,
    now: std::time::SystemTime,
    message_id: Option<&str>,
) -> Res<Json> {
    let mut written = None;
    if let Some(dir) = &outbox.dir {
        let path = dir.join(format!("{id}.eml"));
        std::fs::create_dir_all(dir)
            .and_then(|()| std::fs::write(&path, message))
            .map_err(|e| Fail::new(502, "unavailable", format!("cannot keep the message: {e}")))?;
        written = Some(path);
    }
    eprintln!(
        "opngw dev: email {}: {id} from {from} to {} ({} bytes){}",
        outbox.name,
        recipients.join(", "),
        message.len(),
        written
            .as_ref()
            .map(|p| format!(" -> {}", p.display()))
            .unwrap_or_default()
    );
    let at = util::iso_millis(now);
    let mut view = json!({
        "id": id,
        "status": "sent",
        "from": from,
        "recipients": recipients,
        "size": message.len(),
        "attempts": 1,
        "last_error": null,
        "idempotency_key": key,
        "created_at": at,
        "updated_at": at,
        "sent_at": at,
    });
    if let Some(m) = message_id {
        view["message_id"] = json!(m);
    }
    let events = vec![
        json!({ "id": format!("{id}-1"), "type": "queued", "recipient": null, "detail": null, "created_at": at }),
        json!({ "id": format!("{id}-2"), "type": "sent", "recipient": null, "detail": null, "created_at": at }),
    ];
    lock(&outbox.messages).insert(
        id.to_string(),
        Kept {
            view: view.clone(),
            events,
        },
    );
    Ok(view)
}

impl Runtime {
    pub(crate) fn serve_email(
        &self,
        parts: &Parts,
        b: &Bound,
        tail: Option<&str>,
        body: &[u8],
    ) -> Res<Answer> {
        let Some(outbox) = &b.email else {
            return Err(unknown_call());
        };
        if let Some(call @ ("send" | "send_raw")) = tail {
            if parts.method != http::Method::POST {
                return Err(method_not_allowed("POST"));
            }
            return self.send_cloudflare(parts, b, outbox, body, call == "send_raw");
        }
        let segments: Vec<&str> = tail.unwrap_or_default().split('/').collect();
        if segments[0] != "messages" || segments.len() > 2 {
            return Err(unknown_call());
        }
        if segments.len() == 2 {
            if parts.method != http::Method::GET {
                return Err(method_not_allowed("GET"));
            }
            let mut id = util::percent_decode(segments[1])
                .ok_or_else(|| invalid("the message id is not valid"))?;
            if let Some(alias) = lock(&outbox.aliases).get(&id.to_ascii_lowercase()) {
                id = alias.clone();
            }
            let messages = lock(&outbox.messages);
            let Some(kept) = messages.get(&id) else {
                return Err(Fail::new(
                    404,
                    "message_not_found",
                    format!("no message {id}"),
                ));
            };
            let mut view = kept.view.clone();
            view["events"] = Json::Array(kept.events.clone());
            return Ok(json_answer(200, &view));
        }
        if parts.method != http::Method::POST {
            return Err(method_not_allowed("POST"));
        }
        self.send_email(parts, b, outbox, body)
    }

    fn send_email(&self, parts: &Parts, b: &Bound, outbox: &Outbox, body: &[u8]) -> Res<Answer> {
        if body.len() > MAX_SEND_BODY {
            return Err(Fail::new(413, "too_large", "the body has at most 40 MiB"));
        }
        let request = match serde_json::from_slice::<Json>(body) {
            Ok(v @ Json::Object(_)) => v,
            _ => return Err(invalid("the body is not valid JSON")),
        };
        let key = match parts.headers.get("idempotency-key") {
            None => None,
            Some(v) => {
                let k = v
                    .to_str()
                    .map_err(|_| invalid("the idempotency key is not valid"))?;
                let n = k.chars().count();
                if n == 0 || n > 255 {
                    return Err(invalid("an idempotency key has 1-255 characters"));
                }
                Some(k.to_string())
            }
        };
        if let Some(k) = &key {
            if let Some((seen, id)) = lock(&outbox.keys).get(k) {
                if seen.as_slice() != body {
                    return Err(Fail::new(
                        409,
                        "idempotency_conflict",
                        "the idempotency key was used for another message",
                    ));
                }
                let view = lock(&outbox.messages)
                    .get(id)
                    .map(|m| m.view.clone())
                    .unwrap_or(Json::Null);
                return Ok(respond(
                    200,
                    vec![
                        (http::header::CONTENT_TYPE, "application/json".into()),
                        (
                            HeaderName::from_static("idempotent-replayed"),
                            "true".into(),
                        ),
                    ],
                    bytes::Bytes::from(view.to_string()),
                ));
            }
        }
        let from = request
            .get("from")
            .and_then(Json::as_str)
            .filter(|f| !f.trim().is_empty())
            .ok_or_else(|| invalid("from is missing"))?
            .to_string();
        let to = addresses(&request, "to")?;
        if to.is_empty() {
            return Err(invalid("to is missing"));
        }
        let raw = request.get("raw");
        let (cc, bcc) = if raw.is_some() {
            (Vec::new(), Vec::new())
        } else {
            (addresses(&request, "cc")?, addresses(&request, "bcc")?)
        };
        let recipients: Vec<String> = to.iter().chain(&cc).chain(&bcc).cloned().collect();
        check_policy(b, &from, &recipients, false)?;
        let id = uuid4();
        let now = self.0.clock.now();
        let message = match raw {
            Some(r) => r
                .as_str()
                .and_then(util::base64_decode)
                .filter(|m| !m.is_empty())
                .ok_or_else(|| invalid("raw is the message in base64"))?,
            None => {
                let subject = request.get("subject").and_then(Json::as_str);
                if subject.is_none_or(|s| s.trim().is_empty()) {
                    return Err(invalid("subject is missing"));
                }
                if request.get("text").and_then(Json::as_str).is_none()
                    && request.get("html").and_then(Json::as_str).is_none()
                {
                    return Err(invalid("a message needs text or html"));
                }
                build_mime(&id, &util::http_date(now), &request, &to, &cc)?
            }
        };
        let view = keep(
            outbox,
            &id,
            &from,
            &recipients,
            &message,
            key.as_deref(),
            now,
            None,
        )?;
        if let Some(k) = key {
            lock(&outbox.keys).insert(k, (body.to_vec(), id));
        }
        Ok(json_answer(202, &view))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn senders_and_addresses() {
        let allowed = vec![
            "noreply@example.com".to_string(),
            "Shop.example".to_string(),
        ];
        assert!(sender_allowed(&allowed, "NoReply@Example.com"));
        assert!(sender_allowed(&allowed, "Shop <sales@shop.example>"));
        assert!(!sender_allowed(&allowed, "other@example.com"));
        assert!(sender_allowed(&[], "anyone@anywhere.example"));
        assert_eq!(bare("Ada <ADA@example.org>"), "ada@example.org");
    }

    #[test]
    fn mime_messages() {
        let body = json!({"from": "a@example.com", "subject": "Hi", "text": "line\nnext"});
        let single = build_mime("x", "date", &body, &["b@example.org".into()], &[]).unwrap();
        let single = String::from_utf8(single).unwrap();
        assert!(single.contains("Content-Type: text/plain; charset=utf-8\r\n"));
        assert!(single.ends_with("\r\n\r\nline\r\nnext\r\n"));
        let body = json!({"from": "a@example.com", "subject": "Hi", "html": "<p>x</p>",
            "attachments": [{"filename": "a.txt", "content": "aGVsbG8="}]});
        let multi = build_mime("x", "date", &body, &["b@example.org".into()], &[]).unwrap();
        let multi = String::from_utf8(multi).unwrap();
        assert!(multi.contains("multipart/mixed; boundary=\"opngw-x\""));
        assert!(multi.contains("Content-Disposition: attachment; filename=\"a.txt\"\r\n"));
        assert!(multi.contains("aGVsbG8=\r\n"));
        assert!(multi.ends_with("--opngw-x--\r\n"));
    }
}
