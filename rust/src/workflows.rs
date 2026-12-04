//! Durable workflows (opngw ADR-0087), shaped like Cloudflare Workflows.
//!
//! A workflow is an async function of a [`WorkflowEvent`] and a [`Step`]; [`Step::run`] (`step.do`
//! in TypeScript and Python, `Do` in Go — `do` is a keyword in Rust), [`Step::sleep`],
//! [`Step::sleep_until`] and [`Step::wait_for_event`] mark the durable points:
//!
//! ```no_run
//! use std::time::Duration;
//! use opngw::workflows::{Step, StepConfig, Workflow, WorkflowEvent};
//!
//! # async fn reserve(order: u64) -> Result<String, std::io::Error> { Ok(String::new()) }
//! # async fn pay(reservation: String) -> Result<u64, std::io::Error> { Ok(0) }
//! let checkout = Workflow::new(|event: WorkflowEvent, step: Step| async move {
//!     let order: u64 = event.params()?;
//!     let reservation: String = step.run("reserve", move || reserve(order)).await?;
//!     step.sleep("cool-off", Duration::from_secs(600)).await?;
//!     let approval = step.wait_for_event::<serde_json::Value>("approval", "approved", Some(Duration::from_secs(86_400))).await?;
//!     let paid: u64 = step.run_with("pay", StepConfig::retries(5), move || pay(reservation)).await?;
//!     Ok::<_, opngw::BoxError>(serde_json::json!({ "paid": paid, "approval": approval.payload }))
//! });
//! ```
//!
//! The control plane keeps all state. Each call (`POST /.opngw/v1/workflow`) carries the
//! instance's params and the recorded steps; [`run_workflow`] runs the workflow from the start,
//! returns recorded outputs without calling a step's function again, runs new steps until the
//! first one that sleeps, waits or fails, and answers with the steps it finished and what comes
//! next.
//!
//! Code outside `step.run` runs on every call: keep side effects and anything non-deterministic
//! (time, random values) inside steps. A step's function runs in a task of its own (so it must be
//! `Send + 'static`); a call that suspends stops polling the workflow future (the `.await` of the
//! step that suspended never returns), lets running steps finish so their outputs are kept, and
//! answers.

use std::collections::{HashMap, HashSet};
use std::fmt;
use std::future::{Future, poll_fn};
use std::pin::{Pin, pin};
use std::sync::{Arc, Mutex, MutexGuard};
use std::task::Poll;
use std::time::{Duration, SystemTime};

use serde::Serialize;
use serde::de::DeserializeOwned;
use serde_json::{Map, Value as Json, json};
use tokio::sync::Notify;

use crate::error::{BoxError, Error, ErrorKind};
use crate::util;

/// The largest body of an invocation, in each direction.
pub const MAX_INVOCATION_BODY: usize = 1 << 20;
const MAX_STEP_NAME: usize = 256;
/// Largest output of one step (JSON): the answer must fit in 1 MiB with its envelope.
const MAX_STEP_OUTPUT: usize = MAX_INVOCATION_BODY - 4096;
/// Once new steps of a call produced this much output, the next new step waits for a new call.
const CALL_OUTPUT_BUDGET: usize = 256 << 10;

type BoxFuture<T> = Pin<Box<dyn Future<Output = T> + Send + 'static>>;
type RunFn = dyn Fn(WorkflowEvent, Step) -> BoxFuture<Result<Json, BoxError>> + Send + Sync;

/// How the delay between retries grows.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Backoff {
    /// The same delay each time.
    Constant,
    /// `delay × attempt`.
    Linear,
    /// `delay × 2^(attempt − 1)`.
    Exponential,
}

/// A step's retries, as on Cloudflare.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct RetryConfig {
    /// How often a failed attempt is retried (0: never).
    pub limit: u32,
    /// The first delay (default: the component's `workflow.retries`).
    pub delay: Option<Duration>,
    /// How the delay grows.
    pub backoff: Option<Backoff>,
}

/// A step's own settings: retries (default: the component's `workflow.retries`, 10 s,
/// exponential) and the longest one attempt may take.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub struct StepConfig {
    /// Retries of a failed attempt.
    pub retries: Option<RetryConfig>,
    /// The longest one attempt may take; the step's task is cancelled after it.
    pub timeout: Option<Duration>,
}

impl StepConfig {
    /// At most `limit` retries with the default delay.
    pub fn retries(limit: u32) -> Self {
        Self {
            retries: Some(RetryConfig {
                limit,
                delay: None,
                backoff: None,
            }),
            timeout: None,
        }
    }

    /// The same with a timeout per attempt.
    pub fn timeout(mut self, timeout: Duration) -> Self {
        self.timeout = Some(timeout);
        self
    }
}

/// Returned by a step's function (or as the source of its error): the step is not retried; the
/// instance fails unless the workflow handles the [`StepError`] it gets.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct NonRetryableError(pub String);

impl NonRetryableError {
    /// An error with that message.
    pub fn new(message: impl Into<String>) -> Self {
        Self(message.into())
    }
}

impl fmt::Display for NonRetryableError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(&self.0)
    }
}

impl std::error::Error for NonRetryableError {}

/// A step that failed for good (its retries are used up, or its wait timed out), returned
/// again in every later call at the step's place; the workflow may handle it.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct StepError {
    /// The step's name.
    pub step: String,
    /// The last attempt's error (`timeout` for a wait that ran out).
    pub message: String,
    /// How many attempts it took.
    pub attempts: u32,
}

impl StepError {
    /// Whether a `wait_for_event` ran out of time.
    pub fn is_timeout(&self) -> bool {
        self.message == "timeout"
    }

    fn invalid(step: &str, message: impl Into<String>) -> Self {
        Self {
            step: step.to_string(),
            message: message.into(),
            attempts: 0,
        }
    }
}

impl fmt::Display for StepError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "step {}: {}", self.step, self.message)
    }
}

impl std::error::Error for StepError {}

/// What the workflow gets: the instance and its params.
#[derive(Debug, Clone, PartialEq)]
pub struct WorkflowEvent {
    /// The instance's params (`Null` without).
    pub payload: Json,
    /// When the instance was created.
    pub timestamp: SystemTime,
    /// The instance's id.
    pub instance_id: String,
    /// The workflow's (the component's) name.
    pub workflow: String,
}

impl WorkflowEvent {
    /// The params decoded as `T`.
    pub fn params<T: DeserializeOwned>(&self) -> Result<T, Error> {
        serde_json::from_value(self.payload.clone())
            .map_err(|e| Error::invalid(None, format!("the params are not the expected JSON: {e}")))
    }
}

/// What [`Step::wait_for_event`] returns.
#[derive(Debug, Clone, PartialEq)]
pub struct StepEvent<T> {
    /// The event's type.
    pub event_type: String,
    /// Its payload.
    pub payload: T,
}

/// A workflow definition: an async function of the event and the steps. Cheap to clone.
#[derive(Clone)]
pub struct Workflow {
    run: Arc<RunFn>,
}

impl fmt::Debug for Workflow {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("Workflow")
    }
}

impl Workflow {
    /// A workflow from an async function; its output (any serializable value) completes the
    /// instance, its error fails it.
    pub fn new<F, Fut, T, E>(run: F) -> Self
    where
        F: Fn(WorkflowEvent, Step) -> Fut + Send + Sync + 'static,
        Fut: Future<Output = Result<T, E>> + Send + 'static,
        T: Serialize,
        E: Into<BoxError>,
    {
        Self {
            run: Arc::new(move |event, step| {
                let fut = run(event, step);
                Box::pin(async move {
                    let value = fut.await.map_err(Into::into)?;
                    serde_json::to_value(value)
                        .map_err(|e| format!("the output is not JSON: {e}").into())
                })
            }),
        }
    }
}

/// A workflow as a type of its own, like `WorkflowEntrypoint` in TypeScript and Python and
/// the `Workflow` interface in Go; [`Workflow::from_entrypoint`] serves it.
///
/// ```no_run
/// use opngw::workflows::{Step, Workflow, WorkflowEntrypoint, WorkflowEvent};
///
/// struct Checkout { shop: String }
///
/// impl WorkflowEntrypoint for Checkout {
///     type Output = String;
///     async fn run(&self, event: WorkflowEvent, step: Step) -> Result<String, opngw::BoxError> {
///         let shop = self.shop.clone();
///         let id: String = step.run("reserve", move || async move { Ok::<_, opngw::BoxError>(shop) }).await?;
///         Ok(id)
///     }
/// }
/// let workflow = Workflow::from_entrypoint(Checkout { shop: "berlin".into() });
/// ```
pub trait WorkflowEntrypoint: Send + Sync + 'static {
    /// What completes the instance.
    type Output: Serialize;

    /// Runs the workflow; an error fails the instance.
    fn run(
        &self,
        event: WorkflowEvent,
        step: Step,
    ) -> impl Future<Output = Result<Self::Output, BoxError>> + Send;
}

impl Workflow {
    /// A workflow from a [`WorkflowEntrypoint`].
    pub fn from_entrypoint<W: WorkflowEntrypoint>(entrypoint: W) -> Self {
        let entrypoint = Arc::new(entrypoint);
        Self::new(move |event, step| {
            let entrypoint = entrypoint.clone();
            async move { entrypoint.run(event, step).await }
        })
    }
}

/// The durable points of a workflow. Cheap to clone; steps may run concurrently
/// (`tokio::join!`).
#[derive(Clone)]
pub struct Step {
    call: Arc<CallState>,
}

impl fmt::Debug for Step {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("Step")
            .field("instance", &self.call.event.instance_id)
            .finish()
    }
}

struct CallState {
    recorded: Map<String, Json>,
    event: WorkflowEvent,
    now: Arc<dyn Fn() -> SystemTime + Send + Sync>,
    state: Mutex<State>,
    /// Woken when `next` is set: the runner stops polling the workflow.
    suspended: Notify,
    /// Woken when a step's task ends (running count, finished names).
    changed: Notify,
}

#[derive(Default)]
struct State {
    done: Vec<(String, Json, usize)>,
    outputs: HashMap<String, Json>,
    spent: usize,
    running: usize,
    started: HashSet<String>,
    finished: HashSet<String>,
    next: Option<Json>,
}

enum Action {
    Start,
    Wait,
    Suspend,
    Continue,
}

enum Replay {
    New,
    Output(Json),
}

fn message(error: &(dyn std::error::Error + 'static)) -> String {
    let text = error.to_string();
    util_truncate(if text.is_empty() { "error" } else { &text })
}

fn util_truncate(text: &str) -> String {
    crate::queue::truncate(text, 4096)
}

fn non_retryable(error: &(dyn std::error::Error + 'static)) -> bool {
    let mut current = Some(error);
    while let Some(e) = current {
        if e.is::<NonRetryableError>() {
            return true;
        }
        current = e.source();
    }
    false
}

fn check_name(name: &str) -> Result<(), StepError> {
    if name.is_empty() || name.chars().count() > MAX_STEP_NAME {
        return Err(StepError::invalid(
            name,
            format!("step names have 1–{MAX_STEP_NAME} characters"),
        ));
    }
    Ok(())
}

fn failure(name: &str, error: &str, non_retryable: bool, config: &StepConfig) -> Json {
    let mut out = json!({ "kind": "retry", "name": name, "error": error });
    if non_retryable {
        // Limit 0: the engine records the error at once and the next call returns it here.
        out["retries"] = json!({ "limit": 0 });
    } else if let Some(r) = &config.retries {
        let mut wire = json!({ "limit": r.limit });
        if let Some(d) = r.delay {
            wire["delay_ms"] = json!(d.as_millis() as u64);
        }
        if let Some(b) = r.backoff {
            wire["backoff"] = json!(match b {
                Backoff::Constant => "constant",
                Backoff::Linear => "linear",
                Backoff::Exponential => "exponential",
            });
        }
        out["retries"] = wire;
    }
    out
}

impl CallState {
    fn lock(&self) -> MutexGuard<'_, State> {
        self.state
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner)
    }

    fn replayed(&self, name: &str) -> Result<Replay, StepError> {
        if let Some(v) = self.lock().outputs.get(name) {
            return Ok(Replay::Output(v.clone()));
        }
        if let Some(step) = self.recorded.get(name).and_then(Json::as_object) {
            if let Some(output) = step.get("output") {
                return Ok(Replay::Output(output.clone()));
            }
            if let Some(error) = step.get("error").filter(|e| !e.is_null()) {
                let attempts = step.get("attempts").and_then(Json::as_u64).unwrap_or(1) as u32;
                let message = error
                    .as_str()
                    .map_or_else(|| error.to_string(), str::to_string);
                return Err(StepError {
                    step: name.to_string(),
                    message,
                    attempts,
                });
            }
        }
        Ok(Replay::New)
    }

    /// Records what comes next (the first one wins) and wakes the runner.
    fn suspend(&self, what: Json) {
        let mut state = self.lock();
        if state.next.is_none() {
            state.next = Some(what);
        }
        drop(state);
        self.suspended.notify_one();
    }

    fn is_suspended(&self) -> bool {
        self.lock().next.is_some()
    }
}

/// Never returns: the call is suspended and the runner stops polling the workflow.
async fn suspended<T>() -> T {
    std::future::pending().await
}

fn decode<T: DeserializeOwned>(name: &str, value: Json) -> Result<T, StepError> {
    serde_json::from_value(value).map_err(|e| {
        StepError::invalid(
            name,
            format!("the recorded output does not fit the step's type: {e}"),
        )
    })
}

impl Step {
    /// The workflow's instance.
    pub fn event(&self) -> &WorkflowEvent {
        &self.call.event
    }

    /// Runs `f` once as the step `name` (retried by the engine) and returns its output; later
    /// calls return the recorded output without calling `f`. A step out of retries returns
    /// [`StepError`] here, in this and every later call. The output goes through JSON, so the
    /// first run returns what a replay will. `do` in the other SDKs.
    pub async fn run<T, F, Fut, E>(&self, name: &str, f: F) -> Result<T, StepError>
    where
        T: Serialize + DeserializeOwned + Send + 'static,
        F: FnOnce() -> Fut + Send + 'static,
        Fut: Future<Output = Result<T, E>> + Send + 'static,
        E: Into<BoxError> + 'static,
    {
        self.run_with(name, StepConfig::default(), f).await
    }

    /// [`Step::run`] with retries and a timeout of its own.
    pub async fn run_with<T, F, Fut, E>(
        &self,
        name: &str,
        config: StepConfig,
        f: F,
    ) -> Result<T, StepError>
    where
        T: Serialize + DeserializeOwned + Send + 'static,
        F: FnOnce() -> Fut + Send + 'static,
        Fut: Future<Output = Result<T, E>> + Send + 'static,
        E: Into<BoxError> + 'static,
    {
        check_name(name)?;
        let call = &self.call;
        loop {
            if let Replay::Output(v) = call.replayed(name)? {
                return decode(name, v);
            }
            let changed = call.changed.notified();
            let mut changed = pin!(changed);
            changed.as_mut().enable();
            // Decided under the lock, acted on after it (no guard across an await).
            let action = {
                let mut state = call.lock();
                if state.next.is_some() {
                    Action::Suspend
                } else if !state.started.contains(name) {
                    if state.spent >= CALL_OUTPUT_BUDGET {
                        Action::Continue
                    } else {
                        state.started.insert(name.to_string());
                        state.running += 1;
                        Action::Start
                    }
                } else if state.finished.contains(name) {
                    // It failed in this call: the call is suspended.
                    Action::Suspend
                } else {
                    Action::Wait
                }
            };
            match action {
                Action::Start => break,
                Action::Suspend => return suspended().await,
                Action::Continue => {
                    call.suspend(json!({ "kind": "continue" }));
                    return suspended().await;
                }
                Action::Wait => {}
            }
            // The same name runs in another future: its outcome is this one's.
            changed.await;
        }
        let task = tokio::spawn(attempt(call.clone(), name.to_string(), config, f));
        match task.await {
            Ok(Some(value)) => decode(name, value),
            // Failed (the call is suspended), or the task was lost with the runtime.
            _ => suspended().await,
        }
    }

    /// Sleeps for `duration`; nothing runs meanwhile.
    pub async fn sleep(&self, name: &str, duration: Duration) -> Result<(), StepError> {
        let until = (self.call.now)() + duration;
        self.sleep_until(name, until).await
    }

    /// Sleeps until `until`.
    pub async fn sleep_until(&self, name: &str, until: SystemTime) -> Result<(), StepError> {
        check_name(name)?;
        if let Replay::Output(_) = self.call.replayed(name)? {
            return Ok(());
        }
        self.call
            .suspend(json!({ "kind": "sleep", "name": name, "until": util::iso_millis(until) }));
        suspended().await
    }

    /// Waits for an event of `event_type` sent to the instance (`send_event`); after `timeout`
    /// (default 24 hours) it returns a [`StepError`] with [`StepError::is_timeout`].
    pub async fn wait_for_event<T: DeserializeOwned>(
        &self,
        name: &str,
        event_type: &str,
        timeout: Option<Duration>,
    ) -> Result<StepEvent<T>, StepError> {
        check_name(name)?;
        if event_type.is_empty() || event_type.chars().count() > MAX_STEP_NAME {
            return Err(StepError::invalid(
                name,
                format!("an event type has 1–{MAX_STEP_NAME} characters"),
            ));
        }
        if let Replay::Output(payload) = self.call.replayed(name)? {
            return Ok(StepEvent {
                event_type: event_type.to_string(),
                payload: decode(name, payload)?,
            });
        }
        let mut wait = json!({ "kind": "wait", "name": name, "event": event_type });
        if let Some(t) = timeout {
            wait["timeout_ms"] = json!(t.as_millis() as u64);
        }
        self.call.suspend(wait);
        suspended().await
    }
}

/// One attempt of a step, in a task of its own: the bookkeeping happens here, so it holds even
/// when the workflow future that started it is dropped.
async fn attempt<T, F, Fut, E>(
    call: Arc<CallState>,
    name: String,
    config: StepConfig,
    f: F,
) -> Option<Json>
where
    T: Serialize + Send + 'static,
    F: FnOnce() -> Fut + Send + 'static,
    Fut: Future<Output = Result<T, E>> + Send + 'static,
    E: Into<BoxError> + 'static,
{
    let work = tokio::spawn(async move { f().await.map_err(Into::into) });
    let abort = work.abort_handle();
    let joined = match config.timeout {
        Some(t) => match tokio::time::timeout(t, work).await {
            Ok(joined) => Some(joined),
            Err(_) => {
                abort.abort();
                None
            }
        },
        None => Some(work.await),
    };
    let outcome: Result<(Json, usize), (String, bool)> = match joined {
        None => Err((
            format!(
                "step {name} took longer than {:?}",
                config.timeout.unwrap_or_default()
            ),
            false,
        )),
        Some(Err(join)) if join.is_panic() => Err((format!("step {name} panicked"), false)),
        Some(Err(_)) => Err((format!("step {name} was cancelled"), false)),
        Some(Ok(Err(e))) => Err((message(e.as_ref()), non_retryable(e.as_ref()))),
        Some(Ok(Ok(value))) => match serde_json::to_vec(&value) {
            Err(e) => Err((format!("the output of step {name} is not JSON: {e}"), true)),
            Ok(text) if text.len() > MAX_STEP_OUTPUT => Err((
                format!("the output of step {name} is larger than 1 MiB"),
                true,
            )),
            Ok(text) => match serde_json::from_slice::<Json>(&text) {
                Ok(v) => Ok((v, text.len())),
                Err(e) => Err((format!("the output of step {name} is not JSON: {e}"), true)),
            },
        },
    };
    let result = {
        let mut state = call.lock();
        state.running -= 1;
        state.finished.insert(name.clone());
        match outcome {
            Ok((value, size)) => {
                // Kept even when another step suspended the call meanwhile: it ran.
                state
                    .done
                    .push((name.clone(), value.clone(), size + name.len() + 32));
                state.outputs.insert(name, value.clone());
                state.spent += size;
                Some(value)
            }
            Err((error, non_retryable)) => {
                if state.next.is_none() {
                    state.next = Some(failure(&name, &error, non_retryable, &config));
                }
                None
            }
        }
    };
    if result.is_none() {
        call.suspended.notify_one();
    }
    call.changed.notify_waiters();
    result
}

fn parse_call(
    body: &[u8],
    now: Arc<dyn Fn() -> SystemTime + Send + Sync>,
) -> Result<CallState, Error> {
    let bad = |m: String| Error::new(ErrorKind::Invalid, "bad_request", m);
    let body: Json = serde_json::from_slice(body)
        .map_err(|e| bad(format!("the workflow call is not valid JSON: {e}")))?;
    let Some(obj) = body.as_object() else {
        return Err(bad("the workflow call is not a JSON object".into()));
    };
    if obj.get("version") != Some(&json!(1)) {
        return Err(bad(format!(
            "workflow call version {} is not supported",
            obj.get("version").unwrap_or(&Json::Null)
        )));
    }
    let Some(instance) = obj.get("instance").and_then(Json::as_object) else {
        return Err(bad("the workflow call has no instance".into()));
    };
    let timestamp = instance
        .get("created_at")
        .and_then(Json::as_str)
        .and_then(util::parse_iso)
        .unwrap_or_else(SystemTime::now);
    Ok(CallState {
        recorded: obj
            .get("steps")
            .and_then(Json::as_object)
            .cloned()
            .unwrap_or_default(),
        event: WorkflowEvent {
            payload: instance.get("params").cloned().unwrap_or(Json::Null),
            timestamp,
            instance_id: instance
                .get("id")
                .and_then(Json::as_str)
                .unwrap_or_default()
                .to_string(),
            workflow: obj
                .get("workflow")
                .and_then(Json::as_str)
                .unwrap_or_default()
                .to_string(),
        },
        now,
        state: Mutex::new(State::default()),
        suspended: Notify::new(),
        changed: Notify::new(),
    })
}

/// Answers one call of the engine (the body of `POST /.opngw/v1/workflow`).
///
/// It replays the workflow against the recorded steps and runs new work until the first step
/// that sleeps, waits or fails. [`Invocations`](crate::Invocations) calls it; use it directly to
/// serve the path yourself. An error means the body is not a workflow call.
pub async fn run_workflow(workflow: &Workflow, body: &[u8]) -> Result<Json, Error> {
    run_workflow_with_clock(workflow, body, SystemTime::now).await
}

/// [`run_workflow`] with a clock of its own (for `sleep` in tests).
pub async fn run_workflow_with_clock(
    workflow: &Workflow,
    body: &[u8],
    now: impl Fn() -> SystemTime + Send + Sync + 'static,
) -> Result<Json, Error> {
    let call = Arc::new(parse_call(body, Arc::new(now))?);
    let step = Step { call: call.clone() };
    let outcome: Option<Result<Json, BoxError>> = {
        let mut run = (workflow.run)(call.event.clone(), step);
        let notified = call.suspended.notified();
        let mut notified = pin!(notified);
        poll_fn(|cx| {
            if let Poll::Ready(r) = run.as_mut().poll(cx) {
                return Poll::Ready(Some(r));
            }
            if notified.as_mut().poll(cx).is_ready() || call.is_suspended() {
                return Poll::Ready(None);
            }
            Poll::Pending
        })
        .await
        // The workflow future is dropped here: suspended steps never resume.
    };
    // Steps still running (in their tasks) finish first, so their outputs are kept.
    loop {
        let changed = call.changed.notified();
        let mut changed = pin!(changed);
        changed.as_mut().enable();
        if call.lock().running == 0 {
            break;
        }
        changed.await;
    }
    Ok(answer(&call, outcome))
}

fn answer(call: &CallState, outcome: Option<Result<Json, BoxError>>) -> Json {
    let (next, mut done) = {
        let state = call.lock();
        (state.next.clone(), state.done.clone())
    };
    let mut result = match (next, outcome) {
        (Some(next), _) => next,
        (None, None) => json!({ "kind": "continue" }),
        (None, Some(Ok(output))) => {
            let size = serde_json::to_vec(&output).map_or(usize::MAX, |v| v.len());
            if size > MAX_STEP_OUTPUT {
                json!({ "kind": "fail", "error": "the output is larger than 1 MiB" })
            } else {
                json!({ "kind": "complete", "output": output })
            }
        }
        (None, Some(Err(e))) => json!({ "kind": "fail", "error": message(e.as_ref()) }),
    };
    // Keep the answer within 1 MiB: steps that do not fit run again in the next call.
    let mut size = done.iter().map(|d| d.2).sum::<usize>()
        + serde_json::to_vec(&result).map_or(0, |v| v.len())
        + 64;
    while size > MAX_INVOCATION_BODY && done.len() > 1 {
        if let Some(d) = done.pop() {
            size -= d.2;
        }
        result = json!({ "kind": "continue" });
    }
    let steps: Vec<Json> = done
        .into_iter()
        .map(|(n, o, _)| json!({ "name": n, "output": o }))
        .collect();
    json!({ "steps": steps, "next": result })
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::atomic::{AtomicUsize, Ordering};

    fn call(steps: Json) -> Vec<u8> {
        serde_json::to_vec(&json!({
            "version": 1,
            "workflow": "checkout",
            "instance": {"id": "i1", "params": {"order": 7}, "created_at": "2026-12-04T10:00:00.000Z"},
            "steps": steps,
        }))
        .unwrap()
    }

    fn checkout(counter: Arc<AtomicUsize>) -> Workflow {
        Workflow::new(move |event: WorkflowEvent, step: Step| {
            let counter = counter.clone();
            async move {
                #[derive(serde::Deserialize)]
                struct P {
                    order: u64,
                }
                let p: P = event.params()?;
                let c = counter.clone();
                let reserved: String = step
                    .run("reserve", move || async move {
                        c.fetch_add(1, Ordering::SeqCst);
                        Ok::<_, std::io::Error>(format!("r-{}", p.order))
                    })
                    .await?;
                step.sleep("cool-off", Duration::from_secs(600)).await?;
                let ev: StepEvent<Json> = step
                    .wait_for_event("approval", "approved", Some(Duration::from_secs(60)))
                    .await?;
                Ok::<_, BoxError>(json!({ "reserved": reserved, "by": ev.payload["by"] }))
            }
        })
    }

    #[tokio::test]
    async fn replay_sleep_wait_complete() {
        let counter = Arc::new(AtomicUsize::new(0));
        let wf = checkout(counter.clone());
        let clock = || util::from_unix_secs(1_764_842_400);
        let first = run_workflow_with_clock(&wf, &call(json!({})), clock)
            .await
            .unwrap();
        assert_eq!(
            first["steps"],
            json!([{"name": "reserve", "output": "r-7"}])
        );
        assert_eq!(
            first["next"],
            json!({"kind": "sleep", "name": "cool-off", "until": "2025-12-04T10:10:00.000Z"})
        );
        let second = run_workflow(
            &wf,
            &call(json!({"reserve": {"output": "r-7"}, "cool-off": {"output": null}})),
        )
        .await
        .unwrap();
        assert_eq!(second["steps"], json!([]));
        assert_eq!(
            second["next"],
            json!({"kind": "wait", "name": "approval", "event": "approved", "timeout_ms": 60000})
        );
        let done = run_workflow(
            &wf,
            &call(json!({"reserve": {"output": "r-7"}, "cool-off": {"output": null}, "approval": {"output": {"by": "ops"}}})),
        )
        .await
        .unwrap();
        assert_eq!(
            done["next"],
            json!({"kind": "complete", "output": {"reserved": "r-7", "by": "ops"}})
        );
        assert_eq!(counter.load(Ordering::SeqCst), 1);
        // A wait that timed out is a StepError the workflow did not handle: the instance fails.
        let timeout = run_workflow(
            &wf,
            &call(json!({"reserve": {"output": "r-7"}, "cool-off": {"output": null}, "approval": {"error": "timeout", "attempts": 1}})),
        )
        .await
        .unwrap();
        assert_eq!(
            timeout["next"],
            json!({"kind": "fail", "error": "step approval: timeout"})
        );
    }

    #[tokio::test]
    async fn failures_and_retries() {
        let wf = Workflow::new(|_e: WorkflowEvent, step: Step| async move {
            let a: u32 = step
                .run_with("flaky", StepConfig::retries(3), || async {
                    Err::<u32, _>("boom")
                })
                .await?;
            Ok::<_, BoxError>(a)
        });
        let out = run_workflow(&wf, &call(json!({}))).await.unwrap();
        assert_eq!(
            out["next"],
            json!({"kind": "retry", "name": "flaky", "error": "boom", "retries": {"limit": 3}})
        );
        let wf = Workflow::new(|_e: WorkflowEvent, step: Step| async move {
            let r = step
                .run("final", || async {
                    Err::<u32, BoxError>(NonRetryableError::new("nope").into())
                })
                .await;
            match r {
                Err(e) => Ok::<_, BoxError>(format!("handled {} after {}", e.message, e.attempts)),
                Ok(v) => Ok(v.to_string()),
            }
        });
        let out = run_workflow(&wf, &call(json!({}))).await.unwrap();
        assert_eq!(out["next"]["retries"], json!({"limit": 0}));
        let out = run_workflow(
            &wf,
            &call(json!({"final": {"error": "nope", "attempts": 1}})),
        )
        .await
        .unwrap();
        assert_eq!(
            out["next"],
            json!({"kind": "complete", "output": "handled nope after 1"})
        );
        // A timeout cancels the attempt.
        let wf = Workflow::new(|_e: WorkflowEvent, step: Step| async move {
            let v: u8 = step
                .run_with(
                    "slow",
                    StepConfig::default().timeout(Duration::from_millis(20)),
                    || async {
                        tokio::time::sleep(Duration::from_secs(10)).await;
                        Ok::<_, std::io::Error>(1)
                    },
                )
                .await?;
            Ok::<_, BoxError>(v)
        });
        let out = run_workflow(&wf, &call(json!({}))).await.unwrap();
        assert_eq!(out["next"]["kind"], "retry");
        assert!(
            out["next"]["error"]
                .as_str()
                .unwrap()
                .contains("took longer")
        );
        // A panic is a failed attempt.
        let wf = Workflow::new(|_e: WorkflowEvent, step: Step| async move {
            let v: u8 = step
                .run("bad", || async {
                    if true {
                        panic!("oops");
                    }
                    Ok::<u8, std::io::Error>(1)
                })
                .await?;
            Ok::<_, BoxError>(v)
        });
        let out = run_workflow(&wf, &call(json!({}))).await.unwrap();
        assert_eq!(out["next"]["error"], "step bad panicked");
        assert!(run_workflow(&wf, b"{}").await.is_err());
    }

    #[tokio::test]
    async fn concurrent_steps_settle_before_the_answer() {
        let wf = Workflow::new(|_e: WorkflowEvent, step: Step| async move {
            let fast = step.run("fast", || async { Err::<u8, _>("fails") });
            let slow = step.run("slow", || async {
                tokio::time::sleep(Duration::from_millis(50)).await;
                Ok::<_, std::io::Error>(2u8)
            });
            let same = step.run("slow", || async { Ok::<_, std::io::Error>(99u8) });
            let (a, b, c) = tokio::join!(fast, slow, same);
            Ok::<_, BoxError>(a? + b? + c?)
        });
        let out = run_workflow(&wf, &call(json!({}))).await.unwrap();
        assert_eq!(out["steps"], json!([{"name": "slow", "output": 2}]));
        assert_eq!(out["next"]["name"], "fast");
    }
}
