//! Analytics Engine (kind analytics_engine, opngw ADR-0140): Cloudflare's limits before any
//! request, batched fire-and-forget writes and flush.

use std::sync::{Arc, Mutex};

use axum::http::{StatusCode, Uri};
use opngw::{Blob, DataPoint, Env, ErrorKind};
use serde_json::{Value as Json, json};

async fn proxy(status: StatusCode) -> (String, Arc<Mutex<Vec<(String, Json)>>>) {
    let seen = Arc::new(Mutex::new(Vec::new()));
    let log = Arc::clone(&seen);
    let app = axum::Router::new().fallback(move |uri: Uri, body: axum::body::Bytes| {
        let log = Arc::clone(&log);
        async move {
            let body = serde_json::from_slice(&body).unwrap_or(Json::Null);
            log.lock().unwrap().push((uri.path().to_owned(), body));
            status
        }
    });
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
            r#"{"events": {"kind": "analytics_engine", "dataset": "ds"}, "cache": {"kind": "sqlite"}}"#,
        )])
        .build()
        .unwrap()
}

#[tokio::test]
async fn limits_and_messages() {
    let (url, seen) = proxy(StatusCode::NO_CONTENT).await;
    let env = env(&url);
    assert_eq!(
        env.analytics_engine("cache").unwrap_err().kind(),
        ErrorKind::WrongKind
    );
    assert_eq!(
        env.analytics_engine("nope").unwrap_err().kind(),
        ErrorKind::BindingNotFound
    );
    let ds = env.analytics_engine("events").unwrap();
    let message = |p: DataPoint| {
        let e = ds.write_data_point(p).unwrap_err();
        assert_eq!(e.kind(), ErrorKind::Invalid);
        e.message().to_owned()
    };
    let blobs = |n: usize, s: &str| DataPoint {
        blobs: Some(vec![Blob::from(s); n]),
        ..DataPoint::default()
    };
    assert_eq!(
        message(blobs(21, "x")),
        "writeDataPoint(): Maximum of 20 blobs supported."
    );
    assert_eq!(
        message(DataPoint {
            doubles: Some(vec![1.0; 21]),
            ..DataPoint::default()
        }),
        "writeDataPoint(): Maximum of 20 doubles supported."
    );
    assert_eq!(
        message(DataPoint::new().index("a").index("b")),
        "writeDataPoint(): Maximum of 1 indexes supported."
    );
    assert_eq!(
        message(DataPoint::new().index(vec![0u8; 97])),
        "writeDataPoint(): Size of indexes[0] exceeds 96 bytes)."
    );
    assert_eq!(
        message(blobs(2, &"ü".repeat(4001))),
        "writeDataPoint(): Cumulative size of blobs exceeds 16000 bytes)."
    );
    assert_eq!(
        message(DataPoint::new().double(f64::NAN)),
        "writeDataPoint(): doubles are finite numbers"
    );
    ds.write_data_point(DataPoint::new().index("x".repeat(96)))
        .unwrap();
    ds.flush().await;
    assert_eq!(seen.lock().unwrap().len(), 1);
}

#[tokio::test]
async fn batches_and_flushes() {
    let (url, seen) = proxy(StatusCode::NO_CONTENT).await;
    let ds = env(&url).analytics_engine("events").unwrap();
    ds.write_data_point(
        DataPoint::new()
            .blob("GET")
            .blob(Blob::Null)
            .blob(b"hi".to_vec())
            .double(1.5)
            .index("u1"),
    )
    .unwrap();
    ds.write_data_point(DataPoint::new().double(2.0)).unwrap();
    ds.flush().await;
    {
        let seen = seen.lock().unwrap();
        assert_eq!(seen.len(), 1);
        assert_eq!(seen[0].0, "/v1/analytics_engine/events/write");
        assert_eq!(
            seen[0].1,
            json!({"data_points": [
                {"blobs": ["GET", null, {"base64": "aGk="}], "doubles": [1.5], "indexes": ["u1"]},
                {"doubles": [2.0]},
            ]})
        );
    }
    seen.lock().unwrap().clear();
    for i in 0..300 {
        ds.write_data_point(DataPoint::new().double(f64::from(i)))
            .unwrap();
    }
    ds.flush().await;
    let sizes: Vec<usize> = seen
        .lock()
        .unwrap()
        .iter()
        .map(|(_, b)| b["data_points"].as_array().unwrap().len())
        .collect();
    assert_eq!(sizes, [250, 50]);
    // Nothing pending: flush returns at once.
    ds.flush().await;
}

#[tokio::test]
async fn failures_are_logged_not_returned() {
    let (url, seen) = proxy(StatusCode::INTERNAL_SERVER_ERROR).await;
    let ds = env(&url).analytics_engine("events").unwrap();
    ds.write_data_point(DataPoint::new().blob("a")).unwrap();
    ds.flush().await;
    assert_eq!(seen.lock().unwrap().len(), 1);
}
