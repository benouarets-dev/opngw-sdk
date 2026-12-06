//! Stream and media bindings (opngw ADR-0131 §7) against a fake bindings proxy: the wire form
//! of every call, Cloudflare's errors and the refusals before a call.

use std::collections::HashMap;
use std::sync::{Arc, Mutex};
use std::time::{Duration, UNIX_EPOCH};

use axum::body::Bytes;
use axum::http::{Method, StatusCode, Uri};
use axum::response::IntoResponse;
use opngw::{
    Env, ErrorKind, MediaOutput, MediaTransform, StreamClipParams, StreamDirectUploadCreateParams,
    StreamTokenOptions, StreamUpdateVideoParams, StreamUrlUploadParams, StreamVideosListParams,
    StreamWatermarkCreateParams,
};
use serde_json::{Value as Json, json};

#[derive(Clone, Debug)]
struct Seen {
    method: String,
    uri: String,
    content_type: String,
    body: Bytes,
}

impl Seen {
    fn json(&self) -> Json {
        serde_json::from_slice(&self.body).unwrap()
    }
}

/// The parts of a multipart body by name (the SDK's own layout).
fn parts(content_type: &str, body: &[u8]) -> HashMap<String, Vec<u8>> {
    let boundary = content_type.split("boundary=").nth(1).unwrap();
    let delimiter = format!("--{boundary}").into_bytes();
    let mut out = HashMap::new();
    let mut rest = body;
    while let Some(at) = rest
        .windows(delimiter.len())
        .position(|w| w == delimiter.as_slice())
    {
        let chunk = &rest[..at];
        rest = &rest[at + delimiter.len()..];
        let chunk = chunk.strip_prefix(b"\r\n").unwrap_or(chunk);
        let Some(h) = chunk.windows(4).position(|w| w == b"\r\n\r\n") else {
            continue;
        };
        let head = String::from_utf8_lossy(&chunk[..h]).to_string();
        let name = head
            .split("name=\"")
            .nth(1)
            .unwrap()
            .split('"')
            .next()
            .unwrap();
        let data = &chunk[h + 4..];
        out.insert(
            name.to_string(),
            data.strip_suffix(b"\r\n").unwrap_or(data).to_vec(),
        );
    }
    out
}

fn video() -> Json {
    json!({"id": "v1", "status": {"state": "ready", "pctComplete": "100",
        "errorReasonCode": "", "errorReasonText": ""}, "watermark": {"id": "w1"},
        "requireSignedURLs": false, "meta": {"name": "Talk"}, "duration": 12.5,
        "input": {"width": 640, "height": 360}, "maxDurationSeconds": -1,
        "hlsPlaybackUrl": "https://s/v1/manifest/video.m3u8", "readyToStream": true})
}

fn failure(status: u16, code: &str, number: Option<u32>) -> axum::response::Response {
    (
        StatusCode::from_u16(status).unwrap(),
        [("x-opngw-error", code.to_string())],
        json!({"error": {"code": code, "message": format!("{code} happened"), "status": number}})
            .to_string(),
    )
        .into_response()
}

async fn proxy() -> (String, Arc<Mutex<Vec<Seen>>>) {
    let seen = Arc::new(Mutex::new(Vec::new()));
    let log = seen.clone();
    let app = axum::Router::new().fallback(
        move |method: Method, uri: Uri, headers: axum::http::HeaderMap, body: Bytes| {
            let log = log.clone();
            async move {
                log.lock().unwrap().push(Seen {
                    method: method.to_string(),
                    uri: uri.to_string(),
                    content_type: headers
                        .get("content-type")
                        .and_then(|v| v.to_str().ok())
                        .unwrap_or_default()
                        .to_string(),
                    body: body.clone(),
                });
                let ok = |v: Json| ([("content-type", "application/json")], v.to_string()).into_response();
                let path = uri.path();
                if let Some(rest) = path.strip_prefix("/v1/stream/fail/") {
                    let (status, code, number) = match rest {
                        "videos/bad" => (400, "stream_bad_request", Some(10006)),
                        "videos/gone" => (404, "stream_not_found", Some(10005)),
                        "videos/denied" => (403, "denied", None),
                        "videos/slow" => (429, "stream_rate_limited", Some(10011)),
                        "videos/big" => (413, "stream_max_file_size", Some(10004)),
                        _ => (500, "stream_internal", Some(10002)),
                    };
                    return failure(status, code, number);
                }
                if path.starts_with("/v1/media/") {
                    return match path {
                        "/v1/media/MEDIA/transform" => {
                            ([("content-type", "image/jpeg")], "JPEG").into_response()
                        }
                        "/v1/media/broken/transform" => failure(422, "media_9523", Some(9523)),
                        _ => failure(404, "binding_not_found", None),
                    };
                }
                let Some(rest) = path.strip_prefix("/v1/stream/STREAM/") else {
                    return failure(409, "wrong_kind", None);
                };
                match (method.as_str(), rest) {
                    ("POST", "direct_upload") => ok(json!({"uploadURL": "https://up", "id": "v2",
                        "watermark": null, "scheduledDeletion": null})),
                    ("GET", "videos") => ok(json!([video()])),
                    ("POST", r) if r.ends_with("/token") => ok(json!({"token": "tok"})),
                    (_, r) if r.ends_with("/downloads") => ok(if method == Method::DELETE {
                        json!({})
                    } else {
                        json!({"default": {"status": "ready", "url": "u", "percentComplete": 100.0}})
                    }),
                    ("GET", r) if r.ends_with("/vtt") => {
                        ([("content-type", "text/vtt")], "WEBVTT\n").into_response()
                    }
                    ("GET", r) if r.ends_with("/captions") => ok(json!([{"language": "de",
                        "label": "de", "generated": false, "status": "ready"}])),
                    (_, r) if r.contains("/captions/") && r.ends_with("/generate") => {
                        failure(400, "stream_bad_request", Some(10006))
                    }
                    ("PUT", r) if r.contains("/captions/") => ok(json!({"language": "de",
                        "label": "de", "generated": false, "status": "ready"})),
                    ("GET", "watermarks") => ok(json!([])),
                    (_, r) if r.starts_with("watermarks") && method != Method::DELETE => {
                        ok(json!({"id": "w1", "name": "logo", "opacity": 0.5, "position": "center"}))
                    }
                    ("DELETE", _) => ok(json!({})),
                    _ => ok(video()),
                }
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
        .vars([(
            "OPNGW_BINDINGS",
            r#"{"STREAM": {"kind": "stream"}, "fail": {"kind": "stream"},
                "MEDIA": {"kind": "media"}, "broken": {"kind": "media"},
                "gone": {"kind": "media"}, "cache": {"kind": "sqlite"}}"#,
        )])
        .build()
        .unwrap()
}

#[tokio::test]
async fn stream_calls_wire() {
    let (url, log) = proxy().await;
    let env = env(&url);
    assert_eq!(
        env.stream("cache").unwrap_err().kind(),
        ErrorKind::WrongKind
    );
    assert_eq!(
        env.stream("missing").unwrap_err().kind(),
        ErrorKind::BindingNotFound
    );
    assert!(opngw::KINDS.contains(&"stream") && opngw::KINDS.contains(&"media"));
    let s = env.stream("STREAM").unwrap();
    let last = || log.lock().unwrap().last().cloned().unwrap();

    let v = s
        .upload(
            "https://example.com/a.mp4",
            &StreamUrlUploadParams {
                creator: Some("me".into()),
                watermark_id: Some("w1".into()),
                ..Default::default()
            },
        )
        .await
        .unwrap();
    assert_eq!(v.id, "v1");
    assert_eq!(v.watermark.unwrap().id, "w1");
    assert_eq!(v.require_signed_urls, Some(false));
    assert_eq!(v.input.width, Some(640));
    assert_eq!(v.max_duration_seconds, Some(-1));
    let seen = last();
    assert_eq!(
        (seen.method.as_str(), seen.uri.as_str()),
        ("POST", "/v1/stream/STREAM/upload")
    );
    assert_eq!(seen.content_type, "application/json");
    assert_eq!(
        seen.json(),
        json!({"creator": "me", "watermarkId": "w1", "url": "https://example.com/a.mp4"})
    );

    let d = s
        .create_direct_upload(&StreamDirectUploadCreateParams::new(60))
        .await
        .unwrap();
    assert_eq!((d.upload_url.as_str(), d.id.as_str()), ("https://up", "v2"));
    assert_eq!(last().json(), json!({"maxDurationSeconds": 60}));
    let count = log.lock().unwrap().len();
    let e = s
        .create_direct_upload(&StreamDirectUploadCreateParams::default())
        .await
        .unwrap_err();
    assert_eq!(e.stream_error_name(), Some("BadRequestError"));
    assert_eq!((e.stream_code(), e.status()), (Some(10006), 400));
    assert_eq!(log.lock().unwrap().len(), count);

    s.clip(
        "v1",
        &StreamClipParams {
            start_time_seconds: 1.0,
            end_time_seconds: 5.0,
            ..Default::default()
        },
    )
    .await
    .unwrap();
    assert_eq!(
        last().json(),
        json!({"startTimeSeconds": 1.0, "endTimeSeconds": 5.0, "id": "v1"})
    );

    let list = s
        .videos()
        .list(&StreamVideosListParams {
            limit: Some(2),
            after: Some("2026-01-01T00:00:00Z".into()),
            after_comp: Some("gt".into()),
            ..Default::default()
        })
        .await
        .unwrap();
    assert_eq!(list.len(), 1);
    assert_eq!(
        last().uri,
        "/v1/stream/STREAM/videos?limit=2&after=2026-01-01T00%3A00%3A00Z&afterComp=gt"
    );

    let h = s.video("v 1");
    assert_eq!(h.id(), "v 1");
    h.details().await.unwrap();
    assert_eq!(
        (last().method, last().uri),
        ("GET".into(), "/v1/stream/STREAM/videos/v%201".into())
    );
    h.update(&StreamUpdateVideoParams {
        require_signed_urls: Some(true),
        ..Default::default()
    })
    .await
    .unwrap();
    assert_eq!(last().json(), json!({"requireSignedURLs": true}));
    h.delete().await.unwrap();
    assert_eq!(last().method, "DELETE");

    let token = h
        .generate_token(&StreamTokenOptions {
            expires_at: Some(UNIX_EPOCH + Duration::from_secs(1_800_000_000)),
            downloadable: Some(true),
            ..Default::default()
        })
        .await
        .unwrap();
    assert_eq!(token, "tok");
    assert_eq!(
        last().json(),
        json!({"expiresAt": 1_800_000_000, "downloadable": true})
    );

    let dl = h.downloads().generate("default").await.unwrap();
    assert_eq!(dl.default.unwrap().status, "ready");
    assert_eq!(last().json(), json!({"type": "default"}));
    h.downloads().get().await.unwrap();
    h.downloads().delete("default").await.unwrap();
    assert_eq!(last().method, "DELETE");
    let e = h.downloads().delete("audio").await.unwrap_err();
    assert_eq!(e.stream_error_name(), Some("BadRequestError"));

    let c = h.captions().upload("de", "WEBVTT\n").await.unwrap();
    assert_eq!(c.language, "de");
    let seen = last();
    assert_eq!(
        (
            seen.method.as_str(),
            seen.uri.as_str(),
            seen.content_type.as_str()
        ),
        (
            "PUT",
            "/v1/stream/STREAM/videos/v%201/captions/de",
            "text/vtt"
        )
    );
    assert_eq!(&seen.body[..], b"WEBVTT\n");
    assert_eq!(h.captions().list(Some("de")).await.unwrap().len(), 1);
    assert_eq!(
        last().uri,
        "/v1/stream/STREAM/videos/v%201/captions?language=de"
    );
    assert_eq!(h.captions().get("de").await.unwrap(), "WEBVTT\n");
    assert_eq!(last().uri, "/v1/stream/STREAM/videos/v%201/captions/de/vtt");
    h.captions().delete("de").await.unwrap();
    assert_eq!(last().method, "DELETE");
    let e = h.captions().generate("de").await.unwrap_err();
    assert_eq!(e.kind(), ErrorKind::Stream);
    assert_eq!(e.stream_error_name(), Some("BadRequestError"));

    let w = s
        .watermarks()
        .generate(
            b"PNG".to_vec(),
            &StreamWatermarkCreateParams {
                name: Some("logo".into()),
                opacity: Some(0.5),
                ..Default::default()
            },
        )
        .await
        .unwrap();
    assert_eq!((w.id.as_str(), w.position.as_str()), ("w1", "center"));
    let seen = last();
    let form = parts(&seen.content_type, &seen.body);
    assert_eq!(form["file"], b"PNG");
    assert_eq!(form["name"], b"logo");
    assert_eq!(form["opacity"], b"0.5");
    assert!(s.watermarks().list().await.unwrap().is_empty());
    s.watermarks().get("w1").await.unwrap();
    assert_eq!(last().uri, "/v1/stream/STREAM/watermarks/w1");
    s.watermarks().delete("w1").await.unwrap();
    assert_eq!(last().method, "DELETE");
}

#[tokio::test]
async fn stream_errors_are_cloudflares() {
    let (url, _) = proxy().await;
    let s = env(&url).stream("fail").unwrap();
    for (id, name, code, status) in [
        ("bad", "BadRequestError", 10006, 400),
        ("gone", "NotFoundError", 10005, 404),
        ("denied", "ForbiddenError", 403, 403),
        ("slow", "RateLimitedError", 10011, 429),
        ("big", "MaxFileSizeError", 10004, 413),
        ("other", "InternalError", 10002, 500),
    ] {
        let e = s.video(id).details().await.unwrap_err();
        assert_eq!(e.kind(), ErrorKind::Stream, "{id}");
        assert_eq!(e.stream_error_name(), Some(name), "{id}");
        assert_eq!((e.stream_code(), e.status()), (Some(code), status), "{id}");
        assert!(e.message().ends_with("happened"));
        assert_eq!(e.media_code(), None);
    }
}

#[tokio::test]
async fn media_wire_checks_and_errors() {
    let (url, log) = proxy().await;
    let env = env(&url);
    let m = env.media("MEDIA").unwrap();
    let out = m
        .input(b"MP4".to_vec())
        .transform(MediaTransform {
            width: Some(320),
            height: Some(240),
            fit: Some("cover".into()),
        })
        .output(&MediaOutput::mode("frame").time("2s").format("jpg"))
        .await
        .unwrap();
    assert_eq!(out.content_type(), "image/jpeg");
    assert_eq!(&out.media()[..], b"JPEG");
    let seen = log.lock().unwrap().last().cloned().unwrap();
    assert_eq!(seen.uri, "/v1/media/MEDIA/transform");
    let form = parts(&seen.content_type, &seen.body);
    assert_eq!(
        serde_json::from_slice::<Json>(&form["options"]).unwrap(),
        json!({"transform": {"width": 320, "height": 240, "fit": "cover"},
            "output": {"mode": "frame", "time": "2s", "format": "jpg"}})
    );
    assert_eq!(form["input"], b"MP4");
    assert_eq!(
        m.input(b"x".to_vec())
            .output(&MediaOutput::default())
            .await
            .unwrap()
            .into_bytes(),
        Bytes::from_static(b"JPEG")
    );

    let count = log.lock().unwrap().len();
    let bad: Vec<(MediaTransform, MediaOutput)> = vec![
        (
            MediaTransform {
                width: Some(5),
                ..Default::default()
            },
            MediaOutput::default(),
        ),
        (
            MediaTransform {
                height: Some(2001),
                ..Default::default()
            },
            MediaOutput::default(),
        ),
        (
            MediaTransform {
                fit: Some("pad".into()),
                ..Default::default()
            },
            MediaOutput::default(),
        ),
        (MediaTransform::default(), MediaOutput::mode("gif")),
        (
            MediaTransform::default(),
            MediaOutput::mode("video").format("png"),
        ),
        (
            MediaTransform::default(),
            MediaOutput::mode("frame").format("m4a"),
        ),
        (
            MediaTransform::default(),
            MediaOutput {
                audio: Some(false),
                ..MediaOutput::mode("audio")
            },
        ),
        (
            MediaTransform::default(),
            MediaOutput {
                image_count: Some(0),
                ..MediaOutput::mode("spritesheet")
            },
        ),
    ];
    for (t, o) in bad {
        let e = m
            .input(b"x".to_vec())
            .transform(t)
            .output(&o)
            .await
            .unwrap_err();
        assert_eq!(
            (e.kind(), e.media_code()),
            (ErrorKind::Media, Some(9401)),
            "{o:?}"
        );
    }
    let e = m
        .input(vec![0u8; 100_000_001])
        .output(&MediaOutput::default())
        .await
        .unwrap_err();
    assert_eq!(e.media_code(), Some(9402));
    assert_eq!(log.lock().unwrap().len(), count);

    let e = env
        .media("broken")
        .unwrap()
        .input(b"x".to_vec())
        .output(&MediaOutput::mode("audio").format("m4a"))
        .await
        .unwrap_err();
    assert_eq!(
        (e.kind(), e.media_code(), e.status()),
        (ErrorKind::Media, Some(9523), 422)
    );
    assert_eq!(e.message(), "media_9523 happened");
    let e = env
        .media("gone")
        .unwrap()
        .input(b"x".to_vec())
        .output(&MediaOutput::default())
        .await
        .unwrap_err();
    assert_eq!(e.kind(), ErrorKind::BindingNotFound);
}
