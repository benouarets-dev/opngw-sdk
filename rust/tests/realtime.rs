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
