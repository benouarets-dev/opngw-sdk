//! Realtime (kind realtime, opngw ADR-0156 §4): calls below /v1/realtime/{name}/.

use std::sync::{Arc, Mutex};

use axum::http::{Method, Uri};
use opngw::{Env, ErrorKind};
use serde_json::{Value as Json, json};

async fn proxy() -> (String, Arc<Mutex<Vec<(String, String, Json)>>>) {
    let seen = Arc::new(Mutex::new(Vec::new()));
    let log = Arc::clone(&seen);
    let app =
        axum::Router::new().fallback(move |method: Method, uri: Uri, body: axum::body::Bytes| {
            let log = Arc::clone(&log);
            async move {
                let body = serde_json::from_slice(&body).unwrap_or(Json::Null);
                log.lock()
                    .unwrap()
                    .push((method.to_string(), uri.path().to_owned(), body));
                (
                    [(axum::http::header::CONTENT_TYPE, "application/json")],
                    json!({ "ok": true, "token": "tok" }).to_string(),
                )
            }
        });
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let url = format!("http://{}", listener.local_addr().unwrap());
    tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });
    (url, seen)
}

#[tokio::test]
async fn realtime_calls_below_the_binding() {
    let (url, seen) = proxy().await;
    let env = Env::builder()
        .url(&url)
        .vars([(
            "OPNGW_BINDINGS",
            r#"{"rtc": {"kind": "realtime"}, "cache": {"kind": "sqlite"}}"#,
        )])
        .build()
        .unwrap();
    assert_eq!(
        env.realtime("cache").unwrap_err().kind(),
        ErrorKind::WrongKind
    );
    let rtc = env.realtime("rtc").unwrap();
    assert_eq!(
        rtc.generate_ice_servers(Some(60)).await.unwrap()["ok"],
        true
    );
    rtc.new_session(None).await.unwrap();
    rtc.new_tracks("s1", &json!({ "tracks": [] }))
        .await
        .unwrap();
    rtc.renegotiate("s1", "answer", "v=0").await.unwrap();
    rtc.close_tracks("s1", &json!({})).await.unwrap();
    rtc.new_data_channels("s1", &json!({})).await.unwrap();
    rtc.update_tracks("s1", &json!({})).await.unwrap();
    rtc.get_session("s1").await.unwrap();
    rtc.create_meeting("Standup").await.unwrap();
    rtc.get_meeting("m1").await.unwrap();
    let p = rtc.add_participant("m1", "Ada", "u1", None).await.unwrap();
    assert_eq!(p["token"], "tok");
    rtc.refresh_participant_token("m1", "p1").await.unwrap();
    let seen = seen.lock().unwrap().clone();
    let calls: Vec<String> = seen.iter().map(|(m, p, _)| format!("{m} {p}")).collect();
    assert_eq!(
        calls,
        [
            "POST /v1/realtime/rtc/turn/ice-servers",
            "POST /v1/realtime/rtc/sfu/sessions/new",
            "POST /v1/realtime/rtc/sfu/sessions/s1/tracks/new",
            "PUT /v1/realtime/rtc/sfu/sessions/s1/renegotiate",
            "PUT /v1/realtime/rtc/sfu/sessions/s1/tracks/close",
            "POST /v1/realtime/rtc/sfu/sessions/s1/datachannels/new",
            "PUT /v1/realtime/rtc/sfu/sessions/s1/tracks/update",
            "GET /v1/realtime/rtc/sfu/sessions/s1",
            "POST /v1/realtime/rtc/meetings",
            "GET /v1/realtime/rtc/meetings/m1",
            "POST /v1/realtime/rtc/meetings/m1/participants",
            "POST /v1/realtime/rtc/meetings/m1/participants/p1/token",
        ]
    );
    assert_eq!(seen[0].2, json!({ "ttl": 60 }));
    assert_eq!(seen[10].2["preset_name"], "group_call_participant");
}

/// testdata/realtime-changes/changes-token.json: create_changes_token's bindings RPC call and its
/// answer, against a proxy that answers each case's response.
#[tokio::test]
async fn create_changes_token_vectors() {
    let path = concat!(
        env!("CARGO_MANIFEST_DIR"),
        "/../testdata/realtime-changes/changes-token.json"
    );
    let vector: Json = serde_json::from_slice(&std::fs::read(path).unwrap()).unwrap();
    type Seen = Vec<(String, String, Json)>;
    let seen: Arc<Mutex<Seen>> = Arc::default();
    let answer: Arc<Mutex<Json>> = Arc::default();
    let (log, next) = (Arc::clone(&seen), Arc::clone(&answer));
    let app =
        axum::Router::new().fallback(move |method: Method, uri: Uri, body: axum::body::Bytes| {
            let (log, next) = (Arc::clone(&log), Arc::clone(&next));
            async move {
                let body = serde_json::from_slice(&body).unwrap_or(Json::Null);
                log.lock()
                    .unwrap()
                    .push((method.to_string(), uri.path().to_owned(), body));
                let response = next.lock().unwrap().clone();
                let mut builder = axum::http::Response::builder()
                    .status(response["status"].as_u64().unwrap() as u16)
                    .header(axum::http::header::CONTENT_TYPE, "application/json");
                for (k, v) in response["headers"].as_object().into_iter().flatten() {
                    builder = builder.header(k, v.as_str().unwrap());
                }
                builder
                    .body(axum::body::Body::from(response["body"].to_string()))
                    .unwrap()
            }
        });
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let url = format!("http://{}", listener.local_addr().unwrap());
    tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });
    let binding = vector["binding"].as_str().unwrap();
    let env = Env::builder()
        .url(&url)
        .vars([(
            "OPNGW_BINDINGS",
            format!(r#"{{"{binding}": {{"kind": "realtime"}}}}"#),
        )])
        .build()
        .unwrap();
    let rtc = env.realtime(binding).unwrap();
    for (i, case) in vector["cases"].as_array().unwrap().iter().enumerate() {
        *answer.lock().unwrap() = case["response"].clone();
        let input = &case["input"];
        let ttl = input["ttl"].as_u64().map(|t| t as u32);
        let result = rtc.create_changes_token(&input["claims"], ttl).await;
        let (method, path, body) = seen.lock().unwrap().pop().unwrap();
        let request = &case["request"];
        assert_eq!(method, request["method"], "case {i}");
        assert_eq!(path, request["path"], "case {i}");
        assert_eq!(body, request["body"], "case {i}");
        if let Some(want) = case.get("error") {
            let e = result.unwrap_err();
            assert_eq!(e.code(), want["code"], "case {i}");
            assert_eq!(u64::from(e.status()), want["status"], "case {i}");
        } else {
            let token = result.unwrap();
            let got = json!({
                "token": token.token, "expires_at": token.expires_at, "public_key": token.public_key,
            });
            assert_eq!(got, case["result"], "case {i}");
        }
    }
}
