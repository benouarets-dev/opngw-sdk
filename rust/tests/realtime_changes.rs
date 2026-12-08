//! Runs the shared vectors of testdata/realtime-changes (see its README) against RealtimeClient
//! with a fake socket, a fake scheduler and a fixed clock.

use std::collections::{HashMap, VecDeque};
use std::path::PathBuf;
use std::sync::{Arc, Mutex, MutexGuard};
use std::time::{Duration, Instant};

use opngw::realtime_changes::RealtimeTimers;
use opngw::{
    PostgresChangesFilter, RealtimeChangesError, RealtimeChannel, RealtimeChannelOptions,
    RealtimeClient, RealtimeClientOptions, RealtimeClose, RealtimeSocket, RealtimeVsn,
};
use serde_json::{Map, Value as Json, json};
use tokio::sync::{mpsc, oneshot};

type Inbox = mpsc::UnboundedSender<Result<String, RealtimeClose>>;

struct Connect {
    url: String,
    ready: Option<oneshot::Sender<bool>>,
    inbox: Inbox,
    opened: bool,
}

type TimerFn = Box<dyn FnOnce() + Send>;

#[derive(Default)]
struct Harness {
    sent: VecDeque<String>,
    closes: VecDeque<u16>,
    connects: VecDeque<Connect>,
    outputs: VecDeque<Json>,
    timers: HashMap<String, (u64, u64, TimerFn)>,
    next_timer: u64,
    tokens: VecDeque<Option<String>>,
}

#[derive(Clone, Default)]
struct Shared(Arc<Mutex<Harness>>);

impl Shared {
    fn lock(&self) -> MutexGuard<'_, Harness> {
        self.0.lock().unwrap_or_else(|e| e.into_inner())
    }

    fn output(&self, output: Json) {
        self.lock().outputs.push_back(output);
    }
}

struct FakeSocket {
    h: Shared,
    inbox: tokio::sync::Mutex<mpsc::UnboundedReceiver<Result<String, RealtimeClose>>>,
}

impl RealtimeSocket for FakeSocket {
    fn send(&self, text: String) {
        self.h.lock().sent.push_back(text);
    }

    fn close(&self, code: u16, _reason: &str) {
        self.h.lock().closes.push_back(code);
    }

    fn recv(
        &self,
    ) -> std::pin::Pin<Box<dyn Future<Output = Result<String, RealtimeClose>> + Send + '_>> {
        Box::pin(async move {
            match self.inbox.lock().await.recv().await {
                Some(message) => message,
                None => Err(RealtimeClose {
                    code: 1006,
                    reason: String::new(),
                }),
            }
        })
    }
}

struct FakeTimers {
    h: Shared,
    now_ms: i64,
}

impl RealtimeTimers for FakeTimers {
    fn set(&self, kind: &str, delay_ms: u64, f: TimerFn) -> TimerFn {
        let mut h = self.h.lock();
        h.next_timer += 1;
        let id = h.next_timer;
        h.timers.insert(kind.to_owned(), (delay_ms, id, f));
        let shared = self.h.clone();
        let kind = kind.to_owned();
        Box::new(move || {
            let mut h = shared.lock();
            if h.timers.get(&kind).is_some_and(|t| t.1 == id) {
                h.timers.remove(&kind);
            }
        })
    }

    fn now(&self) -> i64 {
        self.now_ms
    }
}

fn str_of<'a>(step: &'a Json, key: &str) -> &'a str {
    step[key].as_str().unwrap_or_default()
}

fn decode(text: &str, vsn: &str, at: &str) -> Json {
    let value: Json =
        serde_json::from_str(text).unwrap_or_else(|_| panic!("{at}: not JSON: {text}"));
    if vsn == "1.0.0" {
        assert!(
            value.as_object().is_some_and(|o| o.len() == 5),
            "{at}: vsn 1.0.0 frames are objects of five: {text}"
        );
        return value;
    }
    let a = value
        .as_array()
        .filter(|a| a.len() == 5)
        .unwrap_or_else(|| panic!("{at}: vsn 2.0.0 frames are arrays of five: {text}"));
    json!({"join_ref": a[0], "ref": a[1], "topic": a[2], "event": a[3], "payload": a[4]})
}

fn encode(frame: &Json, vsn: &str) -> String {
    if vsn == "1.0.0" {
        return frame.to_string();
    }
    json!([
        frame["join_ref"],
        frame["ref"],
        frame["topic"],
        frame["event"],
        frame["payload"]
    ])
    .to_string()
}

/// Every field `expected` names is equal; `change` compares exactly.
fn matches(actual: &Json, expected: &Json, path: &str) -> Result<(), String> {
    let Some(e) = expected.as_object() else {
        return if actual == expected {
            Ok(())
        } else {
            Err(format!("{path}: got {actual}, want {expected}"))
        };
    };
    let Some(a) = actual.as_object() else {
        return Err(format!("{path}: got {actual}, want an object"));
    };
    for (k, v) in e {
        let got = a.get(k).unwrap_or(&Json::Null);
        if k == "change" {
            if got != v {
                return Err(format!("{path}.{k}: got {got}, want {v}"));
            }
            continue;
        }
        matches(got, v, &format!("{path}.{k}"))?;
    }
    Ok(())
}

async fn until(h: &Shared, what: &str, ready: impl Fn(&Harness) -> bool) {
    let deadline = Instant::now() + Duration::from_secs(3);
    loop {
        if ready(&h.lock()) {
            return;
        }
        assert!(Instant::now() < deadline, "timed out waiting for {what}");
        tokio::time::sleep(Duration::from_millis(1)).await;
    }
}

async fn settle() {
    for _ in 0..3 {
        tokio::time::sleep(Duration::from_millis(5)).await;
    }
}

async fn idle(h: &Shared, at: &str) {
    settle().await;
    let h = h.lock();
    assert!(
        h.sent.is_empty() && h.outputs.is_empty() && h.connects.is_empty() && h.closes.is_empty(),
        "{at}: not idle: sent {:?}, outputs {:?}, connects {}, closes {:?}",
        h.sent,
        h.outputs,
        h.connects.len(),
        h.closes
    );
}

async fn run_vector(v: &Json) {
    let name = str_of(v, "name").to_owned();
    let c = &v["client"];
    let vsn = str_of(c, "vsn").to_owned();
    let h = Shared::default();
    let dial_h = h.clone();
    let err_h = h.clone();
    let mut options = RealtimeClientOptions::new()
        .vsn(if vsn == "1.0.0" {
            RealtimeVsn::V1
        } else {
            RealtimeVsn::V2
        })
        .timers(Arc::new(FakeTimers {
            h: h.clone(),
            now_ms: c["now_ms"].as_i64().unwrap_or(0),
        }))
        .dial(move |url| {
            let h = dial_h.clone();
            async move {
                let (ready, opened) = oneshot::channel();
                let (inbox, rx) = mpsc::unbounded_channel();
                h.lock().connects.push_back(Connect {
                    url,
                    ready: Some(ready),
                    inbox,
                    opened: false,
                });
                if opened.await.unwrap_or(false) {
                    Ok(Box::new(FakeSocket {
                        h,
                        inbox: tokio::sync::Mutex::new(rx),
                    }) as Box<dyn RealtimeSocket>)
                } else {
                    Err(RealtimeChangesError::new(
                        "connection_lost",
                        "connection refused",
                        false,
                    ))
                }
            }
        })
        .on_error(move |e| {
            err_h.output(json!({
                "type": "error", "kind": e.kind(), "code": e.close_code(), "fatal": e.fatal(),
            }));
        });
    if let Some(token) = c["access_token"].as_str() {
        options = options.access_token(token);
    }
    if let Some(tokens) = c["token_source"].as_array() {
        h.lock().tokens = tokens
            .iter()
            .map(|t| t.as_str().map(str::to_owned))
            .collect();
        let token_h = h.clone();
        options = options.get_access_token(move || {
            token_h.output(json!({ "type": "token_request" }));
            let token = token_h.lock().tokens.pop_front().flatten();
            async move { Ok::<_, std::io::Error>(token) }
        });
    }
    let client = RealtimeClient::new(str_of(c, "url"), str_of(c, "api_key"), options);
    let mut channels: HashMap<String, RealtimeChannel> = HashMap::new();
    for ch in v["channels"].as_array().unwrap() {
        let channel_name = str_of(ch, "name").to_owned();
        let channel = client.channel(
            &channel_name,
            RealtimeChannelOptions {
                database: ch["database"].as_str().map(str::to_owned),
                after: ch["after"].as_str().map(str::to_owned),
            },
        );
        for (i, b) in ch["bindings"].as_array().unwrap().iter().enumerate() {
            let field = |k: &str| b[k].as_str().map(str::to_owned);
            let (out, n) = (h.clone(), channel_name.clone());
            channel.on_postgres_changes(
                PostgresChangesFilter {
                    event: field("event"),
                    schema: field("schema"),
                    table: field("table"),
                    filter: field("filter"),
                },
                move |change| {
                    out.output(json!({
                        "type": "change", "channel": n, "binding": i,
                        "change": serde_json::to_value(&change).unwrap(),
                    }));
                },
            );
        }
        let (out, n) = (h.clone(), channel_name.clone());
        channel.on_system(move |notice| {
            out.output(json!({
                "type": "system", "channel": n, "payload": Json::Object(notice.payload),
            }));
        });
        channels.insert(channel_name, channel);
    }

    let mut socket: Option<Connect> = None;
    for (n, step) in v["steps"].as_array().unwrap().iter().enumerate() {
        let op = str_of(step, "op");
        let at = format!("{name} step {n} ({op})");
        match op {
            "subscribe" => {
                let channel_name = str_of(step, "channel").to_owned();
                let out = h.clone();
                channels[&channel_name].subscribe(move |status, error| {
                    let mut o = Map::new();
                    o.insert("type".into(), json!("status"));
                    o.insert("channel".into(), json!(channel_name));
                    o.insert("status".into(), json!(status.as_str()));
                    if let Some(e) = error {
                        o.insert(
                            "error".into(),
                            json!({ "kind": e.kind(), "message": e.message() }),
                        );
                    }
                    out.output(Json::Object(o));
                });
            }
            "unsubscribe" => channels[str_of(step, "channel")].unsubscribe(),
            "set_auth" => client.set_auth(step["token"].as_str()),
            "disconnect" => client.disconnect(),
            "expect_connect" => {
                until(&h, &format!("{at}: a connect"), |h| !h.connects.is_empty()).await;
                let connect = h.lock().connects.pop_front().unwrap();
                assert_eq!(connect.url, str_of(step, "url"), "{at}");
                socket = Some(connect);
            }
            "open" => {
                let s = socket.as_mut().expect("a connect before open");
                s.opened = true;
                let _ = s.ready.take().unwrap().send(true);
            }
            "close" => {
                let s = socket.as_mut().expect("a connect before close");
                if s.opened {
                    let _ = s.inbox.send(Err(RealtimeClose {
                        code: step["code"].as_u64().unwrap() as u16,
                        reason: str_of(step, "reason").to_owned(),
                    }));
                } else {
                    let _ = s.ready.take().unwrap().send(false);
                }
            }
            "expect_closed" => {
                until(&h, &format!("{at}: a close"), |h| !h.closes.is_empty()).await;
                let code = h.lock().closes.pop_front().unwrap();
                assert_eq!(Some(u64::from(code)), step["code"].as_u64(), "{at}");
            }
            "expect_send" => {
                until(&h, &format!("{at}: a frame"), |h| !h.sent.is_empty()).await;
                let text = h.lock().sent.pop_front().unwrap();
                let got = decode(&text, &vsn, &at);
                assert_eq!(got, step["frame"], "{at}: sent {text}");
            }
            "receive" => {
                let text = match step["text"].as_str() {
                    Some(text) => text.to_owned(),
                    None => encode(&step["frame"], &vsn),
                };
                let s = socket.as_ref().expect("a socket before receive");
                s.inbox.send(Ok(text)).unwrap();
            }
            "expect" => {
                until(&h, &format!("{at}: an output"), |h| !h.outputs.is_empty()).await;
                let got = h.lock().outputs.pop_front().unwrap();
                if let Err(e) = matches(&got, &step["output"], &at) {
                    panic!("{e}");
                }
            }
            "expect_cursor" => {
                settle().await;
                let got = channels[str_of(step, "channel")].cursor();
                assert_eq!(got.as_deref(), step["cursor"].as_str(), "{at}");
            }
            "expect_timer" => {
                let kind = str_of(step, "timer").to_owned();
                until(&h, &format!("{at}: timer {kind}"), |h| {
                    h.timers.contains_key(&kind)
                })
                .await;
                let delay = h.lock().timers[&kind].0;
                assert_eq!(Some(delay), step["delay_ms"].as_u64(), "{at}");
            }
            "expect_no_timer" => {
                settle().await;
                let pending = h.lock().timers.contains_key(str_of(step, "timer"));
                assert!(!pending, "{at}: timer pending");
            }
            "fire" => {
                let kind = str_of(step, "timer").to_owned();
                until(&h, &format!("{at}: timer {kind}"), |h| {
                    h.timers.contains_key(&kind)
                })
                .await;
                let (_, _, f) = h.lock().timers.remove(&kind).unwrap();
                f();
            }
            "expect_idle" => idle(&h, &at).await,
            other => panic!("{at}: unknown op {other}"),
        }
    }
    idle(&h, &format!("{name}: end")).await;
    client.disconnect();
}

fn testdata() -> PathBuf {
    PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("../testdata/realtime-changes")
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn realtime_changes_vectors() {
    let mut files: Vec<PathBuf> = std::fs::read_dir(testdata())
        .unwrap()
        .map(|e| e.unwrap().path())
        .filter(|p| {
            p.extension().is_some_and(|e| e == "json")
                && p.file_name().is_some_and(|n| n != "changes-token.json")
        })
        .collect();
    files.sort();
    assert!(files.len() >= 10, "only {} vectors", files.len());
    for file in files {
        let v: Json = serde_json::from_slice(&std::fs::read(&file).unwrap()).unwrap();
        run_vector(&v).await;
    }
}

#[tokio::test]
async fn default_socket_refuses_what_it_cannot_dial() {
    let errors = Arc::new(Mutex::new(Vec::new()));
    let seen = Arc::clone(&errors);
    let client = RealtimeClient::new(
        "ftp://example.com/realtime/v1",
        "rtpk_1",
        RealtimeClientOptions::new().on_error(move |e| seen.lock().unwrap().push(e.clone())),
    );
    client
        .channel("c", RealtimeChannelOptions::default())
        .subscribe(|_, _| {});
    let deadline = Instant::now() + Duration::from_secs(3);
    while errors.lock().unwrap().is_empty() {
        assert!(Instant::now() < deadline, "no error");
        tokio::time::sleep(Duration::from_millis(1)).await;
    }
    let e = errors.lock().unwrap()[0].clone();
    assert_eq!((e.kind(), e.fatal()), ("unsupported", true));
    client.disconnect();
}
