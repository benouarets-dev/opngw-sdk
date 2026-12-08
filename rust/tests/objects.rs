//! Durable Object classes in a class host (opngw ADR-0121, feature `objects`): the object
//! protocol, storage, alarms, WebSockets and instances, against a fake bindings proxy.
#![cfg(feature = "objects")]

use std::path::PathBuf;
use std::sync::atomic::{AtomicU32, Ordering};
use std::sync::{Arc, Mutex, OnceLock};
use std::time::Duration;

use axum::body::Bytes;
use axum::http::{HeaderMap, Method, StatusCode, Uri};
use axum::response::IntoResponse;
use opngw::objects::{
    AlarmInfo, DurableObject, ListOptions, Message, Request, Response, State, WebSocket,
};
use opngw::sqlite::Value as Cell;
use opngw::{BoxError, Env, Error, ErrorKind, InvocationResponse, Invocations};
use serde_json::{Value, json};

const UK: &str = "app1-production-C";
const LOBBY: &str = "4dd2a4f679bb2f3737da497b001bd923f5daf66bd8e387fcb2f1fcd4344644db";
const BINDINGS: &str = r#"{"counters": {"kind": "durable_object", "class_name": "Counter", "component": "api", "runtime": "container", "unique_key": "app1-production-C"},
  "slow": {"kind": "durable_object", "class_name": "Slow", "component": "api", "runtime": "container", "unique_key": "app1-production-S"}}"#;

static ALARMS: AtomicU32 = AtomicU32::new(0);
static SLOW_FAILS: Mutex<bool> = Mutex::new(false);
static RELEASE: OnceLock<tokio::sync::Notify> = OnceLock::new();
/// Signalled once `block` holds the object, so the test does not guess with a sleep.
static HELD: OnceLock<tokio::sync::Notify> = OnceLock::new();

struct Counter {
    ctx: State,
    env: Env,
}

impl DurableObject for Counter {
    fn new(ctx: State, env: Env) -> Self {
        Self { ctx, env }
    }

    async fn rpc(&self, method: &str, args: Vec<Value>) -> Result<Value, BoxError> {
        let storage = self.ctx.storage();
        match method {
            "increment" => {
                let by = args.first().and_then(Value::as_i64).unwrap_or(1);
                let n = storage.get::<i64>("count")?.unwrap_or(0) + by;
                storage.put("count", &n)?;
                Ok(json!(n))
            }
            "echo" => Ok(Value::Array(args)),
            "fail" => Err(Error::object("RangeError", "nope").into()),
            "name" => Ok(json!(self.ctx.id().name())),
            "call" => {
                let other = args.first().and_then(Value::as_str).unwrap_or_default();
                let ns = self.env.durable_object("counters")?;
                Ok(ns.get_by_name(other).call("increment", (1,)).await?)
            }
            "set_alarm_at" => {
                let ms = args.first().and_then(Value::as_i64).unwrap_or_default();
                storage.set_alarm(std::time::UNIX_EPOCH + Duration::from_millis(ms as u64))?;
                Ok(Value::Null)
            }
            "block" => {
                self.ctx
                    .block_concurrency_while(async {
                        HELD.get_or_init(tokio::sync::Notify::new).notify_one();
                        RELEASE
                            .get_or_init(tokio::sync::Notify::new)
                            .notified()
                            .await;
                        Ok::<_, BoxError>(())
                    })
                    .await?;
                Ok(Value::Null)
            }
            "sockets" => {
                let sockets = self.ctx.get_web_sockets(Some("room")).await?;
                let ws = &sockets[0];
                let attachment: Option<Vec<u8>> = ws.deserialize_attachment()?;
                ws.serialize_attachment(&7).await?;
                ws.send(vec![9u8]).await?;
                self.ctx
                    .set_web_socket_auto_response(Some(("ping", "pong")))
                    .await?;
                self.ctx.set_web_socket_auto_response(None).await?;
                let stamp = self.ctx.get_web_socket_auto_response_timestamp(ws).await?;
                Ok(json!([
                    ws.id(),
                    attachment,
                    stamp.map(
                        |t| t.duration_since(std::time::UNIX_EPOCH).unwrap().as_millis() as u64
                    )
                ]))
            }
            _ => Err(Error::object(
                "TypeError",
                format!("The RPC receiver does not implement the method \"{method}\"."),
            )
            .into()),
        }
    }

    async fn fetch(&self, request: Request) -> Result<Response, BoxError> {
        if request.headers().contains_key("upgrade") {
            let ws = self.ctx.accept_web_socket(&request, &["room", "a"])?;
            ws.serialize_attachment(&json!({"user": "ann"})).await?;
            return Ok(Response::empty().with_status(299));
        }
        self.ctx
            .storage()
            .set_alarm(std::time::UNIX_EPOCH + Duration::from_millis(1_800_000_000_000))?;
        let headers: Vec<&str> = request.headers().keys().map(|k| k.as_str()).collect();
        Ok(Response::json(&json!({
            "url": request.uri().to_string(),
            "method": request.method().as_str(),
            "authorization": request.headers().get("authorization").and_then(|v| v.to_str().ok()),
            "headers": headers,
            "body": String::from_utf8_lossy(request.body()),
        }))
        .with_status(201))
    }

    async fn alarm(&self, info: AlarmInfo) -> Result<(), BoxError> {
        ALARMS.fetch_add(1, Ordering::SeqCst);
        if info.retry_count == 9 {
            return Err("alarm failed".into());
        }
        Ok(())
    }

    async fn web_socket_message(&self, ws: WebSocket, message: Message) -> Result<(), BoxError> {
        let att: Value = ws.deserialize_attachment()?.unwrap_or_default();
        let Message::Text(text) = message else {
            return Ok(());
        };
        ws.send(format!(
            "{text} from {} {}",
            att["user"].as_str().unwrap_or_default(),
            ws.tags().join(",")
        ))
        .await?;
        Ok(())
    }

    async fn web_socket_close(
        &self,
        ws: WebSocket,
        code: u16,
        reason: String,
        _clean: bool,
    ) -> Result<(), BoxError> {
        ws.close(code, &reason).await?;
        Ok(())
    }
}

struct Slow;

impl DurableObject for Slow {
    fn new(ctx: State, _env: Env) -> Self {
        let fails = *SLOW_FAILS.lock().unwrap();
        drop(ctx.block_concurrency_while(async move {
            if fails {
                return Err::<(), BoxError>("setup failed".into());
            }
            Ok(())
        }));
        Self
    }

    async fn rpc(&self, _method: &str, _args: Vec<Value>) -> Result<Value, BoxError> {
        Ok(json!("pong"))
    }
}

struct Host {
    dir: PathBuf,
    invocations: Invocations,
    log: Arc<Mutex<Vec<String>>>,
}

static SEQ: AtomicU32 = AtomicU32::new(0);

async fn host() -> Host {
    let dir = std::env::temp_dir().join(format!(
        "opngw-objects-{}-{}",
        std::process::id(),
        SEQ.fetch_add(1, Ordering::SeqCst)
    ));
    let _ = std::fs::remove_dir_all(&dir);
    let log = Arc::new(Mutex::new(Vec::<String>::new()));
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let url = format!("http://{}", listener.local_addr().unwrap());
    let env = Env::builder()
        .url(&url)
        .vars([("OPNGW_BINDINGS", BINDINGS)])
        .build()
        .unwrap();
    let invocations = Invocations::new()
        .token("token")
        .object::<Counter>("Counter")
        .object::<Slow>("Slow")
        .objects_env(env)
        .objects_dir(&dir);
    let inv = invocations.clone();
    let seen = log.clone();
    let app = axum::Router::new().fallback(move |method: Method, uri: Uri, headers: HeaderMap, body: Bytes| {
        let inv = inv.clone();
        let seen = seen.clone();
        async move {
            let text = String::from_utf8_lossy(&body).to_string();
            let header = |n: &str| headers.get(n).and_then(|v| v.to_str().ok()).unwrap_or_default().to_string();
            seen.lock().unwrap().push(format!(
                "{method} {uri} {} {} {text}",
                header("content-type"),
                header("x-opngw-object-chain")
            ));
            let path = uri.path().to_string();
            if path.contains("/rpc/") {
                let parts: Vec<&str> = path.split('/').collect();
                let mut h = HeaderMap::new();
                h.insert("authorization", "Bearer token".parse().unwrap());
                h.insert("x-opngw-object-namespace", UK.parse().unwrap());
                if let Some(n) = headers.get("x-opngw-object-name") {
                    h.insert("x-opngw-object-name", n.clone());
                }
                let answer = inv
                    .handle(&Method::POST, &format!("/.opngw/v1/objects/Counter/{}/rpc/{}", parts[4], parts[6]), &h, &body)
                    .await
                    .unwrap();
                return answer.into_http().map(axum::body::Body::from).into_response();
            }
            if path.ends_with("/websockets") {
                return ([("content-type", "application/json")], json!({"websockets": [{"id": "ws2", "tags": ["room"], "attachment": {"$opngw": "bytes", "v": "AQ=="}}]}).to_string()).into_response();
            }
            if path.ends_with("/auto-response-timestamp") {
                return ([("content-type", "application/json")], r#"{"time": 1800000000000}"#).into_response();
            }
            StatusCode::NO_CONTENT.into_response()
        }
    });
    tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });
    Host {
        dir,
        invocations,
        log,
    }
}

impl Host {
    async fn call(
        &self,
        method: Method,
        path: &str,
        body: &str,
        headers: &[(&str, &str)],
    ) -> InvocationResponse {
        let mut h = HeaderMap::new();
        h.insert("authorization", "Bearer token".parse().unwrap());
        for (k, v) in headers {
            h.insert(
                http::HeaderName::from_bytes(k.as_bytes()).unwrap(),
                v.parse().unwrap(),
            );
        }
        self.invocations
            .handle(&method, path, &h, body.as_bytes())
            .await
            .unwrap()
    }

    fn log(&self) -> Vec<String> {
        self.log.lock().unwrap().clone()
    }
}

fn header<'a>(r: &'a InvocationResponse, name: &str) -> &'a str {
    r.headers
        .get(name)
        .and_then(|v| v.to_str().ok())
        .unwrap_or_default()
}

fn json_of(r: &InvocationResponse) -> Value {
    serde_json::from_slice(&r.body).unwrap()
}

const NS: (&str, &str) = ("x-opngw-object-namespace", UK);

#[tokio::test]
async fn registry_and_errors() {
    let h = host().await;
    let r = h.call(Method::GET, "/.opngw/v1/objects", "", &[]).await;
    assert_eq!(
        json_of(&r),
        json!({"sdk": {"language": "rust", "version": opngw::VERSION}, "classes": ["Counter", "Slow"]})
    );
    let r = h
        .call(
            Method::POST,
            &format!("/.opngw/v1/objects/Nope/{LOBBY}/rpc/x"),
            r#"{"args":[]}"#,
            &[],
        )
        .await;
    assert_eq!(
        (r.status, json_of(&r)["error"]["code"].clone()),
        (404, json!("class_not_found"))
    );
    let r = h
        .call(
            Method::POST,
            "/.opngw/v1/objects/Counter/ABC/rpc/x",
            r#"{"args":[]}"#,
            &[],
        )
        .await;
    assert_eq!(
        (r.status, json_of(&r)["error"]["code"].clone()),
        (400, json!("invalid"))
    );
    let mut wrong = HeaderMap::new();
    wrong.insert("authorization", "Bearer x".parse().unwrap());
    assert!(
        h.invocations
            .handle(&Method::GET, "/.opngw/v1/objects", &wrong, b"")
            .await
            .is_none()
    );
}

#[tokio::test]
async fn rpc_and_storage_file() {
    let h = host().await;
    let path = format!("/.opngw/v1/objects/Counter/{LOBBY}/rpc/");
    for want in [r#"{"result":2}"#, r#"{"result":4}"#] {
        let r = h
            .call(
                Method::POST,
                &format!("{path}increment"),
                r#"{"args":[2]}"#,
                &[NS, ("x-opngw-object-name", "lobby")],
            )
            .await;
        assert_eq!(
            (r.status, String::from_utf8_lossy(&r.body).to_string()),
            (200, want.to_string())
        );
        assert_eq!(header(&r, "x-opngw-alarm"), "none");
    }
    let r = h
        .call(Method::POST, &format!("{path}echo"), r#"{"args":[{"$opngw":"bytes","v":"AQ=="},{"$opngw":"bigint","v":"18446744073709551616"},null]}"#, &[NS])
        .await;
    assert_eq!(
        json_of(&r),
        json!({"result": [[1], "18446744073709551616", null]})
    );
    let r = h
        .call(
            Method::POST,
            &format!("{path}name"),
            r#"{"args":[]}"#,
            &[NS, ("x-opngw-object-name", "lobby")],
        )
        .await;
    assert_eq!(json_of(&r), json!({"result": "lobby"}));
    for (method, name, message) in [
        ("fail", "RangeError", "nope".to_string()),
        (
            "missing",
            "TypeError",
            "The RPC receiver does not implement the method \"missing\".".to_string(),
        ),
    ] {
        let r = h
            .call(
                Method::POST,
                &format!("{path}{method}"),
                r#"{"args":[]}"#,
                &[NS],
            )
            .await;
        assert_eq!(
            (r.status, json_of(&r)),
            (
                200,
                json!({"exception": {"name": name, "message": message}})
            )
        );
    }
    let db = rusqlite_open(&h.dir.join(UK).join(format!("{LOBBY}.sqlite")));
    assert_eq!(db.0, b"4".to_vec());
    assert_eq!(db.1, "wal");
}

fn rusqlite_open(path: &std::path::Path) -> (Vec<u8>, String) {
    let db = rusqlite::Connection::open(path).unwrap();
    let value: Vec<u8> = db
        .query_row("SELECT value FROM _cf_KV WHERE key = 'count'", [], |r| {
            r.get(0)
        })
        .unwrap();
    let mode: String = db
        .query_row("PRAGMA journal_mode", [], |r| r.get(0))
        .unwrap();
    (value, mode)
}

#[tokio::test]
async fn chain_on_calls_from_events() {
    let h = host().await;
    let chain = format!("{UK}/{LOBBY}");
    let r = h
        .call(
            Method::POST,
            &format!("/.opngw/v1/objects/Counter/{LOBBY}/rpc/call"),
            r#"{"args":["other"]}"#,
            &[NS, ("x-opngw-object-chain", &chain)],
        )
        .await;
    assert_eq!(json_of(&r), json!({"result": 1}));
    let log = h.log();
    assert_eq!(log.len(), 1);
    assert!(log[0].starts_with("POST /v1/objects/counters/"), "{log:?}");
    assert!(
        log[0].contains(&format!(" application/json {chain} ")),
        "{log:?}"
    );
}

#[tokio::test]
async fn fetch_event() {
    let h = host().await;
    let r = h
        .call(
            Method::PUT,
            &format!("/.opngw/v1/objects/Counter/{LOBBY}/fetch"),
            "hello",
            &[
                NS,
                ("x-opngw-object-url", "https://counters/x?y=1"),
                ("x-opngw-object-authorization", "Bearer user"),
                ("x-opngw-object-chain", "a/b"),
                ("x-custom", "1"),
            ],
        )
        .await;
    assert_eq!(r.status, 201);
    let got = json_of(&r);
    assert_eq!(
        (
            got["url"].clone(),
            got["method"].clone(),
            got["authorization"].clone(),
            got["body"].clone()
        ),
        (
            json!("https://counters/x?y=1"),
            json!("PUT"),
            json!("Bearer user"),
            json!("hello")
        )
    );
    let headers: Vec<String> = serde_json::from_value(got["headers"].clone()).unwrap();
    assert!(
        headers.iter().all(|h| !h.starts_with("x-opngw-")),
        "{headers:?}"
    );
    assert!(headers.contains(&"x-custom".to_string()));
    assert_eq!(header(&r, "x-opngw-alarm"), "1800000000000");
    assert_eq!(header(&r, "content-type"), "application/json");
}

#[tokio::test]
async fn storage_api() {
    let h = host().await;
    let host = h.invocations.object_host().unwrap();
    let s = host.open_storage(UK, LOBBY, Some("lobby".into())).unwrap();
    s.put_many(&[
        ("a", json!(1)),
        ("b", json!("two")),
        ("c", opngw::durable_object::bytes_value(&[3])),
        ("pre:1", json!(true)),
        ("pre:2", Value::Null),
    ])
    .unwrap();
    assert_eq!(s.get::<String>("b").unwrap().as_deref(), Some("two"));
    assert_eq!(s.get::<Value>("zz").unwrap(), None);
    assert_eq!(s.get::<Vec<u8>>("c").unwrap(), Some(vec![3]));
    let many = s.get_many(&["a", "c", "zz"]).unwrap();
    assert_eq!(
        many.into_iter().collect::<Vec<_>>(),
        vec![("a".to_string(), json!(1)), ("c".to_string(), json!([3]))]
    );
    let keys = |o: ListOptions| {
        s.list(&o)
            .unwrap()
            .into_iter()
            .map(|(k, _)| k)
            .collect::<Vec<_>>()
            .join(",")
    };
    assert_eq!(keys(ListOptions::default()), "a,b,c,pre:1,pre:2");
    assert_eq!(
        keys(ListOptions {
            prefix: Some("pre:".into()),
            ..Default::default()
        }),
        "pre:1,pre:2"
    );
    assert_eq!(
        keys(ListOptions {
            start: Some("b".into()),
            end: Some("pre:1".into()),
            ..Default::default()
        }),
        "b,c"
    );
    assert_eq!(
        keys(ListOptions {
            start_after: Some("b".into()),
            limit: Some(2),
            ..Default::default()
        }),
        "c,pre:1"
    );
    assert_eq!(
        keys(ListOptions {
            reverse: true,
            limit: Some(3),
            ..Default::default()
        }),
        "pre:2,pre:1,c"
    );
    assert!(s.delete("a").unwrap());
    assert!(!s.delete("a").unwrap());
    assert_eq!(s.delete_many(&["b", "c", "zz"]).unwrap(), 2);
    assert_eq!(
        s.put(&"k".repeat(2049), &1).unwrap_err().kind(),
        ErrorKind::TooLarge
    );

    let q = s.sql();
    q.exec(
        "CREATE TABLE t (id INTEGER PRIMARY KEY, name TEXT, data BLOB, score REAL)",
        &[],
    )
    .unwrap();
    let ins = q
        .exec(
            "INSERT INTO t (name, data, score) VALUES (?, ?, ?), (?, ?, ?)",
            &[
                "x".into(),
                Cell::Blob(vec![1]),
                1.5.into(),
                "y".into(),
                Cell::Null,
                2.into(),
            ],
        )
        .unwrap();
    assert_eq!(ins.rows_written(), 2);
    let mut c = q
        .exec(
            "SELECT id, name, data, score FROM t ORDER BY id -- comment; with a semicolon",
            &[],
        )
        .unwrap();
    assert_eq!(c.column_names(), ["id", "name", "data", "score"]);
    assert_eq!((c.rows_read(), c.rows_written()), (2, 0));
    let first = c.next().unwrap();
    assert_eq!(
        first.values(),
        [
            Cell::Integer(1),
            Cell::Text("x".into()),
            Cell::Blob(vec![1]),
            Cell::Real(1.5)
        ]
    );
    assert_eq!(
        c.raw(),
        vec![vec![
            Cell::Integer(2),
            Cell::Text("y".into()),
            Cell::Null,
            Cell::Real(2.0)
        ]]
    );
    assert_eq!(
        q.exec("SELECT count(*) AS n FROM t", &[])
            .unwrap()
            .one()
            .unwrap()
            .get::<i64>("n")
            .unwrap(),
        2
    );
    assert!(q.exec("SELECT * FROM t", &[]).unwrap().one().is_err());
    assert_eq!(
        q.exec("SELECT name FROM t ORDER BY id", &[])
            .unwrap()
            .map(|r| r.get::<String>("name").unwrap())
            .collect::<Vec<_>>(),
        ["x", "y"]
    );
    for bad in [
        "SELECT * FROM _cf_KV",
        "select * from \"_CF_kv\"",
        "SELECT 1; SELECT 2",
        "DELETE FROM [_cf_KV]",
    ] {
        assert!(q.exec(bad, &[]).is_err(), "{bad}");
    }
    assert_eq!(
        q.exec("SELECT '_cf_KV; x' AS a;", &[])
            .unwrap()
            .one()
            .unwrap()
            .get::<String>("a")
            .unwrap(),
        "_cf_KV; x"
    );
    assert!(q.database_size().unwrap() > 0);
    let failed: Result<(), Error> = s.transaction(|tx| {
        tx.sql().exec("INSERT INTO t (name) VALUES ('z')", &[])?;
        tx.put("tx", &1)?;
        Err(Error::object("Error", "roll back"))
    });
    assert!(failed.is_err());
    assert_eq!(
        q.exec("SELECT count(*) AS n FROM t", &[])
            .unwrap()
            .one()
            .unwrap()
            .get::<i64>("n")
            .unwrap(),
        2
    );
    assert_eq!(s.get::<i64>("tx").unwrap(), None);
    s.transaction(|tx| tx.put("tx", &2)).unwrap();
    assert_eq!(s.get::<i64>("tx").unwrap(), Some(2));

    assert_eq!(s.get_alarm().unwrap(), None);
    s.set_alarm(std::time::UNIX_EPOCH + Duration::from_millis(1_800_000_000_000))
        .unwrap();
    assert_eq!(
        s.get_alarm().unwrap(),
        Some(std::time::UNIX_EPOCH + Duration::from_millis(1_800_000_000_000))
    );
    let r = h
        .call(Method::GET, "/.opngw/v1/objects/alarms", "", &[])
        .await;
    assert_eq!(
        json_of(&r),
        json!({"alarms": [{"namespace": UK, "id": LOBBY, "name": "lobby", "time": 1_800_000_000_000i64}]})
    );
    s.delete_all().unwrap();
    assert!(s.list(&ListOptions::default()).unwrap().is_empty());
    assert!(q.exec("SELECT * FROM t", &[]).is_err());
    assert!(s.get_alarm().unwrap().is_some());
    s.delete_alarm().unwrap();
    s.sync().unwrap();
}

#[tokio::test]
async fn alarms() {
    let h = host().await;
    let r = h
        .call(
            Method::POST,
            &format!("/.opngw/v1/objects/Counter/{LOBBY}/rpc/set_alarm_at"),
            r#"{"args":[1800000000000]}"#,
            &[NS, ("x-opngw-object-name", "lobby")],
        )
        .await;
    assert_eq!(header(&r, "x-opngw-alarm"), "1800000000000");
    let before = ALARMS.load(Ordering::SeqCst);
    let r = h
        .call(
            Method::POST,
            &format!("/.opngw/v1/objects/Counter/{LOBBY}/alarm"),
            r#"{"retry_count": 9, "is_retry": true}"#,
            &[NS],
        )
        .await;
    assert_eq!(r.status, 500);
    assert!(String::from_utf8_lossy(&r.body).contains("alarm failed"));
    assert_eq!(header(&r, "x-opngw-alarm"), "1800000000000");
    let r = h
        .call(
            Method::POST,
            &format!("/.opngw/v1/objects/Counter/{LOBBY}/alarm"),
            r#"{"retry_count": 0, "is_retry": false}"#,
            &[NS],
        )
        .await;
    assert_eq!((r.status, header(&r, "x-opngw-alarm")), (204, "none"));
    assert_eq!(ALARMS.load(Ordering::SeqCst), before + 2);
    let r = h
        .call(Method::GET, "/.opngw/v1/objects/alarms", "", &[])
        .await;
    assert_eq!(json_of(&r), json!({"alarms": []}));
}

#[tokio::test]
async fn websockets() {
    let h = host().await;
    let base = format!("/.opngw/v1/objects/Counter/{LOBBY}");
    let r = h
        .call(
            Method::GET,
            &format!("{base}/fetch"),
            "",
            &[
                NS,
                ("upgrade", "websocket"),
                ("sec-websocket-key", "k"),
                ("x-opngw-websocket-id", "0123456789abcdef0123456789abcdef"),
                ("x-opngw-object-url", "http://counters/ws"),
            ],
        )
        .await;
    assert_eq!(r.status, 200);
    let accept: Value = serde_json::from_str(header(&r, "x-opngw-websocket-accept")).unwrap();
    assert_eq!(
        accept,
        json!({"tags": ["room", "a"], "attachment": {"user": "ann"}})
    );
    assert!(h.log().is_empty());
    let r = h
        .call(Method::POST, &format!("{base}/websocket/message"), r#"{"websocket": {"id": "ws1", "tags": ["room"], "attachment": {"user": "bob"}}, "message": "hi"}"#, &[NS])
        .await;
    assert_eq!(r.status, 204);
    let r = h
        .call(Method::POST, &format!("{base}/websocket/close"), r#"{"websocket": {"id": "ws1", "tags": [], "attachment": null}, "code": 1000, "reason": "bye", "was_clean": true}"#, &[NS])
        .await;
    assert_eq!(r.status, 204);
    assert_eq!(
        h.log(),
        [
            format!(
                "POST /v1/objects/counters/{LOBBY}/websockets/ws1/send text/plain; charset=utf-8  hi from bob room"
            ),
            format!(
                r#"POST /v1/objects/counters/{LOBBY}/websockets/ws1/close application/json  {{"code":1000,"reason":"bye"}}"#
            ),
        ]
    );
    let r = h
        .call(
            Method::POST,
            &format!("{base}/rpc/sockets"),
            r#"{"args":[]}"#,
            &[NS],
        )
        .await;
    assert_eq!(
        json_of(&r),
        json!({"result": ["ws2", [1], 1_800_000_000_000i64]})
    );
    assert_eq!(
        h.log()[2..],
        [
            format!("GET /v1/objects/counters/{LOBBY}/websockets?tag=room   "),
            format!(
                "PUT /v1/objects/counters/{LOBBY}/websockets/ws2/attachment application/json  7"
            ),
            format!(
                "POST /v1/objects/counters/{LOBBY}/websockets/ws2/send application/octet-stream  \t"
            ),
            format!(
                r#"PUT /v1/objects/counters/{LOBBY}/auto-response application/json  {{"request":"ping","response":"pong"}}"#
            ),
            format!("DELETE /v1/objects/counters/{LOBBY}/auto-response   "),
            format!("GET /v1/objects/counters/{LOBBY}/websockets/ws2/auto-response-timestamp   "),
        ]
    );
}

#[tokio::test]
async fn block_concurrency_while_failure_resets() {
    let h = host().await;
    let path = format!("/.opngw/v1/objects/Slow/{LOBBY}/rpc/ping");
    let ns = ("x-opngw-object-namespace", "app1-production-S");
    *SLOW_FAILS.lock().unwrap() = true;
    let r = h.call(Method::POST, &path, r#"{"args":[]}"#, &[ns]).await;
    *SLOW_FAILS.lock().unwrap() = false;
    assert_eq!(r.status, 500);
    assert!(String::from_utf8_lossy(&r.body).contains("setup failed"));
    let r = h.call(Method::POST, &path, r#"{"args":[]}"#, &[ns]).await;
    assert_eq!(json_of(&r), json!({"result": "pong"}));
    assert!(
        h.dir
            .join("app1-production-S")
            .join(format!("{LOBBY}.sqlite"))
            .exists()
    );
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn block_concurrency_while_holds_events() {
    let h = Arc::new(host().await);
    let base = format!("/.opngw/v1/objects/Counter/{LOBBY}/rpc/");
    let blocker = {
        let h = h.clone();
        let base = base.clone();
        tokio::spawn(async move {
            h.call(
                Method::POST,
                &format!("{base}block"),
                r#"{"args":[]}"#,
                &[NS],
            )
            .await
        })
    };
    tokio::time::timeout(
        Duration::from_secs(10),
        HELD.get_or_init(tokio::sync::Notify::new).notified(),
    )
    .await
    .expect("block holds the object");
    let event = {
        let h = h.clone();
        let base = base.clone();
        tokio::spawn(async move {
            h.call(
                Method::POST,
                &format!("{base}increment"),
                r#"{"args":[1]}"#,
                &[NS],
            )
            .await
        })
    };
    tokio::time::sleep(Duration::from_millis(100)).await;
    assert!(
        !event.is_finished(),
        "an event ran while blockConcurrencyWhile held the object"
    );
    RELEASE.get_or_init(tokio::sync::Notify::new).notify_one();
    assert_eq!(blocker.await.unwrap().status, 200);
    assert_eq!(event.await.unwrap().status, 200);
}
