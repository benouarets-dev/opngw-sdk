//! Service bindings (kind `service`), like a Workers service binding (opngw ADR-0087).
//!
//! An HTTP request to another application's component of the same tenant, without a public
//! route. It goes through the bindings proxy (`ANY /v1/service/{name}/{path}`) to a ready
//! instance of the target, which sees `host: <component>` and
//! `x-opngw-caller: <application id>/<environment>`.
//!
//! ```no_run
//! # async fn demo(env: opngw::Env) -> opngw::Result<()> {
//! let payments = env.service("payments")?;
//! let request = http::Request::post("http://payments/charges")
//!     .header("content-type", "application/json")
//!     .body(r#"{"amount":7}"#)
//!     .unwrap();
//! let response = payments.fetch(request).await?;
//! let status = response.status();
//! let body = response.into_body().text().await?;
//! # Ok(()) }
//! ```

use std::fmt;
use std::sync::Arc;

use http::{Request, Response};

use crate::body::{Body, RequestBody};
use crate::env::{BindingConfig, Env};
use crate::error::{Error, Result};
use crate::rpc::{Call, ERROR_HEADER, response_error};
use crate::util;

/// Codes only the proxy answers on a service call; every other answer is the target's.
const FAILURES: [&str; 6] = [
    "binding_not_found",
    "wrong_kind",
    "unknown_call",
    "invalid",
    "unavailable",
    "timeout",
];

/// A service binding. Cheap to clone.
#[derive(Clone)]
pub struct Service {
    env: Env,
    name: Arc<str>,
    config: Arc<BindingConfig>,
    target: Option<String>,
}

impl fmt::Debug for Service {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "Service({:?})", self.name)
    }
}

impl Service {
    pub(crate) fn new(env: Env, name: &str, config: BindingConfig) -> Result<Self> {
        let target = match &config.target {
            None => None,
            Some(t) => {
                let ok = (t.starts_with("http://") || t.starts_with("https://"))
                    && t.split("://").nth(1).is_some_and(|r| !r.is_empty());
                if !ok {
                    return Err(Error::configuration(
                        Some(name),
                        "invalid",
                        "the service binding's target is not an absolute URL",
                    ));
                }
                Some(t.trim_end_matches('/').to_string())
            }
        };
        Ok(Self {
            env,
            name: name.into(),
            config: Arc::new(config),
            target,
        })
    }

    /// The binding's name.
    pub fn name(&self) -> &str {
        &self.name
    }

    /// Sends a request to the bound component and returns its answer with a streamed body.
    ///
    /// Only the path and query of the request's URI count (`http://payments/charges` is the
    /// usual form; `/charges` works too). Method, headers and body pass on as they are; redirects
    /// are not followed. The target's answers, error statuses included, come back unchanged;
    /// failures of the binding itself are errors: `BindingNotFound`, `WrongKind`, or
    /// `Unavailable` when no instance of the target became ready within 30 s or the proxy was
    /// not reached.
    pub async fn fetch<B: Into<RequestBody>>(&self, request: Request<B>) -> Result<Response<Body>> {
        let b = Some(&*self.name);
        let (parts, body) = request.into_parts();
        let path_and_query = parts.uri.path_and_query().map_or("/", |p| p.as_str());
        let path_and_query = if path_and_query.starts_with('/') {
            path_and_query.to_string()
        } else {
            format!("/{path_and_query}")
        };
        let url = match &self.target {
            Some(t) => format!("{t}{path_and_query}"),
            None => format!(
                "{}/v1/service/{}{path_and_query}",
                self.env.base_url(b, Some(&self.config))?,
                util::percent_encode(&self.name, &[])
            ),
        };
        let mut call = Call::new(parts.method, url, b);
        call.headers = parts.headers;
        call.headers.remove(http::header::HOST);
        call.body = body.into();
        let info = call.info();
        let response = self.env.transport().send(call).await?;
        let proxy_failure = self.target.is_none()
            && response
                .headers()
                .get(ERROR_HEADER)
                .and_then(|v| v.to_str().ok())
                .is_some_and(|c| FAILURES.contains(&c));
        if proxy_failure {
            return Err(response_error(response, &info).await);
        }
        let (parts, incoming) = response.into_parts();
        Ok(Response::from_parts(parts, Body::new(incoming, b)))
    }
}
