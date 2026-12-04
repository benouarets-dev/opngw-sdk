//! The calls opngw makes to a component (opngw ADR-0087, ADR-0090, ADR-0111).
//!
//! Cron fires (`POST /.opngw/v1/scheduled`), queue batches (`POST /.opngw/v1/queue`), received
//! mail (`POST /.opngw/v1/email`, see [`crate::email`]) and workflow calls
//! (`POST /.opngw/v1/workflow`). The runner sends them to the component's own port, never
//! through a route, with `authorization: Bearer $OPNGW_INVOCATION_TOKEN`.
//!
//! [`Invocations`] answers them framework-neutrally ([`Invocations::handle`]) and, with the
//! crate feature `tower`, as a tower layer in front of an application (axum, hyper, …):
//!
//! ```no_run
//! # fn demo(checkout: opngw::workflows::Workflow) {
//! let invocations = opngw::Invocations::new()
//!     .scheduled(|fire: opngw::ScheduledController| async move {
//!         println!("cron {}", fire.cron);
//!         Ok::<_, opngw::BoxError>(())
//!     })
//!     .queue(|batch: opngw::queue::MessageBatch| async move {
//!         for m in &batch.messages { m.ack(); }
//!         Ok::<_, opngw::BoxError>(())
//!     })
//!     .workflow(checkout);
//! # }
//! ```

use std::collections::HashMap;
use std::fmt;
use std::future::Future;
use std::pin::Pin;
use std::sync::Arc;
use std::time::SystemTime;

use bytes::Bytes;
use http::{HeaderMap, Method};
use serde_json::{Value as Json, json};

pub use crate::email::EMAIL_PATH;
use crate::email::EmailMessage;
use crate::error::BoxError;
use crate::queue::{MessageBatch, truncate};
use crate::util;
use crate::workflows::{Workflow, run_workflow};

/// The path of cron fires.
pub const SCHEDULED_PATH: &str = "/.opngw/v1/scheduled";
/// The path of workflow calls.
pub const WORKFLOW_PATH: &str = "/.opngw/v1/workflow";
/// The path of queue batches.
pub const QUEUE_PATH: &str = "/.opngw/v1/queue";
/// The root of the object protocol a class host serves (opngw ADR-0121 §4).
pub const OBJECTS_PATH: &str = "/.opngw/v1/objects";
/// The variable that holds the token the runner sends.
pub const TOKEN_VARIABLE: &str = "OPNGW_INVOCATION_TOKEN";
pub use crate::workflows::MAX_INVOCATION_BODY;

type BoxFuture<T> = Pin<Box<dyn Future<Output = T> + Send + 'static>>;
type Handler<A> = Arc<dyn Fn(A) -> BoxFuture<Result<(), BoxError>> + Send + Sync>;

/// A cron fire, like `ScheduledController` on Workers.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ScheduledController {
    /// The trigger's expression, e.g. `*/15 * * * *`.
    pub cron: String,
    /// The minute the fire was due.
    pub scheduled_time: SystemTime,
}

/// An answer to an invocation (JSON), or of the object protocol (any answer of an object).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct InvocationResponse {
    /// The status.
    pub status: u16,
    /// The body.
    pub body: Bytes,
    /// The headers (`content-type: application/json` for invocations).
    pub headers: HeaderMap,
}

impl InvocationResponse {
    pub(crate) fn problem(status: u16, code: &str, message: &str) -> Self {
        Self::json(
            status,
            &json!({ "error": { "code": code, "message": message } }),
        )
    }

    pub(crate) fn json(status: u16, value: &Json) -> Self {
        let mut headers = HeaderMap::new();
        headers.insert(
            http::header::CONTENT_TYPE,
            http::HeaderValue::from_static("application/json"),
        );
        Self {
            status,
            body: Bytes::from(serde_json::to_vec(value).unwrap_or_default()),
            headers,
        }
    }

    #[cfg_attr(not(feature = "objects"), allow(dead_code))]
    pub(crate) fn empty(status: u16) -> Self {
        Self {
            status,
            body: Bytes::new(),
            headers: HeaderMap::new(),
        }
    }

    /// The answer as an HTTP response.
    pub fn into_http(self) -> http::Response<Bytes> {
        let mut res = http::Response::new(self.body);
        *res.status_mut() = http::StatusCode::from_u16(self.status)
            .unwrap_or(http::StatusCode::INTERNAL_SERVER_ERROR);
        *res.headers_mut() = self.headers;
        res
    }
}

/// Whether a request is one of opngw's invocations (by method and path only).
pub fn is_invocation(method: &Method, path: &str) -> bool {
    method == Method::POST
        && matches!(
            path,
            SCHEDULED_PATH | WORKFLOW_PATH | QUEUE_PATH | EMAIL_PATH
        )
}

fn constant_time_eq(a: &[u8], b: &[u8]) -> bool {
    if a.len() != b.len() {
        return false;
    }
    a.iter().zip(b).fold(0u8, |acc, (x, y)| acc | (x ^ y)) == 0
}

/// Answers opngw's invocations. Cheap to clone.
///
/// The bearer token is compared in constant time with [`token`](Invocations::token) (default
/// the variable `OPNGW_INVOCATION_TOKEN`, read per request); a missing or wrong token, or none
/// configured, is 401. A fire answers `200 {"ok": true}` when the handler returns `Ok` and 500
/// with the error otherwise (a failed fire is not retried; the next fire is the next attempt); a
/// missing handler is 501; a panicking handler is 500.
#[derive(Clone, Default)]
pub struct Invocations {
    scheduled: Option<Handler<ScheduledController>>,
    queue: Option<Handler<MessageBatch>>,
    email: Option<Handler<EmailMessage>>,
    workflow: Option<Workflow>,
    workflows: HashMap<String, Workflow>,
    token: Option<String>,
    #[cfg(feature = "objects")]
    objects: Objects,
}

/// The Durable Object classes of [`Invocations`] and their host, built on first use.
#[cfg(feature = "objects")]
#[derive(Clone, Default)]
struct Objects {
    classes: HashMap<String, crate::objects::Constructor>,
    env: Option<crate::Env>,
    dir: Option<std::path::PathBuf>,
    host: Arc<std::sync::OnceLock<crate::objects::ObjectHost>>,
}

impl fmt::Debug for Invocations {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("Invocations")
            .field("scheduled", &self.scheduled.is_some())
            .field("queue", &self.queue.is_some())
            .field("email", &self.email.is_some())
            .field("workflow", &self.workflow.is_some())
            .field("workflows", &self.workflows.keys().collect::<Vec<_>>())
            .finish_non_exhaustive()
    }
}

fn boxed<A, F, Fut, E>(f: F) -> Handler<A>
where
    F: Fn(A) -> Fut + Send + Sync + 'static,
    Fut: Future<Output = Result<(), E>> + Send + 'static,
    E: Into<BoxError>,
{
    Arc::new(move |a| {
        let fut = f(a);
        Box::pin(async move { fut.await.map_err(Into::into) })
    })
}

impl Invocations {
    /// Answers nothing yet: every invocation is 501 until a handler is set.
    pub fn new() -> Self {
        Self::default()
    }

    /// The handler of cron fires.
    pub fn scheduled<F, Fut, E>(mut self, handler: F) -> Self
    where
        F: Fn(ScheduledController) -> Fut + Send + Sync + 'static,
        Fut: Future<Output = Result<(), E>> + Send + 'static,
        E: Into<BoxError>,
    {
        self.scheduled = Some(boxed(handler));
        self
    }

    /// The handler of the queues the component consumes (`triggers.queues`). Messages it
    /// neither acknowledged nor retried are acknowledged when it returns `Ok` and retried when
    /// it fails.
    pub fn queue<F, Fut, E>(mut self, handler: F) -> Self
    where
        F: Fn(MessageBatch) -> Fut + Send + Sync + 'static,
        Fut: Future<Output = Result<(), E>> + Send + 'static,
        E: Into<BoxError>,
    {
        self.queue = Some(boxed(handler));
        self
    }

    /// The handler of received mail (`triggers.email: true`, ADR-0111 §6). The message's
    /// `set_reject`, `forward` and `reply` calls become the answer when it returns `Ok`; an error
    /// is a temporary failure (the sender delivers again, so a message may be handled more than
    /// once).
    pub fn email<F, Fut, E>(mut self, handler: F) -> Self
    where
        F: Fn(EmailMessage) -> Fut + Send + Sync + 'static,
        Fut: Future<Output = Result<(), E>> + Send + 'static,
        E: Into<BoxError>,
    {
        self.email = Some(boxed(handler));
        self
    }

    /// The component's workflow (wins over [`workflow_named`](Invocations::workflow_named)).
    pub fn workflow(mut self, workflow: Workflow) -> Self {
        self.workflow = Some(workflow);
        self
    }

    /// One of several workflows of the component, by its name.
    pub fn workflow_named(mut self, name: impl Into<String>, workflow: Workflow) -> Self {
        self.workflows.insert(name.into(), workflow);
        self
    }

    /// The token instead of `OPNGW_INVOCATION_TOKEN`.
    pub fn token(mut self, token: impl Into<String>) -> Self {
        self.token = Some(token.into());
        self
    }

    /// Registers a Durable Object class under its name (the manifest's `class_name`; opngw
    /// ADR-0121, feature `objects`). The object protocol under `/.opngw/v1/objects` is answered
    /// with the token; without it those paths are the application's.
    #[cfg(feature = "objects")]
    pub fn object<T: crate::objects::DurableObject>(mut self, name: impl Into<String>) -> Self {
        self.objects
            .classes
            .insert(name.into(), crate::objects::constructor::<T>());
        self.objects.host = Arc::default();
        self
    }

    /// The env the classes get (default [`Env::from_env`](crate::Env::from_env)).
    #[cfg(feature = "objects")]
    pub fn objects_env(mut self, env: crate::Env) -> Self {
        self.objects.env = Some(env);
        self.objects.host = Arc::default();
        self
    }

    /// The objects directory (default `OPNGW_OBJECTS_DIR`, or `/var/lib/opngw-objects`).
    #[cfg(feature = "objects")]
    pub fn objects_dir(mut self, dir: impl Into<std::path::PathBuf>) -> Self {
        self.objects.dir = Some(dir.into());
        self.objects.host = Arc::default();
        self
    }

    /// The host of the registered classes, built on first use.
    #[cfg(feature = "objects")]
    pub fn object_host(&self) -> crate::Result<crate::objects::ObjectHost> {
        if let Some(host) = self.objects.host.get() {
            return Ok(host.clone());
        }
        let env = match &self.objects.env {
            Some(env) => env.clone(),
            None => crate::Env::from_env()?,
        };
        Ok(self
            .objects
            .host
            .get_or_init(|| {
                crate::objects::ObjectHost::new(
                    self.objects.classes.clone(),
                    env,
                    self.objects.dir.clone(),
                )
            })
            .clone())
    }

    fn valid_token(&self, headers: &HeaderMap) -> bool {
        let token = self
            .token
            .clone()
            .or_else(|| std::env::var(TOKEN_VARIABLE).ok())
            .unwrap_or_default();
        let given = headers
            .get(http::header::AUTHORIZATION)
            .map_or(&b""[..], |v| v.as_bytes());
        !token.is_empty() && constant_time_eq(given, format!("Bearer {token}").as_bytes())
    }

    /// Whether a request belongs to the object protocol: classes registered, the path under
    /// `/.opngw/v1/objects` and the token valid.
    pub fn is_object_call(&self, path: &str, headers: &HeaderMap) -> bool {
        #[cfg(feature = "objects")]
        {
            let path = path.split('?').next().unwrap_or_default();
            !self.objects.classes.is_empty()
                && (path == OBJECTS_PATH || path.starts_with("/.opngw/v1/objects/"))
                && self.valid_token(headers)
        }
        #[cfg(not(feature = "objects"))]
        {
            let _ = (path, headers);
            false
        }
    }

    /// Answers an invocation or a request of the object protocol; `None` for any other request
    /// (pass it to the application).
    pub async fn handle(
        &self,
        method: &Method,
        path: &str,
        headers: &HeaderMap,
        body: &[u8],
    ) -> Option<InvocationResponse> {
        #[cfg(feature = "objects")]
        if self.is_object_call(path, headers) {
            return Some(match self.object_host() {
                Ok(host) => {
                    host.handle(method, path, headers, Bytes::copy_from_slice(body))
                        .await
                }
                Err(e) => InvocationResponse::problem(500, "not_configured", e.message()),
            });
        }
        if !is_invocation(method, path) {
            return None;
        }
        Some(self.answer(path, headers, body).await)
    }

    async fn answer(&self, path: &str, headers: &HeaderMap, body: &[u8]) -> InvocationResponse {
        if !self.valid_token(headers) {
            return InvocationResponse::problem(
                401,
                "unauthorized",
                "the invocation token is missing or wrong",
            );
        }
        if body.len() > MAX_INVOCATION_BODY {
            return InvocationResponse::problem(413, "too_large", "the body is larger than 1 MiB");
        }
        let fields: Json = match serde_json::from_slice(body) {
            Ok(v @ Json::Object(_)) => v,
            _ => {
                return InvocationResponse::problem(
                    400,
                    "bad_request",
                    "the body is not a JSON object",
                );
            }
        };
        match path {
            SCHEDULED_PATH => {
                let Some(handler) = self.scheduled.clone() else {
                    return InvocationResponse::problem(
                        501,
                        "no_handler",
                        "this component has no scheduled handler",
                    );
                };
                let controller = ScheduledController {
                    cron: fields
                        .get("cron")
                        .and_then(Json::as_str)
                        .unwrap_or_default()
                        .to_string(),
                    scheduled_time: fields
                        .get("scheduled_time")
                        .and_then(Json::as_f64)
                        .filter(|ms| *ms > 0.0)
                        .map_or_else(SystemTime::now, |ms| util::from_unix_millis(ms as i64)),
                };
                match run_isolated(handler(controller)).await {
                    Ok(()) => InvocationResponse::json(200, &json!({ "ok": true })),
                    Err(e) => InvocationResponse::problem(500, "failed", &e),
                }
            }
            QUEUE_PATH => {
                let Some(handler) = self.queue.clone() else {
                    return InvocationResponse::problem(
                        501,
                        "no_handler",
                        "this component has no queue handler",
                    );
                };
                let Ok(batch) = MessageBatch::from_json(&fields) else {
                    return InvocationResponse::problem(
                        400,
                        "bad_request",
                        "the body is not a queue batch",
                    );
                };
                let failure = run_isolated(handler(batch.clone())).await.err();
                InvocationResponse::json(200, &batch.answer(failure.as_deref()))
            }
            EMAIL_PATH => {
                let Some(handler) = self.email.clone() else {
                    return InvocationResponse::problem(
                        501,
                        "no_handler",
                        "this component has no email handler",
                    );
                };
                let Ok(message) = EmailMessage::from_json(&fields) else {
                    return InvocationResponse::problem(
                        400,
                        "bad_request",
                        "the body is not a received message",
                    );
                };
                match run_isolated(handler(message.clone())).await {
                    Ok(()) => InvocationResponse::json(200, &message.answer()),
                    Err(e) => InvocationResponse::problem(500, "failed", &e),
                }
            }
            _ => {
                let name = fields
                    .get("workflow")
                    .and_then(Json::as_str)
                    .unwrap_or_default();
                let workflow = match (&self.workflow, self.workflows.get(name)) {
                    (Some(w), _) | (None, Some(w)) => w.clone(),
                    (None, None) if !self.workflows.is_empty() => {
                        return InvocationResponse::problem(
                            500,
                            "failed",
                            &format!("no workflow named {name} in this component"),
                        );
                    }
                    (None, None) => {
                        return InvocationResponse::problem(
                            501,
                            "no_handler",
                            "this component has no workflow handler",
                        );
                    }
                };
                let body = body.to_vec();
                let run = tokio::spawn(async move { run_workflow(&workflow, &body).await });
                match run.await {
                    Ok(Ok(answer)) => InvocationResponse::json(200, &answer),
                    Ok(Err(e)) => InvocationResponse::problem(500, "failed", e.message()),
                    Err(_) => InvocationResponse::problem(500, "failed", "the workflow panicked"),
                }
            }
        }
    }
}

#[cfg(feature = "dev")]
impl Invocations {
    /// The workflow that answers calls of the workflow of that name (the dev runtime runs it on
    /// its own clock).
    pub(crate) fn workflow_for(&self, name: &str) -> Option<Workflow> {
        self.workflow
            .clone()
            .or_else(|| self.workflows.get(name).cloned())
    }

    /// The token set with [`token`](Invocations::token).
    pub(crate) fn token_value(&self) -> Option<&str> {
        self.token.as_deref()
    }
}

/// Runs a handler in a task of its own, so a panic is an error and not the server's.
async fn run_isolated(fut: BoxFuture<Result<(), BoxError>>) -> Result<(), String> {
    match tokio::spawn(fut).await {
        Ok(Ok(())) => Ok(()),
        Ok(Err(e)) => {
            let text = e.to_string();
            Err(truncate(
                if text.is_empty() { "error" } else { &text },
                4096,
            ))
        }
        Err(_) => Err("the handler panicked".to_string()),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::atomic::{AtomicUsize, Ordering};

    fn headers(token: &str) -> HeaderMap {
        let mut h = HeaderMap::new();
        h.insert(
            http::header::AUTHORIZATION,
            format!("Bearer {token}").parse().unwrap(),
        );
        h
    }

    #[tokio::test]
    async fn answers() {
        let fired = Arc::new(AtomicUsize::new(0));
        let f = fired.clone();
        let inv = Invocations::new()
            .token("t0k")
            .scheduled(move |c: ScheduledController| {
                let f = f.clone();
                async move {
                    assert_eq!(c.cron, "*/5 * * * *");
                    assert_eq!(c.scheduled_time, util::from_unix_millis(1_764_842_400_000));
                    f.fetch_add(1, Ordering::SeqCst);
                    Ok::<_, BoxError>(())
                }
            })
            .queue(|batch: MessageBatch| async move {
                batch.messages[0].retry();
                Err::<(), _>("half done")
            });
        let post = Method::POST;
        assert!(
            inv.handle(&Method::GET, SCHEDULED_PATH, &headers("t0k"), b"{}")
                .await
                .is_none()
        );
        assert!(
            inv.handle(&post, "/other", &headers("t0k"), b"{}")
                .await
                .is_none()
        );
        let r = inv
            .handle(&post, SCHEDULED_PATH, &headers("wrong"), b"{}")
            .await
            .unwrap();
        assert_eq!(r.status, 401);
        let r = inv
            .handle(&post, SCHEDULED_PATH, &headers("t0k"), b"[1]")
            .await
            .unwrap();
        assert_eq!(r.status, 400);
        let big = vec![b' '; MAX_INVOCATION_BODY + 1];
        assert_eq!(
            inv.handle(&post, SCHEDULED_PATH, &headers("t0k"), &big)
                .await
                .unwrap()
                .status,
            413
        );
        let r = inv
            .handle(
                &post,
                SCHEDULED_PATH,
                &headers("t0k"),
                br#"{"cron":"*/5 * * * *","scheduled_time":1764842400000}"#,
            )
            .await
            .unwrap();
        assert_eq!((r.status, &r.body[..]), (200, &br#"{"ok":true}"#[..]));
        assert_eq!(fired.load(Ordering::SeqCst), 1);
        let batch =
            br#"{"version":1,"queue":"jobs","messages":[{"id":"a","body":1},{"id":"b","body":2}]}"#;
        let r = inv
            .handle(&post, QUEUE_PATH, &headers("t0k"), batch)
            .await
            .unwrap();
        let answer: Json = serde_json::from_slice(&r.body).unwrap();
        assert_eq!(
            answer,
            json!({"ack": [], "retry": [{"id": "a"}, {"id": "b"}], "error": "half done"})
        );
        let r = inv
            .handle(&post, WORKFLOW_PATH, &headers("t0k"), b"{}")
            .await
            .unwrap();
        assert_eq!(r.status, 501);
        let panics =
            Invocations::new()
                .token("x")
                .scheduled(|_c: ScheduledController| async move {
                    if true {
                        panic!("boom");
                    }
                    Ok::<_, BoxError>(())
                });
        let r = panics
            .handle(&post, SCHEDULED_PATH, &headers("x"), b"{}")
            .await
            .unwrap();
        assert_eq!(r.status, 500);
        assert_eq!(
            r.clone().into_http().headers()["content-type"],
            "application/json"
        );
        // No token configured at all: 401.
        let none = Invocations::new();
        if std::env::var(TOKEN_VARIABLE).is_err() {
            assert_eq!(
                none.handle(&post, QUEUE_PATH, &headers(""), b"{}")
                    .await
                    .unwrap()
                    .status,
                401
            );
        }
    }

    #[tokio::test]
    async fn email() {
        let inv = Invocations::new()
            .token("t")
            .email(|m: EmailMessage| async move {
                match m.header("subject") {
                    Some("spam") => m.set_reject("no spam"),
                    Some("boom") => return Err::<(), BoxError>("mail boom".into()),
                    _ => {
                        m.forward("me@example.net", [("X-Ticket", m.raw.len().to_string())])?;
                        m.reply(crate::EmailReply::text(
                            format!("Re: {}", m.subject.as_deref().unwrap_or_default()),
                            format!("{}>{}:{}", m.from, m.to, m.auth.dmarc),
                        ))?;
                    }
                }
                Ok(())
            });
        let mail = |subject: &str| {
            json!({
                "version": 1, "id": "m1", "from": "alice@example.org",
                "to": "orders+42@example.com", "headers": [["Subject", subject]],
                "subject": "Order 42", "raw": "U3ViamVjdDogT3JkZXIgNDINCg0KaGVsbG8=",
                "raw_size": 26, "auth": {"spf": "pass", "dkim": "pass", "dmarc": "pass"}
            })
            .to_string()
        };
        let post = Method::POST;
        let call = async |inv: &Invocations, subject: &str| {
            let r = inv
                .handle(&post, EMAIL_PATH, &headers("t"), mail(subject).as_bytes())
                .await
                .unwrap();
            (r.status, serde_json::from_slice::<Json>(&r.body).unwrap())
        };
        assert_eq!(
            call(&inv, "Order 42").await,
            (
                200,
                json!({
                    "forward": [{"to": "me@example.net", "headers": {"X-Ticket": "26"}}],
                    "reply": [{"subject": "Re: Order 42",
                               "text": "alice@example.org>orders+42@example.com:pass"}]
                })
            )
        );
        assert_eq!(
            call(&inv, "spam").await,
            (200, json!({"reject": "no spam"}))
        );
        let (status, body) = call(&inv, "boom").await;
        assert_eq!(
            (status, body["error"]["message"].as_str()),
            (500, Some("mail boom"))
        );
        let (status, _) = call(&Invocations::new().token("t"), "x").await;
        assert_eq!(status, 501);
    }

    #[tokio::test]
    async fn workflows_by_name() {
        let wf = Workflow::new(|e: crate::workflows::WorkflowEvent, _s| async move {
            Ok::<_, BoxError>(e.workflow)
        });
        let inv = Invocations::new().token("t").workflow_named("checkout", wf);
        let body = |name: &str| {
            serde_json::to_vec(
                &json!({"version": 1, "workflow": name, "instance": {"id": "i"}, "steps": {}}),
            )
            .unwrap()
        };
        let r = inv
            .handle(
                &Method::POST,
                WORKFLOW_PATH,
                &headers("t"),
                &body("checkout"),
            )
            .await
            .unwrap();
        let answer: Json = serde_json::from_slice(&r.body).unwrap();
        assert_eq!(
            answer["next"],
            json!({"kind": "complete", "output": "checkout"})
        );
        let r = inv
            .handle(&Method::POST, WORKFLOW_PATH, &headers("t"), &body("other"))
            .await
            .unwrap();
        assert_eq!(r.status, 500);
    }
}
