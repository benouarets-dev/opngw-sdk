//! The calls `send` and `send_raw` of the dev runtime's email binding (opngw ADR-0117 §1, §2,
//! §4, §5): Cloudflare's builder and raw messages with the email service's checks and `E_*`
//! codes (50 recipients, 32 attachments, 25 MiB, Cloudflare's header rules), answered
//! `{message_id, queued, suppressed_recipients}`. The binding's policy refuses with
//! `E_SENDER_NOT_VERIFIED` and `E_RECIPIENT_NOT_ALLOWED`.

use std::collections::HashSet;
use std::time::SystemTime;

use http::HeaderName;
use http::request::Parts;
use serde_json::{Map, Value as Json, json};

use super::email::{MAX_SEND_BODY, Outbox, base64_lines, check_policy, crlf, keep, lock};
use super::runtime::{Bound, Runtime};
use super::server::{Answer, json_answer, respond};
use super::{Fail, Res, uuid4};
use crate::util;

/// The largest message after encoding.
const MAX_MESSAGE_BYTES: usize = 25 << 20;
const MAX_RECIPIENTS: usize = 50;
const MAX_ATTACHMENTS: usize = 32;
const MAX_HEADER_VALUE: usize = 2048;
const MAX_HEADERS_BYTES: usize = 16 * 1024;
const MAX_LISTED_HEADERS: usize = 20;
const MAX_X_HEADER_NAME: usize = 100;

/// Headers a message may carry besides `X-…` ones (Cloudflare's allowlist).
const ALLOWED_HEADERS: &[&str] = &[
    "in-reply-to",
    "references",
    "thread-index",
    "thread-topic",
    "list-unsubscribe",
    "list-unsubscribe-post",
    "list-id",
    "list-archive",
    "list-help",
    "list-owner",
    "list-post",
    "list-subscribe",
    "precedence",
    "auto-submitted",
    "content-language",
    "keywords",
    "comments",
    "importance",
    "priority",
    "sensitivity",
    "organization",
    "require-recipient-valid-since",
    "expires",
    "reply-by",
    "archived-at",
    "otp-token",
];

/// Headers the builder's own fields set.
const API_FIELD_HEADERS: &[&str] = &["from", "to", "cc", "bcc", "subject", "reply-to"];

/// The words some headers take (compared without case).
fn header_words(lower: &str) -> Option<&'static [&'static str]> {
    Some(match lower {
        "precedence" => &["bulk", "list", "junk"],
        "importance" => &["high", "normal", "low"],
        "priority" => &["normal", "non-urgent", "urgent"],
        "sensitivity" => &["personal", "private", "company-confidential"],
        _ => return None,
    })
}

/// A refusal with the email service's code (ADR-0117 §3).
fn refuse(code: &str, message: impl Into<String>) -> Fail {
    Fail::new(400, code, message)
}

/// RFC 5322 field name characters: printable ASCII but `:`.
fn is_header_name(name: &str) -> bool {
    !name.is_empty()
        && name
            .bytes()
            .all(|b| (0x21..=0x7e).contains(&b) && b != b':')
}

/// A header line (`Name: …`).
fn is_header_line(line: &str) -> bool {
    line.split_once(':')
        .is_some_and(|(name, _)| is_header_name(name))
}

fn is_unsubscribe_uri(uri: &str) -> bool {
    let Some(inner) = uri.strip_prefix('<').and_then(|u| u.strip_suffix('>')) else {
        return false;
    };
    let lower = inner.to_ascii_lowercase();
    let rest = lower
        .strip_prefix("https://")
        .or_else(|| lower.strip_prefix("mailto:"));
    rest.is_some_and(|r| {
        !r.is_empty() && !r.contains(['<', '>']) && !r.chars().any(char::is_whitespace)
    })
}

/// Cloudflare's header rules (ADR-0117 §5).
fn check_headers(headers: &Map<String, Json>) -> Res<()> {
    let (mut total, mut listed, mut otp) = (0, 0, 0);
    let mut unsubscribe = String::new();
    let mut unsubscribe_post = false;
    for (name, value) in headers {
        if !is_header_name(name) {
            return Err(refuse(
                "E_HEADER_NAME_INVALID",
                format!("invalid header name {name:?}"),
            ));
        }
        let lower = name.to_ascii_lowercase();
        if API_FIELD_HEADERS.contains(&lower.as_str()) {
            return Err(refuse(
                "E_HEADER_USE_API_FIELD",
                format!("set {name} with the message's own field"),
            ));
        }
        if let Some(rest) = lower.strip_prefix("x-") {
            if lower.starts_with("x-opngw-") {
                return Err(refuse(
                    "E_HEADER_NOT_ALLOWED",
                    format!("{name}: X-Opngw-* headers are reserved"),
                ));
            }
            let valid = !rest.is_empty()
                && rest.bytes().all(|b| {
                    b.is_ascii_lowercase() || b.is_ascii_digit() || b == b'_' || b == b'-'
                });
            if !valid || name.len() > MAX_X_HEADER_NAME {
                return Err(refuse(
                    "E_HEADER_NAME_INVALID",
                    format!("invalid header name {name}"),
                ));
            }
        } else if ALLOWED_HEADERS.contains(&lower.as_str()) {
            listed += 1;
            if lower == "otp-token" {
                otp += 1;
                if otp > 1 {
                    return Err(refuse(
                        "E_HEADER_NOT_ALLOWED",
                        "at most one OTP-Token header",
                    ));
                }
            }
        } else {
            return Err(refuse(
                "E_HEADER_NOT_ALLOWED",
                format!("header {name} is not allowed"),
            ));
        }
        let value = match value.as_str() {
            Some(v) if !v.trim().is_empty() && !v.contains(['\r', '\n']) => v,
            _ => {
                return Err(refuse(
                    "E_HEADER_VALUE_INVALID",
                    format!("{name}: a value is one non-empty line"),
                ));
            }
        };
        if value.len() > MAX_HEADER_VALUE {
            return Err(refuse(
                "E_HEADER_VALUE_TOO_LONG",
                format!("{name}: a value has at most 2048 bytes"),
            ));
        }
        if let Some(words) = header_words(&lower) {
            if !words.contains(&value.trim().to_ascii_lowercase().as_str()) {
                return Err(refuse(
                    "E_HEADER_VALUE_INVALID",
                    format!("{name} is one of {}", words.join(", ")),
                ));
            }
        }
        if lower == "list-unsubscribe" {
            if !value.split(',').all(|u| is_unsubscribe_uri(u.trim())) {
                return Err(refuse(
                    "E_HEADER_VALUE_INVALID",
                    format!("{name} lists <https://…> or <mailto:…> URIs"),
                ));
            }
            unsubscribe = value.to_string();
        }
        if lower == "list-unsubscribe-post" {
            if value.trim() != "List-Unsubscribe=One-Click" {
                return Err(refuse(
                    "E_HEADER_VALUE_INVALID",
                    format!("{name} is List-Unsubscribe=One-Click"),
                ));
            }
            unsubscribe_post = true;
        }
        total += name.len() + value.len();
    }
    if unsubscribe_post && !unsubscribe.to_ascii_lowercase().contains("<https://") {
        return Err(refuse(
            "E_HEADER_VALUE_INVALID",
            "List-Unsubscribe-Post needs an https List-Unsubscribe",
        ));
    }
    if total > MAX_HEADERS_BYTES {
        return Err(refuse(
            "E_HEADERS_TOO_LARGE",
            "custom headers have at most 16 KB together",
        ));
    }
    if listed > MAX_LISTED_HEADERS {
        return Err(refuse(
            "E_HEADERS_TOO_MANY",
            "at most 20 headers besides X-… ones",
        ));
    }
    Ok(())
}

/// `local@domain` with no spaces or specials.
fn is_address(a: &str) -> bool {
    let Some((local, domain)) = a.split_once('@') else {
        return false;
    };
    !local.is_empty()
        && !domain.is_empty()
        && !a
            .chars()
            .any(|c| c.is_whitespace() || "<>(),;:\"".contains(c))
        && !domain.contains('@')
}

/// One address: the address and how a header shows it.
struct Address {
    address: String,
    display: String,
}

/// A string (`a@x`, `Name <a@x>`) or `{address|email, name?}`.
fn parse_address(value: &Json, field: &str) -> Res<Address> {
    let (address, name) = match value {
        Json::String(s) => {
            let t = s.trim();
            match (t.rfind('<'), t.ends_with('>')) {
                (Some(start), true) => {
                    let name = t[..start].trim().trim_matches('"').to_string();
                    (t[start + 1..t.len() - 1].trim().to_string(), name)
                }
                _ => (t.to_string(), String::new()),
            }
        }
        Json::Object(o) => {
            let Some(a) = o
                .get("address")
                .or_else(|| o.get("email"))
                .and_then(Json::as_str)
            else {
                return Err(refuse(
                    "E_VALIDATION_ERROR",
                    format!("{field} needs an address"),
                ));
            };
            let name = match o.get("name") {
                None | Some(Json::Null) => String::new(),
                Some(Json::String(n)) => n.clone(),
                Some(_) => {
                    return Err(refuse(
                        "E_VALIDATION_ERROR",
                        format!("{field}: name is a string"),
                    ));
                }
            };
            (a.trim().to_string(), name)
        }
        _ => {
            return Err(refuse(
                "E_VALIDATION_ERROR",
                format!("{field} is an address"),
            ));
        }
    };
    if !is_address(&address) {
        return Err(refuse(
            "E_VALIDATION_ERROR",
            format!("{field}: {address:?} is not an address"),
        ));
    }
    let display = if name.is_empty() {
        address.clone()
    } else {
        let quoted = name.replace('\\', "\\\\").replace('"', "\\\"");
        format!("\"{quoted}\" <{address}>")
    };
    Ok(Address { address, display })
}

fn parse_addresses(value: Option<&Json>, field: &str) -> Res<Vec<Address>> {
    match value {
        None | Some(Json::Null) => Ok(Vec::new()),
        Some(Json::Array(list)) => list.iter().map(|v| parse_address(v, field)).collect(),
        Some(v) => Ok(vec![parse_address(v, field)?]),
    }
}

/// Recipients without repeats (by address, without case): 1 to 50 of them.
fn distinct(addresses: impl IntoIterator<Item = String>) -> Res<Vec<String>> {
    let mut seen = HashSet::new();
    let out: Vec<String> = addresses
        .into_iter()
        .filter(|a| seen.insert(a.to_ascii_lowercase()))
        .collect();
    if out.is_empty() {
        return Err(refuse(
            "E_VALIDATION_ERROR",
            "a message needs at least one recipient",
        ));
    }
    if out.len() > MAX_RECIPIENTS {
        return Err(refuse(
            "E_TOO_MANY_RECIPIENTS",
            format!("at most {MAX_RECIPIENTS} recipients"),
        ));
    }
    Ok(out)
}

/// Writes a message with the `Message-ID` it is given.
type Mime = Box<dyn Fn(&str) -> Vec<u8>>;

/// A checked message: its envelope and how to write it with a `Message-ID`.
struct Parsed {
    from: String,
    recipients: Vec<String>,
    message_id: Option<String>,
    mime: Mime,
}

struct Part {
    headers: Vec<String>,
    body: String,
}

fn attachment_part(value: &Json, i: usize) -> Res<Part> {
    let field = format!("attachments[{i}]");
    let bad = |what: &str| refuse("E_VALIDATION_ERROR", format!("{field}{what}"));
    let a = value.as_object().ok_or_else(|| bad(" is an object"))?;
    let text = |k: &str| a.get(k).and_then(Json::as_str);
    let filename = text("filename")
        .filter(|f| !f.trim().is_empty())
        .ok_or_else(|| bad(" needs a filename"))?;
    let kind = text("type")
        .filter(|t| !t.trim().is_empty())
        .ok_or_else(|| bad(" needs a type"))?;
    let disposition = text("disposition")
        .filter(|d| *d == "attachment" || *d == "inline")
        .ok_or_else(|| bad(": disposition is attachment or inline"))?;
    let content_id = text("content_id").filter(|c| !c.is_empty());
    if disposition == "inline" && content_id.is_none() {
        return Err(bad(": an inline attachment needs a content_id"));
    }
    let content = text("content")
        .map(|c| c.split_whitespace().collect::<String>())
        .and_then(|c| util::base64_decode(&c))
        .ok_or_else(|| bad(": content is base64"))?;
    let mut headers = vec![
        format!("Content-Type: {kind}"),
        format!(
            "Content-Disposition: {disposition}; filename=\"{}\"",
            filename.replace('"', "")
        ),
    ];
    if let Some(c) = content_id {
        headers.push(format!("Content-ID: <{c}>"));
    }
    headers.push("Content-Transfer-Encoding: base64".into());
    Ok(Part {
        headers,
        body: base64_lines(&content),
    })
}

fn mime_of(head: &[String], parts: &[Part], message_id: &str) -> Vec<u8> {
    let mut out = String::new();
    if let [part] = parts {
        out.push_str(&head.join("\r\n"));
        out.push_str("\r\n");
        out.push_str(&part.headers.join("\r\n"));
        out.push_str("\r\n\r\n");
        out.push_str(&crlf(&part.body));
        return out.into_bytes();
    }
    let boundary = format!(
        "opngw-{}",
        message_id
            .chars()
            .filter(char::is_ascii_alphanumeric)
            .collect::<String>()
    );
    out.push_str(&head.join("\r\n"));
    out.push_str(&format!(
        "\r\nContent-Type: multipart/mixed; boundary=\"{boundary}\"\r\n\r\n"
    ));
    for p in parts {
        out.push_str(&format!(
            "--{boundary}\r\n{}\r\n\r\n{}\r\n",
            p.headers.join("\r\n"),
            crlf(&p.body)
        ));
    }
    out.push_str(&format!("--{boundary}--\r\n"));
    out.into_bytes()
}

/// Cloudflare's builder (ADR-0117 §1).
fn parse_builder(m: &Map<String, Json>, now: SystemTime) -> Res<Parsed> {
    let from = parse_address(m.get("from").unwrap_or(&Json::Null), "from")?;
    let to = parse_addresses(m.get("to"), "to")?;
    let cc = parse_addresses(m.get("cc"), "cc")?;
    let bcc = parse_addresses(m.get("bcc"), "bcc")?;
    let recipients = distinct(to.iter().chain(&cc).chain(&bcc).map(|a| a.address.clone()))?;
    let reply_to = match m.get("reply_to") {
        None | Some(Json::Null) => None,
        Some(v) => Some(parse_address(v, "reply_to")?.display),
    };
    let subject = m
        .get("subject")
        .and_then(Json::as_str)
        .filter(|s| !s.trim().is_empty() && s.chars().count() <= 998 && !s.contains(['\r', '\n']))
        .ok_or_else(|| {
            refuse(
                "E_VALIDATION_ERROR",
                "subject is one line of 1–998 characters",
            )
        })?
        .to_string();
    let mut bodies = Vec::new();
    for (field, subtype) in [("text", "plain"), ("html", "html")] {
        match m.get(field) {
            None | Some(Json::Null) => {}
            Some(Json::String(s)) if s.is_empty() => {}
            Some(Json::String(s)) => bodies.push(Part {
                headers: vec![
                    format!("Content-Type: text/{subtype}; charset=utf-8"),
                    "Content-Transfer-Encoding: 8bit".into(),
                ],
                body: s.clone(),
            }),
            Some(_) => {
                return Err(refuse("E_VALIDATION_ERROR", format!("{field} is a string")));
            }
        }
    }
    if bodies.is_empty() {
        return Err(refuse("E_VALIDATION_ERROR", "a message needs text or html"));
    }
    let headers = match m.get("headers") {
        None | Some(Json::Null) => Map::new(),
        Some(Json::Object(h)) => {
            check_headers(h)?;
            h.clone()
        }
        Some(_) => return Err(refuse("E_VALIDATION_ERROR", "headers is an object")),
    };
    let attachments = match m.get("attachments") {
        None | Some(Json::Null) => &[][..],
        Some(Json::Array(a)) => a.as_slice(),
        Some(_) => return Err(refuse("E_VALIDATION_ERROR", "attachments is a list")),
    };
    if attachments.len() > MAX_ATTACHMENTS {
        return Err(refuse(
            "E_TOO_MANY_ATTACHMENTS",
            format!("at most {MAX_ATTACHMENTS} attachments"),
        ));
    }
    let mut parts = bodies;
    for (i, a) in attachments.iter().enumerate() {
        parts.push(attachment_part(a, i)?);
    }
    match m.get("unsubscribe") {
        None | Some(Json::Null) | Some(Json::Bool(false)) => {}
        Some(Json::Bool(true)) if recipients.len() == 1 => {}
        Some(Json::Bool(true)) => {
            return Err(refuse(
                "E_VALIDATION_ERROR",
                "unsubscribe needs exactly one recipient",
            ));
        }
        Some(_) => return Err(refuse("E_VALIDATION_ERROR", "unsubscribe is a boolean")),
    }
    let join = |list: &[Address]| {
        list.iter()
            .map(|a| a.display.as_str())
            .collect::<Vec<_>>()
            .join(", ")
    };
    let mut fixed = vec![format!("From: {}", from.display)];
    if !to.is_empty() {
        fixed.push(format!("To: {}", join(&to)));
    }
    if !cc.is_empty() {
        fixed.push(format!("Cc: {}", join(&cc)));
    }
    if let Some(r) = &reply_to {
        fixed.push(format!("Reply-To: {r}"));
    }
    fixed.push(format!("Subject: {subject}"));
    fixed.push(format!("Date: {}", util::http_date(now)));
    let custom: Vec<String> = headers
        .iter()
        .map(|(k, v)| format!("{k}: {}", v.as_str().unwrap_or_default()))
        .collect();
    Ok(Parsed {
        from: from.address,
        recipients,
        message_id: None,
        mime: Box::new(move |message_id| {
            let mut head = fixed.clone();
            head.push(format!("Message-ID: {message_id}"));
            head.push("MIME-Version: 1.0".into());
            head.extend(custom.iter().cloned());
            mime_of(&head, &parts, message_id)
        }),
    })
}

/// A raw message `{from, recipients, mime_message}` (ADR-0117 §2).
fn parse_raw(m: &Map<String, Json>) -> Res<Parsed> {
    let from = match m.get("from") {
        Some(v @ Json::String(_)) => parse_address(v, "from")?,
        _ => return Err(refuse("E_VALIDATION_ERROR", "from is an address")),
    };
    let listed = match m.get("recipients") {
        Some(Json::Array(list)) if list.iter().all(Json::is_string) => list,
        _ => {
            return Err(refuse(
                "E_VALIDATION_ERROR",
                "recipients is a list of addresses",
            ));
        }
    };
    let recipients = distinct(
        listed
            .iter()
            .map(|r| parse_address(r, "recipients").map(|a| a.address))
            .collect::<Res<Vec<_>>>()?,
    )?;
    let mime = m
        .get("mime_message")
        .and_then(Json::as_str)
        .filter(|t| !t.is_empty())
        .ok_or_else(|| refuse("E_VALIDATION_ERROR", "mime_message is the MIME message"))?
        .to_string();
    if mime.len() > MAX_MESSAGE_BYTES {
        return Err(refuse(
            "E_CONTENT_TOO_LARGE",
            "the message is larger than 25 MiB",
        ));
    }
    let lines: Vec<&str> = mime
        .split('\n')
        .map(|l| l.strip_suffix('\r').unwrap_or(l))
        .take_while(|l| !l.is_empty())
        .collect();
    let readable = lines.first().is_some_and(|l| is_header_line(l))
        && lines
            .iter()
            .all(|l| is_header_line(l) || l.starts_with([' ', '\t']));
    if !readable {
        return Err(refuse(
            "E_VALIDATION_ERROR",
            "mime_message is not a MIME message",
        ));
    }
    let field = |name: &str| {
        lines.iter().find_map(|l| {
            let (n, v) = l.split_once(':')?;
            n.eq_ignore_ascii_case(name).then(|| v.trim().to_string())
        })
    };
    if field("from").is_none() {
        return Err(refuse("E_FIELD_MISSING", "the message has no From header"));
    }
    let existing = field("message-id");
    let has_id = existing.is_some();
    Ok(Parsed {
        from: from.address,
        recipients,
        message_id: existing,
        mime: Box::new(move |message_id| {
            if has_id {
                mime.clone().into_bytes()
            } else {
                format!("Message-ID: {message_id}\r\n{mime}").into_bytes()
            }
        }),
    })
}

impl Runtime {
    /// `send` and `send_raw`: key, JSON, checks, policy, keeping and the answer.
    pub(crate) fn send_cloudflare(
        &self,
        parts: &Parts,
        b: &Bound,
        outbox: &Outbox,
        body: &[u8],
        raw: bool,
    ) -> Res<Answer> {
        if body.len() > MAX_SEND_BODY {
            return Err(Fail::new(
                413,
                "E_CONTENT_TOO_LARGE",
                "the request is too large",
            ));
        }
        let key = match parts.headers.get("idempotency-key") {
            None => None,
            Some(v) => {
                let k = v.to_str().ok().filter(|k| {
                    let n = k.chars().count();
                    n > 0 && n <= 255
                });
                Some(
                    k.ok_or_else(|| {
                        refuse(
                            "E_VALIDATION_ERROR",
                            "Idempotency-Key has 1 to 255 characters",
                        )
                    })?
                    .to_string(),
                )
            }
        };
        if let Some(k) = &key {
            if let Some((seen, answer)) = lock(&outbox.sent).get(k) {
                if seen.as_slice() != body {
                    return Err(Fail::new(
                        409,
                        "E_VALIDATION_ERROR",
                        "the key was used for another message",
                    ));
                }
                return Ok(respond(
                    200,
                    vec![
                        (http::header::CONTENT_TYPE, "application/json".into()),
                        (
                            HeaderName::from_static("idempotent-replayed"),
                            "true".into(),
                        ),
                    ],
                    bytes::Bytes::from(answer.to_string()),
                ));
            }
        }
        let request = match serde_json::from_slice::<Json>(body) {
            Ok(Json::Object(m)) => m,
            _ => {
                return Err(refuse(
                    "E_VALIDATION_ERROR",
                    "the body is not a JSON object",
                ));
            }
        };
        let now = self.0.clock.now();
        let parsed = if raw {
            parse_raw(&request)?
        } else {
            parse_builder(&request, now)?
        };
        let id = uuid4();
        let simple = id.replace('-', "");
        let message_id = parsed.message_id.clone().unwrap_or_else(|| {
            let domain = parsed.from.rsplit_once('@').map_or("", |(_, d)| d);
            format!("<{simple}@{domain}>")
        });
        let message = (parsed.mime)(&message_id);
        if message.len() > MAX_MESSAGE_BYTES {
            return Err(refuse(
                "E_CONTENT_TOO_LARGE",
                "the message is larger than 25 MiB",
            ));
        }
        check_policy(b, &parsed.from, &parsed.recipients, true)?;
        keep(
            outbox,
            &id,
            &parsed.from,
            &parsed.recipients,
            &message,
            key.as_deref(),
            now,
            Some(&message_id),
        )?;
        {
            let mut aliases = lock(&outbox.aliases);
            aliases.insert(simple, id.clone());
            aliases.insert(message_id.to_ascii_lowercase(), id);
        }
        let answer = json!({
            "message_id": message_id,
            "queued": parsed.recipients,
            "suppressed_recipients": [],
        });
        if let Some(k) = key {
            lock(&outbox.sent).insert(k, (body.to_vec(), answer.clone()));
        }
        Ok(json_answer(200, &answer))
    }
}
