//! The dev runtime (feature `dev`), like Go's dev/dev_test.go.
#![cfg(feature = "dev")]

use std::collections::{BTreeMap, HashMap};
use std::path::PathBuf;
use std::sync::atomic::{AtomicU32, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use bytes::Bytes;
use opngw::bucket::{
    GetOptions, HttpMetadata, ListOptions, ListVersionsOptions, PutOptions, Range,
};
use opngw::dev::{
    Binding, Clock, Consumer, Cron, Options, RunOptions, Runtime, WorkflowEngine,
    WorkflowEngineOptions, WorkflowStatus,
};
use opngw::kv::{GetOptions as KvGet, ListOptions as KvList, PutOptions as KvPut};
use opngw::queue::{MessageBatch, PullOptions, QueueMessage};
use opngw::workflow_binding::CreateOptions;
use opngw::workflows::{Backoff, RetryConfig, Step, StepConfig, Workflow, WorkflowEvent};
use opngw::{
    BindingConfig, BoxError, Env, ErrorKind, Invocations, RequestBody, ScheduledController,
};
use serde_json::{Value as Json, json};

/// A minute of December 2026 (UTC); the 4th is a Friday.
fn at(day: u64, hour: u64, minute: u64) -> SystemTime {
    // 2026-12-01T00:00:00Z is 1_796_083_200.
    UNIX_EPOCH + Duration::from_secs(1_796_083_200 + (day - 1) * 86_400 + hour * 3600 + minute * 60)
}

fn temp_dir(name: &str) -> PathBuf {
    let nanos = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap()
        .as_nanos();
    std::env::temp_dir().join(format!("opngw-dev-{name}-{}-{nanos}", std::process::id()))
}

fn start(mut options: Options) -> (Runtime, Env) {
    if options.clock.is_none() {
        options.clock = Some(Clock::new(at(4, 10, 0)));
    }
    let runtime = Runtime::start(options).unwrap();
    let env = runtime.env().unwrap();
    (runtime, env)
}

fn bindings<const N: usize>(list: [(&str, Binding); N]) -> BTreeMap<String, Binding> {
    list.into_iter().map(|(n, b)| (n.to_string(), b)).collect()
}

#[tokio::test]
async fn sqlite_has_d1_semantics() {
    let dir = temp_dir("sqlite");
    let (runtime, env) = start(Options {
        dir: Some(dir.clone()),
        bindings: bindings([("db", Binding::new("sqlite"))]),
        ..Default::default()
    });
    let db = env.sqlite("db").unwrap();
    db.exec("CREATE TABLE t (id INTEGER PRIMARY KEY, name TEXT, data BLOB); INSERT INTO t (id, name) VALUES (9007199254740993, 'big')")
        .await
        .unwrap();
    let run = db
        .prepare("INSERT INTO t (name, data) VALUES (?, ?)")
        .bind(opngw::params!["x", vec![1u8, 2]])
        .run()
        .await
        .unwrap();
    assert_eq!(
        (run.meta.last_row_id, run.meta.changes),
        (9_007_199_254_740_994, 1)
    );
    let row = db
        .prepare("SELECT id, name, data FROM t WHERE name = ?")
        .bind(("x",))
        .first()
        .await
        .unwrap()
        .unwrap();
    assert_eq!(row.get::<i64>("id").unwrap(), 9_007_199_254_740_994);
    assert_eq!(row.get::<String>("name").unwrap(), "x");
    assert_eq!(
        row.value("data").and_then(|v| v.as_bytes()),
        Some(&[1u8, 2][..])
    );
    // A batch is one transaction.
    let err = db
        .batch([
            db.prepare("INSERT INTO t (name) VALUES ('a')"),
            db.prepare("INSERT INTO nope VALUES (1)"),
        ])
        .await
        .unwrap_err();
    assert_eq!(err.kind(), ErrorKind::Sqlite);
    let count: i64 = db
        .prepare("SELECT count(*) AS n FROM t")
        .first_value("n")
        .await
        .unwrap()
        .unwrap();
    assert_eq!(count, 2);
    runtime.close().unwrap();
    assert!(dir.join("db.sqlite").exists() && dir.join("state.sqlite").exists());
    let _ = std::fs::remove_dir_all(dir);
}

/// Posts one statement with this `x-opngw-session` and returns the raw HTTP answer.
async fn post_with_session(url: &str, session: &str) -> String {
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    let address = url.trim_start_matches("http://").trim_end_matches('/');
    let mut socket = tokio::net::TcpStream::connect(address).await.unwrap();
    let body = r#"{"sql":"SELECT 1","params":[]}"#;
    let request = format!(
        "POST /v1/sqlite/db/query HTTP/1.1\r\nhost: {address}\r\ncontent-type: application/json\r\nx-opngw-session: {session}\r\ncontent-length: {}\r\nconnection: close\r\n\r\n{body}",
        body.len()
    );
    socket.write_all(request.as_bytes()).await.unwrap();
    let mut answer = String::new();
    socket.read_to_string(&mut answer).await.unwrap();
    answer
}

#[tokio::test]
async fn sqlite_sessions_and_bookmarks() {
    let (runtime, env) = start(Options {
        bindings: bindings([("db", Binding::new("sqlite"))]),
        ..Default::default()
    });
    let db = env.sqlite("db").unwrap();
    let session = db.with_session(opngw::sqlite::SessionConstraint::FirstPrimary);
    session.prepare("CREATE TABLE t (x)").run().await.unwrap();
    assert_eq!(
        session.bookmark().as_deref(),
        Some("0000000000000000-0000000000000001")
    );
    let insert = session
        .prepare("INSERT INTO t VALUES (1)")
        .run()
        .await
        .unwrap();
    assert_eq!(insert.meta.served_by_primary, Some(true));
    let bookmark = session.bookmark().unwrap();
    assert_eq!(bookmark, "0000000000000000-0000000000000002");
    let later = db.with_session(bookmark.clone());
    let n: Option<i64> = later
        .prepare("SELECT count(*) AS n FROM t")
        .first_value("n")
        .await
        .unwrap();
    assert_eq!(n, Some(1));
    assert!(later.bookmark().unwrap() >= bookmark);
    for value in ["first-replica", "00000000000000AA-0000000000000001", "1-2"] {
        let answer = post_with_session(runtime.url(), value).await;
        assert!(answer.starts_with("HTTP/1.1 400"), "{value}: {answer}");
        assert!(answer.contains(r#""invalid""#), "{value}: {answer}");
    }
}

#[tokio::test]
async fn bucket_versions_conditions_ranges() {
    let (_runtime, env) = start(Options {
        bindings: bindings([
            ("files", Binding::new("bucket")),
            (
                "archive",
                Binding {
                    versioning: true,
                    ..Binding::new("bucket")
                },
            ),
        ]),
        ..Default::default()
    });
    let files = env.bucket("files").unwrap();
    let put = files
        .put(
            "a/b.txt",
            "hello world",
            PutOptions {
                http_metadata: HttpMetadata {
                    content_type: Some("text/plain".into()),
                    ..Default::default()
                },
                custom_metadata: BTreeMap::from([("owner".into(), "ada".into())]),
                ..Default::default()
            },
        )
        .await
        .unwrap();
    assert_eq!(put.version_id, None);
    let got = files
        .get(
            "a/b.txt",
            GetOptions {
                range: Some(Range::from(6).length(5)),
                ..Default::default()
            },
        )
        .await
        .unwrap();
    assert_eq!(got.size, 11);
    assert_eq!(got.custom_metadata["owner"], "ada");
    assert_eq!(
        got.http_metadata.content_type.as_deref(),
        Some("text/plain")
    );
    assert_eq!(&got.body.bytes().await.unwrap()[..], b"world");
    let not_modified = files
        .get(
            "a/b.txt",
            GetOptions {
                if_none_match: Some(put.etag.clone()),
                ..Default::default()
            },
        )
        .await
        .unwrap_err();
    assert_eq!(not_modified.kind(), ErrorKind::NotModified);
    let conditional = files
        .put(
            "a/b.txt",
            "x",
            PutOptions {
                if_match: Some("nope".into()),
                ..Default::default()
            },
        )
        .await
        .unwrap_err();
    assert_eq!(conditional.kind(), ErrorKind::PreconditionFailed);
    let range = files
        .get(
            "a/b.txt",
            GetOptions {
                range: Some(Range::from(50)),
                ..Default::default()
            },
        )
        .await
        .unwrap_err();
    assert_eq!(range.kind(), ErrorKind::RangeNotSatisfiable);
    let list = files
        .list(&ListOptions {
            delimiter: Some("/".into()),
            ..Default::default()
        })
        .await
        .unwrap();
    assert_eq!(list.delimited_prefixes, ["a/"]);

    let archive = env.bucket("archive").unwrap();
    let v1 = archive
        .put("doc", "one", PutOptions::default())
        .await
        .unwrap();
    let v2 = archive
        .put("doc", "two", PutOptions::default())
        .await
        .unwrap();
    let (id1, id2) = (v1.version_id.unwrap(), v2.version_id.unwrap());
    assert_ne!(id1, id2);
    let old = archive
        .get(
            "doc",
            GetOptions {
                version_id: Some(id1.clone()),
                ..Default::default()
            },
        )
        .await
        .unwrap();
    assert_eq!(old.version_id.as_deref(), Some(id1.as_str()));
    assert_eq!(&old.body.bytes().await.unwrap()[..], b"one");
    assert_eq!(
        archive.head("doc").await.unwrap().version_id,
        Some(id2.clone())
    );
    archive
        .put("other", "x", PutOptions::default())
        .await
        .unwrap();
    archive.delete(["doc"]).await.unwrap();
    assert_eq!(
        archive.head("doc").await.unwrap_err().kind(),
        ErrorKind::ObjectNotFound
    );
    let page = archive
        .list_versions(&ListVersionsOptions {
            limit: Some(1),
            ..Default::default()
        })
        .await
        .unwrap();
    assert!(
        page.truncated && page.cursor.as_deref() == Some("doc"),
        "{page:?}"
    );
    assert_eq!(page.versions.len(), 3);
    assert!(page.versions[0].delete_marker && page.versions[0].latest);
    let marker = page.versions[0].version_id.clone();
    assert_eq!(
        archive
            .head_version("doc", &marker)
            .await
            .unwrap_err()
            .kind(),
        ErrorKind::ObjectNotFound
    );
    let next = archive
        .list_versions(&ListVersionsOptions {
            cursor: page.cursor.clone(),
            ..Default::default()
        })
        .await
        .unwrap();
    assert!(!next.truncated && next.versions.len() == 1 && next.versions[0].key == "other");
    // Removing the marker brings the newest version back.
    archive.delete_version("doc", &marker).await.unwrap();
    assert_eq!(archive.head("doc").await.unwrap().version_id, Some(id2));
}

#[tokio::test]
async fn kv_expires_on_the_runtime_clock() {
    let (runtime, env) = start(Options {
        bindings: bindings([("cache", Binding::new("kv"))]),
        ..Default::default()
    });
    let kv = env.kv("cache").unwrap();
    kv.put(
        "k",
        "v",
        KvPut {
            expiration_ttl: Some(Duration::from_secs(60)),
            metadata: Some(json!({"n": 1})),
            ..Default::default()
        },
    )
    .await
    .unwrap();
    let short = kv
        .put(
            "short",
            "v",
            KvPut {
                expiration_ttl: Some(Duration::from_secs(1)),
                ..Default::default()
            },
        )
        .await
        .unwrap_err();
    assert_eq!(short.kind(), ErrorKind::Invalid);
    let v = kv.get("k", KvGet::default()).await.unwrap();
    assert_eq!(
        (&v.value[..], v.metadata),
        (&b"v"[..], Some(json!({"n": 1})))
    );
    runtime.clock().advance(Duration::from_secs(61));
    assert_eq!(
        kv.get("k", KvGet::default()).await.unwrap_err().kind(),
        ErrorKind::KeyNotFound
    );
    assert!(kv.list(&KvList::default()).await.unwrap().keys.is_empty());
}

#[tokio::test]
async fn queue_consumer_retries_and_dead_letter() {
    let seen: Arc<Mutex<HashMap<String, u32>>> = Arc::default();
    let counted = seen.clone();
    let invocations = Invocations::new().queue(move |batch: MessageBatch| {
        let counted = counted.clone();
        async move {
            for m in &batch.messages {
                let text = m.text().unwrap_or_default().to_string();
                *counted.lock().unwrap().entry(text.clone()).or_default() += 1;
                if text == "bad" {
                    m.retry();
                }
            }
            Ok::<_, BoxError>(())
        }
    });
    let (runtime, env) = start(Options {
        invocations: Some(invocations),
        bindings: bindings([
            (
                "jobs",
                Binding {
                    consumer: Some(Consumer {
                        batch_size: 5,
                        retries: Some(1),
                        retry_delay: Duration::from_secs(30),
                        dead_letter: Some("jobs-dlq".into()),
                    }),
                    ..Binding::new("queue")
                },
            ),
            ("jobs-dlq", Binding::new("queue")),
        ]),
        ..Default::default()
    });
    let jobs = env.queue("jobs").unwrap();
    for text in ["good", "bad"] {
        jobs.send(QueueMessage::text(text)).await.unwrap();
    }
    runtime.drain(0).await.unwrap();
    {
        let seen = seen.lock().unwrap();
        assert_eq!((seen["good"], seen["bad"]), (1, 2), "{seen:?}");
    }
    let dead = env
        .queue("jobs-dlq")
        .unwrap()
        .pull(PullOptions::default())
        .await
        .unwrap();
    assert_eq!(dead.len(), 1);
    assert_eq!(dead[0].text(), Some("bad"));
}

#[tokio::test]
async fn workflows_cron_and_service_bindings() {
    let fires: Arc<Mutex<Vec<String>>> = Arc::default();
    let fired = fires.clone();
    let checkout = Workflow::new(|event: WorkflowEvent, step: Step| async move {
        let order: Json = event.params()?;
        let id = order["id"].as_str().unwrap_or_default().to_string();
        let charged: String = step
            .run("charge", move || async move {
                Ok::<_, BoxError>(format!("charged {id}"))
            })
            .await?;
        step.sleep("cool down", Duration::from_secs(3600)).await?;
        let approval = step
            .wait_for_event::<bool>("approval", "approved", Some(Duration::from_secs(86_400)))
            .await?;
        Ok::<_, BoxError>(json!({ "charged": charged, "approved": approval.payload }))
    });
    let invocations = Invocations::new()
        .scheduled(move |c: ScheduledController| {
            let fired = fired.clone();
            async move {
                let secs = c
                    .scheduled_time
                    .duration_since(UNIX_EPOCH)
                    .unwrap()
                    .as_secs();
                let hm = format!("{:02}:{:02}", secs / 3600 % 24, secs / 60 % 60);
                fired.lock().unwrap().push(format!("{}@{hm}", c.cron));
                Ok::<_, BoxError>(())
            }
        })
        .workflow_named("checkout", checkout);
    let echo = Binding::service_handler(|request: http::Request<Bytes>| async move {
        let caller = request
            .headers()
            .get("x-opngw-caller")
            .and_then(|v| v.to_str().ok())
            .unwrap_or_default()
            .to_string();
        http::Response::new(Bytes::from(format!(
            "{} {} {caller}",
            request.method(),
            request.uri()
        )))
    });
    let (runtime, env) = start(Options {
        invocations: Some(invocations),
        crons: vec!["*/15 * * * *".into()],
        bindings: bindings([("checkout", Binding::new("workflow")), ("payments", echo)]),
        ..Default::default()
    });
    let wf = env.workflow("checkout").unwrap();
    let instance = wf
        .create(CreateOptions::id("o-1").params(json!({"id": "o-1"})))
        .await
        .unwrap();
    runtime.drain(0).await.unwrap();
    assert_eq!(instance.status().await.unwrap().status, "waiting");
    instance
        .send_event("approved", Some(json!(true)))
        .await
        .unwrap();
    runtime.drain(0).await.unwrap();
    let status = instance.status().await.unwrap();
    assert_eq!(status.status, "complete");
    assert_eq!(
        status.output,
        Some(json!({"approved": true, "charged": "charged o-1"}))
    );
    // The clock moved an hour (the sleep): the first tick noted 10:00, the next fires the
    // quarters of the last five minutes only, as opngw catches up.
    runtime.tick().await.unwrap();
    runtime.scheduled("0 3 * * *").await.unwrap();
    assert_eq!(
        fires.lock().unwrap().last().map(String::as_str),
        Some("0 3 * * *@11:00")
    );
    let request = http::Request::builder()
        .method("POST")
        .uri("http://payments/pay?x=1")
        .body(RequestBody::empty())
        .unwrap();
    let response = env
        .service("payments")
        .unwrap()
        .fetch(request)
        .await
        .unwrap();
    let text = response.into_body().bytes().await.unwrap();
    assert_eq!(&text[..], b"POST /pay?x=1 dev/local");
    assert_eq!(
        runtime
            .workflow("checkout")
            .unwrap()
            .instance("o-1")
            .unwrap()
            .status(),
        WorkflowStatus::Complete
    );
}

#[tokio::test]
async fn workflow_engine_retries() {
    let attempts = Arc::new(AtomicU32::new(0));
    let counter = attempts.clone();
    let flaky = Workflow::new(move |_: WorkflowEvent, step: Step| {
        let counter = counter.clone();
        async move {
            let config = StepConfig {
                retries: Some(RetryConfig {
                    limit: 2,
                    delay: Some(Duration::from_secs(60)),
                    backoff: Some(Backoff::Constant),
                }),
                timeout: None,
            };
            let n: u32 = step
                .run_with("flaky", config, move || async move {
                    let n = counter.fetch_add(1, Ordering::SeqCst) + 1;
                    if n < 3 {
                        return Err::<u32, BoxError>("not yet".into());
                    }
                    Ok(n)
                })
                .await?;
            Ok::<_, BoxError>(n)
        }
    });
    let engine = WorkflowEngine::new(flaky, WorkflowEngineOptions::default());
    let started = engine.clock().now();
    let instance = engine.create(None, Json::Null).unwrap();
    instance.run(RunOptions::default()).await.unwrap();
    assert_eq!(
        (instance.status(), instance.output()),
        (WorkflowStatus::Complete, Some(json!(3))),
        "{:?}",
        instance.error()
    );
    assert_eq!(
        engine.clock().now().duration_since(started).unwrap(),
        Duration::from_secs(120)
    );
    assert_eq!(attempts.load(Ordering::SeqCst), 3);
}

#[test]
fn cron() {
    let c = Cron::parse("0 9 * * 1-5").unwrap();
    assert_eq!(c.next(at(4, 10, 0)), Some(at(7, 9, 0)));
    let both = Cron::parse("0 0 13 * 5").unwrap();
    assert!(both.matches(at(4, 0, 0)));
    assert!(both.matches(at(13, 0, 0)));
    assert!(!both.matches(at(5, 0, 0)));
    let sunday = Cron::parse("0 0 * * 7").unwrap();
    assert!(sunday.matches(at(6, 0, 0)));
    for bad in ["* * * *", "60 * * * *", "*/0 * * * *", "MON * * * *"] {
        assert_eq!(
            Cron::parse(bad).unwrap_err().kind(),
            ErrorKind::Invalid,
            "{bad}"
        );
    }
    let quarter = Cron::parse("*/15 * * * *").unwrap();
    assert_eq!(quarter.next(at(4, 10, 7)), Some(at(4, 10, 15)));
    assert_eq!(c.to_string(), "0 9 * * 1-5");
}

#[tokio::test]
async fn local_targets_and_other_processes() {
    // file and memory entries work with the feature `dev`.
    let dir = temp_dir("local");
    let file = dir.join("app.sqlite");
    let env = Env::builder()
        .vars(std::iter::empty::<(String, String)>())
        .binding(
            "db",
            BindingConfig {
                file: Some(file.to_string_lossy().into_owned()),
                ..BindingConfig::new("sqlite")
            },
        )
        .binding(
            "files",
            BindingConfig {
                memory: true,
                ..BindingConfig::new("bucket")
            },
        )
        .binding(
            "cache",
            BindingConfig {
                memory: true,
                ..BindingConfig::new("kv")
            },
        )
        .build()
        .unwrap();
    env.sqlite("db")
        .unwrap()
        .prepare("CREATE TABLE x (a)")
        .run()
        .await
        .unwrap();
    assert!(file.exists());
    env.bucket("files")
        .unwrap()
        .put("k", "v", PutOptions::default())
        .await
        .unwrap();
    // The binding keeps its runtime: the object is there for the next accessor.
    let got = env
        .bucket("files")
        .unwrap()
        .get("k", GetOptions::default())
        .await
        .unwrap();
    assert_eq!(&got.body.bytes().await.unwrap()[..], b"v");
    assert_eq!(
        env.postgres("files").unwrap_err().kind(),
        ErrorKind::WrongKind
    );
    let _ = std::fs::remove_dir_all(dir);

    // Another process (a container) sees the same bindings through environ().
    let (runtime, mine) = start(Options {
        bindings: bindings([("cache", Binding::new("kv"))]),
        ..Default::default()
    });
    let vars: HashMap<String, String> = runtime.environ().into_iter().collect();
    assert_eq!(vars["OPNGW_BINDINGS"], r#"{"cache":{"kind":"kv"}}"#);
    assert!(!vars["OPNGW_INVOCATION_TOKEN"].is_empty());
    let other = Env::builder().vars(vars).build().unwrap();
    other
        .kv("cache")
        .unwrap()
        .put("shared", "yes", KvPut::default())
        .await
        .unwrap();
    let v = mine
        .kv("cache")
        .unwrap()
        .get("shared", KvGet::default())
        .await
        .unwrap();
    assert_eq!(&v.value[..], b"yes");
    other.discover().await.unwrap();
    runtime.close().unwrap();
}

#[tokio::test]
async fn email_keeps_messages_and_applies_the_policy() {
    use opngw::email_binding::{Attachment, EmailAddress, EmailMessageBuilder, RawEmail};
    let dir = temp_dir("email");
    let mail_binding = Binding {
        allowed_sender_addresses: vec!["noreply@example.com".into(), "shop.example".into()],
        allowed_destination_addresses: vec!["ada@example.org".into(), "ops@example.org".into()],
        ..Binding::new("email")
    };
    let (runtime, env) = start(Options {
        dir: Some(dir.clone()),
        bindings: bindings([
            ("mail", mail_binding),
            (
                "fixed",
                Binding {
                    destination_address: Some("ops@example.org".into()),
                    ..Binding::new("email")
                },
            ),
        ]),
        ..Default::default()
    });
    assert!(
        runtime
            .bindings_json()
            .contains(r#""mail":{"kind":"email"}"#)
    );
    let mail = env.email("mail").unwrap();
    let message =
        EmailMessageBuilder::new(EmailAddress::named("sales@Shop.example", "Shop"), "Receipt")
            .to("ada@example.org")
            .bcc("ops@example.org")
            .text("Thanks")
            .header("X-Order", "7")
            .attachment(Attachment::new("hello", "a.txt", "text/plain"))
            .idempotency_key("order-7");
    let sent = mail.send(message.clone()).await.unwrap();
    let (local, domain) = sent.message_id[1..sent.message_id.len() - 1]
        .split_once('@')
        .unwrap();
    assert_eq!((local.len(), domain), (32, "Shop.example"));
    let status = mail.status(&sent.message_id).await.unwrap();
    assert_eq!(status.recipients, ["ada@example.org", "ops@example.org"]);
    assert_eq!(
        status
            .events
            .iter()
            .map(|e| e.kind.as_str())
            .collect::<Vec<_>>(),
        ["queued", "sent"]
    );
    let eml =
        std::fs::read_to_string(dir.join("email/mail").join(format!("{}.eml", status.id))).unwrap();
    assert_eq!(status.size, eml.len() as u64);
    assert!(eml.contains("From: \"Shop\" <sales@Shop.example>\r\n"));
    assert!(eml.contains("Subject: Receipt\r\n"));
    assert!(eml.contains(&format!("Message-ID: {}\r\n", sent.message_id)));
    assert!(eml.contains("X-Order: 7\r\n"));
    assert!(!eml.contains("ops@example.org"));
    assert!(eml.contains("filename=\"a.txt\""));
    assert!(eml.contains("aGVsbG8=\r\n"));
    // The same key and message: the first answer again.
    assert_eq!(mail.send(message.clone()).await.unwrap(), sent);
    let e = mail
        .send(
            EmailMessageBuilder::new("noreply@example.com", "Other")
                .to("ada@example.org")
                .text("x")
                .idempotency_key("order-7"),
        )
        .await
        .unwrap_err();
    assert_eq!(
        (e.kind(), e.code(), e.status()),
        (ErrorKind::Email, "E_VALIDATION_ERROR", 409)
    );
    assert_eq!(
        mail.status("nope").await.unwrap_err().kind(),
        ErrorKind::MessageNotFound
    );

    let raw = "From: noreply@example.com\r\nTo: ops@example.org\r\nSubject: Raw\r\n\r\nHi\r\n";
    let sent = mail
        .send_raw("noreply@example.com", ["ops@example.org"], raw)
        .await
        .unwrap();
    let id = mail.status(&sent.message_id).await.unwrap().id;
    let kept = std::fs::read_to_string(dir.join("email/mail").join(format!("{id}.eml"))).unwrap();
    assert_eq!(kept, format!("Message-ID: {}\r\n{raw}", sent.message_id));
    let own = "Message-ID: <own@example.com>\r\nFrom: noreply@example.com\r\n\r\nHi\r\n";
    let sent = mail
        .send(RawEmail::new(
            "noreply@example.com",
            ["ops@example.org"],
            own,
        ))
        .await
        .unwrap();
    assert_eq!(sent.message_id, "<own@example.com>");

    let e = mail
        .send_raw("someone@example.com", ["ada@example.org"], raw)
        .await
        .unwrap_err();
    assert_eq!(
        (e.kind(), e.code(), e.status()),
        (ErrorKind::Email, "E_SENDER_NOT_VERIFIED", 403)
    );
    let e = mail
        .send(
            EmailMessageBuilder::new("noreply@example.com", "x")
                .to("ada@example.org")
                .text("y")
                .bcc("eve@example.net"),
        )
        .await
        .unwrap_err();
    assert_eq!(
        (e.kind(), e.code()),
        (ErrorKind::Email, "E_RECIPIENT_NOT_ALLOWED")
    );

    let fixed = env.email("fixed").unwrap();
    fixed
        .send_raw("any@where.example", ["OPS@example.org"], raw)
        .await
        .unwrap();
    let e = fixed
        .send_raw("any@where.example", ["ada@example.org"], raw)
        .await
        .unwrap_err();
    assert_eq!(e.code(), "E_RECIPIENT_NOT_ALLOWED");
    runtime.close().unwrap();
    let _ = std::fs::remove_dir_all(&dir);

    let both = Runtime::start(Options {
        bindings: bindings([(
            "mail",
            Binding {
                destination_address: Some("a@example.org".into()),
                allowed_destination_addresses: vec!["b@example.org".into()],
                ..Binding::new("email")
            },
        )]),
        ..Default::default()
    });
    assert_eq!(both.unwrap_err().kind(), ErrorKind::Configuration);
}

#[tokio::test]
async fn email_limits_and_header_rules() {
    use opngw::email_binding::{Attachment, EmailMessageBuilder};
    let (runtime, env) = start(Options {
        bindings: bindings([("mail", Binding::new("email"))]),
        ..Default::default()
    });
    let mail = env.email("mail").unwrap();
    let many: Vec<String> = (0..51).map(|i| format!("r{i}@example.org")).collect();
    let base = || {
        EmailMessageBuilder::new("a@example.com", "s")
            .to("b@example.org")
            .text("t")
    };
    let headers = |list: &[(&str, &str)]| list.iter().fold(base(), |m, (k, v)| m.header(*k, *v));
    let attachment = Attachment::new("hi", "a.txt", "text/plain");
    let mut all = base();
    all.to = many.iter().map(|a| a.as_str().into()).collect();
    let mut spread = base();
    spread.to = many[..20].iter().map(|a| a.as_str().into()).collect();
    spread.cc = many[20..40].iter().map(|a| a.as_str().into()).collect();
    spread.bcc = many[40..].iter().map(|a| a.as_str().into()).collect();
    let mut attached = base();
    attached.attachments = vec![attachment.clone(); 33];
    let mut no_subject = base();
    no_subject.subject = String::new();
    let mut long_subject = base();
    long_subject.subject = "x".repeat(999);
    let mut no_body = base();
    no_body.text = Some(String::new());
    let mut bad_address = base();
    bad_address.to = vec!["not an address".into()];
    let mut big = base();
    big.attachments = vec![Attachment::new(vec![0u8; 26 << 20], "big.bin", "a/b")];
    let large: Vec<(String, String)> = (0..9)
        .map(|i| (format!("X-H{i}"), "v".repeat(2000)))
        .collect();
    let mut too_large = base();
    for (k, v) in &large {
        too_large = too_large.header(k, v);
    }
    let mut too_many = base().header("Precedence", "bulk");
    for h in [
        "List-Id",
        "List-Archive",
        "List-Help",
        "List-Owner",
        "List-Post",
        "List-Subscribe",
        "Keywords",
        "Comments",
        "Organization",
        "Expires",
        "Reply-By",
        "Archived-At",
        "In-Reply-To",
        "References",
        "Thread-Index",
        "Thread-Topic",
        "Auto-Submitted",
        "Content-Language",
        "Require-Recipient-Valid-Since",
        "OTP-Token",
    ] {
        too_many = too_many.header(h, "v");
    }
    let long_value = "v".repeat(2049);
    let long_name = format!("X-{}", "n".repeat(99));
    let cases: Vec<(EmailMessageBuilder, &str)> = vec![
        (all, "E_TOO_MANY_RECIPIENTS"),
        (spread, "E_TOO_MANY_RECIPIENTS"),
        (attached, "E_TOO_MANY_ATTACHMENTS"),
        (no_subject, "E_VALIDATION_ERROR"),
        (long_subject, "E_VALIDATION_ERROR"),
        (no_body, "E_VALIDATION_ERROR"),
        (bad_address, "E_VALIDATION_ERROR"),
        (headers(&[("Received", "x")]), "E_HEADER_NOT_ALLOWED"),
        (headers(&[("Message-ID", "<x@y>")]), "E_HEADER_NOT_ALLOWED"),
        (headers(&[("X-Opngw-Tenant", "x")]), "E_HEADER_NOT_ALLOWED"),
        (
            headers(&[("OTP-Token", "1"), ("otp-token", "2")]),
            "E_HEADER_NOT_ALLOWED",
        ),
        (headers(&[("Subject", "x")]), "E_HEADER_USE_API_FIELD"),
        (headers(&[("reply-to", "x@y.z")]), "E_HEADER_USE_API_FIELD"),
        (
            headers(&[("X-A", "a\r\nBcc: x@y.z")]),
            "E_HEADER_VALUE_INVALID",
        ),
        (headers(&[("X-A", " ")]), "E_HEADER_VALUE_INVALID"),
        (
            headers(&[("Importance", "extreme")]),
            "E_HEADER_VALUE_INVALID",
        ),
        (
            headers(&[("List-Unsubscribe", "<http://x.test/u>")]),
            "E_HEADER_VALUE_INVALID",
        ),
        (
            headers(&[("List-Unsubscribe-Post", "List-Unsubscribe=One-Click")]),
            "E_HEADER_VALUE_INVALID",
        ),
        (
            headers(&[("X-A", long_value.as_str())]),
            "E_HEADER_VALUE_TOO_LONG",
        ),
        (headers(&[("X-Ä", "v")]), "E_HEADER_NAME_INVALID"),
        (headers(&[("X-a.b", "v")]), "E_HEADER_NAME_INVALID"),
        (
            headers(&[(long_name.as_str(), "v")]),
            "E_HEADER_NAME_INVALID",
        ),
        (too_large, "E_HEADERS_TOO_LARGE"),
        (too_many, "E_HEADERS_TOO_MANY"),
        (big, "E_CONTENT_TOO_LARGE"),
    ];
    for (message, code) in cases {
        let e = mail.send(message).await.unwrap_err();
        assert_eq!((e.kind(), e.code()), (ErrorKind::Email, code), "{e}");
    }
    let mut ok = headers(&[
        (
            "List-Unsubscribe",
            "<https://example.com/u>, <mailto:u@example.com>",
        ),
        ("List-Unsubscribe-Post", "List-Unsubscribe=One-Click"),
        ("Precedence", "Bulk"),
        ("X-Ok_1", "v"),
    ]);
    ok.to = many[..50].iter().map(|a| a.as_str().into()).collect();
    ok.attachments = vec![attachment; 32];
    mail.send(ok).await.unwrap();
    for (to, mime, code) in [
        (&many[..1], "no headers here", "E_VALIDATION_ERROR"),
        (&many[..1], "Subject: x\r\n\r\nbody", "E_FIELD_MISSING"),
        (
            &many[..],
            "From: a@example.com\r\n\r\nx",
            "E_TOO_MANY_RECIPIENTS",
        ),
    ] {
        let e = mail
            .send_raw("a@example.com", to.iter().cloned(), mime)
            .await
            .unwrap_err();
        assert_eq!(e.code(), code);
    }
    runtime.close().unwrap();
}
