//! opngw SDK for Rust: bindings to the data services of an application's environment.
//!
//! The runner injects `OPNGW_BINDINGS_URL` and `OPNGW_BINDINGS` into every component; this crate
//! speaks the bindings RPC (version 1) of opngw's ADR-0083 to the host's bindings proxy, async on
//! tokio:
//!
//! ```no_run
//! # async fn demo() -> opngw::Result<()> {
//! use opngw::{Env, workflow_binding::CreateOptions};
//!
//! let env = Env::from_env()?;
//! let carts = env.sqlite("cache")?.prepare("select * from carts where id = ?").bind(7).all().await?;
//! env.bucket("files")?.put("receipts/7.pdf", b"%PDF".to_vec(), Default::default()).await?;
//! env.kv("config")?.put("flags", r#"{"beta":true}"#, Default::default()).await?;
//! env.queue("jobs")?.send_json(&serde_json::json!({"order": 7})).await?;
//! env.workflow("checkout")?.create(CreateOptions::id("order-7")).await?;
//! env.email("mail")?.send(opngw::EmailMessageBuilder::new("noreply@example.com", "Hi").to("ada@example.org").text("Hello")).await?;
//! let dsn = env.postgres("db")?.connection_string(opngw::postgres::Role::App).await?;
//! let found = env.vectorize("docs")?.query(&[0.1, 0.2, 0.3], &Default::default()).await?;
//! let html = env.browser("browser")?.content(&serde_json::json!({ "url": "https://example.com" })).await?;
//! # Ok(()) }
//! ```
//!
//! [`Invocations`] answers cron fires, queue batches and workflow calls (framework-neutral, and
//! as a tower layer with the feature `tower`); [`workflows`] runs durable workflows.
//!
//! Errors are [`Error`]s whose [`kind`](Error::kind) is the category of the RPC code, as Go's
//! `errors.Is` sentinels and Python's exception classes.
#![warn(missing_docs)]

pub mod analytics_engine;
pub mod body;
pub mod browser;
pub mod bucket;
#[cfg(feature = "caller-identity")]
pub mod caller_identity;
mod components;
pub mod database_change;
#[cfg(feature = "dev")]
pub mod dev;
pub mod durable_object;
pub mod email;
pub mod email_binding;
mod env;
mod error;
#[cfg(feature = "identity")]
pub mod identity;
pub mod images;
pub mod invocations;
pub mod kv;
pub mod media;
#[cfg(feature = "mtls")]
pub mod mtls;
#[cfg(feature = "objects")]
pub mod objects;
pub mod postgres;
pub mod queue;
pub mod realtime;
pub mod realtime_changes;
mod realtime_websocket;
mod rpc;
pub mod service;
pub mod sqlite;
pub mod stream;
#[cfg(feature = "tower")]
pub mod tower;
mod util;
pub mod vectorize;
pub mod workflow_binding;
pub mod workflows;

pub use crate::analytics_engine::{AnalyticsEngineDataset, Blob, DataPoint};
pub use crate::body::{Body, RequestBody};
pub use crate::browser::{
    Browser, BrowserHistoryEntry, BrowserLimits, BrowserSession, LiveView, LiveViewOptions,
    QuickActionResponse, ScrapeResult, ScrapedAttribute, ScrapedElement,
};
pub use crate::components::{Component, component, components, parse_components};
pub use crate::database_change::{DatabaseChange, DatabaseChangeType, DatabaseEngine};
pub use crate::durable_object::{DurableObjectId, DurableObjectNamespace, DurableObjectStub};
pub use crate::email::{EmailAttachment, EmailAuth, EmailMessage, EmailReply};
#[allow(deprecated)]
pub use crate::email_binding::{
    Attachment, Disposition, EmailAddress, EmailBinding, EmailEvent, EmailMessageBuilder,
    EmailSendResult, EmailStatus, OutgoingAttachment, OutgoingEmail, OutgoingMessage, RawEmail,
};
pub use crate::env::{BindingConfig, Env, EnvBuilder, KINDS, parse_bindings, password_variable};
pub use crate::error::{BoxError, Error, ErrorKind, OptionalExt, Result};
pub use crate::images::{
    ImageDrawOptions, ImageDrawSource, ImageInfo, ImageOutput, ImageResult, ImageTransform,
    ImageTransformer, ImagesBinding,
};
pub use crate::invocations::{InvocationResponse, Invocations, ScheduledController, is_invocation};
pub use crate::media::{MediaBinding, MediaOutput, MediaResult, MediaTransform, MediaTransformer};
#[cfg(feature = "identity")]
pub use crate::postgres::identity_claims;
pub use crate::postgres::{CLAIMS_SETTING, claims_statement};
pub use crate::realtime::{ChangesToken, RealtimeBinding};
pub use crate::realtime_changes::{
    PostgresChangesFilter, RealtimeChangesError, RealtimeChannel, RealtimeChannelOptions,
    RealtimeChannelStatus, RealtimeClient, RealtimeClientOptions, RealtimeClose, RealtimeSocket,
    RealtimeSystemNotice, RealtimeVsn,
};
pub use crate::stream::{
    StreamBinding, StreamCaption, StreamClipParams, StreamDirectUpload,
    StreamDirectUploadCreateParams, StreamDownload, StreamDownloadGetResponse,
    StreamScopedCaptions, StreamScopedDownloads, StreamSigningKey, StreamTokenOptions,
    StreamUpdateVideoParams, StreamUrlUploadParams, StreamVideo, StreamVideoHandle,
    StreamVideoInput, StreamVideoStatus, StreamVideos, StreamVideosListParams, StreamWatermark,
    StreamWatermarkCreateParams, StreamWatermarkRef, StreamWatermarks,
};
pub use crate::vectorize::{
    ReturnMetadata, Vector, VectorIndexInfo, VectorMatch, VectorMatches, VectorMutation,
    VectorQuery, VectorizeIndex,
};
pub use ::http;
pub use bytes::Bytes;

/// The crate's version (the same for npm, PyPI, crates.io and the Go module).
pub const VERSION: &str = env!("CARGO_PKG_VERSION");
