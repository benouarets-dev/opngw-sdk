//! The email binding (opngw ADR-0117 §4) against a fake bindings proxy: Cloudflare's builder as
//! the body of send, raw messages to send_raw, the idempotency header, status with events, the
//! E_* error codes and the checks before any request.

#![allow(deprecated)] // ADR-0108's OutgoingEmail is tested on purpose.

use std::sync::{Arc, Mutex};
use std::time::Duration;

use axum::body::Bytes;
use axum::http::{HeaderMap, Method, StatusCode, Uri};
use axum::response::IntoResponse;
use opngw::email_binding::{Attachment, EmailAddress, EmailMessageBuilder};
use opngw::{Env, ErrorKind, OutgoingAttachment, OutgoingEmail, RawEmail};
use serde_json::{Value as Json, json};

#[derive(Clone, Debug)]
struct Seen {
    method: Method,
    uri: String,
    headers: HeaderMap,
    body: Bytes,
}

const MESSAGE_ID: &str = "<0193aa00bb11cc22dd33ee44ff550066@example.com>";

fn view(id: &str) -> Json {
    json!({"id": id, "status": "queued", "from": "noreply@example.com",
        "recipients": ["ada@example.org"], "size": 321, "attempts": 0, "last_error": null,
        "created_at": "2026-12-05T10:00:00Z", "key_id": null})
}

async fn proxy() -> (String, Arc<Mutex<Vec<Seen>>>) {
    let seen = Arc::new(Mutex::new(Vec::new()));
    let log = seen.clone();
    let app = axum::Router::new().fallback(
        move |method: Method, uri: Uri, headers: HeaderMap, body: Bytes| {
            let log = log.clone();
            async move {
                log.lock().unwrap().push(Seen {
                    method: method.clone(),
                    uri: uri.to_string(),
                    headers: headers.clone(),
                    body: body.clone(),
                });
                let path = uri.path().to_string();
                let error =
                    |status: StatusCode,
                     code: &str,
                     extra: Option<(&'static str, &'static str)>| {
                        let mut r = (
                            status,
                            [("x-opngw-error", code.to_string())],
                            json!({"error": {"code": code, "message": format!("refused: {code}")}})
                                .to_string(),
                        )
                            .into_response();
                        if let Some((k, v)) = extra {
                            r.headers_mut().insert(k, v.parse().unwrap());
                        }
                        r
                    };
                match path.as_str() {
                    "/v1/email/mail/send" | "/v1/email/mail/send_raw" => {
                        let request: Json = serde_json::from_slice(&body).unwrap_or(Json::Null);
                        let from = match &request["from"] {
                            Json::String(s) => s.clone(),
                            other => other["address"].as_str().unwrap_or_default().to_string(),
                        };
                        let refuse = |status: StatusCode, code: &str| error(status, code, None);
                        match from.as_str() {
                            "unverified@example.com" => {
                                refuse(StatusCode::FORBIDDEN, "E_SENDER_NOT_VERIFIED")
                            }
                            "suppressed@example.com" => {
                                refuse(StatusCode::BAD_REQUEST, "E_RECIPIENT_SUPPRESSED")
                            }
                            "headers@example.com" => {
                                refuse(StatusCode::BAD_REQUEST, "E_HEADER_NOT_ALLOWED")
                            }
                            "notready@example.com" => {
                                refuse(StatusCode::CONFLICT, "E_EMAIL_SENDING_NOT_READY")
                            }
                            "broken@example.com" => {
                                refuse(StatusCode::INTERNAL_SERVER_ERROR, "E_INTERNAL_SERVER_ERROR")
                            }
                            "busy@example.com" => error(
                                StatusCode::TOO_MANY_REQUESTS,
                                "E_RATE_LIMIT_EXCEEDED",
                                Some(("retry-after", "7")),
                            ),
                            "big@example.com" => {
                                error(StatusCode::PAYLOAD_TOO_LARGE, "too_large", None)
                            }
                            "missing@example.com" => {
                                error(StatusCode::NOT_FOUND, "binding_not_found", None)
                            }
                            "down@example.com" => {
                                error(StatusCode::SERVICE_UNAVAILABLE, "unavailable", None)
                            }
                            _ => (
                                StatusCode::OK,
                                [("content-type", "application/json")],
                                json!({"message_id": MESSAGE_ID, "queued": ["ada@example.org"],
                                    "suppressed_recipients": []})
                                .to_string(),
                            )
                                .into_response(),
                        }
                    }
                    "/v1/email/mail/messages/0193aa00bb11cc22dd33ee44ff550066" => {
                        let mut v = view("m 1");
                        v["status"] = json!("sent");
                        v["sent_at"] = json!("2026-12-05T10:00:01Z");
                        v["events"] = json!([
                            {"id": "e1", "type": "queued", "created_at": "2026-12-05T10:00:00Z"},
                            {"id": "e2", "type": "sent", "recipient": "ada@example.org",
                                "detail": "250 ok", "created_at": "2026-12-05T10:00:01Z"}
                        ]);
                        ([("content-type", "application/json")], v.to_string()).into_response()
                    }
                    _ => error(StatusCode::NOT_FOUND, "message_not_found", None),
                }
            }
        },
    );
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let url = format!("http://{}", listener.local_addr().unwrap());
    tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });
    (url, seen)
}

fn env(url: &str) -> Env {
    Env::builder()
        .url(url)
        .vars([(
            "OPNGW_BINDINGS",
            r#"{"mail": {"kind": "email"}, "jobs": {"kind": "queue"}}"#,
        )])
        .build()
        .unwrap()
}

fn last(seen: &Arc<Mutex<Vec<Seen>>>) -> Seen {
    seen.lock().unwrap().last().cloned().unwrap()
}

fn body(s: &Seen) -> Json {
    serde_json::from_slice(&s.body).unwrap()
}

#[tokio::test]
async fn builder_send() {
    let (url, seen) = proxy().await;
    let env = env(&url);
    let mail = env.email("mail").unwrap();
    let sent = mail
        .send(
            EmailMessageBuilder::new(
                EmailAddress::named("noreply@example.com", "Shop"),
                "Receipt",
            )
            .to("ada@example.org")
            .to(EmailAddress::named("bob@example.org", "Bob"))
            .cc("ops@example.org")
            .reply_to(EmailAddress::named("help@example.com", "Help"))
            .text("Thanks")
            .html("<p>Thanks</p>")
            .header("X-Order", "7")
            .attachment(Attachment::new("hello", "a.txt", "text/plain"))
            .attachment(Attachment::new(vec![0u8, 1, 2], "logo.png", "image/png").inline("logo"))
            .unsubscribe()
            .idempotency_key("order-7"),
        )
        .await
        .unwrap();
    assert_eq!(sent.message_id, MESSAGE_ID);
    let s = last(&seen);
    assert_eq!(s.method, Method::POST);
    assert_eq!(s.uri, "/v1/email/mail/send");
    assert_eq!(s.headers["content-type"], "application/json");
    assert_eq!(s.headers["idempotency-key"], "order-7");
    assert_eq!(
        body(&s),
        json!({
            "from": {"address": "noreply@example.com", "name": "Shop"},
            "to": ["ada@example.org", {"address": "bob@example.org", "name": "Bob"}],
            "cc": ["ops@example.org"],
            "reply_to": {"address": "help@example.com", "name": "Help"},
            "subject": "Receipt", "text": "Thanks", "html": "<p>Thanks</p>",
            "headers": {"X-Order": "7"}, "unsubscribe": true,
            "attachments": [
                {"content": "aGVsbG8=", "filename": "a.txt", "type": "text/plain",
                    "disposition": "attachment"},
                {"content": "AAEC", "filename": "logo.png", "type": "image/png",
                    "disposition": "inline", "content_id": "logo"}
            ]
        })
    );
}

#[tokio::test]
async fn deprecated_shape() {
    let (url, seen) = proxy().await;
    let mail = env(&url).email("mail").unwrap();
    mail.send(
        OutgoingEmail::new("noreply@example.com", ["ada@example.org"], "Receipt")
            .text("Thanks")
            .attachment(OutgoingAttachment::new("a.txt", "hello")),
    )
    .await
    .unwrap();
    assert_eq!(
        body(&last(&seen)),
        json!({
            "from": "noreply@example.com", "to": ["ada@example.org"], "subject": "Receipt",
            "text": "Thanks",
            "attachments": [{"content": "aGVsbG8=", "filename": "a.txt",
                "type": "application/octet-stream", "disposition": "attachment"}]
        })
    );
}

#[tokio::test]
async fn raw_send() {
    let (url, seen) = proxy().await;
    let mail = env(&url).email("mail").unwrap();
    let raw = "From: noreply@example.com\r\nTo: ada@example.org\r\nSubject: Hi\r\n\r\nHello\r\n";
    let sent = mail
        .send_raw("noreply@example.com", ["ada@example.org"], raw)
        .await
        .unwrap();
    assert_eq!(sent.message_id, MESSAGE_ID);
    let s = last(&seen);
    assert_eq!(s.uri, "/v1/email/mail/send_raw");
    assert!(!s.headers.contains_key("idempotency-key"));
    assert_eq!(
        body(&s),
        json!({"from": "noreply@example.com", "recipients": ["ada@example.org"],
            "mime_message": raw})
    );
    mail.send(
        RawEmail::new(
            "noreply@example.com",
            ["ada@example.org", "bob@example.org"],
            raw,
        )
        .idempotency_key("order-7"),
    )
    .await
    .unwrap();
    let s = last(&seen);
    assert_eq!(s.headers["idempotency-key"], "order-7");
    assert_eq!(
        body(&s)["recipients"],
        json!(["ada@example.org", "bob@example.org"])
    );
}

#[tokio::test]
async fn refused_before_sending() {
    let (url, seen) = proxy().await;
    let env = env(&url);
    let mail = env.email("mail").unwrap();
    let ok = || {
        EmailMessageBuilder::new("a@example.com", "x")
            .to("b@example.org")
            .text("y")
    };
    let mut no_from = ok();
    no_from.from = EmailAddress::default();
    let mut no_to = ok();
    no_to.to.clear();
    let mut blank_to = ok();
    blank_to.to = vec![EmailAddress::named("", "x")];
    let messages: Vec<opngw::OutgoingMessage> = vec![
        no_from.into(),
        no_to.into(),
        blank_to.into(),
        ok().reply_to("").into(),
        ok().attachment(Attachment::new("x", "", "text/plain"))
            .into(),
        ok().attachment(Attachment::new("x", "a.txt", "")).into(),
        ok().attachment(Attachment {
            disposition: opngw::Disposition::Inline,
            ..Attachment::new("x", "a.png", "image/png")
        })
        .into(),
        ok().idempotency_key("k".repeat(256)).into(),
        RawEmail::new("a@example.com", ["b@example.org"], "").into(),
        RawEmail::new("a@example.com", Vec::<String>::new(), "x").into(),
    ];
    for message in messages {
        let e = mail.send(message).await.unwrap_err();
        assert_eq!(
            (e.kind(), e.code(), e.status()),
            (ErrorKind::Invalid, "invalid", 0)
        );
    }
    assert!(seen.lock().unwrap().is_empty());
    assert_eq!(env.email("jobs").unwrap_err().kind(), ErrorKind::WrongKind);
    assert_eq!(
        env.email("nope").unwrap_err().kind(),
        ErrorKind::BindingNotFound
    );
}

#[tokio::test]
async fn error_codes() {
    let (url, _) = proxy().await;
    let mail = env(&url).email("mail").unwrap();
    let send = |from: &'static str| {
        let mail = mail.clone();
        async move {
            mail.send(
                EmailMessageBuilder::new(from, "x")
                    .to("ada@example.org")
                    .text("y"),
            )
            .await
            .unwrap_err()
        }
    };
    for (from, code, status) in [
        ("unverified@example.com", "E_SENDER_NOT_VERIFIED", 403),
        ("suppressed@example.com", "E_RECIPIENT_SUPPRESSED", 400),
        ("headers@example.com", "E_HEADER_NOT_ALLOWED", 400),
        ("notready@example.com", "E_EMAIL_SENDING_NOT_READY", 409),
        ("broken@example.com", "E_INTERNAL_SERVER_ERROR", 500),
    ] {
        let e = send(from).await;
        assert_eq!(
            (e.kind(), e.code(), e.status()),
            (ErrorKind::Email, code, status)
        );
        assert_eq!(e.message(), format!("refused: {code}"));
    }
    let e = send("busy@example.com").await;
    assert_eq!(
        (e.kind(), e.code(), e.retry_after()),
        (
            ErrorKind::Email,
            "E_RATE_LIMIT_EXCEEDED",
            Some(Duration::from_secs(7))
        )
    );
    let e = send("big@example.com").await;
    assert_eq!(
        (e.kind(), e.code(), e.status()),
        (ErrorKind::Email, "E_CONTENT_TOO_LARGE", 413)
    );
    assert_eq!(
        send("missing@example.com").await.kind(),
        ErrorKind::BindingNotFound
    );
    assert_eq!(
        send("down@example.com").await.kind(),
        ErrorKind::Unavailable
    );
    let e = mail.status("gone").await.unwrap_err();
    assert_eq!(
        (e.kind(), e.code()),
        (ErrorKind::MessageNotFound, "message_not_found")
    );
    assert!(e.is_not_found());
}

#[tokio::test]
async fn status_with_events() {
    let (url, seen) = proxy().await;
    let mail = env(&url).email("mail").unwrap();
    let status = mail.status(MESSAGE_ID).await.unwrap();
    let s = last(&seen);
    assert_eq!(s.method, Method::GET);
    assert_eq!(
        s.uri,
        "/v1/email/mail/messages/0193aa00bb11cc22dd33ee44ff550066"
    );
    assert_eq!(status.status, "sent");
    assert_eq!(status.sent_at.as_deref(), Some("2026-12-05T10:00:01Z"));
    assert_eq!(status.events.len(), 2);
    assert_eq!(status.events[0].kind, "queued");
    assert_eq!(status.events[0].recipient, None);
    assert_eq!(
        status.events[1].recipient.as_deref(),
        Some("ada@example.org")
    );
    assert_eq!(status.events[1].detail.as_deref(), Some("250 ok"));
}
