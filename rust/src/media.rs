//! Media transformations (kind `media`) like Cloudflare's Workers media binding (opngw
//! ADR-0131 §7).
//!
//! `input(video).transform(…).output(…)`: a resized video, a frame, a spritesheet or the audio.
//! opngw's control plane runs the job in its transcoder container; the runner's bindings proxy
//! forwards the call. Refusals are [`ErrorKind::Media`] errors with Cloudflare's number in
//! [`Error::media_code`]; options are checked before the call as Cloudflare does.
//!
//! ```no_run
//! # async fn demo(env: opngw::Env, video: Vec<u8>) -> opngw::Result<()> {
//! use opngw::media::{MediaOutput, MediaTransform};
//!
//! let media = env.media("MEDIA")?;
//! let frame = media
//!     .input(video)
//!     .transform(MediaTransform { width: Some(640), ..Default::default() })
//!     .output(&MediaOutput::mode("frame").time("5s").format("jpg"))
//!     .await?;
//! println!("{} {} bytes", frame.content_type(), frame.media().len());
//! # Ok(()) }
//! ```

use std::fmt;
use std::sync::Arc;

use bytes::Bytes;
use http::{HeaderValue, Method};
use serde::Serialize;
use serde_json::json;

use crate::env::{BindingConfig, Env};
use crate::error::{Error, ErrorKind, Result};
use crate::images::boundary;
use crate::rpc::{Call, read_body, send_ok};
use crate::util;

/// The largest input, 100 MB (Cloudflare's limit).
const MAX_INPUT: usize = 100_000_000;

/// A media error: kind [`ErrorKind::Media`], code `media_<code>`.
fn media_error(binding: Option<&str>, code: u32, message: impl Into<String>) -> Error {
    Error::new(ErrorKind::Media, format!("media_{code}"), message).with_binding(binding)
}

/// `transform`'s options (Cloudflare's `MediaTransformationInputOptions`).
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize)]
pub struct MediaTransform {
    /// `contain`, `cover` or `scale-down`.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub fit: Option<String>,
    /// 10–2000.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub width: Option<u32>,
    /// 10–2000.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub height: Option<u32>,
}

/// `output`'s options (Cloudflare's `MediaTransformationOutputOptions`); `video` by default.
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct MediaOutput {
    /// `video`, `spritesheet`, `frame` or `audio`.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub mode: Option<String>,
    /// Whether a video keeps its audio.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub audio: Option<bool>,
    /// Where to start, like `5s` or `2m`.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub time: Option<String>,
    /// How long, like `5s` or `1m`.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub duration: Option<String>,
    /// A spritesheet's number of images (1–100).
    #[serde(skip_serializing_if = "Option::is_none")]
    pub image_count: Option<u32>,
    /// `jpg` or `png` (frames), `m4a` (audio).
    #[serde(skip_serializing_if = "Option::is_none")]
    pub format: Option<String>,
}

impl MediaOutput {
    /// An output of that mode.
    pub fn mode(mode: impl Into<String>) -> Self {
        Self {
            mode: Some(mode.into()),
            ..Self::default()
        }
    }

    /// Sets where to start.
    #[must_use]
    pub fn time(mut self, time: impl Into<String>) -> Self {
        self.time = Some(time.into());
        self
    }

    /// Sets the format.
    #[must_use]
    pub fn format(mut self, format: impl Into<String>) -> Self {
        self.format = Some(format.into());
        self
    }
}

/// The output of a transformation.
#[derive(Debug, Clone)]
pub struct MediaResult {
    content_type: String,
    data: Bytes,
}

impl MediaResult {
    /// The output's MIME type.
    pub fn content_type(&self) -> &str {
        &self.content_type
    }

    /// The output.
    pub fn media(&self) -> &Bytes {
        &self.data
    }

    /// The output, consuming the result.
    pub fn into_bytes(self) -> Bytes {
        self.data
    }
}

/// Cloudflare's checks of the options (9401).
fn check(binding: Option<&str>, t: &MediaTransform, o: &MediaOutput) -> Result<()> {
    let bad = |m: &str| media_error(binding, 9401, m);
    for (side, v) in [("width", t.width), ("height", t.height)] {
        if v.is_some_and(|v| !(10..=2000).contains(&v)) {
            return Err(bad(&format!("{side} must be 10–2000")));
        }
    }
    if t.fit
        .as_deref()
        .is_some_and(|f| !matches!(f, "contain" | "cover" | "scale-down"))
    {
        return Err(bad("fit must be contain, cover or scale-down"));
    }
    let mode = o.mode.as_deref().unwrap_or("video");
    if !matches!(mode, "video" | "spritesheet" | "frame" | "audio") {
        return Err(bad("mode must be video, frame, spritesheet or audio"));
    }
    if let Some(format) = o.format.as_deref() {
        let ok = match mode {
            "frame" => matches!(format, "jpg" | "png"),
            "audio" => format == "m4a",
            _ => false,
        };
        if !ok {
            return Err(bad("format is jpg or png for frames and m4a for audio"));
        }
    }
    if o.audio == Some(false) && mode == "audio" {
        return Err(bad("audio cannot be false in audio mode"));
    }
    if o.image_count.is_some_and(|n| !(1..=100).contains(&n)) {
        return Err(bad("imageCount must be 1–100"));
    }
    Ok(())
}

/// One input (Cloudflare's `MediaTransformer`); `output` consumes it, so an input is used once,
/// as on Cloudflare.
#[derive(Debug, Clone)]
pub struct MediaTransformer {
    binding: MediaBinding,
    input: Bytes,
    transform: MediaTransform,
}

impl MediaTransformer {
    /// Sets the output's size.
    #[must_use]
    pub fn transform(mut self, transform: MediaTransform) -> Self {
        self.transform = transform;
        self
    }

    /// Runs the transformation: the options are checked, then the input is sent.
    pub async fn output(self, output: &MediaOutput) -> Result<MediaResult> {
        let b = self.binding.b();
        check(b, &self.transform, output)?;
        if self.input.len() > MAX_INPUT {
            return Err(media_error(b, 9402, "the input is larger than 100 MB"));
        }
        let options = json!({ "transform": self.transform, "output": output });
        let boundary = boundary();
        let mut body = Vec::with_capacity(self.input.len() + 512);
        body.extend_from_slice(
            format!("--{boundary}\r\nContent-Disposition: form-data; name=\"options\"\r\nContent-Type: application/json\r\n\r\n{options}\r\n")
                .as_bytes(),
        );
        body.extend_from_slice(
            format!("--{boundary}\r\nContent-Disposition: form-data; name=\"input\"; filename=\"input\"\r\nContent-Type: application/octet-stream\r\n\r\n")
                .as_bytes(),
        );
        body.extend_from_slice(&self.input);
        body.extend_from_slice(format!("\r\n--{boundary}--\r\n").as_bytes());
        let url = format!(
            "{}/v1/media/{}/transform",
            self.binding.env.base_url(b, Some(&self.binding.config))?,
            util::percent_encode(&self.binding.name, &[])
        );
        let mut call = Call::new(Method::POST, url, b);
        call.headers.insert(
            http::header::CONTENT_TYPE,
            HeaderValue::from_str(&format!("multipart/form-data; boundary={boundary}"))
                .map_err(|_| Error::invalid(b, "the content type is not valid"))?,
        );
        call.body = Bytes::from(body).into();
        let response = send_ok(self.binding.env.transport(), call).await?;
        let content_type = response
            .headers()
            .get(http::header::CONTENT_TYPE)
            .and_then(|v| v.to_str().ok())
            .unwrap_or("application/octet-stream")
            .to_string();
        let data = read_body(response, b).await?;
        Ok(MediaResult { content_type, data })
    }
}

/// A media binding (kind `media`), Cloudflare's `env.MEDIA`; cheap to clone.
#[derive(Clone)]
pub struct MediaBinding {
    env: Env,
    name: Arc<str>,
    config: Arc<BindingConfig>,
}

impl fmt::Debug for MediaBinding {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "MediaBinding({:?})", self.name)
    }
}

impl MediaBinding {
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

    /// Starts a transformation of a video (or audio) input.
    pub fn input(&self, media: impl Into<Bytes>) -> MediaTransformer {
        MediaTransformer {
            binding: self.clone(),
            input: media.into(),
            transform: MediaTransform::default(),
        }
    }
}
