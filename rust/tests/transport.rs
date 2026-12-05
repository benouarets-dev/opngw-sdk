//! The HTTP behaviour the bindings proxy relies on, against a hand-written HTTP/1.1 server:
//! early answers to conditional uploads, "100 Continue", error codes from body, header and
//! status, timeouts.

use std::sync::Arc;
use std::sync::atomic::{AtomicUsize, Ordering};
use std::time::Duration;

use bytes::Bytes;
use opngw::bucket::{GetOptions, PutOptions};
use opngw::kv::GetOptions as KvGet;
use opngw::{BindingConfig, Env, ErrorKind, RequestBody};
use tokio::io::{AsyncBufReadExt, AsyncReadExt, AsyncWriteExt, BufReader};
use tokio::net::TcpListener;

struct Request {
    head: String,
    body_len: usize,
}

/// Serves connections with `answer(request head) -> (send 100 first, response)`; reads the body
/// only after "100 Continue" or when the request has no Expect.
async fn serve<F>(answer: F) -> (String, Arc<AtomicUsize>)
where
    F: Fn(&Request) -> (bool, String) + Send + Sync + 'static,
{
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let url = format!("http://{}", listener.local_addr().unwrap());
    let bodies = Arc::new(AtomicUsize::new(0));
    let answer = Arc::new(answer);
    let seen = bodies.clone();
    tokio::spawn(async move {
        loop {
            let (socket, _) = listener.accept().await.unwrap();
            let answer = answer.clone();
            let seen = seen.clone();
            tokio::spawn(async move {
                let (read, mut write) = socket.into_split();
                let mut reader = BufReader::new(read);
                loop {
                    let mut head = String::new();
                    loop {
                        let mut line = String::new();
                        if reader.read_line(&mut line).await.unwrap_or(0) == 0 {
                            return;
                        }
                        if line == "\r\n" {
                            break;
                        }
                        head.push_str(&line.to_ascii_lowercase());
                    }
                    let length = head
                        .lines()
                        .find_map(|l| l.strip_prefix("content-length: "))
                        .and_then(|n| n.trim().parse::<usize>().ok());
                    let chunked = head.contains("transfer-encoding: chunked");
                    let expect = head.contains("expect: 100-continue");
                    let request = Request {
                        head: head.clone(),
                        body_len: length.unwrap_or(0),
                    };
                    let (continue_first, response) = answer(&request);
                    if expect && !continue_first {
                        // Early answer, the body unread, and the connection closed.
                        write.write_all(response.as_bytes()).await.unwrap();
                        return;
                    }
                    if expect {
                        write
                            .write_all(b"HTTP/1.1 100 Continue\r\n\r\n")
                            .await
                            .unwrap();
                    }
                    let mut total = 0;
                    if let Some(n) = length {
                        let mut buf = vec![0; n];
                        reader.read_exact(&mut buf).await.unwrap();
                        total = n;
                    } else if chunked {
                        loop {
                            let mut size = String::new();
                            reader.read_line(&mut size).await.unwrap();
                            let n = usize::from_str_radix(size.trim(), 16).unwrap();
                            let mut buf = vec![0; n + 2];
                            reader.read_exact(&mut buf).await.unwrap();
                            total += n;
                            if n == 0 {
                                break;
                            }
                        }
                    }
                    seen.fetch_add(total, Ordering::SeqCst);
                    write.write_all(response.as_bytes()).await.unwrap();
                    if head.contains("connection: close") {
                        return;
                    }
                }
            });
        }
    });
    (url, bodies)
}

fn response(status: &str, headers: &[&str], body: &str) -> String {
    let mut out = format!("HTTP/1.1 {status}\r\ncontent-length: {}\r\n", body.len());
    for h in headers {
        out.push_str(h);
        out.push_str("\r\n");
    }
    out.push_str("\r\n");
    out.push_str(body);
    out
}

fn env(url: &str) -> Env {
    Env::builder()
        .url(url)
        .vars([("X", "y")])
        .binding("files", BindingConfig::new("bucket"))
        .binding("config", BindingConfig::new("kv"))
        .build()
        .unwrap()
}

fn big_stream() -> RequestBody {
    let chunks = (0..64).map(|_| Ok::<_, std::io::Error>(Bytes::from(vec![1u8; 1 << 16])));
    RequestBody::stream(Iter(chunks))
}

struct Iter<I>(I);
impl<I: Iterator + Unpin> futures_core::Stream for Iter<I> {
    type Item = I::Item;
    fn poll_next(
        mut self: std::pin::Pin<&mut Self>,
        _: &mut std::task::Context<'_>,
    ) -> std::task::Poll<Option<I::Item>> {
        std::task::Poll::Ready(self.0.next())
    }
}

#[tokio::test]
async fn conditional_upload_answered_early() {
    let (url, bodies) = serve(|r| {
        if r.head.contains("if-match: \"stale\"") {
            let body = r#"{"error":{"code":"precondition_failed","message":"the condition does not hold"}}"#;
            (false, response("412 Precondition Failed", &["connection: close", "x-opngw-error: precondition_failed"], body))
        } else {
            (true, response("200 OK", &[], r#"{"key":"k","size":4194304,"etag":"e-1"}"#))
        }
    })
    .await;
    let files = env(&url).bucket("files").unwrap();
    for _ in 0..3 {
        let e = files
            .put(
                "k",
                big_stream(),
                PutOptions {
                    if_match: Some("stale".into()),
                    ..Default::default()
                },
            )
            .await
            .unwrap_err();
        assert_eq!(
            (e.kind(), e.status()),
            (ErrorKind::PreconditionFailed, 412),
            "{e}"
        );
        assert_eq!(e.message(), "the condition does not hold");
    }
    assert_eq!(bodies.load(Ordering::SeqCst), 0);
    // "100 Continue": the body follows.
    let ok = files
        .put(
            "k",
            big_stream(),
            PutOptions {
                if_match: Some("fresh".into()),
                ..Default::default()
            },
        )
        .await
        .unwrap();
    assert_eq!((ok.size, ok.etag.as_str()), (4 << 20, "e-1"));
    assert_eq!(bodies.load(Ordering::SeqCst), 4 << 20);
    // Without conditions: no Expect.
    files.put("k", "data", PutOptions::default()).await.unwrap();
    assert_eq!(bodies.load(Ordering::SeqCst), (4 << 20) + 4);
}

/// The request's `x-opngw-session`, or "-" without one.
fn session_of(r: &Request) -> String {
    r.head
        .lines()
        .find_map(|l| l.strip_prefix("x-opngw-session: "))
        .map_or_else(|| "-".to_string(), |v| v.trim().to_string())
}

#[tokio::test]
async fn sqlite_sessions_send_the_largest_bookmark() {
    let seen = Arc::new(std::sync::Mutex::new(Vec::<String>::new()));
    let calls = Arc::new(AtomicUsize::new(0));
    let (record, count) = (seen.clone(), calls.clone());
    let (url, _) = serve(move |r| {
        record.lock().unwrap().push(session_of(r));
        let body = match count.fetch_add(1, Ordering::SeqCst) {
            0 => r#"{"results":[{"columns":[],"rows":[],"meta":{"changes":0,"last_row_id":0,"duration_ms":1,"served_by_primary":true}}],"bookmark":"0000000000000001-0000000000000005"}"#,
            1 => r#"{"results":[{"columns":[],"rows":[],"meta":{"changes":0,"last_row_id":0,"duration_ms":1,"served_by_primary":false}}],"bookmark":"0000000000000001-0000000000000005"}"#,
            2 => r#"{"results":[{"columns":[],"rows":[],"meta":{"changes":0,"last_row_id":0,"duration_ms":1}}],"bookmark":"0000000000000001-0000000000000003"}"#,
            _ => r#"{"results":[{"columns":[],"rows":[],"meta":{"changes":0,"last_row_id":0,"duration_ms":1}}]}"#,
        };
        (true, response("200 OK", &["content-type: application/json"], body))
    })
    .await;
    let env = Env::builder()
        .url(&url)
        .vars([("X", "y")])
        .binding("cache", BindingConfig::new("sqlite"))
        .build()
        .unwrap();
    let db = env.sqlite("cache").unwrap();
    // Outside a session: no header; the bookmark is ignored.
    let plain = db.prepare("select 1").run().await.unwrap();
    assert_eq!(plain.meta.served_by_primary, Some(true));
    let session = db.with_session("");
    assert_eq!(session.bookmark(), None);
    let read = session.prepare("select ?").bind(1).run().await.unwrap();
    assert_eq!(read.meta.served_by_primary, Some(false));
    assert_eq!(
        session.bookmark().as_deref(),
        Some("0000000000000001-0000000000000005")
    );
    // A smaller bookmark does not move the session back.
    session.batch([session.prepare("select 2")]).await.unwrap();
    // An old server sends no bookmark: the session keeps its own.
    session.prepare("select 4").first().await.unwrap();
    assert_eq!(
        session.bookmark().as_deref(),
        Some("0000000000000001-0000000000000005")
    );
    let later = db.with_session(opngw::sqlite::SessionConstraint::FirstPrimary);
    later.prepare("select 5").raw().await.unwrap();
    assert_eq!(later.bookmark(), None);
    assert_eq!(
        *seen.lock().unwrap(),
        [
            "-",
            "first-unconstrained",
            "0000000000000001-0000000000000005",
            "0000000000000001-0000000000000005",
            "first-primary",
        ]
    );
}

#[tokio::test]
async fn error_codes_from_body_header_and_status() {
    let (url, _) = serve(|r| {
        let first = r.head.lines().next().unwrap_or_default().to_string();
        let answer = if first.starts_with("head /v1/buckets/files/objects/gone") {
            response("404 Not Found", &["x-opngw-error: object_not_found"], "")
        } else if first.starts_with("head /v1/buckets/files/objects/bare") {
            response("404 Not Found", &[], "")
        } else if first.starts_with("get /v1/buckets/files/objects/range") {
            response(
                "416 Range Not Satisfiable",
                &["content-range: bytes */11"],
                "",
            )
        } else if first.starts_with("get /v1/buckets/files/objects/legacy") {
            response(
                "404 Not Found",
                &[],
                r#"{"error":{"code":"not_found","message":"no such binding"}}"#,
            )
        } else if first.starts_with("get /v1/kv/config/values/") {
            response("404 Not Found", &[], "")
        } else if first.starts_with("delete") {
            response("405 Method Not Allowed", &["allow: GET, HEAD"], "")
        } else {
            response(
                "507 Insufficient Storage",
                &[],
                r#"{"error":{"code":"full","message":"the database is full"}}"#,
            )
        };
        let _ = r.body_len;
        (true, answer)
    })
    .await;
    let env = env(&url);
    let files = env.bucket("files").unwrap();
    assert_eq!(
        files.head("gone").await.unwrap_err().kind(),
        ErrorKind::ObjectNotFound
    );
    assert_eq!(
        files.head("bare").await.unwrap_err().kind(),
        ErrorKind::ObjectNotFound
    );
    let e = files.get("range", GetOptions::default()).await.unwrap_err();
    assert_eq!(
        (e.kind(), e.size()),
        (ErrorKind::RangeNotSatisfiable, Some(11))
    );
    let e = files
        .get("legacy", GetOptions::default())
        .await
        .unwrap_err();
    assert_eq!(e.kind(), ErrorKind::BindingNotFound);
    let e = files.delete(["x"]).await.unwrap_err();
    assert_eq!(
        (e.kind(), e.allow()),
        (ErrorKind::MethodNotAllowed, Some("GET, HEAD"))
    );
    let e = env
        .kv("config")
        .unwrap()
        .get("k", KvGet::default())
        .await
        .unwrap_err();
    assert_eq!(e.kind(), ErrorKind::KeyNotFound);
    let many = env
        .kv("config")
        .unwrap()
        .get_many(&["a", "b"], KvGet::default())
        .await
        .unwrap();
    assert_eq!((many.len(), many["a"].is_none()), (2, true));
    let keys: Vec<String> = (0..101).map(|i| i.to_string()).collect();
    let keys: Vec<&str> = keys.iter().map(String::as_str).collect();
    let e = env
        .kv("config")
        .unwrap()
        .get_many(&keys, KvGet::default())
        .await
        .unwrap_err();
    assert_eq!(e.kind(), ErrorKind::Invalid);
    let e = env
        .kv("config")
        .unwrap()
        .put("k", "v", Default::default())
        .await
        .unwrap_err();
    assert_eq!(
        (e.kind(), e.code(), e.status()),
        (ErrorKind::Full, "full", 507)
    );
}

#[tokio::test]
async fn timeouts_and_unreachable() {
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let url = format!("http://{}", listener.local_addr().unwrap());
    tokio::spawn(async move {
        let mut held = Vec::new();
        loop {
            let (socket, _) = listener.accept().await.unwrap();
            held.push(socket); // never answers
        }
    });
    let slow = Env::builder()
        .url(&url)
        .vars([("X", "y")])
        .binding("files", BindingConfig::new("bucket"))
        .timeout(Duration::from_millis(100))
        .build()
        .unwrap();
    let e = slow.bucket("files").unwrap().head("k").await.unwrap_err();
    assert_eq!(e.kind(), ErrorKind::Timeout);
    let closed = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = closed.local_addr().unwrap();
    drop(closed);
    let e = env(&format!("http://{addr}"))
        .bucket("files")
        .unwrap()
        .head("k")
        .await
        .unwrap_err();
    assert_eq!(e.kind(), ErrorKind::Unavailable);
    let e = env("https://example.invalid")
        .bucket("files")
        .unwrap()
        .head("k")
        .await
        .unwrap_err();
    if cfg!(feature = "rustls") {
        assert_eq!(e.kind(), ErrorKind::Unavailable);
    } else {
        assert_eq!(
            (e.kind(), e.code()),
            (ErrorKind::Configuration, "unsupported")
        );
    }
}
