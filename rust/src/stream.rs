//! Video streaming (kind `stream`) like Cloudflare's Workers stream binding (opngw ADR-0131 §7).
//!
//! `upload(url)`, `create_direct_upload(…)`, `clip(id, …)`, `videos().list(…)`, `video(id)` with
//! details, update, delete, generate_token, downloads and captions, and `watermarks()`. opngw's
//! control plane hosts the videos; the runner's bindings proxy forwards the calls below
//! `/v1/stream/{name}/` with the environment's stream token. Every failure of a call is an
//! [`ErrorKind::Stream`] error with Cloudflare's class in [`Error::stream_error_name`] and
//! number in [`Error::stream_code`].
//!
//! ```no_run
//! # async fn demo(env: opngw::Env) -> opngw::Result<()> {
//! use opngw::stream::{StreamDirectUploadCreateParams, StreamUrlUploadParams};
//!
//! let stream = env.stream("STREAM")?;
//! let video = stream
//!     .upload("https://example.com/talk.mp4", &StreamUrlUploadParams::default())
//!     .await?;
//! let upload = stream
//!     .create_direct_upload(&StreamDirectUploadCreateParams::new(600))
//!     .await?;
//! let token = stream.video(&video.id).generate_token(&Default::default()).await?;
//! println!("{} {} {token}", video.id, upload.upload_url);
//! # Ok(()) }
//! ```

use std::fmt;
use std::sync::Arc;
use std::time::{SystemTime, UNIX_EPOCH};

use bytes::Bytes;
use http::{HeaderValue, Method};
use serde::{Deserialize, Serialize};
use serde_json::{Map, Value as Json, json};

use crate::env::{BindingConfig, Env};
use crate::error::{Error, ErrorKind, Result};
use crate::images::boundary;
use crate::rpc::{Call, error_of_answer, read_body};
use crate::util;

/// Cloudflare's number of a request refused before a call (`stream_bad_request`).
const BAD_REQUEST: u32 = 10006;

/// A `BadRequestError` the SDK raises before calling.
fn bad_request(binding: Option<&str>, message: impl Into<String>) -> Error {
    let mut e = Error::new(ErrorKind::Stream, "stream_bad_request", message)
        .with_status(400)
        .with_binding(binding);
    e.set_number(BAD_REQUEST);
    e
}

/// A video's processing state.
#[derive(Debug, Clone, Default, PartialEq, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct StreamVideoStatus {
    /// `pendingupload`, `downloading`, `queued`, `inprogress`, `ready` or `error`.
    pub state: String,
    /// The processing step, when there is one.
    pub step: Option<String>,
    /// The percentage done, as text.
    pub pct_complete: Option<String>,
    /// Why processing failed.
    pub error_reason_code: String,
    /// Why processing failed, in words.
    pub error_reason_text: String,
}

/// A video's dimensions.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq, Deserialize)]
#[serde(default)]
pub struct StreamVideoInput {
    /// The width in pixels, when known.
    pub width: Option<u32>,
    /// The height in pixels, when known.
    pub height: Option<u32>,
}

/// A watermark by its id (a video's `watermark`, a direct upload's `watermark`).
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct StreamWatermarkRef {
    /// The watermark profile's id.
    pub id: String,
}

/// A video as the binding returns it.
#[derive(Debug, Clone, Default, PartialEq, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct StreamVideo {
    /// The video's id.
    pub id: String,
    /// The creator given at upload.
    pub creator: Option<String>,
    /// The thumbnail's URL.
    pub thumbnail: String,
    /// Where the thumbnail is taken, 0–1.
    pub thumbnail_timestamp_pct: f64,
    /// Whether the video can be played.
    pub ready_to_stream: bool,
    /// When it became playable (RFC 3339).
    pub ready_to_stream_at: Option<String>,
    /// The processing state.
    pub status: StreamVideoStatus,
    /// User metadata.
    pub meta: Map<String, Json>,
    /// Created (RFC 3339).
    pub created: String,
    /// Last changed (RFC 3339).
    pub modified: String,
    /// When the video is deleted (RFC 3339).
    pub scheduled_deletion: Option<String>,
    /// The size in bytes.
    pub size: u64,
    /// The watch page's URL.
    pub preview: Option<String>,
    /// Origins allowed to embed the video.
    pub allowed_origins: Vec<String>,
    /// Whether playback needs a signed token.
    #[serde(rename = "requireSignedURLs")]
    pub require_signed_urls: Option<bool>,
    /// When the upload finished (RFC 3339).
    pub uploaded: Option<String>,
    /// When a direct upload URL expires (RFC 3339).
    pub upload_expiry: Option<String>,
    /// The largest upload allowed.
    pub max_size_bytes: Option<u64>,
    /// The longest video allowed (-1: no limit).
    pub max_duration_seconds: Option<i64>,
    /// The duration in seconds (-1 while unknown).
    pub duration: f64,
    /// The dimensions.
    pub input: StreamVideoInput,
    /// The HLS manifest's URL.
    pub hls_playback_url: String,
    /// The DASH manifest's URL.
    pub dash_playback_url: String,
    /// The video's watermark.
    pub watermark: Option<StreamWatermarkRef>,
    /// The video this clip was cut from.
    pub clipped_from_id: Option<String>,
}

/// A watermark profile.
#[derive(Debug, Clone, Default, PartialEq, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct StreamWatermark {
    /// The profile's id.
    pub id: String,
    /// The image's size in bytes.
    pub size: u64,
    /// The image's height.
    pub height: u32,
    /// The image's width.
    pub width: u32,
    /// Created (RFC 3339).
    pub created: String,
    /// The URL the image came from.
    pub downloaded_from: Option<String>,
    /// The profile's name.
    pub name: String,
    /// 0–1.
    pub opacity: f64,
    /// The distance from the edges, 0–1.
    pub padding: f64,
    /// The size relative to the video, 0–1.
    pub scale: f64,
    /// `upperRight`, `upperLeft`, `lowerLeft`, `lowerRight` or `center`.
    pub position: String,
}

/// A caption track.
#[derive(Debug, Clone, Default, PartialEq, Eq, Deserialize)]
#[serde(default)]
pub struct StreamCaption {
    /// Whether it was generated (never on opngw).
    pub generated: Option<bool>,
    /// The track's label.
    pub label: String,
    /// The BCP 47 language.
    pub language: String,
    /// `ready`, `inprogress` or `error`.
    pub status: Option<String>,
}

/// One download of a video.
#[derive(Debug, Clone, Default, PartialEq, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct StreamDownload {
    /// 0–100.
    pub percent_complete: f64,
    /// `ready`, `inprogress` or `error`.
    pub status: String,
    /// The file's URL.
    pub url: Option<String>,
}

/// A video's downloads.
#[derive(Debug, Clone, Default, PartialEq, Deserialize)]
#[serde(default)]
pub struct StreamDownloadGetResponse {
    /// The MP4.
    pub default: Option<StreamDownload>,
    /// The audio file (not on opngw).
    pub audio: Option<StreamDownload>,
}

/// `create_direct_upload`'s answer.
#[derive(Debug, Clone, Default, PartialEq, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct StreamDirectUpload {
    /// The one-time upload URL for a client.
    #[serde(rename = "uploadURL")]
    pub upload_url: String,
    /// The new video's id.
    pub id: String,
    /// The watermark the video gets.
    pub watermark: Option<StreamWatermarkRef>,
    /// When the video is deleted (RFC 3339).
    pub scheduled_deletion: Option<String>,
}

/// The settings of `upload` (Cloudflare's `StreamUrlUploadParams`).
#[derive(Debug, Clone, Default, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct StreamUrlUploadParams {
    /// Origins allowed to embed the video.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub allowed_origins: Option<Vec<String>>,
    /// The creator.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub creator: Option<String>,
    /// User metadata.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub meta: Option<Map<String, Json>>,
    /// Whether playback needs a signed token.
    #[serde(rename = "requireSignedURLs", skip_serializing_if = "Option::is_none")]
    pub require_signed_urls: Option<bool>,
    /// When the video is deleted (RFC 3339).
    #[serde(skip_serializing_if = "Option::is_none")]
    pub scheduled_deletion: Option<String>,
    /// Where the thumbnail is taken, 0–1.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub thumbnail_timestamp_pct: Option<f64>,
    /// The longest video allowed.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub max_duration_seconds: Option<u32>,
    /// The watermark profile to apply.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub watermark_id: Option<String>,
}

/// The settings of `create_direct_upload`; `max_duration_seconds` is required.
#[derive(Debug, Clone, Default, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct StreamDirectUploadCreateParams {
    /// The longest video allowed.
    pub max_duration_seconds: u32,
    /// When the upload URL expires (RFC 3339).
    #[serde(skip_serializing_if = "Option::is_none")]
    pub expiry: Option<String>,
    /// The creator.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub creator: Option<String>,
    /// User metadata.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub meta: Option<Map<String, Json>>,
    /// Origins allowed to embed the video.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub allowed_origins: Option<Vec<String>>,
    /// Whether playback needs a signed token.
    #[serde(rename = "requireSignedURLs", skip_serializing_if = "Option::is_none")]
    pub require_signed_urls: Option<bool>,
    /// Where the thumbnail is taken, 0–1.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub thumbnail_timestamp_pct: Option<f64>,
    /// When the video is deleted (RFC 3339).
    #[serde(skip_serializing_if = "Option::is_none")]
    pub scheduled_deletion: Option<String>,
    /// The watermark profile to apply.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub watermark: Option<StreamWatermarkRef>,
}

impl StreamDirectUploadCreateParams {
    /// A direct upload of videos up to `max_duration_seconds` long.
    pub fn new(max_duration_seconds: u32) -> Self {
        Self {
            max_duration_seconds,
            ..Self::default()
        }
    }
}

/// The settings of `video(id).update`.
#[derive(Debug, Clone, Default, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct StreamUpdateVideoParams {
    /// Origins allowed to embed the video.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub allowed_origins: Option<Vec<String>>,
    /// The creator.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub creator: Option<String>,
    /// The longest video allowed.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub max_duration_seconds: Option<u32>,
    /// User metadata.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub meta: Option<Map<String, Json>>,
    /// Whether playback needs a signed token.
    #[serde(rename = "requireSignedURLs", skip_serializing_if = "Option::is_none")]
    pub require_signed_urls: Option<bool>,
    /// When the video is deleted (RFC 3339).
    #[serde(skip_serializing_if = "Option::is_none")]
    pub scheduled_deletion: Option<String>,
    /// Where the thumbnail is taken, 0–1.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub thumbnail_timestamp_pct: Option<f64>,
}

/// The settings of `clip`: the part of the video to keep, plus the new video's settings.
#[derive(Debug, Clone, Default, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct StreamClipParams {
    /// Where the clip starts.
    pub start_time_seconds: f64,
    /// Where the clip ends.
    pub end_time_seconds: f64,
    /// The new video's settings.
    #[serde(flatten)]
    pub params: StreamUrlUploadParams,
}

/// The filter of `videos().list`: times are RFC 3339, comparisons `eq`, `gt`, `gte`, `lt`,
/// `lte`.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct StreamVideosListParams {
    /// At most this many videos (1–1000).
    pub limit: Option<u32>,
    /// Videos created before this time.
    pub before: Option<String>,
    /// The comparison with `before` (default `lt`).
    pub before_comp: Option<String>,
    /// Videos created after this time.
    pub after: Option<String>,
    /// The comparison with `after` (default `gte`).
    pub after_comp: Option<String>,
}

/// A signing key of `generate_token`.
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize)]
pub struct StreamSigningKey {
    /// The key's id.
    pub id: String,
    /// The private key, PEM.
    pub pem: String,
}

/// The options of `generate_token`.
#[derive(Debug, Clone, Default, PartialEq)]
pub struct StreamTokenOptions {
    /// Signs with this key instead of the environment's.
    pub signing_key: Option<StreamSigningKey>,
    /// When the token expires.
    pub expires_at: Option<SystemTime>,
    /// When the token becomes valid.
    pub not_before: Option<SystemTime>,
    /// Whether the token allows downloads.
    pub downloadable: Option<bool>,
    /// Cloudflare's access rules.
    pub access_rules: Option<Vec<Json>>,
    /// Cloudflare's flags.
    pub flags: Option<Json>,
}

/// The settings of `watermarks().generate`.
#[derive(Debug, Clone, Default, PartialEq)]
pub struct StreamWatermarkCreateParams {
    /// The profile's name.
    pub name: Option<String>,
    /// 0–1.
    pub opacity: Option<f64>,
    /// The distance from the edges, 0–1.
    pub padding: Option<f64>,
    /// The size relative to the video, 0–1.
    pub scale: Option<f64>,
    /// `upperRight`, `upperLeft`, `lowerLeft`, `lowerRight` or `center`.
    pub position: Option<String>,
}

fn enc(text: &str) -> String {
    util::percent_encode(text, &[])
}

fn seconds(t: SystemTime) -> i64 {
    match t.duration_since(UNIX_EPOCH) {
        Ok(d) => i64::try_from(d.as_secs()).unwrap_or(i64::MAX),
        Err(e) => -i64::try_from(e.duration().as_secs()).unwrap_or(i64::MAX),
    }
}

/// A stream binding (kind `stream`), Cloudflare's `env.STREAM`; cheap to clone.
#[derive(Clone)]
pub struct StreamBinding {
    env: Env,
    name: Arc<str>,
    config: Arc<BindingConfig>,
}

impl fmt::Debug for StreamBinding {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "StreamBinding({:?})", self.name)
    }
}

impl StreamBinding {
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

    /// One video.
    pub fn video(&self, id: &str) -> StreamVideoHandle {
        StreamVideoHandle {
            binding: self.clone(),
            id: id.to_string(),
        }
    }

    /// The videos (Cloudflare's `videos`).
    pub fn videos(&self) -> StreamVideos {
        StreamVideos {
            binding: self.clone(),
        }
    }

    /// The watermark profiles (Cloudflare's `watermarks`).
    pub fn watermarks(&self) -> StreamWatermarks {
        StreamWatermarks {
            binding: self.clone(),
        }
    }

    /// Copies a video from a URL.
    pub async fn upload(&self, url: &str, params: &StreamUrlUploadParams) -> Result<StreamVideo> {
        let mut body = to_object(params);
        body.insert("url".into(), url.into());
        self.json(Method::POST, "upload", Some(&Json::Object(body)))
            .await
    }

    /// A one-time upload URL for a client.
    pub async fn create_direct_upload(
        &self,
        params: &StreamDirectUploadCreateParams,
    ) -> Result<StreamDirectUpload> {
        if params.max_duration_seconds == 0 {
            return Err(bad_request(self.b(), "maxDurationSeconds is required"));
        }
        self.json(Method::POST, "direct_upload", Some(&json!(params)))
            .await
    }

    /// A new video from part of another (opngw's addition; Cloudflare's REST API has it).
    pub async fn clip(&self, id: &str, params: &StreamClipParams) -> Result<StreamVideo> {
        let mut body = to_object(params);
        body.insert("id".into(), id.into());
        self.json(Method::POST, "clip", Some(&Json::Object(body)))
            .await
    }

    async fn json<T: serde::de::DeserializeOwned>(
        &self,
        method: Method,
        path: &str,
        body: Option<&Json>,
    ) -> Result<T> {
        let body = body.map(|b| {
            (
                "application/json",
                Bytes::from(serde_json::to_vec(b).unwrap_or_default()),
            )
        });
        let data = self.call(method, path, body).await?;
        self.decode(&data)
    }

    fn decode<T: serde::de::DeserializeOwned>(&self, data: &[u8]) -> Result<T> {
        serde_json::from_slice(data).map_err(|e| {
            Error::new(
                ErrorKind::Stream,
                "stream_internal",
                format!("the answer is not the expected JSON: {e}"),
            )
            .with_binding(self.b())
            .with_source(e)
        })
    }

    /// `method /v1/stream/{name}/{path}`: the answer's body; a failure is an
    /// [`ErrorKind::Stream`] error.
    async fn call(&self, method: Method, path: &str, body: Option<(&str, Bytes)>) -> Result<Bytes> {
        let b = self.b();
        let url = format!(
            "{}/v1/stream/{}/{path}",
            self.env.base_url(b, Some(&self.config))?,
            enc(&self.name)
        );
        let mut call = Call::new(method, url, b);
        if let Some((content_type, data)) = body {
            call.headers.insert(
                http::header::CONTENT_TYPE,
                HeaderValue::from_str(content_type)
                    .map_err(|_| Error::invalid(b, "the content type is not valid"))?,
            );
            call.body = data.into();
        }
        let info = call.info();
        let response = self.env.transport().send(call).await?;
        let status = response.status().as_u16();
        if response.status().is_success() {
            return read_body(response, b).await;
        }
        let headers = response.headers().clone();
        let data = read_body(response, b).await.unwrap_or_default();
        let rpc = error_of_answer(status, &headers, &data, &info);
        let mut error = Error::new(ErrorKind::Stream, rpc.code(), rpc.message())
            .with_status(status)
            .with_binding(b);
        let number = serde_json::from_slice::<Json>(&data).ok().and_then(|v| {
            v.get("error")?
                .get("status")?
                .as_u64()
                .and_then(|n| u32::try_from(n).ok())
        });
        if let Some(n) = number {
            error.set_number(n);
        }
        Err(error)
    }
}

fn to_object(value: &impl Serialize) -> Map<String, Json> {
    match serde_json::to_value(value) {
        Ok(Json::Object(map)) => map,
        _ => Map::new(),
    }
}

/// `videos()`: the binding's videos.
#[derive(Debug, Clone)]
pub struct StreamVideos {
    binding: StreamBinding,
}

impl StreamVideos {
    /// The videos, newest first, filtered by creation time.
    pub async fn list(&self, params: &StreamVideosListParams) -> Result<Vec<StreamVideo>> {
        let mut query = Vec::new();
        if let Some(l) = params.limit {
            query.push(format!("limit={l}"));
        }
        for (k, v) in [
            ("before", &params.before),
            ("beforeComp", &params.before_comp),
            ("after", &params.after),
            ("afterComp", &params.after_comp),
        ] {
            if let Some(v) = v {
                query.push(format!("{k}={}", enc(v)));
            }
        }
        let path = if query.is_empty() {
            "videos".to_string()
        } else {
            format!("videos?{}", query.join("&"))
        };
        self.binding.json(Method::GET, &path, None).await
    }
}

/// `video(id)`: one video.
#[derive(Debug, Clone)]
pub struct StreamVideoHandle {
    binding: StreamBinding,
    id: String,
}

impl StreamVideoHandle {
    /// The video's id.
    pub fn id(&self) -> &str {
        &self.id
    }

    fn path(&self, rest: &str) -> String {
        format!("videos/{}{rest}", enc(&self.id))
    }

    /// The video.
    pub async fn details(&self) -> Result<StreamVideo> {
        self.binding.json(Method::GET, &self.path(""), None).await
    }

    /// Changes the video's settings.
    pub async fn update(&self, params: &StreamUpdateVideoParams) -> Result<StreamVideo> {
        self.binding
            .json(Method::POST, &self.path(""), Some(&json!(params)))
            .await
    }

    /// Deletes the video.
    pub async fn delete(&self) -> Result<()> {
        self.binding
            .call(Method::DELETE, &self.path(""), None)
            .await
            .map(drop)
    }

    /// A signed playback token for the video.
    pub async fn generate_token(&self, options: &StreamTokenOptions) -> Result<String> {
        let mut body = Map::new();
        if let Some(k) = &options.signing_key {
            body.insert("signingKey".into(), json!(k));
        }
        if let Some(t) = options.expires_at {
            body.insert("expiresAt".into(), seconds(t).into());
        }
        if let Some(t) = options.not_before {
            body.insert("notBefore".into(), seconds(t).into());
        }
        if let Some(d) = options.downloadable {
            body.insert("downloadable".into(), d.into());
        }
        if let Some(r) = &options.access_rules {
            body.insert("accessRules".into(), json!(r));
        }
        if let Some(f) = &options.flags {
            body.insert("flags".into(), f.clone());
        }
        #[derive(Deserialize)]
        struct Token {
            token: String,
        }
        let t: Token = self
            .binding
            .json(
                Method::POST,
                &self.path("/token"),
                Some(&Json::Object(body)),
            )
            .await?;
        Ok(t.token)
    }

    /// The video's downloads.
    pub fn downloads(&self) -> StreamScopedDownloads {
        StreamScopedDownloads {
            video: self.clone(),
        }
    }

    /// The video's captions.
    pub fn captions(&self) -> StreamScopedCaptions {
        StreamScopedCaptions {
            video: self.clone(),
        }
    }
}

/// `video(id).downloads()`; only the `default` download (the MP4) exists on opngw.
#[derive(Debug, Clone)]
pub struct StreamScopedDownloads {
    video: StreamVideoHandle,
}

impl StreamScopedDownloads {
    /// Starts the download of that type (`default`).
    pub async fn generate(&self, download_type: &str) -> Result<StreamDownloadGetResponse> {
        self.video
            .binding
            .json(
                Method::POST,
                &self.video.path("/downloads"),
                Some(&json!({ "type": download_type })),
            )
            .await
    }

    /// The video's downloads.
    pub async fn get(&self) -> Result<StreamDownloadGetResponse> {
        self.video
            .binding
            .json(Method::GET, &self.video.path("/downloads"), None)
            .await
    }

    /// Removes the download of that type; anything but `default` is a `BadRequestError`.
    pub async fn delete(&self, download_type: &str) -> Result<()> {
        if download_type != "default" {
            return Err(bad_request(
                self.video.binding.b(),
                "only the default (MP4) download exists",
            ));
        }
        self.video
            .binding
            .call(Method::DELETE, &self.video.path("/downloads"), None)
            .await
            .map(drop)
    }
}

/// `video(id).captions()`.
#[derive(Debug, Clone)]
pub struct StreamScopedCaptions {
    video: StreamVideoHandle,
}

impl StreamScopedCaptions {
    fn path(&self, language: &str, rest: &str) -> String {
        self.video
            .path(&format!("/captions/{}{rest}", enc(language)))
    }

    /// Uploads a WebVTT caption for a language.
    pub async fn upload(&self, language: &str, vtt: impl Into<Bytes>) -> Result<StreamCaption> {
        let data = self
            .video
            .binding
            .call(
                Method::PUT,
                &self.path(language, ""),
                Some(("text/vtt", vtt.into())),
            )
            .await?;
        self.video.binding.decode(&data)
    }

    /// Generated captions need AI models opngw does not run: always a `BadRequestError`.
    pub async fn generate(&self, language: &str) -> Result<StreamCaption> {
        self.video
            .binding
            .json(
                Method::POST,
                &self.path(language, "/generate"),
                Some(&json!({})),
            )
            .await
    }

    /// The video's captions, or those of one language.
    pub async fn list(&self, language: Option<&str>) -> Result<Vec<StreamCaption>> {
        let q = language.map_or_else(String::new, |l| format!("?language={}", enc(l)));
        self.video
            .binding
            .json(
                Method::GET,
                &self.video.path(&format!("/captions{q}")),
                None,
            )
            .await
    }

    /// The caption's WebVTT text.
    pub async fn get(&self, language: &str) -> Result<String> {
        let data = self
            .video
            .binding
            .call(Method::GET, &self.path(language, "/vtt"), None)
            .await?;
        Ok(String::from_utf8_lossy(&data).into_owned())
    }

    /// Deletes the caption of a language.
    pub async fn delete(&self, language: &str) -> Result<()> {
        self.video
            .binding
            .call(Method::DELETE, &self.path(language, ""), None)
            .await
            .map(drop)
    }
}

/// `watermarks()`: the binding's watermark profiles.
#[derive(Debug, Clone)]
pub struct StreamWatermarks {
    binding: StreamBinding,
}

impl StreamWatermarks {
    /// A watermark profile from an image (a URL is not supported on opngw: upload the image).
    pub async fn generate(
        &self,
        image: impl Into<Bytes>,
        params: &StreamWatermarkCreateParams,
    ) -> Result<StreamWatermark> {
        let boundary = boundary();
        let mut body = Vec::new();
        let mut part = |name: &str, filename: Option<&str>, data: &[u8]| {
            body.extend_from_slice(format!("--{boundary}\r\n").as_bytes());
            let file = filename.map_or_else(String::new, |f| format!("; filename=\"{f}\""));
            body.extend_from_slice(
                format!("Content-Disposition: form-data; name=\"{name}\"{file}\r\n\r\n").as_bytes(),
            );
            body.extend_from_slice(data);
            body.extend_from_slice(b"\r\n");
        };
        part("file", Some("watermark"), &image.into());
        if let Some(v) = &params.name {
            part("name", None, v.as_bytes());
        }
        for (k, v) in [
            ("opacity", params.opacity),
            ("padding", params.padding),
            ("scale", params.scale),
        ] {
            if let Some(v) = v {
                part(k, None, v.to_string().as_bytes());
            }
        }
        if let Some(v) = &params.position {
            part("position", None, v.as_bytes());
        }
        body.extend_from_slice(format!("--{boundary}--\r\n").as_bytes());
        let content_type = format!("multipart/form-data; boundary={boundary}");
        let data = self
            .binding
            .call(
                Method::POST,
                "watermarks",
                Some((&content_type, body.into())),
            )
            .await?;
        self.binding.decode(&data)
    }

    /// The watermark profiles.
    pub async fn list(&self) -> Result<Vec<StreamWatermark>> {
        self.binding.json(Method::GET, "watermarks", None).await
    }

    /// One watermark profile.
    pub async fn get(&self, id: &str) -> Result<StreamWatermark> {
        self.binding
            .json(Method::GET, &format!("watermarks/{}", enc(id)), None)
            .await
    }

    /// Deletes a watermark profile.
    pub async fn delete(&self, id: &str) -> Result<()> {
        self.binding
            .call(Method::DELETE, &format!("watermarks/{}", enc(id)), None)
            .await
            .map(drop)
    }
}
