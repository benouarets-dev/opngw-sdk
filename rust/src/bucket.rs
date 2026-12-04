//! Bucket bindings (kind `bucket`), shaped like Cloudflare R2 (opngw ADR-0083 and its addendum).
//!
//! ```no_run
//! # async fn demo(env: opngw::Env) -> opngw::Result<()> {
//! use opngw::bucket::{GetOptions, HttpMetadata, PutOptions, Range};
//!
//! let files = env.bucket("files")?;
//! let opts = PutOptions { http_metadata: HttpMetadata { content_type: Some("application/pdf".into()), ..Default::default() }, ..Default::default() };
//! files.put("receipts/1.pdf", b"%PDF-1.7".to_vec(), opts).await?;
//! let object = files.get("receipts/1.pdf", GetOptions { range: Some(Range::from(0).length(1024)), ..Default::default() }).await?;
//! let head = object.body.bytes().await?;
//! # Ok(()) }
//! ```

use std::collections::BTreeMap;
use std::fmt;
use std::sync::Arc;
use std::time::SystemTime;

use http::{HeaderMap, Method};
use serde_json::Value as Json;

use crate::body::{Body, RequestBody};
use crate::env::{BindingConfig, Env};
use crate::error::{Error, Result};
use crate::rpc::{Call, decode_json, read_body, send_ok};
use crate::util;

const MAX_KEY: usize = 1024;
const MAX_METADATA: usize = 2048;
const META_PREFIX: &str = "x-opngw-meta-";

/// The HTTP headers stored with an object (R2's `httpMetadata`).
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct HttpMetadata {
    /// `content-type`.
    pub content_type: Option<String>,
    /// `content-language`.
    pub content_language: Option<String>,
    /// `content-disposition`.
    pub content_disposition: Option<String>,
    /// `content-encoding` (bodies come back as stored, not decoded).
    pub content_encoding: Option<String>,
    /// `cache-control`.
    pub cache_control: Option<String>,
}

impl HttpMetadata {
    /// The metadata as (name, value) headers, e.g. to serve the object.
    pub fn headers(&self) -> Vec<(&'static str, &str)> {
        [
            ("content-type", &self.content_type),
            ("content-language", &self.content_language),
            ("content-disposition", &self.content_disposition),
            ("content-encoding", &self.content_encoding),
            ("cache-control", &self.cache_control),
        ]
        .into_iter()
        .filter_map(|(k, v)| v.as_deref().filter(|v| !v.is_empty()).map(|v| (k, v)))
        .collect()
    }
}

/// Part of an object: `length` bytes from `offset` (`None`: to the end), or the last `suffix`
/// bytes.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub struct Range {
    /// The first byte.
    pub offset: u64,
    /// How many bytes; `None` to the end.
    pub length: Option<u64>,
    /// The last bytes of the object (instead of offset and length).
    pub suffix: Option<u64>,
}

impl Range {
    /// From `offset` to the end.
    pub fn from(offset: u64) -> Self {
        Self {
            offset,
            ..Self::default()
        }
    }

    /// The last `n` bytes.
    pub fn suffix(n: u64) -> Self {
        Self {
            suffix: Some(n),
            ..Self::default()
        }
    }

    /// At most `length` bytes.
    pub fn length(mut self, length: u64) -> Self {
        self.length = Some(length);
        self
    }

    fn header(&self) -> std::result::Result<String, &'static str> {
        if let Some(s) = self.suffix {
            if self.offset != 0 || self.length.is_some() {
                return Err("a suffix range has no offset or length");
            }
            return Ok(format!("bytes=-{s}"));
        }
        match self.length {
            None => Ok(format!("bytes={}-", self.offset)),
            Some(0) => Err("a range has at least one byte"),
            Some(n) => Ok(format!("bytes={}-{}", self.offset, self.offset + n - 1)),
        }
    }
}

/// The part of an object a ranged get returned.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct ObjectRange {
    /// The first byte.
    pub offset: u64,
    /// How many bytes.
    pub length: u64,
}

/// An object's metadata (R2's `R2Object`).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Object {
    /// The key.
    pub key: String,
    /// The whole object's size.
    pub size: u64,
    /// The entity tag without quotes.
    pub etag: String,
    /// The entity tag in quotes, as the `ETag` header.
    pub http_etag: String,
    /// When it was stored (to the second for get/head; milliseconds in lists).
    pub uploaded: Option<SystemTime>,
    /// The stored HTTP headers (not filled in by list).
    pub http_metadata: HttpMetadata,
    /// The `x-opngw-meta-<name>` values, names in lower case (not filled in by list).
    pub custom_metadata: BTreeMap<String, String>,
    /// The part a ranged get returned; `None` for the whole object.
    pub range: Option<ObjectRange>,
    /// The object's version (opngw ADR-0107), from get, head and put once the bucket has had
    /// versioning; `None` otherwise (and in lists).
    pub version_id: Option<String>,
}

/// An object with its streamed body (R2's `R2ObjectBody`).
#[derive(Debug)]
pub struct ObjectBody {
    /// The metadata.
    pub object: Object,
    /// The content (or the requested range of it), streamed.
    pub body: Body,
}

impl std::ops::Deref for ObjectBody {
    type Target = Object;
    fn deref(&self) -> &Object {
        &self.object
    }
}

/// Conditions and range of [`Bucket::get`] (R2's `onlyIf` and `range`).
#[derive(Debug, Clone, Default)]
pub struct GetOptions {
    /// Part of the object.
    pub range: Option<Range>,
    /// Reads that version of the object instead of the current one (opngw ADR-0107).
    pub version_id: Option<String>,
    /// Only if the entity tag matches (`*`: any) — else [`ErrorKind::PreconditionFailed`](crate::ErrorKind::PreconditionFailed).
    pub if_match: Option<String>,
    /// Only if the entity tag differs — else [`ErrorKind::NotModified`](crate::ErrorKind::NotModified).
    pub if_none_match: Option<String>,
    /// Only if stored at or before this time (to the second) — else `PreconditionFailed`.
    pub uploaded_before: Option<SystemTime>,
    /// Only if stored after this time (to the second) — else `NotModified`.
    pub uploaded_after: Option<SystemTime>,
}

/// Metadata and conditions of [`Bucket::put`].
#[derive(Debug, Clone, Default)]
pub struct PutOptions {
    /// The HTTP headers stored with the object.
    pub http_metadata: HttpMetadata,
    /// Custom metadata (`x-opngw-meta-*`): HTTP token names, printable ASCII values, at most
    /// 2 KiB of names and values together.
    pub custom_metadata: BTreeMap<String, String>,
    /// Only if the current object's entity tag matches (`*`: an object exists).
    pub if_match: Option<String>,
    /// Only if it does not match (`*`: no object exists).
    pub if_none_match: Option<String>,
    /// Only if the current object was stored at or before this time (an object must exist).
    pub uploaded_before: Option<SystemTime>,
    /// Only if the current object was stored after this time (an object must exist).
    pub uploaded_after: Option<SystemTime>,
}

/// A listing's filters (R2's `list` options).
#[derive(Debug, Clone, Default)]
pub struct ListOptions {
    /// Only keys with this prefix.
    pub prefix: Option<String>,
    /// Groups keys up to the delimiter into `delimited_prefixes` ("folders").
    pub delimiter: Option<String>,
    /// Continues a listing.
    pub cursor: Option<String>,
    /// 1–1000 per page (default 1000).
    pub limit: Option<u32>,
}

/// One page of a bucket's objects.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Listing {
    /// The objects of the page.
    pub objects: Vec<Object>,
    /// Common prefixes up to the delimiter.
    pub delimited_prefixes: Vec<String>,
    /// Whether more pages follow.
    pub truncated: bool,
    /// Continues the listing while `truncated`.
    pub cursor: Option<String>,
}

/// Filters of [`Bucket::list_versions`].
#[derive(Debug, Clone, Default)]
pub struct ListVersionsOptions {
    /// Only keys with this prefix.
    pub prefix: Option<String>,
    /// Continues a listing.
    pub cursor: Option<String>,
    /// 1–1000 keys per page (default 1000): a page ends after a key's last version.
    pub limit: Option<u32>,
}

/// One version of an object in a listing, or a delete marker.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ObjectVersion {
    /// The key.
    pub key: String,
    /// The version; `"null"` in a bucket that never had versioning.
    pub version_id: String,
    /// Marks the current version of its key.
    pub latest: bool,
    /// Marks a delete of a versioned bucket (no size, no entity tag).
    pub delete_marker: bool,
    /// The size (0 for a delete marker).
    pub size: u64,
    /// The entity tag without quotes (empty for a delete marker).
    pub etag: String,
    /// When it was stored.
    pub uploaded: Option<SystemTime>,
}

/// One page of [`Bucket::list_versions`].
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct VersionListing {
    /// The versions by key, newest first within a key.
    pub versions: Vec<ObjectVersion>,
    /// Whether more pages follow.
    pub truncated: bool,
    /// Continues the listing while `truncated`.
    pub cursor: Option<String>,
}

const VERSION_HEADER: &str = "x-opngw-version-id";

/// A bucket binding, like R2. Cheap to clone.
#[derive(Clone)]
pub struct Bucket {
    env: Env,
    name: Arc<str>,
    config: Arc<BindingConfig>,
}

impl fmt::Debug for Bucket {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "Bucket({:?})", self.name)
    }
}

fn quote_etag(etag: &str) -> String {
    if etag == "*" || etag.starts_with('"') || etag.starts_with("W/\"") {
        etag.to_string()
    } else {
        format!("\"{etag}\"")
    }
}

fn header_str<'a>(headers: &'a HeaderMap, name: &str) -> Option<&'a str> {
    headers.get(name).and_then(|v| v.to_str().ok())
}

pub(crate) fn object_from_headers(key: &str, headers: &HeaderMap) -> Object {
    let etag = header_str(headers, "etag").unwrap_or_default();
    let etag = etag
        .strip_prefix("W/")
        .unwrap_or(etag)
        .trim_matches('"')
        .to_string();
    let text = |name: &str| header_str(headers, name).map(str::to_string);
    let mut size = header_str(headers, "content-length")
        .and_then(|v| v.parse().ok())
        .unwrap_or(0);
    let mut range = None;
    if let Some(cr) = header_str(headers, "content-range").and_then(|v| v.strip_prefix("bytes ")) {
        if let Some((span, total)) = cr.split_once('/') {
            if let Some((a, b)) = span.split_once('-') {
                if let (Ok(a), Ok(b)) = (a.parse::<u64>(), b.parse::<u64>()) {
                    range = Some(ObjectRange {
                        offset: a,
                        length: b - a + 1,
                    });
                    if let Ok(t) = total.parse() {
                        size = t;
                    }
                }
            }
        }
    }
    let custom_metadata = headers
        .iter()
        .filter_map(|(k, v)| {
            let name = k.as_str().strip_prefix(META_PREFIX)?;
            Some((name.to_string(), v.to_str().ok()?.to_string()))
        })
        .collect();
    Object {
        key: key.to_string(),
        size,
        http_etag: format!("\"{etag}\""),
        etag,
        uploaded: header_str(headers, "last-modified").and_then(util::parse_http_date),
        http_metadata: HttpMetadata {
            content_type: text("content-type"),
            content_language: text("content-language"),
            content_disposition: text("content-disposition"),
            content_encoding: text("content-encoding"),
            cache_control: text("cache-control"),
        },
        custom_metadata,
        range,
        version_id: text(VERSION_HEADER).filter(|v| !v.is_empty()),
    }
}

fn is_token(name: &str) -> bool {
    !name.is_empty()
        && name
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b"!#$%&'*+-.^_`|~".contains(&b))
}

impl Bucket {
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

    fn object_url(&self, key: &str) -> Result<String> {
        self.version_url(key, None)
    }

    /// The URL of one version of an object (`None`: the current one).
    fn version_url(&self, key: &str, version: Option<&str>) -> Result<String> {
        if key.is_empty() || key.len() > MAX_KEY {
            return Err(Error::invalid(
                self.b(),
                format!("an object key has 1 to {MAX_KEY} bytes"),
            ));
        }
        Ok(format!(
            "{}/v1/buckets/{}/objects/{}{}",
            self.env.base_url(self.b(), Some(&self.config))?,
            util::percent_encode(&self.name, &[]),
            util::percent_encode(key, b"/"),
            util::query(&[("version_id", version.map(str::to_string))])
        ))
    }

    fn conditions(
        &self,
        mut call: Call,
        if_match: &Option<String>,
        if_none_match: &Option<String>,
        before: Option<SystemTime>,
        after: Option<SystemTime>,
    ) -> Result<Call> {
        if let Some(e) = if_match.as_deref().filter(|e| !e.is_empty()) {
            call = call.header("if-match", &quote_etag(e))?;
        }
        if let Some(e) = if_none_match.as_deref().filter(|e| !e.is_empty()) {
            call = call.header("if-none-match", &quote_etag(e))?;
        }
        if let Some(t) = before {
            call = call.header("if-unmodified-since", &util::http_date(t))?;
        }
        if let Some(t) = after {
            call = call.header("if-modified-since", &util::http_date(t))?;
        }
        Ok(call)
    }

    /// The object with a streamed body.
    ///
    /// Fails with [`ErrorKind::ObjectNotFound`](crate::ErrorKind::ObjectNotFound) for a missing
    /// object, `RangeNotSatisfiable` (with [`Error::size`]) for a range outside it,
    /// `PreconditionFailed` when `if_match` or `uploaded_before` does not hold and `NotModified`
    /// when `if_none_match` or `uploaded_after` does not (an entity tag condition wins over the
    /// date of its side, RFC 9110) — like Go and Python; R2 and TypeScript return the metadata
    /// without a body instead.
    ///
    /// With `version_id`, it reads that version (opngw ADR-0107); a missing version, or one that
    /// is a delete marker, is `ObjectNotFound`.
    pub async fn get(&self, key: &str, options: GetOptions) -> Result<ObjectBody> {
        let version = options.version_id.as_deref().filter(|v| !v.is_empty());
        let mut call = Call::new(Method::GET, self.version_url(key, version)?, self.b());
        call.object = true;
        if let Some(r) = &options.range {
            call = call.header(
                "range",
                &r.header().map_err(|e| Error::invalid(self.b(), e))?,
            )?;
        }
        call = self.conditions(
            call,
            &options.if_match,
            &options.if_none_match,
            options.uploaded_before,
            options.uploaded_after,
        )?;
        let response = send_ok(self.env.transport(), call).await?;
        let object = object_from_headers(key, response.headers());
        Ok(ObjectBody {
            object,
            body: Body::new(response.into_body(), self.b()),
        })
    }

    /// The object's metadata; [`ErrorKind::ObjectNotFound`](crate::ErrorKind::ObjectNotFound)
    /// for a missing object.
    pub async fn head(&self, key: &str) -> Result<Object> {
        self.head_at(key, None).await
    }

    /// The metadata of one version of the object (opngw ADR-0107). A missing version, or one
    /// that is a delete marker, is [`ErrorKind::ObjectNotFound`](crate::ErrorKind::ObjectNotFound).
    pub async fn head_version(&self, key: &str, version_id: &str) -> Result<Object> {
        self.head_at(key, Some(version_id).filter(|v| !v.is_empty()))
            .await
    }

    async fn head_at(&self, key: &str, version: Option<&str>) -> Result<Object> {
        let mut call = Call::new(Method::HEAD, self.version_url(key, version)?, self.b());
        call.object = true;
        let response = send_ok(self.env.transport(), call).await?;
        Ok(object_from_headers(key, response.headers()))
    }

    /// Stores an object (at most 5 GiB): bytes, text, or a stream ([`RequestBody::stream`],
    /// [`RequestBody::reader`]); a stream with a length goes in one request, without one chunked
    /// (the proxy then stores a long body in parts of 8 MiB).
    ///
    /// Conditions refer to the object the upload replaces (R2's `onlyIf`). When one does not
    /// hold, nothing is stored and the error is
    /// [`ErrorKind::PreconditionFailed`](crate::ErrorKind::PreconditionFailed), also when the
    /// object changes meanwhile. A conditional upload sends `Expect: 100-continue` and
    /// `Connection: close`: the proxy answers a failed condition before reading the body and
    /// closes the connection, and the body is only sent after "100 Continue".
    pub async fn put(
        &self,
        key: &str,
        body: impl Into<RequestBody>,
        options: PutOptions,
    ) -> Result<Object> {
        let mut call = Call::new(Method::PUT, self.object_url(key)?, self.b());
        for (k, v) in options.http_metadata.headers() {
            call.headers.insert(
                http::HeaderName::from_static(k),
                http::HeaderValue::from_str(v).map_err(|_| {
                    Error::invalid(self.b(), format!("the value of {k} is not valid"))
                })?,
            );
        }
        let mut total = 0;
        let mut custom = BTreeMap::new();
        for (name, value) in &options.custom_metadata {
            if !is_token(name) {
                return Err(Error::invalid(
                    self.b(),
                    format!("metadata name {name:?} is not an HTTP token"),
                ));
            }
            if !value.bytes().all(|b| (0x20..0x7f).contains(&b)) || value.trim() != value {
                return Err(Error::invalid(
                    self.b(),
                    format!(
                        "metadata value of {name:?} is printable ASCII without surrounding spaces"
                    ),
                ));
            }
            let lower = name.to_ascii_lowercase();
            call.headers.insert(
                http::HeaderName::from_bytes(format!("{META_PREFIX}{lower}").as_bytes())
                    .map_err(|_| Error::invalid(self.b(), "invalid metadata name"))?,
                http::HeaderValue::from_str(value)
                    .map_err(|_| Error::invalid(self.b(), "invalid metadata value"))?,
            );
            total += name.len() + value.len();
            custom.insert(lower, value.clone());
        }
        if total > MAX_METADATA {
            return Err(Error::too_large(
                self.b(),
                "custom metadata has at most 2 KiB of names and values",
            ));
        }
        call = self.conditions(
            call,
            &options.if_match,
            &options.if_none_match,
            options.uploaded_before,
            options.uploaded_after,
        )?;
        call.expect_continue = options.if_match.is_some()
            || options.if_none_match.is_some()
            || options.uploaded_before.is_some()
            || options.uploaded_after.is_some();
        call.body = body.into();
        let response = send_ok(self.env.transport(), call).await?;
        let header_version = header_str(response.headers(), VERSION_HEADER)
            .filter(|v| !v.is_empty())
            .map(str::to_string);
        let stored: Json = decode_json(response, self.b()).await?;
        let version_id = match stored.get("version_id") {
            Some(Json::String(v)) => Some(v.clone()).filter(|v| !v.is_empty()),
            _ => header_version,
        };
        let etag = stored
            .get("etag")
            .and_then(Json::as_str)
            .unwrap_or_default()
            .trim_matches('"')
            .to_string();
        let size = match stored.get("size") {
            Some(Json::Number(n)) => n.as_u64().unwrap_or(0),
            Some(Json::String(s)) => s.parse().unwrap_or(0),
            _ => 0,
        };
        Ok(Object {
            key: stored
                .get("key")
                .and_then(Json::as_str)
                .unwrap_or(key)
                .to_string(),
            size,
            http_etag: format!("\"{etag}\""),
            etag,
            uploaded: Some(SystemTime::now()),
            http_metadata: options.http_metadata,
            custom_metadata: custom,
            range: None,
            version_id,
        })
    }

    /// Deletes objects; missing objects are not an error.
    pub async fn delete<I, K>(&self, keys: I) -> Result<()>
    where
        I: IntoIterator<Item = K>,
        K: AsRef<str>,
    {
        let urls = keys
            .into_iter()
            .map(|k| self.object_url(k.as_ref()))
            .collect::<Result<Vec<_>>>()?;
        for url in urls {
            let response = send_ok(
                self.env.transport(),
                Call::new(Method::DELETE, url, self.b()),
            )
            .await?;
            read_body(response, self.b()).await?;
        }
        Ok(())
    }

    /// Removes one version of an object for good (opngw ADR-0107); the newest remaining version
    /// becomes current. A missing version is not an error; removing a delete marker brings the
    /// object back.
    pub async fn delete_version(&self, key: &str, version_id: &str) -> Result<()> {
        if version_id.is_empty() {
            return Err(Error::invalid(
                self.b(),
                "a version id is needed; delete removes the current object",
            ));
        }
        let url = self.version_url(key, Some(version_id))?;
        let response = send_ok(
            self.env.transport(),
            Call::new(Method::DELETE, url, self.b()),
        )
        .await?;
        read_body(response, self.b()).await?;
        Ok(())
    }

    /// One page of every version and delete marker of the bucket's objects (opngw ADR-0107);
    /// continue with `cursor` while `truncated`. A bucket without versioning lists its objects
    /// with the version `"null"`.
    pub async fn list_versions(&self, options: &ListVersionsOptions) -> Result<VersionListing> {
        if let Some(l) = options.limit {
            if !(1..=1000).contains(&l) {
                return Err(Error::invalid(self.b(), "limit must be between 1 and 1000"));
            }
        }
        let url = format!(
            "{}/v1/buckets/{}/versions{}",
            self.env.base_url(self.b(), Some(&self.config))?,
            util::percent_encode(&self.name, &[]),
            util::query(&[
                ("prefix", options.prefix.clone()),
                ("cursor", options.cursor.clone()),
                ("limit", options.limit.map(|l| l.to_string())),
            ])
        );
        let response = send_ok(self.env.transport(), Call::new(Method::GET, url, self.b())).await?;
        let page: Json = decode_json(response, self.b()).await?;
        let text = |v: &Json, name: &str| {
            v.get(name)
                .and_then(Json::as_str)
                .unwrap_or_default()
                .to_string()
        };
        let versions = page
            .get("versions")
            .and_then(Json::as_array)
            .map(|versions| {
                versions
                    .iter()
                    .map(|v| ObjectVersion {
                        key: text(v, "key"),
                        version_id: text(v, "version_id"),
                        latest: v.get("latest").and_then(Json::as_bool).unwrap_or(false),
                        delete_marker: v
                            .get("delete_marker")
                            .and_then(Json::as_bool)
                            .unwrap_or(false),
                        size: match v.get("size") {
                            Some(Json::Number(n)) => n.as_u64().unwrap_or(0),
                            Some(Json::String(s)) => s.parse().unwrap_or(0),
                            _ => 0,
                        },
                        etag: text(v, "etag").trim_matches('"').to_string(),
                        uploaded: v
                            .get("uploaded")
                            .and_then(Json::as_str)
                            .and_then(util::parse_iso),
                    })
                    .collect()
            })
            .unwrap_or_default();
        Ok(VersionListing {
            versions,
            truncated: page
                .get("truncated")
                .and_then(Json::as_bool)
                .unwrap_or(false),
            cursor: page
                .get("cursor")
                .and_then(Json::as_str)
                .filter(|c| !c.is_empty())
                .map(str::to_string),
        })
    }

    /// One page of objects; continue with `cursor`.
    pub async fn list(&self, options: &ListOptions) -> Result<Listing> {
        if let Some(l) = options.limit {
            if !(1..=1000).contains(&l) {
                return Err(Error::invalid(self.b(), "limit must be between 1 and 1000"));
            }
        }
        let url = format!(
            "{}/v1/buckets/{}/objects{}",
            self.env.base_url(self.b(), Some(&self.config))?,
            util::percent_encode(&self.name, &[]),
            util::query(&[
                ("prefix", options.prefix.clone()),
                ("delimiter", options.delimiter.clone()),
                ("cursor", options.cursor.clone()),
                ("limit", options.limit.map(|l| l.to_string())),
            ])
        );
        let response = send_ok(self.env.transport(), Call::new(Method::GET, url, self.b())).await?;
        let page: Json = decode_json(response, self.b()).await?;
        let objects = page
            .get("objects")
            .and_then(Json::as_array)
            .map(|objects| {
                objects
                    .iter()
                    .map(|o| {
                        let etag = o
                            .get("etag")
                            .and_then(Json::as_str)
                            .unwrap_or_default()
                            .trim_matches('"');
                        Object {
                            key: o
                                .get("key")
                                .and_then(Json::as_str)
                                .unwrap_or_default()
                                .to_string(),
                            size: o.get("size").and_then(Json::as_u64).unwrap_or(0),
                            etag: etag.to_string(),
                            http_etag: format!("\"{etag}\""),
                            uploaded: o
                                .get("uploaded")
                                .and_then(Json::as_str)
                                .and_then(util::parse_iso),
                            http_metadata: HttpMetadata::default(),
                            custom_metadata: BTreeMap::new(),
                            range: None,
                            version_id: None,
                        }
                    })
                    .collect()
            })
            .unwrap_or_default();
        Ok(Listing {
            objects,
            delimited_prefixes: page
                .get("prefixes")
                .and_then(Json::as_array)
                .map(|p| {
                    p.iter()
                        .filter_map(|x| x.as_str().map(str::to_string))
                        .collect()
                })
                .unwrap_or_default(),
            truncated: page
                .get("truncated")
                .and_then(Json::as_bool)
                .unwrap_or(false),
            cursor: page
                .get("cursor")
                .and_then(Json::as_str)
                .filter(|c| !c.is_empty())
                .map(str::to_string),
        })
    }

    /// Every object, page by page (`limit` per page), starting at `cursor`:
    /// `while let Some(o) = all.next().await? { … }`.
    pub fn list_all(&self, options: ListOptions) -> ListAll {
        ListAll {
            bucket: self.clone(),
            options,
            page: Vec::new().into_iter(),
            done: false,
        }
    }
}

/// Iterates over every object of a listing, fetching page after page.
#[derive(Debug)]
pub struct ListAll {
    bucket: Bucket,
    options: ListOptions,
    page: std::vec::IntoIter<Object>,
    done: bool,
}

impl ListAll {
    /// The next object; `None` after the last one.
    pub async fn next(&mut self) -> Result<Option<Object>> {
        loop {
            if let Some(o) = self.page.next() {
                return Ok(Some(o));
            }
            if self.done {
                return Ok(None);
            }
            let page = self.bucket.list(&self.options).await?;
            self.done = !page.truncated || page.cursor.is_none();
            self.options.cursor = page.cursor;
            self.page = page.objects.into_iter();
        }
    }

    /// Every remaining object.
    pub async fn collect(mut self) -> Result<Vec<Object>> {
        let mut out = Vec::new();
        while let Some(o) = self.next().await? {
            out.push(o);
        }
        Ok(out)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ranges_and_headers() {
        assert_eq!(Range::from(6).header().unwrap(), "bytes=6-");
        assert_eq!(
            Range::from(0).length(1024).header().unwrap(),
            "bytes=0-1023"
        );
        assert_eq!(Range::suffix(4).header().unwrap(), "bytes=-4");
        assert!(Range::from(1).length(0).header().is_err());
        assert!(
            Range {
                offset: 1,
                suffix: Some(2),
                length: None
            }
            .header()
            .is_err()
        );
        assert_eq!(quote_etag("abc"), "\"abc\"");
        assert_eq!(quote_etag("*"), "*");
        assert_eq!(quote_etag("W/\"x\""), "W/\"x\"");
        let mut h = HeaderMap::new();
        h.insert("etag", "\"e1\"".parse().unwrap());
        h.insert("content-length", "5".parse().unwrap());
        h.insert("content-range", "bytes 6-10/11".parse().unwrap());
        h.insert(
            "last-modified",
            "Sun, 06 Nov 1994 08:49:37 GMT".parse().unwrap(),
        );
        h.insert("x-opngw-meta-owner", "ada".parse().unwrap());
        h.insert("content-type", "text/plain".parse().unwrap());
        let o = object_from_headers("k", &h);
        assert_eq!(
            (o.size, o.etag.as_str(), o.http_etag.as_str()),
            (11, "e1", "\"e1\"")
        );
        assert_eq!(
            o.range,
            Some(ObjectRange {
                offset: 6,
                length: 5
            })
        );
        assert_eq!(o.custom_metadata["owner"], "ada");
        assert_eq!(o.uploaded, Some(util::from_unix_secs(784_111_777)));
        assert_eq!(
            o.http_metadata.headers(),
            vec![("content-type", "text/plain")]
        );
        assert!(is_token("trace-id") && !is_token("a b") && !is_token(""));
    }
}
