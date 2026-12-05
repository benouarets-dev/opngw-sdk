//! Images (kind images, opngw ADR-0131 §2) against a fake bindings proxy: the wire form of info
//! and transform, Cloudflare's errors, and the refusals before a call.

use std::collections::HashMap;
use std::sync::{Arc, Mutex};

use axum::body::Bytes;
use axum::http::{StatusCode, Uri};
use axum::response::IntoResponse;
use opngw::{Env, ErrorKind, ImageDrawOptions, ImageInfo, ImageOutput, ImageTransform};
use serde_json::{Value as Json, json};

#[derive(Clone, Debug)]
struct Seen {
    path: String,
    content_type: String,
    body: Bytes,
}

fn png(width: u32, height: u32) -> Vec<u8> {
    let mut b = b"\x89PNG\r\n\x1a\n\x00\x00\x00\x0dIHDR".to_vec();
    b.extend_from_slice(&width.to_be_bytes());
    b.extend_from_slice(&height.to_be_bytes());
    b.resize(33, 0);
    b
}

fn transform(v: Json) -> ImageTransform {
    v.as_object().cloned().unwrap()
}

/// The parts of a multipart body by name (the SDK's own layout).
fn parts(content_type: &str, body: &[u8]) -> HashMap<String, Vec<u8>> {
    let boundary = content_type.split("boundary=").nth(1).unwrap();
    let text = body.to_vec();
    let delimiter = format!("--{boundary}").into_bytes();
    let mut out = HashMap::new();
    let mut rest = &text[..];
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

async fn proxy() -> (String, Arc<Mutex<Vec<Seen>>>) {
    let seen = Arc::new(Mutex::new(Vec::new()));
    let log = seen.clone();
    let app = axum::Router::new().fallback(
        move |uri: Uri, headers: axum::http::HeaderMap, body: Bytes| {
            let log = log.clone();
            async move {
                log.lock().unwrap().push(Seen {
                    path: uri.path().to_string(),
                    content_type: headers
                        .get("content-type")
                        .and_then(|v| v.to_str().ok())
                        .unwrap_or_default()
                        .to_string(),
                    body: body.clone(),
                });
                let refuse = |status: StatusCode, code: &str, message: &str| {
                    (
                        status,
                        [("x-opngw-error", code.to_string())],
                        json!({"error": {"code": code, "message": message}}).to_string(),
                    )
                        .into_response()
                };
                match uri.path() {
                    "/v1/images/media/info" => (
                        [("content-type", "application/json")],
                        json!({"format": "image/png", "fileSize": body.len(), "width": 4, "height": 2})
                            .to_string(),
                    )
                        .into_response(),
                    "/v1/images/media/transform" => {
                        ([("content-type", "image/webp")], "webp!").into_response()
                    }
                    "/v1/images/broken/info" => refuse(
                        StatusCode::PAYLOAD_TOO_LARGE,
                        "images_9413",
                        "the image is too large",
                    ),
                    _ => refuse(StatusCode::CONFLICT, "wrong_kind", "not images"),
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
            r#"{"media": {"kind": "images"}, "broken": {"kind": "images"},
                "other": {"kind": "images"}, "cache": {"kind": "sqlite"}}"#,
        )])
        .build()
        .unwrap()
}

#[tokio::test]
async fn info_and_transform_wire() {
    let (url, log) = proxy().await;
    let env = env(&url);
    assert_eq!(
        env.images("cache").unwrap_err().kind(),
        ErrorKind::WrongKind
    );
    let images = env.images("media").unwrap();
    let info = images.info(png(4, 2)).await.unwrap();
    assert_eq!(
        info,
        ImageInfo {
            format: "image/png".into(),
            file_size: Some(33),
            width: Some(4),
            height: Some(2)
        }
    );
    assert_eq!(log.lock().unwrap()[0].body, png(4, 2));

    let overlay = images
        .input(png(1, 1))
        .transform(transform(json!({"width": 1, "rotate": 90})));
    let result = images
        .input(png(4, 2))
        .transform(transform(json!({"width": 2, "fit": "cover"})))
        .draw(
            overlay,
            ImageDrawOptions {
                opacity: Some(0.5),
                bottom: Some(1),
                ..Default::default()
            },
        )
        .draw(&b"jpeg"[..], ImageDrawOptions::default())
        .output(&ImageOutput {
            quality: Some(80),
            ..ImageOutput::new("webp")
        })
        .await
        .unwrap();
    assert_eq!(result.content_type(), "image/webp");
    assert_eq!(result.image().as_ref(), b"webp!");

    let seen = log.lock().unwrap()[1].clone();
    assert_eq!(seen.path, "/v1/images/media/transform");
    let p = parts(&seen.content_type, &seen.body);
    let options: Json = serde_json::from_slice(&p["options"]).unwrap();
    assert_eq!(
        options,
        json!({
            "transforms": [{"width": 2, "fit": "cover"}],
            "draws": [
                {"image": "draw-0", "transforms": [{"width": 1, "rotate": 90}], "opacity": 0.5, "bottom": 1},
                {"image": "draw-1", "transforms": []}
            ],
            "output": {"format": "image/webp", "quality": 80}
        })
    );
    assert_eq!(p["image"], png(4, 2));
    assert_eq!(p["draw-0"], png(1, 1));
    assert_eq!(p["draw-1"], b"jpeg");
}

#[tokio::test]
async fn errors() {
    let (url, log) = proxy().await;
    let env = env(&url);
    let err = env
        .images("broken")
        .unwrap()
        .info(png(1, 1))
        .await
        .unwrap_err();
    assert_eq!(err.kind(), ErrorKind::Images);
    assert_eq!(err.images_code(), Some(9413));
    assert_eq!(err.status(), 413);
    assert_eq!(
        err.to_string(),
        "IMAGES_TRANSFORM_ERROR 9413: the image is too large"
    );
    let err = env
        .images("other")
        .unwrap()
        .info(png(1, 1))
        .await
        .unwrap_err();
    assert_eq!(err.kind(), ErrorKind::WrongKind);
    assert_eq!(err.images_code(), None);

    let images = env.images("media").unwrap();
    let seen = log.lock().unwrap().len();
    let err = images.text("hi").unwrap_err();
    assert_eq!(err.images_code(), Some(9432));
    assert_eq!(
        err.to_string(),
        "IMAGES_TRANSFORM_ERROR 9432: text overlays are not supported"
    );
    let code = |r: opngw::Result<opngw::ImageResult>| r.unwrap_err().images_code();
    assert_eq!(
        code(
            images
                .input(png(1, 1))
                .output(&ImageOutput::new("rgba"))
                .await
        ),
        Some(9432)
    );
    assert_eq!(
        code(
            images
                .input(png(1, 1))
                .output(&ImageOutput::new("tiff"))
                .await
        ),
        Some(9401)
    );
    let xor = ImageDrawOptions {
        composite: Some("xor".into()),
        ..Default::default()
    };
    assert_eq!(
        code(
            images
                .input(png(1, 1))
                .draw(png(1, 1), xor)
                .output(&ImageOutput::new("png"))
                .await
        ),
        Some(9432)
    );
    let nested = images
        .input(png(1, 1))
        .draw(png(1, 1), ImageDrawOptions::default());
    assert_eq!(
        code(
            images
                .input(png(1, 1))
                .draw(nested, ImageDrawOptions::default())
                .output(&ImageOutput::new("png"))
                .await
        ),
        Some(9432)
    );
    assert_eq!(log.lock().unwrap().len(), seen);
}
