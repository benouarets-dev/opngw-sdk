//! Image transformations (kind `images`) like Cloudflare's images binding (opngw ADR-0131 §2).
//!
//! `info` and the chain `input(image).transform(…).draw(…).output(…)`. opngw's control plane
//! runs the image engine; the runner's bindings proxy forwards the calls. Refusals of the engine
//! are [`ErrorKind::Images`] errors with Cloudflare's number in
//! [`Error::images_code`].
//!
//! ```no_run
//! # async fn demo(env: opngw::Env, data: Vec<u8>) -> opngw::Result<()> {
//! use opngw::images::{ImageOutput, ImageTransform};
//!
//! let images = env.images("media")?;
//! let info = images.info(data.clone()).await?;
//! let mut resize = ImageTransform::new();
//! resize.insert("width".into(), 200.into());
//! let result = images.input(data).transform(resize).output(&ImageOutput::new("webp")).await?;
//! println!("{} {}x{:?} → {}", info.format, info.width.unwrap_or(0), info.height, result.content_type());
//! # Ok(()) }
//! ```

use std::fmt;
use std::sync::Arc;
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::{SystemTime, UNIX_EPOCH};

use bytes::Bytes;
use http::{HeaderValue, Method};
use serde::Deserialize;
use serde_json::{Map, Value as Json, json};

use crate::env::{BindingConfig, Env};
use crate::error::{Error, ErrorKind, Result};
use crate::rpc::{Call, decode_json, read_body, send_ok};
use crate::util;

/// One transformation with Cloudflare's options (`width`, `height`, `fit`, `gravity`, `rotate`,
/// `blur`, …; opngw ADR-0131 §1), sent as given.
pub type ImageTransform = Map<String, Json>;

/// `info`'s answer; an SVG image has its `format` only.
#[derive(Debug, Clone, PartialEq, Eq, Deserialize)]
pub struct ImageInfo {
    /// The MIME type (`image/png`, …).
    pub format: String,
    /// The size in bytes.
    #[serde(rename = "fileSize", default)]
    pub file_size: Option<u64>,
    /// The width in pixels.
    #[serde(default)]
    pub width: Option<u32>,
    /// The height in pixels.
    #[serde(default)]
    pub height: Option<u32>,
}

/// How an overlay is drawn; opngw draws `composite` `over` (or none) only.
#[derive(Debug, Clone, Default)]
pub struct ImageDrawOptions {
    /// 0–1.
    pub opacity: Option<f64>,
    /// `true`, `"x"` or `"y"`.
    pub repeat: Option<Json>,
    /// Distance from the top edge in pixels.
    pub top: Option<i64>,
    /// Distance from the left edge in pixels.
    pub left: Option<i64>,
    /// Distance from the bottom edge in pixels.
    pub bottom: Option<i64>,
    /// Distance from the right edge in pixels.
    pub right: Option<i64>,
    /// The composite mode; only `over` is supported.
    pub composite: Option<String>,
}

/// The output: `format` is a MIME type (`image/avif`, `image/webp`, `image/jpeg`, `image/png`,
/// `image/gif`) or its short name (`avif`, `webp`, `jpeg`, `png`, `gif`).
#[derive(Debug, Clone, Default)]
pub struct ImageOutput {
    /// The output format.
    pub format: String,
    /// 1–100.
    pub quality: Option<u8>,
    /// The background colour for transparent areas (CSS colour).
    pub background: Option<String>,
    /// Whether to keep an animation.
    pub anim: Option<bool>,
}

impl ImageOutput {
    /// The output in `format`, with the engine's defaults otherwise.
    pub fn new(format: impl Into<String>) -> Self {
        Self {
            format: format.into(),
            ..Self::default()
        }
    }
}

/// The image `output` returns.
#[derive(Debug, Clone)]
pub struct ImageResult {
    content_type: String,
    data: Bytes,
}

impl ImageResult {
    /// The image's MIME type.
    pub fn content_type(&self) -> &str {
        &self.content_type
    }

    /// The image.
    pub fn image(&self) -> &Bytes {
        &self.data
    }

    /// The image, consuming the result.
    pub fn into_bytes(self) -> Bytes {
        self.data
    }
}

/// An overlay for [`ImageTransformer::draw`]: an image, or another chain (its transformations
/// applied to the overlay).
#[derive(Debug, Clone)]
pub enum ImageDrawSource {
    /// An image.
    Image(Bytes),
    /// Another chain without draws of its own.
    Transformer(ImageTransformer),
}

impl From<Bytes> for ImageDrawSource {
    fn from(b: Bytes) -> Self {
        Self::Image(b)
    }
}

impl From<Vec<u8>> for ImageDrawSource {
    fn from(b: Vec<u8>) -> Self {
        Self::Image(b.into())
    }
}

impl From<&'static [u8]> for ImageDrawSource {
    fn from(b: &'static [u8]) -> Self {
        Self::Image(Bytes::from_static(b))
    }
}

impl From<ImageTransformer> for ImageDrawSource {
    fn from(t: ImageTransformer) -> Self {
        Self::Transformer(t)
    }
}

/// An error of the image engine: kind [`ErrorKind::Images`], code `images_<code>`.
pub(crate) fn images_error(binding: Option<&str>, code: u32, message: impl Into<String>) -> Error {
    Error::new(ErrorKind::Images, format!("images_{code}"), message).with_binding(binding)
}

/// The MIME type of an output format; `rgb`, `rgba` and unknown formats are refused.
fn mime_type(binding: Option<&str>, format: &str) -> Result<&'static str> {
    const FORMATS: [(&str, &str); 6] = [
        ("avif", "image/avif"),
        ("webp", "image/webp"),
        ("jpeg", "image/jpeg"),
        ("jpg", "image/jpeg"),
        ("png", "image/png"),
        ("gif", "image/gif"),
    ];
    let f = format.to_ascii_lowercase();
    if f.is_empty() {
        return Err(images_error(binding, 9401, "output format is missing"));
    }
    if let Some((_, m)) = FORMATS.iter().find(|(n, m)| *n == f || *m == f) {
        return Ok(m);
    }
    if f == "rgb" || f == "rgba" {
        return Err(images_error(
            binding,
            9432,
            format!("output format {format} is not supported"),
        ));
    }
    Err(images_error(
        binding,
        9401,
        format!("unknown output format {format}"),
    ))
}

/// A chain of transformations on one input (Cloudflare's `ImageTransformer`).
#[derive(Debug, Clone)]
pub struct ImageTransformer {
    binding: ImagesBinding,
    input: Bytes,
    transforms: Vec<ImageTransform>,
    draws: Vec<(ImageDrawSource, ImageDrawOptions)>,
}

impl ImageTransformer {
    /// Adds a transformation.
    #[must_use]
    pub fn transform(mut self, transform: ImageTransform) -> Self {
        self.transforms.push(transform);
        self
    }

    /// Draws an overlay over the image.
    #[must_use]
    pub fn draw(mut self, image: impl Into<ImageDrawSource>, options: ImageDrawOptions) -> Self {
        self.draws.push((image.into(), options));
        self
    }

    /// Runs the chain and returns the image in `output.format`.
    pub async fn output(&self, output: &ImageOutput) -> Result<ImageResult> {
        let b = self.binding.b();
        let mime = mime_type(b, &output.format)?;
        let mut out = Map::new();
        out.insert("format".into(), mime.into());
        if let Some(q) = output.quality {
            out.insert("quality".into(), q.into());
        }
        if let Some(bg) = &output.background {
            out.insert("background".into(), bg.clone().into());
        }
        if let Some(anim) = output.anim {
            out.insert("anim".into(), anim.into());
        }
        let mut draws = Vec::new();
        let mut parts = Vec::new();
        for (i, (source, o)) in self.draws.iter().enumerate() {
            if let Some(c) = o.composite.as_deref().filter(|c| *c != "over") {
                return Err(images_error(
                    b,
                    9432,
                    format!("composite {c} is not supported"),
                ));
            }
            let mut draw = Map::new();
            draw.insert("image".into(), format!("draw-{i}").into());
            let transforms = match source {
                ImageDrawSource::Image(data) => {
                    parts.push(data.clone());
                    Vec::new()
                }
                ImageDrawSource::Transformer(t) => {
                    if !t.draws.is_empty() {
                        return Err(images_error(b, 9432, "nested draws are not supported"));
                    }
                    parts.push(t.input.clone());
                    t.transforms.clone()
                }
            };
            draw.insert("transforms".into(), json!(transforms));
            for (k, v) in [
                ("opacity", o.opacity.map(Json::from)),
                ("repeat", o.repeat.clone()),
                ("top", o.top.map(Json::from)),
                ("left", o.left.map(Json::from)),
                ("bottom", o.bottom.map(Json::from)),
                ("right", o.right.map(Json::from)),
            ] {
                if let Some(v) = v {
                    draw.insert(k.into(), v);
                }
            }
            draws.push(Json::Object(draw));
        }
        let options = json!({ "transforms": self.transforms, "draws": draws, "output": out });
        let boundary = boundary();
        let mut body = Vec::new();
        let mut part = |name: &str, content_type: &str, data: &[u8], filename: bool| {
            body.extend_from_slice(format!("--{boundary}\r\n").as_bytes());
            let file = if filename {
                format!("; filename=\"{name}\"")
            } else {
                String::new()
            };
            body.extend_from_slice(
                format!("Content-Disposition: form-data; name=\"{name}\"{file}\r\nContent-Type: {content_type}\r\n\r\n")
                    .as_bytes(),
            );
            body.extend_from_slice(data);
            body.extend_from_slice(b"\r\n");
        };
        part(
            "options",
            "application/json",
            options.to_string().as_bytes(),
            false,
        );
        part("image", "application/octet-stream", &self.input, true);
        for (i, data) in parts.iter().enumerate() {
            part(&format!("draw-{i}"), "application/octet-stream", data, true);
        }
        body.extend_from_slice(format!("--{boundary}--\r\n").as_bytes());
        let response = self
            .binding
            .post(
                "transform",
                &format!("multipart/form-data; boundary={boundary}"),
                body.into(),
            )
            .await?;
        let content_type = response
            .headers()
            .get(http::header::CONTENT_TYPE)
            .and_then(|v| v.to_str().ok())
            .unwrap_or(mime)
            .to_string();
        let data = read_body(response, b).await?;
        Ok(ImageResult { content_type, data })
    }
}

/// A multipart boundary unique within the process.
pub(crate) fn boundary() -> String {
    static COUNTER: AtomicU64 = AtomicU64::new(0);
    let nanos = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_nanos())
        .unwrap_or_default();
    format!(
        "opngw-{nanos:x}-{:x}",
        COUNTER.fetch_add(1, Ordering::Relaxed)
    )
}

/// An images binding (kind `images`), Cloudflare's `env.IMAGES`; cheap to clone.
#[derive(Clone)]
pub struct ImagesBinding {
    env: Env,
    name: Arc<str>,
    config: Arc<BindingConfig>,
}

impl fmt::Debug for ImagesBinding {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "ImagesBinding({:?})", self.name)
    }
}

impl ImagesBinding {
    pub(crate) fn new(env: Env, name: &str, config: BindingConfig) -> Self {
        Self {
            env,
            name: name.into(),
            config: Arc::new(config),
        }
    }

    /// The binding's name.
    pub fn name(&self) -> &str {
        &self.name
    }

    fn b(&self) -> Option<&str> {
        Some(&self.name)
    }

    /// Format, size and dimensions of an image (SVG: the format only).
    pub async fn info(&self, image: impl Into<Bytes>) -> Result<ImageInfo> {
        let response = self
            .post("info", "application/octet-stream", image.into())
            .await?;
        decode_json(response, self.b()).await
    }

    /// Starts a chain of transformations on an image.
    pub fn input(&self, image: impl Into<Bytes>) -> ImageTransformer {
        ImageTransformer {
            binding: self.clone(),
            input: image.into(),
            transforms: Vec::new(),
            draws: Vec::new(),
        }
    }

    /// Text overlays are not supported on opngw: an [`ErrorKind::Images`] error 9432.
    pub fn text(&self, _content: &str) -> Result<ImageTransformer> {
        Err(images_error(
            self.b(),
            9432,
            "text overlays are not supported",
        ))
    }

    async fn post(
        &self,
        op: &str,
        content_type: &str,
        body: Bytes,
    ) -> Result<http::Response<hyper::body::Incoming>> {
        let url = format!(
            "{}/v1/images/{}/{op}",
            self.env.base_url(self.b(), Some(&self.config))?,
            util::percent_encode(&self.name, &[])
        );
        let mut call = Call::new(Method::POST, url, self.b());
        call.headers.insert(
            http::header::CONTENT_TYPE,
            HeaderValue::from_str(content_type)
                .map_err(|_| Error::invalid(self.b(), "the content type is not valid"))?,
        );
        call.body = body.into();
        send_ok(self.env.transport(), call).await
    }
}
