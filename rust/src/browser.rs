//! Headless browsers (kind `browser`) like Cloudflare Browser Rendering (opngw ADR-0130).
//!
//! Sessions of a Chromium on the environment's runners, reached over the Chrome DevTools
//! Protocol (chromiumoxide, `fantoccini` or any CDP client on [`Browser::websocket_url`]), and
//! the quick actions (content, screenshot, pdf, markdown, snapshot, scrape, json, links,
//! accessibilityTree) with Cloudflare's bodies and answers.
//!
//! ```no_run
//! # async fn demo(env: opngw::Env) -> opngw::Result<()> {
//! let browser = env.browser("browser")?;
//! let session = browser.acquire(None).await?;
//! let ws = browser.websocket_url(&session)?; // a CDP client connects here
//! let html = browser.content(&serde_json::json!({ "url": "https://example.com" })).await?;
//! # Ok(()) }
//! ```

use std::fmt;
use std::sync::Arc;
use std::time::Duration;

use bytes::Bytes;
use http::{HeaderMap, Method};
use serde::Deserialize;
use serde_json::{Map, Value as Json};

use crate::env::{BindingConfig, Env};
use crate::error::{Error, ErrorKind, Result};
use crate::rpc::{
    Call, decode_json, error_of_answer, kind_of_status, read_body, retry_after_of, send_ok,
};
use crate::util;

/// The shortest keep-alive of [`Browser::acquire`].
pub const BROWSER_MIN_KEEP_ALIVE: Duration = Duration::from_secs(10);
/// The longest keep-alive of [`Browser::acquire`].
pub const BROWSER_MAX_KEEP_ALIVE: Duration = Duration::from_secs(20 * 60);

/// A signed Live View URL of a session (opngw ADR-0130 L2, Cloudflare's `getLiveView` shape):
/// the console's page that shows it; treat it as a credential.
#[derive(Debug, Clone, PartialEq, Eq, Deserialize)]
#[serde(rename_all = "camelCase")]
#[non_exhaustive]
pub struct LiveView {
    /// The console's Live View page.
    pub live_view_url: String,
    /// The same URL (Cloudflare's name).
    pub devtools_frontend_url: String,
    /// Milliseconds since the epoch until which it may be used to connect.
    pub expires_at: u64,
}

/// Which target and how a Live View URL lets its holder watch.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct LiveViewOptions {
    /// The page to show first; `None`: the session's first page.
    pub target_id: Option<String>,
    /// Input allowed (audited); otherwise view only.
    pub interactive: bool,
    /// How long the URL may be used to connect (`None`: 5 minutes; at most an hour).
    pub expires_in: Option<Duration>,
}

/// An open session; times in milliseconds since the epoch.
#[derive(Debug, Clone, PartialEq, Eq, Deserialize)]
#[serde(rename_all = "camelCase")]
#[non_exhaustive]
pub struct BrowserSession {
    /// The session's id.
    pub session_id: String,
    /// When it started.
    #[serde(default)]
    pub start_time: i64,
    /// The connected client, if any.
    #[serde(default)]
    pub connection_id: Option<String>,
    /// When the client connected.
    #[serde(default)]
    pub connection_start_time: Option<i64>,
}

/// A recent session that has ended.
#[derive(Debug, Clone, PartialEq, Eq, Deserialize)]
#[serde(rename_all = "camelCase")]
#[non_exhaustive]
pub struct BrowserHistoryEntry {
    /// The session's id.
    pub session_id: String,
    /// When it started.
    #[serde(default)]
    pub start_time: i64,
    /// When it ended.
    #[serde(default)]
    pub end_time: i64,
    /// Why it ended (Cloudflare's numbers).
    #[serde(default)]
    pub close_reason: i64,
    /// Why it ended, as text.
    #[serde(default)]
    pub close_reason_text: String,
}

/// The binding's limits now.
#[derive(Debug, Clone, PartialEq, Eq)]
#[non_exhaustive]
pub struct BrowserLimits {
    /// The ids of the open sessions.
    pub active_sessions: Vec<String>,
    /// The most sessions open at once.
    pub max_concurrent_sessions: u64,
    /// How many sessions can be acquired now.
    pub allowed_browser_acquisitions: u64,
    /// How long until a session can be acquired; zero when one can now.
    pub time_until_next_allowed_browser_acquisition: Duration,
}

/// A quick action's raw answer: Cloudflare's JSON envelope, or a screenshot's or PDF's bytes.
#[derive(Debug, Clone)]
#[non_exhaustive]
pub struct QuickActionResponse {
    /// The HTTP status.
    pub status: u16,
    /// The headers (`content-type`, `x-browser-ms-used`, …).
    pub headers: HeaderMap,
    /// The body.
    pub body: Bytes,
}

/// An attribute of a scraped element.
#[derive(Debug, Clone, PartialEq, Eq, Deserialize)]
#[non_exhaustive]
pub struct ScrapedAttribute {
    /// The attribute's name.
    pub name: String,
    /// Its value.
    pub value: String,
}

/// One element a selector of [`Browser::scrape`] matched.
#[derive(Debug, Clone, PartialEq, Deserialize)]
#[non_exhaustive]
pub struct ScrapedElement {
    /// Its text.
    #[serde(default)]
    pub text: String,
    /// Its inner HTML.
    #[serde(default)]
    pub html: String,
    /// Its attributes.
    #[serde(default)]
    pub attributes: Vec<ScrapedAttribute>,
    /// Its height in CSS pixels.
    #[serde(default)]
    pub height: f64,
    /// Its width.
    #[serde(default)]
    pub width: f64,
    /// Its top edge.
    #[serde(default)]
    pub top: f64,
    /// Its left edge.
    #[serde(default)]
    pub left: f64,
}

/// What one of [`Browser::scrape`]'s selectors matched.
#[derive(Debug, Clone, PartialEq, Deserialize)]
#[non_exhaustive]
pub struct ScrapeResult {
    /// The selector.
    pub selector: String,
    /// The elements it matched.
    #[serde(default)]
    pub results: Vec<ScrapedElement>,
}

/// A browser binding (like Cloudflare's browser binding). Cheap to clone.
#[derive(Clone)]
pub struct Browser {
    env: Env,
    name: Arc<str>,
    config: Arc<BindingConfig>,
}

impl fmt::Debug for Browser {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "Browser({:?})", self.name)
    }
}

fn session_path(id: &str) -> String {
    format!("/v1/devtools/browser/{}", util::percent_encode(id, &[]))
}

/// The error of a quick action's failure envelope, or `None` when the answer is none.
fn quick_error(name: &str, status: u16, headers: &HeaderMap, body: &[u8]) -> Option<Error> {
    let envelope: Json = serde_json::from_slice(body).ok()?;
    if envelope.get("success") != Some(&Json::Bool(false)) {
        return None;
    }
    let first = envelope
        .get("errors")
        .and_then(Json::as_array)
        .and_then(|e| e.first());
    let code = match first.and_then(|e| e.get("code")) {
        Some(Json::String(s)) => s.clone(),
        Some(c @ Json::Number(_)) => c.to_string(),
        _ => format!("http_{status}"),
    };
    let message = first
        .and_then(|e| e.get("message"))
        .and_then(Json::as_str)
        .map_or_else(|| format!("HTTP {status}"), str::to_string);
    let mut error = Error::new(kind_of_status(status), code, message)
        .with_status(status)
        .with_binding(Some(name));
    if let Some(after) = retry_after_of(headers) {
        error.set_retry_after(after);
    }
    Some(error)
}

impl Browser {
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

    fn url(&self, rest: &str) -> Result<String> {
        Ok(format!(
            "{}/v1/browser/{}{rest}",
            self.env.base_url(self.b(), Some(&self.config))?,
            util::percent_encode(&self.name, &[])
        ))
    }

    async fn call<T: serde::de::DeserializeOwned>(&self, method: Method, rest: &str) -> Result<T> {
        let call = Call::new(method, self.url(rest)?, self.b());
        let response = send_ok(self.env.transport(), call).await?;
        decode_json(response, self.b()).await
    }

    /// Opens a session and returns its id; `keep_alive` (10 s to 20 min; `None` for the default
    /// of one minute) is how long it stays open without a client.
    pub async fn acquire(&self, keep_alive: Option<Duration>) -> Result<String> {
        let mut rest = "/v1/devtools/browser".to_string();
        if let Some(keep) = keep_alive {
            if !(BROWSER_MIN_KEEP_ALIVE..=BROWSER_MAX_KEEP_ALIVE).contains(&keep) {
                return Err(Error::invalid(
                    self.b(),
                    "keep_alive must be between 10 s and 20 min",
                ));
            }
            rest.push_str(&format!("?keep_alive={}", keep.as_millis()));
        }
        #[derive(Deserialize)]
        #[serde(rename_all = "camelCase")]
        struct Acquired {
            session_id: String,
        }
        let out: Acquired = self.call(Method::POST, &rest).await?;
        Ok(out.session_id)
    }

    /// The open sessions.
    pub async fn sessions(&self) -> Result<Vec<BrowserSession>> {
        #[derive(Deserialize)]
        struct Out {
            #[serde(default)]
            sessions: Vec<BrowserSession>,
        }
        let out: Out = self.call(Method::GET, "/v1/sessions").await?;
        Ok(out.sessions)
    }

    /// The recent sessions that have ended.
    pub async fn history(&self) -> Result<Vec<BrowserHistoryEntry>> {
        #[derive(Deserialize)]
        struct Out {
            #[serde(default)]
            history: Vec<BrowserHistoryEntry>,
        }
        let out: Out = self.call(Method::GET, "/v1/history").await?;
        Ok(out.history)
    }

    /// The binding's limits now.
    pub async fn limits(&self) -> Result<BrowserLimits> {
        #[derive(Deserialize)]
        struct Id {
            id: String,
        }
        #[derive(Deserialize)]
        #[serde(rename_all = "camelCase")]
        struct Out {
            #[serde(default)]
            active_sessions: Vec<Id>,
            #[serde(default)]
            max_concurrent_sessions: u64,
            #[serde(default)]
            allowed_browser_acquisitions: u64,
            #[serde(default)]
            time_until_next_allowed_browser_acquisition: u64,
        }
        let out: Out = self.call(Method::GET, "/v1/limits").await?;
        Ok(BrowserLimits {
            active_sessions: out.active_sessions.into_iter().map(|s| s.id).collect(),
            max_concurrent_sessions: out.max_concurrent_sessions,
            allowed_browser_acquisitions: out.allowed_browser_acquisitions,
            time_until_next_allowed_browser_acquisition: Duration::from_millis(
                out.time_until_next_allowed_browser_acquisition,
            ),
        })
    }

    /// The session of that id, or `None` when there is none.
    pub async fn get_session(&self, id: &str) -> Result<Option<BrowserSession>> {
        match self.call(Method::GET, &session_path(id)).await {
            Ok(session) => Ok(Some(session)),
            Err(e) if e.status() == 404 && e.kind() != ErrorKind::BindingNotFound => Ok(None),
            Err(e) => Err(e),
        }
    }

    /// Closes the session of that id: `"closing"` or `"closed"`.
    pub async fn close_session(&self, id: &str) -> Result<String> {
        #[derive(Deserialize)]
        struct Out {
            #[serde(default)]
            status: String,
        }
        let out: Out = self.call(Method::DELETE, &session_path(id)).await?;
        Ok(out.status)
    }

    /// The session's Chrome DevTools Protocol WebSocket (`ws://`, or `wss://` for an https
    /// bindings URL), for any CDP client.
    pub fn websocket_url(&self, id: &str) -> Result<String> {
        let url = self.url(&session_path(id))?;
        Ok(if let Some(rest) = url.strip_prefix("https://") {
            format!("wss://{rest}")
        } else if let Some(rest) = url.strip_prefix("http://") {
            format!("ws://{rest}")
        } else {
            url
        })
    }

    /// A signed Live View URL of the session; an interactive one lets its holder drive the page
    /// (audited).
    pub async fn live_view_url(&self, id: &str, options: &LiveViewOptions) -> Result<LiveView> {
        let mut query = format!(
            "mode={}",
            if options.interactive {
                "interactive"
            } else {
                "view"
            }
        );
        if let Some(target) = &options.target_id {
            query.push_str(&format!("&target_id={}", util::percent_encode(target, &[])));
        }
        if let Some(expires) = options.expires_in {
            if expires.is_zero() || expires > Duration::from_secs(3600) {
                return Err(Error::invalid(self.b(), "the URL lives at most an hour"));
            }
            query.push_str(&format!("&expires_in_ms={}", expires.as_millis()));
        }
        self.call(
            Method::GET,
            &format!("{}/live_view?{query}", session_path(id)),
        )
        .await
    }

    /// Runs a quick action with Cloudflare's body and returns the raw answer; a failure envelope
    /// becomes an [`Error`] with the first error's code (`"2001"`, …) and the HTTP status.
    pub async fn quick_action(&self, action: &str, body: &Json) -> Result<QuickActionResponse> {
        let url = self.url(&format!("/quick/{}", util::percent_encode(action, &[])))?;
        let call = Call::new(Method::POST, url, self.b()).json(body);
        let info = call.info();
        let response = self.env.transport().send(call).await?;
        let status = response.status().as_u16();
        let headers = response.headers().clone();
        let data = read_body(response, self.b()).await?;
        if !(200..300).contains(&status) {
            return Err(quick_error(&self.name, status, &headers, &data)
                .unwrap_or_else(|| error_of_answer(status, &headers, &data, &info)));
        }
        Ok(QuickActionResponse {
            status,
            headers,
            body: data,
        })
    }

    async fn result<T: serde::de::DeserializeOwned>(&self, action: &str, body: &Json) -> Result<T> {
        let res = self.quick_action(action, body).await?;
        if let Some(error) = quick_error(&self.name, res.status, &res.headers, &res.body) {
            return Err(error);
        }
        #[derive(Deserialize)]
        struct Envelope<T> {
            result: T,
        }
        serde_json::from_slice::<Envelope<T>>(&res.body)
            .map(|e| e.result)
            .map_err(|e| {
                Error::unavailable(
                    self.b(),
                    format!("the answer is not the expected JSON: {e}"),
                )
                .with_status(res.status)
                .with_source(e)
            })
    }

    /// The page's HTML after it loaded.
    pub async fn content(&self, body: &Json) -> Result<String> {
        self.result("content", body).await
    }

    /// The page as Markdown.
    pub async fn markdown(&self, body: &Json) -> Result<String> {
        self.result("markdown", body).await
    }

    /// The page's links.
    pub async fn links(&self, body: &Json) -> Result<Vec<String>> {
        self.result("links", body).await
    }

    /// The elements each of the body's `elements[].selector` matched.
    pub async fn scrape(&self, body: &Json) -> Result<Vec<ScrapeResult>> {
        self.result("scrape", body).await
    }

    /// The page's snapshot (its content and a base64 screenshot, or the body's formats).
    pub async fn snapshot(&self, body: &Json) -> Result<Map<String, Json>> {
        self.result("snapshot", body).await
    }

    /// The structured data a model extracted from the page.
    pub async fn json(&self, body: &Json) -> Result<Map<String, Json>> {
        self.result("json", body).await
    }

    /// The page's accessibility tree.
    pub async fn accessibility_tree(&self, body: &Json) -> Result<Map<String, Json>> {
        self.result("accessibilityTree", body).await
    }

    /// The screenshot's bytes (`image/png` or `image/jpeg`).
    pub async fn screenshot(&self, body: &Json) -> Result<Bytes> {
        Ok(self.quick_action("screenshot", body).await?.body)
    }

    /// The page as a PDF.
    pub async fn pdf(&self, body: &Json) -> Result<Bytes> {
        Ok(self.quick_action("pdf", body).await?.body)
    }
}
