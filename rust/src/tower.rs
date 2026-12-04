//! [`Invocations`] as a tower layer (crate feature `tower`): invocations are answered here,
//! every other request goes to the wrapped service.
//!
//! ```ignore
//! let app = axum::Router::new().route("/", get(home)).layer(invocations.layer());
//! ```

use std::future::Future;
use std::pin::Pin;
use std::task::{Context, Poll};

use bytes::Bytes;
use http::{Request, Response};
use http_body_util::combinators::UnsyncBoxBody;
use http_body_util::{BodyExt, Full, Limited};

use crate::error::BoxError;
use crate::invocations::{InvocationResponse, Invocations, MAX_INVOCATION_BODY, is_invocation};

/// The response body of [`InvocationsService`]: the application's, or an invocation's answer.
pub type ResponseBody = UnsyncBoxBody<Bytes, BoxError>;

/// Wraps a service with [`Invocations`]; from [`Invocations::layer`].
#[derive(Clone, Debug)]
pub struct InvocationsLayer {
    invocations: Invocations,
}

impl Invocations {
    /// A tower layer that answers invocations and passes every other request on.
    pub fn layer(&self) -> InvocationsLayer {
        InvocationsLayer {
            invocations: self.clone(),
        }
    }
}

impl<S> tower_layer::Layer<S> for InvocationsLayer {
    type Service = InvocationsService<S>;

    fn layer(&self, inner: S) -> Self::Service {
        InvocationsService {
            invocations: self.invocations.clone(),
            inner,
        }
    }
}

/// The service of [`InvocationsLayer`].
#[derive(Clone, Debug)]
pub struct InvocationsService<S> {
    invocations: Invocations,
    inner: S,
}

impl<S, ReqBody, ResBody> tower_service::Service<Request<ReqBody>> for InvocationsService<S>
where
    S: tower_service::Service<Request<ReqBody>, Response = Response<ResBody>>
        + Clone
        + Send
        + 'static,
    S::Future: Send + 'static,
    ReqBody: http_body::Body + Send + 'static,
    ReqBody::Data: Send,
    ReqBody::Error: Into<BoxError>,
    ResBody: http_body::Body<Data = Bytes> + Send + 'static,
    ResBody::Error: Into<BoxError>,
{
    type Response = Response<ResponseBody>;
    type Error = S::Error;
    type Future = Pin<Box<dyn Future<Output = Result<Self::Response, S::Error>> + Send + 'static>>;

    fn poll_ready(&mut self, cx: &mut Context<'_>) -> Poll<Result<(), S::Error>> {
        self.inner.poll_ready(cx)
    }

    fn call(&mut self, request: Request<ReqBody>) -> Self::Future {
        if self
            .invocations
            .is_object_call(request.uri().path(), request.headers())
        {
            let invocations = self.invocations.clone();
            return Box::pin(async move {
                let (parts, body) = request.into_parts();
                let collected = body.collect().await.map(|c| c.to_bytes()).ok();
                let answer = match collected {
                    Some(bytes) => invocations
                        .handle(&parts.method, parts.uri.path(), &parts.headers, &bytes)
                        .await
                        .unwrap_or_else(unreachable_answer),
                    None => InvocationResponse {
                        status: 400,
                        body: Bytes::from_static(
                            br#"{"error":{"code":"bad_request","message":"the body broke off"}}"#,
                        ),
                        headers: json_headers(),
                    },
                };
                Ok(answer
                    .into_http()
                    .map(|b| Full::new(b).map_err(|e| match e {}).boxed_unsync()))
            });
        }
        if !is_invocation(request.method(), request.uri().path()) {
            let clone = self.inner.clone();
            let mut inner = std::mem::replace(&mut self.inner, clone);
            let fut = inner.call(request);
            return Box::pin(async move {
                Ok(fut.await?.map(|b| b.map_err(Into::into).boxed_unsync()))
            });
        }
        let invocations = self.invocations.clone();
        Box::pin(async move {
            let (parts, body) = request.into_parts();
            let answer = match Limited::new(body, MAX_INVOCATION_BODY).collect().await {
                Ok(collected) => invocations
                    .handle(
                        &parts.method,
                        parts.uri.path(),
                        &parts.headers,
                        &collected.to_bytes(),
                    )
                    .await
                    .unwrap_or_else(unreachable_answer),
                // Over the limit: answered like any oversized body (the token is checked first).
                Err(e) if e.is::<http_body_util::LengthLimitError>() => invocations
                    .handle(
                        &parts.method,
                        parts.uri.path(),
                        &parts.headers,
                        &vec![b' '; MAX_INVOCATION_BODY + 1],
                    )
                    .await
                    .unwrap_or_else(unreachable_answer),
                Err(_) => InvocationResponse {
                    status: 400,
                    body: Bytes::from_static(
                        br#"{"error":{"code":"bad_request","message":"the body broke off"}}"#,
                    ),
                    headers: json_headers(),
                },
            };
            Ok(answer
                .into_http()
                .map(|b| Full::new(b).map_err(|e| match e {}).boxed_unsync()))
        })
    }
}

fn unreachable_answer() -> InvocationResponse {
    InvocationResponse {
        status: 404,
        body: Bytes::from_static(b"{}"),
        headers: json_headers(),
    }
}

fn json_headers() -> http::HeaderMap {
    let mut h = http::HeaderMap::new();
    h.insert(
        http::header::CONTENT_TYPE,
        http::HeaderValue::from_static("application/json"),
    );
    h
}
