//! The dev runtime's Analytics Engine datasets (feature `dev`, opngw ADR-0140): the write call's
//! checks and the rows in `state.sqlite`, table `data_points`.
#![cfg(feature = "dev")]

use std::collections::BTreeMap;
use std::path::PathBuf;
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use opngw::DataPoint;
use opngw::dev::{Binding, Clock, Options, Runtime};
use serde_json::{Value as Json, json};
use tokio::io::{AsyncReadExt, AsyncWriteExt};

fn temp_dir(name: &str) -> PathBuf {
    let nanos = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap()
        .as_nanos();
    std::env::temp_dir().join(format!("opngw-dev-{name}-{}-{nanos}", std::process::id()))
}

/// One raw call of the RPC: status and body.
async fn post(url: &str, path: &str, body: &str) -> (u16, Json) {
    let host = url.trim_start_matches("http://");
    let mut stream = tokio::net::TcpStream::connect(host).await.unwrap();
    let request = format!(
        "POST {path} HTTP/1.1\r\nhost: {host}\r\ncontent-type: application/json\r\ncontent-length: {}\r\nconnection: close\r\n\r\n{body}",
        body.len()
    );
    stream.write_all(request.as_bytes()).await.unwrap();
    let mut answer = Vec::new();
    stream.read_to_end(&mut answer).await.unwrap();
    let text = String::from_utf8_lossy(&answer);
    let (head, rest) = text.split_once("\r\n\r\n").unwrap_or((&text, ""));
    let status = head
        .split(' ')
        .nth(1)
        .and_then(|s| s.parse().ok())
        .unwrap_or(0);
    (status, serde_json::from_str(rest).unwrap_or(Json::Null))
}

/// dataset, timestamp, index1, blob1–3, double1–2.
type Row = (String, i64, String, String, String, String, f64, f64);

#[tokio::test]
async fn writes_rows_into_the_state_database() {
    let dir = temp_dir("analytics");
    let runtime = Runtime::start(Options {
        bindings: BTreeMap::from([
            ("events".to_string(), Binding::new("analytics_engine")),
            (
                "other".to_string(),
                Binding {
                    dataset: Some("named".into()),
                    ..Binding::new("analytics_engine")
                },
            ),
        ]),
        dir: Some(dir.clone()),
        clock: Some(Clock::new(UNIX_EPOCH + Duration::from_secs(1_796_378_400))),
        ..Default::default()
    })
    .unwrap();
    let env = runtime.env().unwrap();
    let ds = env.analytics_engine("events").unwrap();
    ds.write_data_point(
        DataPoint::new()
            .index("u1")
            .blob("GET")
            .blob(b"hi".to_vec())
            .double(2.5),
    )
    .unwrap();
    ds.flush().await;
    let url = runtime.url().to_owned();
    let (status, _) = post(
        &url,
        "/v1/analytics_engine/other/write",
        r#"{"data_points": [{"blobs": [null]}]}"#,
    )
    .await;
    assert_eq!(status, 204);
    let (status, body) = post(
        &url,
        "/v1/analytics_engine/events/write",
        &json!({"data_points": [{"doubles": [1]}, {"blobs": vec!["x"; 21]}]}).to_string(),
    )
    .await;
    assert_eq!(status, 400);
    assert_eq!(
        body["error"]["message"],
        "writeDataPoint(): Maximum of 20 blobs supported."
    );
    let (status, body) = post(
        &url,
        "/v1/analytics_engine/events/write",
        r#"{"data_points": []}"#,
    )
    .await;
    assert_eq!(status, 400);
    assert_eq!(body["error"]["message"], "1 to 250 data points per request");
    let (status, _) = post(&url, "/v1/analytics_engine/events/query", "{}").await;
    assert_eq!(status, 404);

    let db = rusqlite::Connection::open(dir.join("state.sqlite")).unwrap();
    let rows: Vec<Row> = db
        .prepare(
            "SELECT dataset, timestamp, index1, blob1, blob2, blob3, double1, double2 \
             FROM data_points ORDER BY dataset",
        )
        .unwrap()
        .query_map([], |r| {
            Ok((
                r.get(0)?,
                r.get(1)?,
                r.get(2)?,
                r.get(3)?,
                r.get(4)?,
                r.get(5)?,
                r.get(6)?,
                r.get(7)?,
            ))
        })
        .unwrap()
        .collect::<Result<_, _>>()
        .unwrap();
    assert_eq!(
        rows,
        [
            (
                "events".into(),
                1_796_378_400_000,
                "u1".into(),
                "GET".into(),
                "hi".into(),
                String::new(),
                2.5,
                0.0
            ),
            (
                "named".into(),
                1_796_378_400_000,
                String::new(),
                String::new(),
                String::new(),
                String::new(),
                0.0,
                0.0
            ),
        ]
    );
    runtime.close().unwrap();
    let _ = std::fs::remove_dir_all(&dir);
}
