//! The dev runtime's images binding (opngw ADR-0131 §2), low fidelity like `wrangler dev`:
//! `info` reads format and dimensions from the PNG, JPEG, GIF and WebP headers (SVG: the format
//! only), and `transform` returns the input unchanged when the output format is the input's
//! (SVG always passes through); transformations and draws are not applied, and a format
//! conversion is refused with 9432, as it needs opngw's image engine.

use std::collections::HashMap;

use bytes::Bytes;
use http::Method;
use http::request::Parts;
use serde_json::{Value as Json, json};

use super::runtime::Runtime;
use super::server::{Answer, json_answer, method_not_allowed, respond, unknown_call};
use super::{Fail, Res};

/// Format, width and height from an image's header (0 × 0 for SVG); `None` for no image.
pub(crate) fn sniff_image(b: &[u8]) -> Option<(&'static str, u32, u32)> {
    let be16 = |i: usize| u32::from(u16::from_be_bytes([b[i], b[i + 1]]));
    let le16 = |i: usize| u32::from(u16::from_le_bytes([b[i], b[i + 1]]));
    let le24 = |i: usize| u32::from(b[i]) | u32::from(b[i + 1]) << 8 | u32::from(b[i + 2]) << 16;
    if b.len() >= 24 && b.starts_with(b"\x89PNG") {
        let w = u32::from_be_bytes([b[16], b[17], b[18], b[19]]);
        let h = u32::from_be_bytes([b[20], b[21], b[22], b[23]]);
        return Some(("image/png", w, h));
    }
    if b.len() >= 10 && (b.starts_with(b"GIF87a") || b.starts_with(b"GIF89a")) {
        return Some(("image/gif", le16(6), le16(8)));
    }
    if b.len() >= 30 && &b[..4] == b"RIFF" && &b[8..12] == b"WEBP" {
        return match &b[12..16] {
            b"VP8 " => Some(("image/webp", le16(26) & 0x3fff, le16(28) & 0x3fff)),
            b"VP8L" => {
                let w = 1 + ((u32::from(b[22] & 0x3f) << 8) | u32::from(b[21]));
                let h = 1
                    + ((u32::from(b[24] & 0x0f) << 10)
                        | (u32::from(b[23]) << 2)
                        | (u32::from(b[22] & 0xc0) >> 6));
                Some(("image/webp", w, h))
            }
            b"VP8X" => Some(("image/webp", 1 + le24(24), 1 + le24(27))),
            _ => None,
        };
    }
    if b.len() >= 4 && b[0] == 0xff && b[1] == 0xd8 {
        let mut i = 2;
        while i + 9 <= b.len() {
            if b[i] != 0xff {
                return None;
            }
            let marker = b[i + 1];
            match marker {
                0xff => i += 1,
                0x01 | 0xd0..=0xd9 => i += 2,
                0xc0..=0xcf if !matches!(marker, 0xc4 | 0xc8 | 0xcc) => {
                    return Some(("image/jpeg", be16(i + 7), be16(i + 5)));
                }
                _ => i += 2 + be16(i + 2) as usize,
            }
        }
        return None;
    }
    let head = String::from_utf8_lossy(&b[..b.len().min(1024)]);
    let text = head.trim_start_matches('\u{feff}').trim_start();
    if (text.starts_with("<?xml") || text.starts_with("<svg") || text.starts_with("<!--"))
        && text.contains("<svg")
    {
        return Some(("image/svg+xml", 0, 0));
    }
    None
}

fn images_fail(status: u16, code: u32, message: impl Into<String>) -> Fail {
    Fail::new(status, &format!("images_{code}"), message)
}

fn sniff_or_fail(b: &[u8]) -> Res<(&'static str, u32, u32)> {
    sniff_image(b).ok_or_else(|| images_fail(415, 9412, "the input is not a supported image"))
}

/// The parts of a multipart/form-data body by name.
pub(crate) fn multipart(content_type: &str, body: &[u8]) -> Res<HashMap<String, Vec<u8>>> {
    let not_multipart = || images_fail(400, 9401, "the request is not multipart/form-data");
    if !content_type
        .to_ascii_lowercase()
        .starts_with("multipart/form-data")
    {
        return Err(not_multipart());
    }
    let boundary = content_type
        .split(';')
        .filter_map(|p| p.trim().strip_prefix("boundary="))
        .next()
        .map(|b| b.trim_matches('"'))
        .filter(|b| !b.is_empty())
        .ok_or_else(not_multipart)?;
    let delimiter = format!("--{boundary}").into_bytes();
    let mut parts = HashMap::new();
    let mut chunks = split(body, &delimiter).into_iter().skip(1);
    for chunk in chunks.by_ref() {
        if chunk.starts_with(b"--") {
            break;
        }
        let chunk = chunk.strip_prefix(b"\r\n").unwrap_or(chunk);
        let Some(at) = find(chunk, b"\r\n\r\n") else {
            return Err(images_fail(400, 9401, "the multipart body is not valid"));
        };
        let head = String::from_utf8_lossy(&chunk[..at]);
        let data = &chunk[at + 4..];
        let data = data.strip_suffix(b"\r\n").unwrap_or(data);
        if let Some(name) = head
            .split("name=\"")
            .nth(1)
            .and_then(|r| r.split('"').next())
        {
            parts.insert(name.to_string(), data.to_vec());
        }
    }
    Ok(parts)
}

fn find(haystack: &[u8], needle: &[u8]) -> Option<usize> {
    haystack.windows(needle.len()).position(|w| w == needle)
}

fn split<'a>(mut body: &'a [u8], delimiter: &[u8]) -> Vec<&'a [u8]> {
    let mut out = Vec::new();
    while let Some(at) = find(body, delimiter) {
        out.push(&body[..at]);
        body = &body[at + delimiter.len()..];
    }
    out.push(body);
    out
}

fn mime(format: &str) -> String {
    let f = format.to_ascii_lowercase();
    match f.as_str() {
        "avif" => "image/avif".into(),
        "webp" => "image/webp".into(),
        "jpeg" | "jpg" => "image/jpeg".into(),
        "png" => "image/png".into(),
        "gif" => "image/gif".into(),
        _ => f,
    }
}

impl Runtime {
    pub(crate) fn serve_images(
        &self,
        parts: &Parts,
        tail: Option<&str>,
        body: &[u8],
    ) -> Res<Answer> {
        if !matches!(tail, Some("info" | "transform")) {
            return Err(unknown_call());
        }
        if parts.method != Method::POST {
            return Err(method_not_allowed("POST"));
        }
        if tail == Some("info") {
            let (format, width, height) = sniff_or_fail(body)?;
            if format == "image/svg+xml" {
                return Ok(json_answer(200, &json!({ "format": format })));
            }
            return Ok(json_answer(
                200,
                &json!({ "format": format, "fileSize": body.len(), "width": width, "height": height }),
            ));
        }
        let content_type = parts
            .headers
            .get(http::header::CONTENT_TYPE)
            .and_then(|v| v.to_str().ok())
            .unwrap_or_default();
        let mut form = multipart(content_type, body)?;
        let options: Json = serde_json::from_slice(form.get("options").map_or(&[][..], |v| v))
            .map_err(|_| images_fail(400, 9401, "the options part is not valid JSON"))?;
        let image = form
            .remove("image")
            .ok_or_else(|| images_fail(400, 9401, "the image part is missing"))?;
        let (format, width, height) = sniff_or_fail(&image)?;
        let wanted = mime(options["output"]["format"].as_str().unwrap_or_default());
        if format != "image/svg+xml" && wanted != format {
            let wanted = if wanted.is_empty() { "none" } else { &wanted };
            return Err(images_fail(
                415,
                9432,
                format!(
                    "format conversion ({format} to {wanted}) needs opngw (the dev runtime is low fidelity)"
                ),
            ));
        }
        let mut headers = vec![(http::header::CONTENT_TYPE, format.to_string())];
        if format != "image/svg+xml" {
            headers.push((
                http::HeaderName::from_static("x-opngw-images-width"),
                width.to_string(),
            ));
            headers.push((
                http::HeaderName::from_static("x-opngw-images-height"),
                height.to_string(),
            ));
        }
        Ok(respond(200, headers, Bytes::from(image)))
    }
}
