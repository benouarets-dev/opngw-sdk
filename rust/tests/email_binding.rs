//! The email binding (opngw ADR-0108 §8) against a fake bindings proxy: the bodies it sends,
//! the idempotency header, replays, status with events, and the error codes.

use std::sync::{Arc, Mutex};
use std::time::Duration;

use axum::body::Bytes;
use axum::http::{HeaderMap, Method, StatusCode, Uri};
use axum::response::IntoResponse;
use opngw::{Env, ErrorKind, OutgoingAttachment, OutgoingEmail, RawEmail};
use serde_json::{Value as Json, json};

#[derive(Clone, Debug)]
struct Seen {
    method: Method,
    uri: String,
    headers: HeaderMap,
    body: Bytes,
}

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
                    "/v1/email/mail/messages" => {
                        let request: Json = serde_json::from_slice(&body).unwrap_or(Json::Null);
                        let from = request["from"].as_str().unwrap_or_default();
                        match from {
                            "bad@example.com" => {
                                error(StatusCode::FORBIDDEN, "from_not_allowed", None)
                            }
                            "unverified@example.com" => error(
                                StatusCode::UNPROCESSABLE_ENTITY,
                                "domain_not_verified",
                                None,
                            ),
                            "busy@example.com" => error(
                                StatusCode::TOO_MANY_REQUESTS,
                                "rate_limited",
                                Some(("retry-after", "7")),
                            ),
                            "bare@example.com" => StatusCode::TOO_MANY_REQUESTS.into_response(),
                            "big@example.com" => {
                                error(StatusCode::PAYLOAD_TOO_LARGE, "too_large", None)
                            }
                            "again@example.com" => {
                                error(StatusCode::CONFLICT, "idempotency_conflict", None)
                            }
                            "down@example.com" => {
                                error(StatusCode::SERVICE_UNAVAILABLE, "unavailable", None)
                            }
                            _ if headers.contains_key("idempotency-key") => (
                                StatusCode::OK,
                                [
                                    ("content-type", "application/json"),
                                    ("idempotent-replayed", "true"),
                                ],
                                view("m-1").to_string(),
                            )
                                .into_response(),
                            _ => (
                                StatusCode::ACCEPTED,
                                [("content-type", "application/json")],
                                view("m-1").to_string(),
                            )
                                .into_response(),
                        }
                    }
                    "/v1/email/mail/messages/m%201" => {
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
async fn structured_send() {
    let (url, seen) = proxy().await;
    let env = env(&url);
    let mail = env.email("mail").unwrap();
    let sent = mail
        .send(
            OutgoingEmail::new("noreply@example.com", ["ada@example.org"], "Receipt")
                .text("Thanks")
                .html("<p>Thanks</p>")
                .cc("ops@example.org")
                .reply_to("help@example.com")
                .header("X-Order", "7")
                .attachment(OutgoingAttachment::new("a.txt", "hello").content_type("text/plain"))
                .attachment(OutgoingAttachment::new("logo.png", vec![0u8, 1, 2]).inline("logo"))
                .unsubscribe(),
        )
        .await
        .unwrap();
    assert_eq!((sent.id.as_str(), sent.status.as_str()), ("m-1", "queued"));
    assert_eq!(sent.recipients, ["ada@example.org"]);
    assert_eq!((sent.size, sent.attempts, sent.replayed), (321, 0, false));
    assert_eq!(sent.view["key_id"], Json::Null);
    let s = last(&seen);
    assert_eq!(s.method, Method::POST);
    assert_eq!(s.uri, "/v1/email/mail/messages");
    assert_eq!(s.headers["content-type"], "application/json");
    assert!(!s.headers.contains_key("idempotency-key"));
    assert_eq!(
        body(&s),
        json!({
            "from": "noreply@example.com", "to": ["ada@example.org"], "cc": ["ops@example.org"],
            "reply_to": "help@example.com", "subject": "Receipt", "text": "Thanks",
            "html": "<p>Thanks</p>", "headers": {"X-Order": "7"}, "unsubscribe": true,
            "attachments": [
                {"filename": "a.txt", "content": "aGVsbG8=", "content_type": "text/plain"},
                {"filename": "logo.png", "content": "AAEC", "disposition": "inline", "content_id": "logo"}
            ]
        })
    );
}

#[tokio::test]
async fn raw_send_idempotency_and_replay() {
    let (url, seen) = proxy().await;
    let mail = env(&url).email("mail").unwrap();
    let raw = "From: noreply@example.com\r\nTo: ada@example.org\r\nSubject: Hi\r\n\r\nHello\r\n";
    let sent = mail
        .send_raw("noreply@example.com", ["ada@example.org"], raw)
        .await
        .unwrap();
    assert!(!sent.replayed);
    let s = last(&seen);
    let b = body(&s);
    assert_eq!(b["to"], json!(["ada@example.org"]));
    assert_eq!(b.as_object().unwrap().len(), 3);
    assert_eq!(
        b["raw"].as_str().unwrap(),
        "RnJvbTogbm9yZXBseUBleGFtcGxlLmNvbQ0KVG86IGFkYUBleGFtcGxlLm9yZw0KU3ViamVjdDogSGkNCg0KSGVsbG8NCg=="
    );
    let again = mail
        .send(
            RawEmail::new("noreply@example.com", ["ada@example.org"], raw)
                .idempotency_key("order-7"),
        )
        .await
        .unwrap();
    assert!(again.replayed);
    assert_eq!(last(&seen).headers["idempotency-key"], "order-7");
}

#[tokio::test]
async fn refused_before_sending() {
    let (url, seen) = proxy().await;
    let env = env(&url);
    let mail = env.email("mail").unwrap();
    let messages: [opngw::OutgoingMessage; 4] = [
        OutgoingEmail::new("", ["ada@example.org"], "x").into(),
        OutgoingEmail::new("a@example.com", Vec::<String>::new(), "x").into(),
        OutgoingEmail::new("a@example.com", ["b@example.org"], "x")
            .idempotency_key("k".repeat(256))
            .into(),
        RawEmail::new("a@example.com", ["b@example.org"], "").into(),
    ];
    for message in messages {
        let e = mail.send(message).await.unwrap_err();
        assert_eq!((e.kind(), e.status()), (ErrorKind::Invalid, 0));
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
            mail.send(OutgoingEmail::new(from, ["ada@example.org"], "x").text("y"))
                .await
                .unwrap_err()
        }
    };
    let e = send("bad@example.com").await;
    assert_eq!(
        (e.kind(), e.code(), e.status()),
        (ErrorKind::Rejected, "from_not_allowed", 403)
    );
    let e = send("unverified@example.com").await;
    assert_eq!(
        (e.kind(), e.code(), e.status()),
        (ErrorKind::Rejected, "domain_not_verified", 422)
    );
    let e = send("busy@example.com").await;
    assert_eq!(
        (e.kind(), e.code(), e.retry_after()),
        (
            ErrorKind::RateLimited,
            "rate_limited",
            Some(Duration::from_secs(7))
        )
    );
    let e = send("bare@example.com").await;
    assert_eq!(
        (e.kind(), e.code(), e.retry_after()),
        (ErrorKind::RateLimited, "rate_limited", None)
    );
    assert_eq!(send("big@example.com").await.kind(), ErrorKind::TooLarge);
    let e = send("again@example.com").await;
    assert_eq!(
        (e.kind(), e.code()),
        (ErrorKind::Other, "idempotency_conflict")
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
    let status = mail.status("m 1").await.unwrap();
    assert_eq!(last(&seen).method, Method::GET);
    assert_eq!(
        (status.id.as_str(), status.status.as_str()),
        ("m 1", "sent")
    );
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
