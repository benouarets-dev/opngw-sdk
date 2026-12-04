//! Workflow bindings (kind `workflow`), like a Cloudflare Workflows binding (opngw ADR-0091).
//!
//! Start and steer instances of a workflow of the same application and environment from code.
//! Writing the workflow itself is [`workflows`](crate::workflows) and
//! [`Invocations`](crate::Invocations).
//!
//! ```no_run
//! # async fn demo(env: opngw::Env) -> opngw::Result<()> {
//! use opngw::workflow_binding::CreateOptions;
//!
//! let checkout = env.workflow("checkout")?;
//! let instance = checkout.create(CreateOptions::id("order-7").params(serde_json::json!({"order": 7}))).await?;
//! let status = instance.status().await?; // status.status: "queued", "running", …, "complete"
//! # Ok(()) }
//! ```

use std::fmt;
use std::sync::Arc;

use http::Method;
use serde_json::{Value as Json, json};

use crate::env::{BindingConfig, Env};
use crate::error::{Error, ErrorKind, Result};
use crate::rpc::{Call, decode_json, read_body, send_ok};
use crate::util;

const MAX_BATCH: usize = 100;
const MAX_JSON: usize = 1 << 20;
const MAX_EVENT_TYPE: usize = 256;

/// Whether `id` can be an instance's id: 1–100 characters of `[A-Za-z0-9_-]`, not starting
/// with `-`.
pub fn valid_instance_id(id: &str) -> bool {
    !id.is_empty()
        && id.len() <= 100
        && !id.starts_with('-')
        && id
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'_' || b == b'-')
}

/// Why an instance errored.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct InstanceError {
    /// The error's name.
    pub name: String,
    /// Its message.
    pub message: String,
}

/// What [`WorkflowInstance::status`] returns.
#[derive(Debug, Clone, PartialEq)]
pub struct InstanceStatus {
    /// One of Cloudflare's statuses: `queued`, `running`, `waiting`, `paused`,
    /// `waitingForPause`, `complete`, `errored`, `terminated`; a newer engine may add others,
    /// passed on as they are.
    pub status: String,
    /// The workflow's result once it is complete.
    pub output: Option<Json>,
    /// Why it failed once it errored.
    pub error: Option<InstanceError>,
}

/// What [`WorkflowBinding::create`] starts: an id (default: the engine's UUID) and params.
#[derive(Debug, Clone, Default, PartialEq)]
pub struct CreateOptions {
    /// The instance's id.
    pub id: Option<String>,
    /// The instance's params (JSON, at most 1 MiB).
    pub params: Option<Json>,
}

impl CreateOptions {
    /// An instance with that id.
    pub fn id(id: impl Into<String>) -> Self {
        Self {
            id: Some(id.into()),
            params: None,
        }
    }

    /// The same with params.
    pub fn params(mut self, params: Json) -> Self {
        self.params = Some(params);
        self
    }
}

/// A workflow binding. Cheap to clone.
#[derive(Clone)]
pub struct WorkflowBinding {
    env: Env,
    name: Arc<str>,
    config: Arc<BindingConfig>,
}

impl fmt::Debug for WorkflowBinding {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "WorkflowBinding({:?})", self.name)
    }
}

/// An instance of a workflow.
#[derive(Clone)]
pub struct WorkflowInstance {
    binding: WorkflowBinding,
    id: String,
}

impl fmt::Debug for WorkflowInstance {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "WorkflowInstance({:?})", self.id)
    }
}

impl WorkflowBinding {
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

    async fn call(
        &self,
        method: Method,
        rest: &str,
        body: Option<Json>,
        expect_json: bool,
    ) -> Result<Json> {
        let url = format!(
            "{}/v1/workflow/{}/instances{rest}",
            self.env.base_url(self.b(), Some(&self.config))?,
            util::percent_encode(&self.name, &[])
        );
        let mut call = Call::new(method, url, self.b());
        if let Some(body) = body {
            call = call.json(&body);
        }
        let response = send_ok(self.env.transport(), call).await?;
        if !expect_json {
            read_body(response, self.b()).await?;
            return Ok(Json::Null);
        }
        decode_json(response, self.b()).await
    }

    fn checked_json(&self, value: &Json, what: &str) -> Result<()> {
        let size = serde_json::to_vec(value).map_or(0, |v| v.len());
        if size > MAX_JSON {
            return Err(Error::too_large(
                self.b(),
                format!("{what} has at most 1 MiB as JSON"),
            ));
        }
        Ok(())
    }

    fn body(&self, options: &CreateOptions) -> Result<Json> {
        let mut body = json!({});
        if let Some(id) = &options.id {
            if !valid_instance_id(id) {
                return Err(Error::invalid(
                    self.b(),
                    "an instance id has 1–100 characters of [A-Za-z0-9_-] and does not start with -",
                ));
            }
            body["id"] = json!(id);
        }
        if let Some(p) = &options.params {
            self.checked_json(p, "params")?;
            body["params"] = p.clone();
        }
        Ok(body)
    }

    async fn create_body(&self, body: Json) -> Result<WorkflowInstance> {
        let out = self.call(Method::POST, "", Some(body), true).await?;
        match out
            .get("id")
            .and_then(Json::as_str)
            .filter(|i| !i.is_empty())
        {
            Some(id) => Ok(WorkflowInstance {
                binding: self.clone(),
                id: id.to_string(),
            }),
            None => Err(Error::unavailable(
                self.b(),
                "the proxy returned no instance id",
            )),
        }
    }

    /// Starts an instance; without an id the engine's UUID is the id.
    ///
    /// Fails with `InstanceExists` when the id is taken, `WorkflowNotFound` when no live
    /// deployment has the workflow, `Invalid` for a bad id.
    pub async fn create(&self, options: CreateOptions) -> Result<WorkflowInstance> {
        self.create_body(self.body(&options)?).await
    }

    /// Starts up to 100 instances, one after another. Like Cloudflare's `createBatch` it is
    /// idempotent: an id that exists already gives that instance instead of an error.
    pub async fn create_batch(&self, batch: Vec<CreateOptions>) -> Result<Vec<WorkflowInstance>> {
        if batch.len() > MAX_BATCH {
            return Err(Error::invalid(
                self.b(),
                "create_batch takes at most 100 instances",
            ));
        }
        let bodies = batch
            .iter()
            .map(|o| self.body(o))
            .collect::<Result<Vec<_>>>()?;
        let mut instances = Vec::with_capacity(bodies.len());
        for (body, options) in bodies.into_iter().zip(&batch) {
            match self.create_body(body).await {
                Ok(i) => instances.push(i),
                Err(e) if e.kind() == ErrorKind::InstanceExists && options.id.is_some() => {
                    instances.push(WorkflowInstance {
                        binding: self.clone(),
                        id: options.id.clone().unwrap_or_default(),
                    })
                }
                Err(e) => return Err(e),
            }
        }
        Ok(instances)
    }

    /// The instance of that id, after asking for its status: a missing one is
    /// `InstanceNotFound`.
    pub async fn get(&self, id: &str) -> Result<WorkflowInstance> {
        if !valid_instance_id(id) {
            return Err(Error::invalid(
                self.b(),
                "an instance id has 1–100 characters of [A-Za-z0-9_-] and does not start with -",
            ));
        }
        let instance = WorkflowInstance {
            binding: self.clone(),
            id: id.to_string(),
        };
        instance.status().await?;
        Ok(instance)
    }
}

impl WorkflowInstance {
    /// The instance's id.
    pub fn id(&self) -> &str {
        &self.id
    }

    fn path(&self, action: &str) -> String {
        let id = util::percent_encode(&self.id, &[]);
        if action.is_empty() {
            format!("/{id}")
        } else {
            format!("/{id}/{action}")
        }
    }

    /// The status, with the output once complete and the error once errored; a missing
    /// instance is `InstanceNotFound`.
    pub async fn status(&self) -> Result<InstanceStatus> {
        let out = self
            .binding
            .call(Method::GET, &self.path(""), None, true)
            .await?;
        let error = out
            .get("error")
            .and_then(Json::as_object)
            .map(|e| InstanceError {
                name: e
                    .get("name")
                    .and_then(Json::as_str)
                    .unwrap_or_default()
                    .to_string(),
                message: e
                    .get("message")
                    .and_then(Json::as_str)
                    .unwrap_or_default()
                    .to_string(),
            });
        Ok(InstanceStatus {
            status: out
                .get("status")
                .and_then(Json::as_str)
                .unwrap_or_default()
                .to_string(),
            output: out.get("output").filter(|o| !o.is_null()).cloned(),
            error,
        })
    }

    async fn action(&self, action: &str) -> Result<()> {
        self.binding
            .call(Method::POST, &self.path(action), Some(json!({})), true)
            .await
            .map(drop)
    }

    /// Pauses the instance (a call in flight finishes first: `waitingForPause`);
    /// `InstanceFinished` once it ended.
    pub async fn pause(&self) -> Result<()> {
        self.action("pause").await
    }

    /// Resumes a paused instance; `InstanceFinished` once it ended.
    pub async fn resume(&self) -> Result<()> {
        self.action("resume").await
    }

    /// Ends the instance as `terminated`.
    pub async fn terminate(&self) -> Result<()> {
        self.action("terminate").await
    }

    /// Starts the instance again with its params, dropping its steps and events (also once it
    /// ended); `Busy` while a call of the engine holds it.
    pub async fn restart(&self) -> Result<()> {
        self.action("restart").await
    }

    /// Delivers an event to a `wait_for_event` of that type (1–256 characters). The payload
    /// (JSON, at most 1 MiB) is kept until a step waits for it; `InstanceFinished` once the
    /// instance ended.
    pub async fn send_event(&self, event_type: &str, payload: Option<Json>) -> Result<()> {
        let b = &self.binding;
        if event_type.trim().is_empty() || event_type.chars().count() > MAX_EVENT_TYPE {
            return Err(Error::invalid(
                b.b(),
                "an event's type has 1–256 characters",
            ));
        }
        let mut body = json!({ "type": event_type });
        if let Some(p) = payload {
            b.checked_json(&p, "an event's payload")?;
            body["payload"] = p;
        }
        b.call(Method::POST, &self.path("events"), Some(body), false)
            .await
            .map(drop)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn instance_ids() {
        assert!(valid_instance_id("order-7_A"));
        assert!(!valid_instance_id("-x"));
        assert!(!valid_instance_id(""));
        assert!(!valid_instance_id(&"a".repeat(101)));
        assert!(!valid_instance_id("a b"));
    }
}
