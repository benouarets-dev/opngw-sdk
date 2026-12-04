//! A local stand-in for opngw's workflow engine, on a clock of its own.

use std::collections::HashMap;
use std::fmt;
use std::future::Future;
use std::pin::Pin;
use std::sync::{Arc, Mutex, MutexGuard};
use std::time::{Duration, SystemTime};

use serde_json::{Map, Value as Json, json};

use super::uuid4;
use crate::error::{Error, ErrorKind, Result};
use crate::util;
use crate::workflow_binding::valid_instance_id;
use crate::workflows::{Workflow, run_workflow_with_clock};

/// The dev runtime's time: the real clock, or a virtual one that tests set and advance. Cheap
/// to clone; clones share the time.
#[derive(Clone)]
pub struct Clock(Arc<Option<Mutex<SystemTime>>>);

impl fmt::Debug for Clock {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self.0.as_ref() {
            None => f.write_str("Clock(real)"),
            Some(_) => write!(f, "Clock(virtual, {})", util::iso_millis(self.now())),
        }
    }
}

impl Clock {
    /// A virtual clock that starts at `t` and moves only with [`set`](Clock::set) and
    /// [`advance`](Clock::advance).
    pub fn new(t: SystemTime) -> Self {
        Self(Arc::new(Some(Mutex::new(t))))
    }

    /// The wall clock.
    pub fn real() -> Self {
        Self(Arc::new(None))
    }

    /// The clock's time.
    pub fn now(&self) -> SystemTime {
        match self.0.as_ref() {
            None => SystemTime::now(),
            Some(t) => *t.lock().unwrap_or_else(std::sync::PoisonError::into_inner),
        }
    }

    /// Whether the clock moves only with `set` and `advance`.
    pub fn is_virtual(&self) -> bool {
        self.0.is_some()
    }

    /// Moves a virtual clock to `t` (never backwards); it does nothing to the real clock.
    pub fn set(&self, t: SystemTime) {
        if let Some(now) = self.0.as_ref() {
            let mut now = now
                .lock()
                .unwrap_or_else(std::sync::PoisonError::into_inner);
            if t > *now {
                *now = t;
            }
        }
    }

    /// Moves a virtual clock by `d`.
    pub fn advance(&self, d: Duration) {
        self.set(self.now() + d);
    }
}

/// The status of an instance in the engine. The bindings RPC reports sleeping and waiting as
/// `waiting` and retrying as `running`.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum WorkflowStatus {
    /// Due for a call.
    Queued,
    /// In a call.
    Running,
    /// In a step's sleep.
    Sleeping,
    /// Waiting for an event.
    Waiting,
    /// Waiting for a retry of a failed step or call.
    Retrying,
    /// Held by a pause.
    Paused,
    /// Ended with an output.
    Complete,
    /// Ended with an error.
    Errored,
    /// Ended by terminate.
    Terminated,
}

impl WorkflowStatus {
    /// The engine's name of the status (`queued`, `running`, …).
    pub fn as_str(self) -> &'static str {
        match self {
            Self::Queued => "queued",
            Self::Running => "running",
            Self::Sleeping => "sleeping",
            Self::Waiting => "waiting",
            Self::Retrying => "retrying",
            Self::Paused => "paused",
            Self::Complete => "complete",
            Self::Errored => "errored",
            Self::Terminated => "terminated",
        }
    }

    /// The status as the bindings RPC reports it (Cloudflare's names).
    pub fn wire(self) -> &'static str {
        match self {
            Self::Retrying => "running",
            Self::Sleeping => "waiting",
            s => s.as_str(),
        }
    }

    /// Whether the instance has ended (complete, errored or terminated).
    pub fn is_ended(self) -> bool {
        matches!(self, Self::Complete | Self::Errored | Self::Terminated)
    }
}

impl fmt::Display for WorkflowStatus {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(self.as_str())
    }
}

/// A step as the engine recorded it.
#[derive(Debug, Clone, PartialEq)]
pub struct WorkflowStep {
    /// The step's name.
    pub name: String,
    /// `complete`, `failed`, `sleeping` or `waiting`.
    pub status: String,
    /// The output of a complete step.
    pub output: Option<Json>,
    /// The error of a step that failed for good.
    pub error: Option<String>,
    /// The attempts so far.
    pub attempts: u32,
}

impl WorkflowStep {
    fn new(name: &str, status: &str, attempts: u32) -> Self {
        Self {
            name: name.to_string(),
            status: status.to_string(),
            output: None,
            error: None,
            attempts,
        }
    }

    fn output(mut self, output: Json) -> Self {
        self.output = Some(output);
        self
    }

    fn failed_for_good(&self) -> bool {
        self.status == "failed" && self.error.is_some()
    }
}

/// Options of a [`WorkflowEngine`].
#[derive(Debug, Clone, Default)]
pub struct WorkflowEngineOptions {
    /// The workflow's name in each call; default `workflow`.
    pub name: Option<String>,
    /// The component's `workflow.retries`; default 3.
    pub retries: Option<u32>,
    /// The engine's time; default a virtual clock at the current time.
    pub clock: Option<Clock>,
}

/// Engine limits, as opngw's workflow engine has them.
const RETRY_DELAY: Duration = Duration::from_secs(10);
const MIN_RETRY_DELAY: Duration = Duration::from_secs(1);
const MAX_RETRY_DELAY: Duration = Duration::from_secs(3600);
const MAX_STEP_RETRIES: u32 = 100;
const MAX_INSTANCE_CALLS: u32 = 10_000;
const WAIT_TIMEOUT: Duration = Duration::from_secs(24 * 3600);
const MAX_SLEEP: Duration = Duration::from_secs(365 * 24 * 3600);

type BoxFuture<T> = Pin<Box<dyn Future<Output = T> + Send + 'static>>;
type Caller =
    Arc<dyn Fn(Vec<u8>) -> BoxFuture<std::result::Result<(u16, Vec<u8>), String>> + Send + Sync>;

struct Shared {
    name: String,
    retries: u32,
    clock: Clock,
    call: Caller,
}

/// A local stand-in for opngw's workflow engine: it keeps each instance's steps, calls the
/// workflow the way the engine does (replay plus new work), and applies the answer's `next`
/// (sleeps, waits, retries with backoff). On a virtual clock a test sees a workflow through to
/// its end in milliseconds. Cheap to clone.
#[derive(Clone)]
pub struct WorkflowEngine {
    shared: Arc<Shared>,
    instances: Arc<Mutex<(u64, HashMap<String, WorkflowInstance>)>>,
}

impl fmt::Debug for WorkflowEngine {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "WorkflowEngine({:?})", self.shared.name)
    }
}

impl WorkflowEngine {
    /// Runs `workflow` in this process
    /// ([`run_workflow_with_clock`](crate::workflows::run_workflow_with_clock) on the engine's
    /// clock).
    pub fn new(workflow: Workflow, options: WorkflowEngineOptions) -> Self {
        let clock = options
            .clock
            .clone()
            .unwrap_or_else(|| Clock::new(SystemTime::now()));
        let at = clock.clone();
        let call: Caller = Arc::new(move |body: Vec<u8>| {
            let workflow = workflow.clone();
            let clock = at.clone();
            Box::pin(async move {
                let run = tokio::spawn(async move {
                    run_workflow_with_clock(&workflow, &body, move || clock.now()).await
                });
                match run.await {
                    Ok(Ok(answer)) => Ok((200, serde_json::to_vec(&answer).unwrap_or_default())),
                    Ok(Err(e)) => Err(e.message().to_string()),
                    Err(_) => Err("the workflow panicked".to_string()),
                }
            })
        });
        Self::build(
            call,
            WorkflowEngineOptions {
                clock: Some(clock),
                ..options
            },
        )
    }

    /// Sends every call (the body of `POST /.opngw/v1/workflow`) through `call`, which answers
    /// the status and body (for example a component over HTTP).
    pub fn with_caller<F, Fut, E>(call: F, options: WorkflowEngineOptions) -> Self
    where
        F: Fn(Vec<u8>) -> Fut + Send + Sync + 'static,
        Fut: Future<Output = std::result::Result<(u16, Vec<u8>), E>> + Send + 'static,
        E: fmt::Display,
    {
        let call: Caller = Arc::new(move |body| {
            let fut = call(body);
            Box::pin(async move { fut.await.map_err(|e| e.to_string()) })
        });
        Self::build(call, options)
    }

    fn build(call: Caller, options: WorkflowEngineOptions) -> Self {
        Self {
            shared: Arc::new(Shared {
                name: options
                    .name
                    .filter(|n| !n.is_empty())
                    .unwrap_or_else(|| "workflow".to_string()),
                retries: options.retries.unwrap_or(3),
                clock: options
                    .clock
                    .unwrap_or_else(|| Clock::new(SystemTime::now())),
                call,
            }),
            instances: Arc::default(),
        }
    }

    /// The workflow's name in each call.
    pub fn name(&self) -> &str {
        &self.shared.name
    }

    /// The engine's clock.
    pub fn clock(&self) -> &Clock {
        &self.shared.clock
    }

    /// Starts an instance with `params`; `None` (or an empty id) gets a random UUID. A taken id
    /// fails with [`ErrorKind::InstanceExists`], one that is not an instance id with
    /// [`ErrorKind::Invalid`].
    pub fn create(&self, id: Option<&str>, params: Json) -> Result<WorkflowInstance> {
        let id = match id.filter(|i| !i.is_empty()) {
            None => uuid4(),
            Some(i) if valid_instance_id(i) => i.to_string(),
            Some(i) => {
                return Err(Error::invalid(
                    None,
                    format!("dev: {i:?} is not an instance id"),
                ));
            }
        };
        let mut instances = self
            .instances
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        if instances.1.contains_key(&id) {
            return Err(Error::new(
                ErrorKind::InstanceExists,
                "instance_exists",
                format!("dev: instance {id} exists already"),
            ));
        }
        instances.0 += 1;
        let now = self.shared.clock.now();
        let instance = WorkflowInstance(Arc::new(InstanceInner {
            shared: self.shared.clone(),
            id: id.clone(),
            params,
            created: now,
            seq: instances.0,
            state: Mutex::new(InstanceState::new(now)),
        }));
        instances.1.insert(id, instance.clone());
        Ok(instance)
    }

    /// The instance with that id.
    pub fn instance(&self, id: &str) -> Option<WorkflowInstance> {
        self.instances
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner)
            .1
            .get(id)
            .cloned()
    }

    /// Every instance, oldest first.
    pub fn instances(&self) -> Vec<WorkflowInstance> {
        let mut out: Vec<WorkflowInstance> = self
            .instances
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner)
            .1
            .values()
            .cloned()
            .collect();
        out.sort_by_key(|i| (i.0.created, i.0.seq));
        out
    }

    /// Calls every instance that is due at the engine's time, once; returns how many it called.
    pub async fn run_due(&self) -> usize {
        let mut n = 0;
        for instance in self.instances() {
            if instance.is_due() {
                n += 1;
                instance.call().await;
            }
        }
        n
    }
}

struct InstanceInner {
    shared: Arc<Shared>,
    id: String,
    params: Json,
    created: SystemTime,
    seq: u64,
    state: Mutex<InstanceState>,
}

struct InstanceState {
    busy: bool,
    status: WorkflowStatus,
    /// The status a pause interrupted.
    paused: WorkflowStatus,
    output: Option<Json>,
    error: Option<String>,
    attempt: u32,
    calls: u32,
    next_at: Option<SystemTime>,
    wait_step: Option<String>,
    wait_event: Option<String>,
    steps: HashMap<String, WorkflowStep>,
    order: Vec<String>,
    events: Vec<(String, Json)>,
    answers: Vec<Json>,
}

impl InstanceState {
    fn new(now: SystemTime) -> Self {
        Self {
            busy: false,
            status: WorkflowStatus::Queued,
            paused: WorkflowStatus::Queued,
            output: None,
            error: None,
            attempt: 0,
            calls: 0,
            next_at: Some(now),
            wait_step: None,
            wait_event: None,
            steps: HashMap::new(),
            order: Vec::new(),
            events: Vec::new(),
            answers: Vec::new(),
        }
    }

    fn record(&mut self, step: WorkflowStep) -> std::result::Result<(), String> {
        if !self.steps.contains_key(&step.name) {
            self.order.push(step.name.clone());
        }
        self.steps.insert(step.name.clone(), step);
        if self.steps.len() > 1024 {
            return Err("more than 1024 steps".into());
        }
        Ok(())
    }

    fn take_event(&mut self, kind: &str) -> Option<Json> {
        let at = self.events.iter().position(|(k, _)| k == kind)?;
        Some(self.events.remove(at).1)
    }

    fn finish(&mut self, status: WorkflowStatus) {
        self.status = status;
        self.next_at = None;
    }

    /// Keeps a pause that came during a call.
    fn repause(&mut self, paused: bool) {
        if paused && !self.status.is_ended() {
            self.paused = self.status;
            self.status = WorkflowStatus::Paused;
        }
    }

    fn attempts(&self, name: &str) -> u32 {
        self.steps.get(name).map_or(1, |s| s.attempts + 1)
    }

    fn apply(
        &mut self,
        answer: &Json,
        now: SystemTime,
        retries: u32,
    ) -> std::result::Result<(), String> {
        let mut finished = 0;
        for done in answer
            .get("steps")
            .and_then(Json::as_array)
            .into_iter()
            .flatten()
        {
            let name = done.get("name").and_then(Json::as_str).unwrap_or_default();
            if self.steps.get(name).is_some_and(|s| s.status == "complete") {
                continue;
            }
            let output = done.get("output").cloned().unwrap_or(Json::Null);
            let attempts = self.attempts(name);
            self.record(WorkflowStep::new(name, "complete", attempts).output(output))?;
            finished += 1;
        }
        let next = &answer["next"];
        let text = |key: &str| next.get(key).and_then(Json::as_str).unwrap_or_default();
        let name = text("name");
        match text("kind") {
            "continue" => {
                self.status = WorkflowStatus::Queued;
                self.next_at = Some(if finished == 0 {
                    now + MIN_RETRY_DELAY
                } else {
                    now
                });
            }
            "sleep" => {
                let until = util::parse_iso(text("until"))
                    .ok_or_else(|| format!("sleep until {:?}: not a date", text("until")))?;
                let until = until.max(now).min(now + MAX_SLEEP);
                let attempts = self.attempts(name);
                self.record(WorkflowStep::new(name, "sleeping", attempts))?;
                self.status = WorkflowStatus::Sleeping;
                self.next_at = Some(until);
                self.wait_step = Some(name.to_string());
            }
            "wait" => {
                let event = text("event");
                let attempts = self.attempts(name);
                if let Some(payload) = self.take_event(event) {
                    self.record(WorkflowStep::new(name, "complete", attempts).output(payload))?;
                    self.status = WorkflowStatus::Queued;
                    self.next_at = Some(now);
                    return Ok(());
                }
                self.record(WorkflowStep::new(name, "waiting", attempts))?;
                let timeout = next
                    .get("timeout_ms")
                    .and_then(Json::as_u64)
                    .map_or(WAIT_TIMEOUT, Duration::from_millis);
                self.status = WorkflowStatus::Waiting;
                self.next_at = Some(now + timeout.min(MAX_SLEEP));
                self.wait_step = Some(name.to_string());
                self.wait_event = Some(event.to_string());
            }
            "retry" => {
                let error = text("error");
                if let Some(previous) = self.steps.get(name) {
                    if previous.failed_for_good() {
                        return Err(format!(
                            "retries_exhausted: step {name:?} failed for good after {} attempts and was answered with retry again: {error}",
                            previous.attempts
                        ));
                    }
                    if previous.status == "complete" {
                        return Err(format!(
                            "step {name:?} finished already and cannot be retried"
                        ));
                    }
                }
                let failed = self.attempts(name);
                let (mut limit, mut delay, mut backoff) = (retries, RETRY_DELAY, "exponential");
                if let Some(r) = next.get("retries").filter(|r| r.is_object()) {
                    if let Some(l) = r.get("limit").and_then(Json::as_u64) {
                        limit = u32::try_from(l).unwrap_or(u32::MAX);
                    }
                    if let Some(d) = r.get("delay_ms").and_then(Json::as_u64) {
                        delay = Duration::from_millis(d);
                    }
                    if let Some(b) = r
                        .get("backoff")
                        .and_then(Json::as_str)
                        .filter(|b| !b.is_empty())
                    {
                        backoff = b;
                    }
                }
                let exhausted = failed > limit.min(MAX_STEP_RETRIES);
                let mut step = WorkflowStep::new(name, "failed", failed);
                if exhausted {
                    step.error = Some(error.to_string());
                }
                self.record(step)?;
                if exhausted {
                    self.status = WorkflowStatus::Queued;
                    self.next_at = Some(now);
                } else {
                    self.status = WorkflowStatus::Retrying;
                    self.error = Some(error.to_string());
                    self.next_at = Some(now + backoff_delay(delay, backoff, failed));
                }
            }
            "complete" => {
                self.output = Some(next.get("output").cloned().unwrap_or(Json::Null));
                self.finish(WorkflowStatus::Complete);
            }
            "fail" => {
                self.error = Some(text("error").to_string());
                self.finish(WorkflowStatus::Errored);
            }
            other => return Err(format!("unknown next kind {other:?}")),
        }
        Ok(())
    }
}

fn clamp_delay(d: Duration) -> Duration {
    d.clamp(MIN_RETRY_DELAY, MAX_RETRY_DELAY)
}

fn backoff_delay(base: Duration, backoff: &str, attempt: u32) -> Duration {
    let n = attempt.max(1);
    let start = clamp_delay(base);
    match backoff {
        "constant" => start,
        "linear" => clamp_delay(start.saturating_mul(n)),
        _ => clamp_delay(start.saturating_mul(1 << (n - 1).min(30))),
    }
}

fn finished(id: &str) -> Error {
    Error::new(
        ErrorKind::InstanceFinished,
        "instance_finished",
        format!("dev: instance {id} has ended"),
    )
}

/// Options of [`WorkflowInstance::run`].
#[derive(Debug, Clone, Copy, Default)]
pub struct RunOptions {
    /// Lets a wait for an event that has not come run into its timeout.
    pub timeouts: bool,
    /// Bounds the calls; 0 means the engine's limit plus one.
    pub max_calls: u32,
}

/// One instance of a workflow in a [`WorkflowEngine`]. Cheap to clone.
#[derive(Clone)]
pub struct WorkflowInstance(Arc<InstanceInner>);

impl fmt::Debug for WorkflowInstance {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "WorkflowInstance({:?}, {})", self.0.id, self.status())
    }
}

impl WorkflowInstance {
    fn lock(&self) -> MutexGuard<'_, InstanceState> {
        self.0
            .state
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner)
    }

    fn now(&self) -> SystemTime {
        self.0.shared.clock.now()
    }

    /// The instance's id.
    pub fn id(&self) -> &str {
        &self.0.id
    }

    /// The instance's status.
    pub fn status(&self) -> WorkflowStatus {
        self.lock().status
    }

    /// The output of a complete instance.
    pub fn output(&self) -> Option<Json> {
        self.lock().output.clone()
    }

    /// Why the instance errored, or the error of its current retry.
    pub fn error(&self) -> Option<String> {
        self.lock().error.clone()
    }

    /// How many calls the instance had.
    pub fn calls(&self) -> u32 {
        self.lock().calls
    }

    /// When the instance is due next; `None` when nothing is scheduled.
    pub fn next_at(&self) -> Option<SystemTime> {
        self.lock().next_at
    }

    /// The recorded steps in the order they were first recorded.
    pub fn steps(&self) -> Vec<WorkflowStep> {
        let s = self.lock();
        s.order.iter().map(|n| s.steps[n].clone()).collect()
    }

    /// Every call's answer, in order.
    pub fn answers(&self) -> Vec<Json> {
        self.lock().answers.clone()
    }

    /// Whether the instance has ended (complete, errored or terminated).
    pub fn is_ended(&self) -> bool {
        self.status().is_ended()
    }

    /// Whether the instance should be called at the engine's time.
    pub fn is_due(&self) -> bool {
        let now = self.now();
        let s = self.lock();
        !s.busy
            && !s.status.is_ended()
            && s.status != WorkflowStatus::Paused
            && s.next_at.is_some_and(|t| t <= now)
    }

    /// Delivers an event, as `POST …/instances/{id}/events` does.
    pub fn send_event(&self, event_type: &str, payload: Json) -> Result<()> {
        let now = self.now();
        let mut s = self.lock();
        if s.status.is_ended() {
            return Err(finished(&self.0.id));
        }
        s.events.push((event_type.to_string(), payload));
        if s.status == WorkflowStatus::Waiting && s.wait_event.as_deref() == Some(event_type) {
            s.next_at = Some(now);
        }
        Ok(())
    }

    /// Holds the instance after its current call.
    pub fn pause(&self) -> Result<()> {
        let mut s = self.lock();
        if s.status.is_ended() {
            return Err(finished(&self.0.id));
        }
        if s.status != WorkflowStatus::Paused {
            s.paused = s.status;
            s.status = WorkflowStatus::Paused;
        }
        Ok(())
    }

    /// Lets a paused instance go on.
    pub fn resume(&self) -> Result<()> {
        let mut s = self.lock();
        if s.status.is_ended() {
            return Err(finished(&self.0.id));
        }
        if s.status == WorkflowStatus::Paused {
            s.status = s.paused;
        }
        Ok(())
    }

    /// Ends the instance.
    pub fn terminate(&self) -> Result<()> {
        let mut s = self.lock();
        if s.status.is_ended() {
            return Err(finished(&self.0.id));
        }
        s.finish(WorkflowStatus::Terminated);
        Ok(())
    }

    /// Drops steps and events and queues the instance again with its params; fails with
    /// [`ErrorKind::Busy`] during a call.
    pub fn restart(&self) -> Result<()> {
        let now = self.now();
        let mut s = self.lock();
        if s.busy {
            return Err(Error::new(
                ErrorKind::Busy,
                "busy",
                format!("dev: instance {} is in a call", self.0.id),
            ));
        }
        *s = InstanceState::new(now);
        Ok(())
    }

    /// Makes one call of the engine and applies what follows from its answer.
    pub async fn call(&self) {
        let shared = &self.0.shared;
        let now = self.now();
        let body = {
            let mut s = self.lock();
            if s.busy || s.status.is_ended() || s.status == WorkflowStatus::Paused {
                return;
            }
            if s.calls >= MAX_INSTANCE_CALLS {
                s.error = Some(format!(
                    "invocation_limit: the instance was called {} times, the most one instance may be called; retry or restart it to go on",
                    s.calls
                ));
                s.finish(WorkflowStatus::Errored);
                return;
            }
            if let Some(name) = s.wait_step.clone() {
                match s.status {
                    WorkflowStatus::Sleeping => {
                        let _ =
                            s.record(WorkflowStep::new(&name, "complete", 1).output(Json::Null));
                    }
                    WorkflowStatus::Waiting => {
                        let event = s.wait_event.clone().unwrap_or_default();
                        if let Some(payload) = s.take_event(&event) {
                            let _ =
                                s.record(WorkflowStep::new(&name, "complete", 1).output(payload));
                        } else if s.next_at.is_some_and(|t| t <= now) {
                            let mut step = WorkflowStep::new(&name, "failed", 1);
                            step.error = Some("timeout".into());
                            let _ = s.record(step);
                        } else {
                            return;
                        }
                    }
                    _ => {}
                }
                s.wait_step = None;
                s.wait_event = None;
            }
            s.calls += 1;
            s.busy = true;
            s.status = WorkflowStatus::Running;
            let mut steps = Map::new();
            for step in s.steps.values() {
                let wire = if step.status == "complete" {
                    json!({ "output": step.output.clone().unwrap_or(Json::Null) })
                } else if step.failed_for_good() {
                    json!({ "error": step.error, "attempts": step.attempts })
                } else if step.status == "failed" {
                    json!({ "attempts": step.attempts })
                } else {
                    continue;
                };
                steps.insert(step.name.clone(), wire);
            }
            serde_json::to_vec(&json!({
                "version": 1,
                "workflow": shared.name,
                "instance": {
                    "id": self.0.id,
                    "params": self.0.params,
                    "created_at": util::iso_millis(self.0.created),
                },
                "steps": steps,
            }))
            .unwrap_or_default()
        };
        let reply = (shared.call)(body).await;
        let mut s = self.lock();
        s.busy = false;
        if s.status == WorkflowStatus::Terminated {
            return;
        }
        let answer = match reply {
            Err(e) => Err(e),
            Ok((200, data)) => match serde_json::from_slice::<Json>(&data) {
                Ok(a) if a["next"]["kind"].as_str().is_some_and(|k| !k.is_empty()) => Ok(a),
                _ => Err("invalid answer".to_string()),
            },
            Ok((status, data)) => Err(format!(
                "status {status}: {}",
                String::from_utf8_lossy(&data)
            )),
        };
        let paused = s.status == WorkflowStatus::Paused;
        match answer {
            Err(problem) => {
                s.attempt += 1;
                s.error = Some(problem);
                if s.attempt > shared.retries {
                    s.finish(WorkflowStatus::Errored);
                } else {
                    s.status = WorkflowStatus::Retrying;
                    s.next_at = Some(now + backoff_delay(RETRY_DELAY, "exponential", s.attempt));
                }
            }
            Ok(answer) => {
                s.attempt = 0;
                s.error = None;
                if let Err(e) = s.apply(&answer, now, shared.retries) {
                    s.error = Some(e);
                    s.finish(WorkflowStatus::Errored);
                }
                s.answers.push(answer);
            }
        }
        s.repause(paused);
    }

    /// Calls the instance until it ends or waits for an event that has not come. On a virtual
    /// clock it moves the clock to each sleep's or retry's end; on the real clock it waits for
    /// them.
    pub async fn run(&self, options: RunOptions) -> Result<()> {
        let limit = if options.max_calls == 0 {
            MAX_INSTANCE_CALLS + 1
        } else {
            options.max_calls
        };
        let clock = self.0.shared.clock.clone();
        for _ in 0..limit {
            let (status, next, pending) = {
                let s = self.lock();
                let pending = s
                    .wait_event
                    .as_deref()
                    .is_some_and(|w| s.events.iter().any(|(k, _)| k == w));
                (s.status, s.next_at, pending)
            };
            if status.is_ended() || status == WorkflowStatus::Paused {
                return Ok(());
            }
            let now = clock.now();
            let later = next.is_none_or(|t| t > now);
            if status == WorkflowStatus::Waiting && !pending && !options.timeouts && later {
                return Ok(());
            }
            if let Some(t) = next.filter(|t| *t > now) {
                if !(status == WorkflowStatus::Waiting && pending) {
                    if clock.is_virtual() {
                        clock.set(t);
                    } else {
                        tokio::time::sleep(t.duration_since(now).unwrap_or_default()).await;
                    }
                }
            }
            self.call().await;
        }
        if self.is_ended() {
            return Ok(());
        }
        Err(Error::new(
            ErrorKind::Other,
            "too_many_calls",
            format!("dev: the workflow made more than {limit} calls"),
        ))
    }
}
