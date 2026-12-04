//! The Durable Object client (opngw ADR-0121 §6): ids as workerd computes them, RPC and fetch
//! through a fake bindings proxy.

use std::sync::{Arc, Mutex};

use axum::body::Bytes;
use axum::http::{HeaderMap, Method, StatusCode, Uri};
use axum::response::IntoResponse;
use opngw::durable_object::{bytes_value, with_object_chain};
use opngw::{Env, ErrorKind};
use serde_json::json;

const BINDINGS: &str = r#"{"counters": {"kind": "durable_object", "class_name": "Counter", "component": "api", "runtime": "container", "unique_key": "app1-production-C"}}"#;
const LOBBY: &str = "4dd2a4f679bb2f3737da497b001bd923f5daf66bd8e387fcb2f1fcd4344644db";

#[derive(Clone, Debug)]
struct Seen {
    method: Method,
    uri: String,
    headers: HeaderMap,
    body: Bytes,
}

async fn proxy() -> (String, Arc<Mutex<Vec<Seen>>>) {
    let seen = Arc::new(Mutex::new(Vec::new()));
    let log = seen.clone();
    let app = axum::Router::new().fallback(
        move |method: Method, uri: Uri, headers: HeaderMap, body: Bytes| {
            let log = log.clone();
            async move {
                log.lock().unwrap().push(Seen {
                    method,
                    uri: uri.to_string(),
                    headers,
                    body,
                });
                let path = uri.path().to_string();
                if path.ends_with("/rpc/increment") {
                    return (
                        [("content-type", "application/json")],
                        json!({"result": {"$opngw": "bigint", "v": "9007199254740993"}})
                            .to_string(),
                    )
                        .into_response();
                }
                if path.ends_with("/rpc/fail") {
                    return (
                        [("content-type", "application/json")],
                        json!({"exception": {"name": "RangeError", "message": "too far"}})
                            .to_string(),
                    )
                        .into_response();
                }
                if path.ends_with("/rpc/busy") {
                    return (
                        StatusCode::SERVICE_UNAVAILABLE,
                        [("x-opngw-error", "overloaded")],
                        r#"{"error":{"code":"overloaded","message":"busy"}}"#,
                    )
                        .into_response();
                }
                (
                    StatusCode::IM_A_TEAPOT,
                    [("x-opngw-error", "teapot")],
                    "object says hi",
                )
                    .into_response()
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
        .vars([("OPNGW_BINDINGS", BINDINGS)])
        .build()
        .unwrap()
}

#[test]
fn ids_match_workerd() {
    let ns = env("http://opngw-bindings")
        .durable_object("counters")
        .unwrap();
    assert_eq!(
        (
            ns.class_name(),
            ns.component(),
            ns.runtime(),
            ns.unique_key()
        ),
        (
            Some("Counter"),
            Some("api"),
            Some("container"),
            "app1-production-C"
        )
    );
    let lobby = ns.id_from_name("lobby");
    assert_eq!(lobby.to_string(), LOBBY);
    assert_eq!(lobby.name(), Some("lobby"));
    assert_eq!(
        ns.id_from_name("").to_string(),
        "aed86df77dd95849edc8b86303119dcb3f9114ab4c2114945a7ad55c25e1184f"
    );
    let back = ns.id_from_string(&LOBBY.to_uppercase()).unwrap();
    assert!(back.equals(&lobby));
    assert_eq!(back.name(), None);
    let unique = ns.new_unique_id();
    assert_eq!(unique.to_string().len(), 64);
    assert!(!unique.equals(&ns.new_unique_id()));
    assert!(ns.id_from_string(&unique.to_string()).is_ok());
    let text = unique.to_string();
    let broken = format!(
        "{}{}",
        if text.starts_with("00") { "11" } else { "00" },
        &text[2..]
    );
    for bad in [broken.as_str(), "xyz", &text[2..]] {
        assert_eq!(
            ns.id_from_string(bad).unwrap_err().kind(),
            ErrorKind::Invalid
        );
    }
}

#[tokio::test]
async fn calls_go_through_the_proxy() {
    let (url, seen) = proxy().await;
    let ns = env(&url).durable_object("counters").unwrap();
    let stub = ns.get_by_name("lö bby/1!");
    let n = with_object_chain(
        Some("uk/abc".into()),
        stub.call("increment", (1, bytes_value(b"x"))),
    )
    .await
    .unwrap();
    assert_eq!(n, json!(9007199254740993u64));
    let call = seen.lock().unwrap().last().cloned().unwrap();
    assert_eq!(call.method, Method::POST);
    assert_eq!(
        call.uri,
        format!("/v1/objects/counters/{}/rpc/increment", stub.id())
    );
    assert_eq!(
        &call.body[..],
        br#"{"args":[1,{"$opngw":"bytes","v":"eA=="}]}"#
    );
    assert_eq!(call.headers["x-opngw-object-name"], "l%C3%B6%20bby%2F1%21");
    assert_eq!(call.headers["x-opngw-object-chain"], "uk/abc");
    let n: u64 = stub.call_as("increment", ()).await.unwrap();
    assert_eq!(n, 9007199254740993);
    assert!(
        !seen
            .lock()
            .unwrap()
            .last()
            .unwrap()
            .headers
            .contains_key("x-opngw-object-chain")
    );

    let e = stub.call("fail", ()).await.unwrap_err();
    assert_eq!(e.kind(), ErrorKind::Object);
    assert_eq!(
        (e.object_name(), e.object_message()),
        (Some("RangeError"), Some("too far"))
    );
    assert_eq!(e.to_string(), "RangeError: too far");
    assert_eq!(
        stub.call("busy", ()).await.unwrap_err().kind(),
        ErrorKind::Unavailable
    );

    let unique = ns.get(&ns.new_unique_id());
    let response = unique
        .fetch(
            http::Request::put("http://counters/a%2Fb/c?x=1")
                .header("authorization", "Bearer user")
                .body("body")
                .unwrap(),
        )
        .await
        .unwrap();
    assert_eq!(response.status(), 418);
    assert_eq!(response.into_body().text().await.unwrap(), "object says hi");
    let f = seen.lock().unwrap().last().cloned().unwrap();
    assert_eq!(f.method, Method::PUT);
    assert_eq!(
        f.uri,
        format!("/v1/objects/counters/{}/fetch/a%2Fb/c?x=1", unique.id())
    );
    assert_eq!(&f.body[..], b"body");
    assert_eq!(f.headers["authorization"], "Bearer user");
    assert_eq!(
        f.headers["x-opngw-object-url"],
        "http://counters/a%2Fb/c?x=1"
    );
    assert!(!f.headers.contains_key("x-opngw-object-name"));
}

#[tokio::test]
async fn forward_upgrade_joins_the_connections() {
    use tokio::io::{AsyncBufReadExt, AsyncReadExt, AsyncWriteExt, BufReader};

    // The proxy: answers 101 and echoes a line upper-cased.
    let proxy = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let proxy_url = format!("http://{}", proxy.local_addr().unwrap());
    let heads = Arc::new(Mutex::new(String::new()));
    let seen = heads.clone();
    tokio::spawn(async move {
        let (socket, _) = proxy.accept().await.unwrap();
        let mut reader = BufReader::new(socket);
        loop {
            let mut line = String::new();
            reader.read_line(&mut line).await.unwrap();
            if line == "\r\n" {
                break;
            }
            seen.lock().unwrap().push_str(&line);
        }
        let mut socket = reader.into_inner();
        socket
            .write_all(b"HTTP/1.1 101 Switching Protocols\r\nupgrade: websocket\r\nconnection: Upgrade\r\n\r\n")
            .await
            .unwrap();
        let mut buf = [0u8; 6];
        socket.read_exact(&mut buf).await.unwrap();
        socket.write_all(&buf.to_ascii_uppercase()).await.unwrap();
    });
    // The application: a hyper server that hands upgrades to the object.
    let ns = env(&proxy_url).durable_object("counters").unwrap();
    let app = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let app_addr = app.local_addr().unwrap();
    tokio::spawn(async move {
        let (socket, _) = app.accept().await.unwrap();
        let service =
            hyper::service::service_fn(move |req: hyper::Request<hyper::body::Incoming>| {
                let stub = ns.get_by_name("lobby");
                async move { opngw::durable_object::forward_upgrade(&stub, req).await }
            });
        hyper::server::conn::http1::Builder::new()
            .serve_connection(hyper_util::rt::TokioIo::new(socket), service)
            .with_upgrades()
            .await
            .unwrap();
    });
    let mut client = tokio::net::TcpStream::connect(app_addr).await.unwrap();
    client
        .write_all(b"GET /ws HTTP/1.1\r\nhost: rooms\r\nupgrade: websocket\r\nconnection: Upgrade\r\nsec-websocket-version: 13\r\n\r\n")
        .await
        .unwrap();
    let mut answer = Vec::new();
    while !answer.ends_with(b"\r\n\r\n") {
        let mut byte = [0u8; 1];
        client.read_exact(&mut byte).await.unwrap();
        answer.push(byte[0]);
    }
    assert!(
        answer.starts_with(b"HTTP/1.1 101"),
        "{}",
        String::from_utf8_lossy(&answer)
    );
    client.write_all(b"hello\n").await.unwrap();
    let mut echo = [0u8; 6];
    client.read_exact(&mut echo).await.unwrap();
    assert_eq!(&echo, b"HELLO\n");
    let head = heads.lock().unwrap().clone();
    assert!(
        head.starts_with(&format!(
            "GET /v1/objects/counters/{LOBBY}/fetch/ws HTTP/1.1"
        )),
        "{head}"
    );
    assert!(
        head.contains("x-opngw-object-url: http://rooms/ws"),
        "{head}"
    );
    assert!(head.contains("x-opngw-object-name: lobby"), "{head}");
}
