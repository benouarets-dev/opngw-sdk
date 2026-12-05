//! The dev runtime's images binding (opngw ADR-0131 §2): headers read, images passed through.

#![cfg(feature = "dev")]

use std::collections::BTreeMap;

use opngw::dev::{Binding, Options, Runtime};
use opngw::{ImageInfo, ImageOutput, ImageTransform};

fn png(width: u32, height: u32) -> Vec<u8> {
    let mut b = b"\x89PNG\r\n\x1a\n\x00\x00\x00\x0dIHDR".to_vec();
    b.extend_from_slice(&width.to_be_bytes());
    b.extend_from_slice(&height.to_be_bytes());
    b.resize(33, 0);
    b
}

fn jpeg(width: u16, height: u16) -> Vec<u8> {
    let mut b =
        b"\xff\xd8\xff\xe0\x00\x10JFIF\x00\x01\x01\x00\x00\x01\x00\x01\x00\x00\xff\xc0\x00\x11\x08"
            .to_vec();
    b.extend_from_slice(&height.to_be_bytes());
    b.extend_from_slice(&width.to_be_bytes());
    b.extend_from_slice(b"\x03\x00\x00\x00");
    b
}

fn info(format: &str, size: u64, width: u32, height: u32) -> ImageInfo {
    ImageInfo {
        format: format.into(),
        file_size: Some(size),
        width: Some(width),
        height: Some(height),
    }
}

#[tokio::test]
async fn info_reads_headers_and_transform_passes_through() {
    let runtime = Runtime::start(Options {
        bindings: BTreeMap::from([("media".to_string(), Binding::new("images"))]),
        ..Default::default()
    })
    .unwrap();
    let images = runtime.env().unwrap().images("media").unwrap();
    let mut webp = b"RIFF\x00\x00\x00\x00WEBPVP8X".to_vec();
    webp.resize(30, 0);
    webp[24..30].copy_from_slice(&[99, 0, 0, 49, 0, 0]);
    let cases = [
        (png(640, 480), info("image/png", 33, 640, 480)),
        (jpeg(300, 200), info("image/jpeg", 33, 300, 200)),
        (
            b"GIF89a\x0a\x00\x05\x00\x00\x00\x00".to_vec(),
            info("image/gif", 13, 10, 5),
        ),
        (webp, info("image/webp", 30, 100, 50)),
        (
            br#"<?xml version="1.0"?><svg xmlns="http://www.w3.org/2000/svg"/>"#.to_vec(),
            ImageInfo {
                format: "image/svg+xml".into(),
                file_size: None,
                width: None,
                height: None,
            },
        ),
    ];
    for (image, want) in cases {
        assert_eq!(images.info(image).await.unwrap(), want);
    }
    let err = images.info(&b"nope"[..]).await.unwrap_err();
    assert_eq!(err.images_code(), Some(9412));

    let mut resize = ImageTransform::new();
    resize.insert("width".into(), 2.into());
    let result = images
        .input(png(8, 4))
        .transform(resize)
        .output(&ImageOutput::new("image/png"))
        .await
        .unwrap();
    assert_eq!(result.content_type(), "image/png");
    assert_eq!(result.image().as_ref(), png(8, 4).as_slice());
    let err = images
        .input(png(8, 4))
        .output(&ImageOutput::new("avif"))
        .await
        .unwrap_err();
    assert_eq!(err.images_code(), Some(9432));
    assert!(err.message().contains("needs opngw"), "{err}");
}
