//! Headless browsers (kind browser, opngw ADR-0130) against a fake bindings proxy: session
//! calls, quick actions and their errors, and the dev runtime's 501.

use std::time::Duration;

use axum::http::{Method, StatusCode, Uri};
use axum::response::IntoResponse;
use opngw::{Env, ErrorKind};
use serde_json::{Value as Json, json};

fn error(status: StatusCode, code: &str) -> axum::response::Response {
    (
        status,
        json!({"error": {"code": code, "message": format!("refused: {code}")}}).to_string(),
    )
        .into_response()
}

fn ok(v: &Json) -> axum::response::Response {
    ([("content-type", "application/json")], v.to_string()).into_response()
}

async fn proxy() -> String {
    let app = axum::Router::new().fallback(|method: Method, uri: Uri| async move {
        let path = uri.path().to_string();
        let query = uri.query().unwrap_or_default().to_string();
        match (method.as_str(), path.as_str()) {
            ("GET", "/v1/browser/web/v1/devtools/browser/s1/live_view") => {
                let live = format!("https://console.example/browser/live/tok?{query}");
                ok(&json!({ "liveViewUrl": live, "devtoolsFrontendUrl": live, "expiresAt": 5 }))
            }
            ("POST", "/v1/browser/web/v1/devtools/browser") => {
                ok(&json!({ "sessionId": format!("s-{query}") }))
            }
            ("GET", "/v1/browser/web/v1/devtools/browser/s1") => ok(
                &json!({"sessionId": "s1", "startTime": 1000, "connectionId": "c1", "connectionStartTime": 1100}),
            ),
            ("GET", "/v1/browser/web/v1/devtools/browser/gone") => {
                error(StatusCode::NOT_FOUND, "session_not_found")
            }
            ("DELETE", "/v1/browser/web/v1/devtools/browser/s1") => {
                ok(&json!({"status": "closing"}))
            }
            (_, "/v1/browser/web/v1/sessions") => {
                ok(&json!({"sessions": [{"sessionId": "s1", "startTime": 1000}]}))
            }
            (_, "/v1/browser/web/v1/history") => ok(&json!({"history": [{
                "sessionId": "s0", "startTime": 1, "endTime": 2, "closeReason": 2,
                "closeReasonText": "BrowserIdle"}]})),
            (_, "/v1/browser/web/v1/limits") => ok(&json!({
                "activeSessions": [{"id": "s1"}], "maxConcurrentSessions": 2,
                "allowedBrowserAcquisitions": 1, "timeUntilNextAllowedBrowserAcquisition": 1500})),
            (_, "/v1/browser/busy/v1/devtools/browser") => {
                error(StatusCode::TOO_MANY_REQUESTS, "too_many_sessions")
            }
            (_, "/v1/browser/web/quick/content") => {
                ok(&json!({"success": true, "result": "<p>hi</p>", "errors": []}))
            }
            (_, "/v1/browser/web/quick/links") => {
                ok(&json!({"success": true, "result": ["https://a.example/"]}))
            }
            (_, "/v1/browser/web/quick/scrape") => ok(&json!({"success": true, "result": [{
                "selector": "h1", "results": [{"text": "Hi", "html": "Hi",
                "attributes": [{"name": "id", "value": "t"}],
                "height": 1, "width": 2, "top": 3, "left": 4}]}]})),
            (_, "/v1/browser/web/quick/screenshot") => (
                [("content-type", "image/png"), ("x-browser-ms-used", "42")],
                b"\x89PNG".to_vec(),
            )
                .into_response(),
            (_, "/v1/browser/web/quick/json") => (
                StatusCode::TOO_MANY_REQUESTS,
                [("content-type", "application/json"), ("retry-after", "3")],
                json!({"success": false, "errors": [{"code": 2001, "message": "Rate limit exceeded"}]})
                    .to_string(),
            )
                .into_response(),
            _ => error(StatusCode::NOT_FOUND, "unknown_call"),
        }
    });
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let url = format!("http://{}", listener.local_addr().unwrap());
    tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });
    url
}

fn env(url: &str) -> Env {
    Env::builder()
        .url(url)
        .vars([(
            "OPNGW_BINDINGS",
            r#"{"web": {"kind": "browser"}, "busy": {"kind": "browser"}, "cache": {"kind": "sqlite"}}"#,
        )])
        .build()
        .unwrap()
}

#[tokio::test]
async fn sessions() {
    let url = proxy().await;
    let env = env(&url);
    assert_eq!(
        env.browser("cache").unwrap_err().kind(),
        ErrorKind::WrongKind
    );
    assert_eq!(
        env.browser("nope").unwrap_err().kind(),
        ErrorKind::BindingNotFound
    );
    let b = env.browser("web").unwrap();
    assert_eq!(
        b.acquire(Some(Duration::from_secs(30))).await.unwrap(),
        "s-keep_alive=30000"
    );
    assert_eq!(
        b.acquire(Some(Duration::from_secs(1)))
            .await
            .unwrap_err()
            .kind(),
        ErrorKind::Invalid
    );
    let s = b.get_session("s1").await.unwrap().unwrap();
    assert_eq!(
        (
            s.session_id.as_str(),
            s.start_time,
            s.connection_id.as_deref()
        ),
        ("s1", 1000, Some("c1"))
    );
    assert!(b.get_session("gone").await.unwrap().is_none());
    assert_eq!(b.close_session("s1").await.unwrap(), "closing");
    assert_eq!(b.sessions().await.unwrap()[0].session_id, "s1");
    let h = b.history().await.unwrap();
    assert_eq!(
        (h[0].end_time, h[0].close_reason_text.as_str()),
        (2, "BrowserIdle")
    );
    let l = b.limits().await.unwrap();
    assert_eq!(l.active_sessions, vec!["s1".to_string()]);
    assert_eq!(l.max_concurrent_sessions, 2);
    assert_eq!(
        l.time_until_next_allowed_browser_acquisition,
        Duration::from_millis(1500)
    );
    assert_eq!(
        b.websocket_url("s 1").unwrap(),
        format!(
            "{}/v1/browser/web/v1/devtools/browser/s%201",
            url.replace("http://", "ws://")
        )
    );
    let live = b
        .live_view_url(
            "s1",
            &opngw::LiveViewOptions {
                target_id: Some("T1".into()),
                interactive: true,
                expires_in: Some(Duration::from_secs(60)),
            },
        )
        .await
        .unwrap();
    assert_eq!(
        live.live_view_url,
        "https://console.example/browser/live/tok?mode=interactive&target_id=T1&expires_in_ms=60000"
    );
    assert_eq!(live.expires_at, 5);
    assert!(
        b.live_view_url(
            "s1",
            &opngw::LiveViewOptions {
                expires_in: Some(Duration::from_secs(7200)),
                ..Default::default()
            }
        )
        .await
        .is_err()
    );
    let e = env
        .browser("busy")
        .unwrap()
        .acquire(None)
        .await
        .unwrap_err();
    assert_eq!(
        (e.kind(), e.code(), e.status()),
        (ErrorKind::RateLimited, "too_many_sessions", 429)
    );
}

#[tokio::test]
async fn quick_actions() {
    let url = proxy().await;
    let b = env(&url).browser("web").unwrap();
    let page = json!({"url": "https://example.com"});
    assert_eq!(b.content(&page).await.unwrap(), "<p>hi</p>");
    assert_eq!(b.links(&page).await.unwrap(), vec!["https://a.example/"]);
    let scraped = b
        .scrape(&json!({"url": "x", "elements": [{"selector": "h1"}]}))
        .await
        .unwrap();
    assert_eq!(scraped[0].selector, "h1");
    assert_eq!(scraped[0].results[0].attributes[0].value, "t");
    assert!((scraped[0].results[0].left - 4.0).abs() < f64::EPSILON);
    assert_eq!(&b.screenshot(&page).await.unwrap()[..], b"\x89PNG");
    let raw = b.quick_action("screenshot", &page).await.unwrap();
    assert_eq!(raw.status, 200);
    assert_eq!(raw.headers.get("x-browser-ms-used").unwrap(), "42");
    let e = b.json(&page).await.unwrap_err();
    assert_eq!(
        (e.kind(), e.code(), e.status(), e.message()),
        (ErrorKind::RateLimited, "2001", 429, "Rate limit exceeded")
    );
    assert_eq!(e.retry_after(), Some(Duration::from_secs(3)));
    assert_eq!(b.markdown(&page).await.unwrap_err().code(), "unknown_call");
}

#[cfg(feature = "dev")]
#[tokio::test]
async fn dev_runtime_is_unsupported() {
    use std::collections::BTreeMap;

    use opngw::dev::{Binding, Options, Runtime};

    let runtime = Runtime::start(Options {
        bindings: BTreeMap::from([(
            "web".to_string(),
            Binding {
                kind: "browser".into(),
                ..Default::default()
            },
        )]),
        ..Default::default()
    })
    .unwrap();
    let env = runtime.env().unwrap();
    assert_eq!(env.kind("web").as_deref(), Some("browser"));
    let b = env.browser("web").unwrap();
    let e = b.acquire(None).await.unwrap_err();
    assert_eq!((e.code(), e.status()), ("unsupported_in_dev", 501));
    let e = b
        .content(&json!({"url": "https://example.com"}))
        .await
        .unwrap_err();
    assert_eq!((e.code(), e.status()), ("unsupported_in_dev", 501));
}
