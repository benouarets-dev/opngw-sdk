//! Errors of every binding call (opngw ADR-0083, ADR-0090, ADR-0091).

use std::fmt;
use std::time::Duration;

/// A boxed error, as step functions and handlers return it.
pub type BoxError = Box<dyn std::error::Error + Send + Sync + 'static>;

/// The result of the SDK's calls.
pub type Result<T, E = Error> = std::result::Result<T, E>;

/// The category of an [`Error`], like Go's `errors.Is` sentinels and Python's exception classes.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
#[non_exhaustive]
pub enum ErrorKind {
    /// `404 binding_not_found`: the environment has no binding of that name.
    BindingNotFound,
    /// `404 object_not_found`: a bucket object does not exist.
    ObjectNotFound,
    /// `404 key_not_found`: a KV key does not exist or expired.
    KeyNotFound,
    /// `404 instance_not_found`: a workflow instance does not exist.
    InstanceNotFound,
    /// `404 workflow_not_found`: no live deployment has the bound workflow.
    WorkflowNotFound,
    /// `404 message_not_found`: an email binding's message does not exist (or was not sent
    /// through this binding).
    MessageNotFound,
    /// `403 from_not_allowed`, `403 destination_not_allowed`, `422 domain_not_verified`,
    /// `422 recipient_suppressed`: the email binding's policy or the sending setup refused the
    /// message ([`Error::code`] says which).
    Rejected,
    /// `429 rate_limited`, `429 queue_full`: try again later ([`Error::retry_after`]).
    RateLimited,
    /// The email service refused a message sent through an email binding (opngw ADR-0117 §3),
    /// like the errors of Cloudflare's `send_email` binding: [`Error::code`] is one of
    /// Cloudflare's `E_*` codes (`E_VALIDATION_ERROR`, `E_TOO_MANY_RECIPIENTS`,
    /// `E_SENDER_NOT_VERIFIED`, `E_RATE_LIMIT_EXCEEDED` with [`Error::retry_after`], …).
    Email,
    /// The image engine refused an images binding's call (opngw ADR-0131 §2), like Cloudflare's
    /// `ImagesError`: [`Error::code`] is `images_<code>` and [`Error::images_code`] Cloudflare's
    /// number (9401 bad options, 9412 not an image, 9413 too large, 9432 not supported, …); the
    /// error displays as `IMAGES_TRANSFORM_ERROR <code>: <message>`.
    Images,
    /// A stream binding's call failed (opngw ADR-0131 §7), like Cloudflare's `StreamError`:
    /// [`Error::stream_error_name`] is Cloudflare's class (`BadRequestError`, `NotFoundError`,
    /// `ForbiddenError`, `RateLimitedError`, `MaxFileSizeError`, `InternalError`, …),
    /// [`Error::stream_code`] Cloudflare's number and [`Error::status`] the HTTP status; every
    /// failure of a stream call has this kind.
    Stream,
    /// The transcoder refused a media binding's call (opngw ADR-0131 §7), like Cloudflare's
    /// `MediaError`: [`Error::code`] is `media_<code>` and [`Error::media_code`] Cloudflare's
    /// number (9401 bad options, 9402 too large, 9523 the job failed, …).
    Media,
    /// `404 unknown_call`: the proxy does not know the call (an SDK newer than the proxy).
    UnknownCall,
    /// `405 method_not_allowed`: the path exists, the method does not ([`Error::allow`]).
    MethodNotAllowed,
    /// `409 wrong_kind`: the binding has another kind.
    WrongKind,
    /// `400 invalid`: the request was refused, or the SDK refused it before sending.
    Invalid,
    /// `409 instance_exists`: an instance with that id exists already.
    InstanceExists,
    /// `409 instance_finished`: pause, resume or an event after the instance ended.
    InstanceFinished,
    /// `409 busy`: a call of the workflow engine holds the instance; restart it later.
    Busy,
    /// `412 precondition_failed`: `if_match` or `uploaded_before` did not hold.
    PreconditionFailed,
    /// `304`: `if_none_match` or `uploaded_after` did not hold (reads).
    NotModified,
    /// `416 range_not_satisfiable`: the range lies outside the object ([`Error::size`]).
    RangeNotSatisfiable,
    /// `413 too_large`: a body, value or result over a limit.
    TooLarge,
    /// `507 full`: a KV namespace's or queue's database reached its size limit.
    Full,
    /// `502 unavailable`, network failures: the data service or the proxy was not reached.
    Unavailable,
    /// `504 timeout`, `408 timeout`, the client's timeout.
    Timeout,
    /// An error of the SQLite query API (`400 sql`, `denied`, …), passed on by the proxy.
    Sqlite,
    /// `unsupported_value`: a value Durable Object RPC and storage cannot carry (opngw ADR-0121
    /// §4), refused by the SDK or the proxy.
    Unsupported,
    /// An exception a Durable Object's method threw ([`Error::object_name`],
    /// [`Error::object_message`]; opngw ADR-0121 §6).
    Object,
    /// The environment's configuration is missing or invalid (no `OPNGW_BINDINGS_URL`, …).
    Configuration,
    /// Any other code (a newer proxy).
    Other,
}

impl ErrorKind {
    /// Whether the kind is one of the `404` "does not exist" codes.
    pub fn is_not_found(self) -> bool {
        matches!(
            self,
            Self::BindingNotFound
                | Self::ObjectNotFound
                | Self::KeyNotFound
                | Self::InstanceNotFound
                | Self::WorkflowNotFound
                | Self::MessageNotFound
        )
    }

    /// The kind of an RPC error code; on a SQLite call every code not shared by all calls is
    /// a SQLite error (a SQLite `busy` or `full` stays [`ErrorKind::Sqlite`]).
    pub(crate) fn of_code(code: &str, sqlite: bool) -> Self {
        if code.len() > 2
            && code.starts_with("E_")
            && code[2..]
                .bytes()
                .all(|b| b.is_ascii_uppercase() || b.is_ascii_digit() || b == b'_')
        {
            return Self::Email;
        }
        if images_number(code).is_some() {
            return Self::Images;
        }
        if prefixed_number(code, "media_").is_some() {
            return Self::Media;
        }
        match code {
            "binding_not_found" => return Self::BindingNotFound,
            "object_not_found" => return Self::ObjectNotFound,
            "key_not_found" => return Self::KeyNotFound,
            "wrong_kind" => return Self::WrongKind,
            "invalid" => return Self::Invalid,
            "precondition_failed" => return Self::PreconditionFailed,
            "not_modified" => return Self::NotModified,
            "range_not_satisfiable" => return Self::RangeNotSatisfiable,
            "too_large" => return Self::TooLarge,
            "unavailable" | "overloaded" => return Self::Unavailable,
            "unsupported_value" => return Self::Unsupported,
            "timeout" => return Self::Timeout,
            "unknown_call" => return Self::UnknownCall,
            "method_not_allowed" => return Self::MethodNotAllowed,
            _ => {}
        }
        if sqlite {
            return Self::Sqlite;
        }
        match code {
            "full" => Self::Full,
            "instance_not_found" => Self::InstanceNotFound,
            "workflow_not_found" => Self::WorkflowNotFound,
            "instance_exists" => Self::InstanceExists,
            "instance_finished" => Self::InstanceFinished,
            "busy" => Self::Busy,
            "message_not_found" => Self::MessageNotFound,
            "from_not_allowed"
            | "destination_not_allowed"
            | "domain_not_verified"
            | "recipient_suppressed" => Self::Rejected,
            "rate_limited" | "queue_full" | "too_many_sessions" => Self::RateLimited,
            _ => Self::Other,
        }
    }
}

/// An error of a binding call: its [`kind`](Error::kind) is the category, `code` the RPC code
/// (`object_not_found`, `sql`, …), `status` the HTTP status (0 before or without an answer).
///
/// Boxed inside, so a `Result<T, Error>` stays one pointer wide on the error side.
pub struct Error {
    inner: Box<Inner>,
}

#[derive(Debug)]
struct Inner {
    kind: ErrorKind,
    code: String,
    message: String,
    status: u16,
    binding: Option<String>,
    size: Option<u64>,
    allow: Option<String>,
    retry_after: Option<Duration>,
    number: Option<u32>,
    source: Option<BoxError>,
}

impl Error {
    /// An error of that kind and code.
    pub fn new(kind: ErrorKind, code: impl Into<String>, message: impl Into<String>) -> Self {
        Self {
            inner: Box::new(Inner {
                kind,
                code: code.into(),
                message: message.into(),
                status: 0,
                binding: None,
                size: None,
                allow: None,
                retry_after: None,
                number: None,
                source: None,
            }),
        }
    }

    pub(crate) fn with_binding(mut self, binding: Option<&str>) -> Self {
        self.inner.binding = binding.map(str::to_string);
        self
    }

    pub(crate) fn with_status(mut self, status: u16) -> Self {
        self.inner.status = status;
        self
    }

    pub(crate) fn with_source(mut self, source: impl Into<BoxError>) -> Self {
        self.inner.source = Some(source.into());
        self
    }

    pub(crate) fn set_size(&mut self, size: u64) {
        self.inner.size = Some(size);
    }

    pub(crate) fn set_allow(&mut self, allow: String) {
        self.inner.allow = Some(allow);
    }

    pub(crate) fn set_number(&mut self, number: u32) {
        self.inner.number = Some(number);
    }

    pub(crate) fn set_retry_after(&mut self, after: Duration) {
        self.inner.retry_after = Some(after);
    }

    /// The exception a Durable Object's method threw: its remote name (`Error`, `TypeError`, a
    /// class of the application) and message. Return it from a method of a class to throw it
    /// with that name.
    pub fn object(name: impl Into<String>, message: impl Into<String>) -> Self {
        Self::new(ErrorKind::Object, name, message)
    }

    /// The remote name of a Durable Object's exception ([`ErrorKind::Object`]).
    pub fn object_name(&self) -> Option<&str> {
        (self.inner.kind == ErrorKind::Object).then_some(self.inner.code.as_str())
    }

    /// The remote message of a Durable Object's exception ([`ErrorKind::Object`]).
    pub fn object_message(&self) -> Option<&str> {
        (self.inner.kind == ErrorKind::Object).then_some(self.inner.message.as_str())
    }

    /// The category.
    pub fn kind(&self) -> ErrorKind {
        self.inner.kind
    }

    /// The RPC code, e.g. `object_not_found` or `sql`.
    pub fn code(&self) -> &str {
        &self.inner.code
    }

    /// The message without the binding and code.
    pub fn message(&self) -> &str {
        &self.inner.message
    }

    /// The HTTP status of the answer, 0 when there was none.
    pub fn status(&self) -> u16 {
        self.inner.status
    }

    /// The binding the call went to.
    pub fn binding(&self) -> Option<&str> {
        self.inner.binding.as_deref()
    }

    /// The object's size for [`ErrorKind::RangeNotSatisfiable`].
    pub fn size(&self) -> Option<u64> {
        self.inner.size
    }

    /// The `allow` header of [`ErrorKind::MethodNotAllowed`].
    pub fn allow(&self) -> Option<&str> {
        self.inner.allow.as_deref()
    }

    /// How long to wait before trying again, from the `Retry-After` header (seconds) of a
    /// [`ErrorKind::RateLimited`] answer, when it had one.
    pub fn retry_after(&self) -> Option<Duration> {
        self.inner.retry_after
    }

    /// Cloudflare's number of an [`ErrorKind::Images`] error (9401, 9412, …), else `None`.
    pub fn images_code(&self) -> Option<u32> {
        if self.inner.kind != ErrorKind::Images {
            return None;
        }
        images_number(&self.inner.code)
    }

    /// Cloudflare's number of an [`ErrorKind::Stream`] error (the envelope's `status`, else the
    /// HTTP status: 10005 not found, 10006 bad request, …), else `None`.
    pub fn stream_code(&self) -> Option<u32> {
        (self.inner.kind == ErrorKind::Stream)
            .then(|| self.inner.number.unwrap_or(u32::from(self.inner.status)))
    }

    /// Cloudflare's class name of an [`ErrorKind::Stream`] error, from the RPC code:
    /// `BadRequestError` (`stream_bad_request`), `NotFoundError` (`stream_not_found`,
    /// `binding_not_found`, `unknown_call`), `ForbiddenError` (`stream_forbidden`, `denied`),
    /// `RateLimitedError`, `QuotaReachedError`, `MaxFileSizeError`, `InvalidURLError`,
    /// `AlreadyUploadedError`, `TooManyWatermarksError`, else `InternalError`.
    pub fn stream_error_name(&self) -> Option<&'static str> {
        if self.inner.kind != ErrorKind::Stream {
            return None;
        }
        Some(match self.inner.code.as_str() {
            "stream_bad_request" => "BadRequestError",
            "stream_not_found" | "binding_not_found" | "unknown_call" => "NotFoundError",
            "stream_forbidden" | "denied" => "ForbiddenError",
            "stream_rate_limited" => "RateLimitedError",
            "stream_quota_reached" => "QuotaReachedError",
            "stream_max_file_size" => "MaxFileSizeError",
            "stream_invalid_url" => "InvalidURLError",
            "stream_already_uploaded" => "AlreadyUploadedError",
            "stream_too_many_watermarks" => "TooManyWatermarksError",
            _ => "InternalError",
        })
    }

    /// Cloudflare's number of an [`ErrorKind::Media`] error (9401, 9402, 9523, …), else `None`.
    pub fn media_code(&self) -> Option<u32> {
        if self.inner.kind != ErrorKind::Media {
            return None;
        }
        prefixed_number(&self.inner.code, "media_")
    }

    /// Whether the error is one of the "does not exist" codes (binding, object, key, instance,
    /// workflow, message).
    pub fn is_not_found(&self) -> bool {
        self.inner.kind.is_not_found()
    }

    pub(crate) fn invalid(binding: Option<&str>, message: impl Into<String>) -> Self {
        Self::new(ErrorKind::Invalid, "invalid", message).with_binding(binding)
    }

    pub(crate) fn too_large(binding: Option<&str>, message: impl Into<String>) -> Self {
        Self::new(ErrorKind::TooLarge, "too_large", message).with_binding(binding)
    }

    pub(crate) fn unavailable(binding: Option<&str>, message: impl Into<String>) -> Self {
        Self::new(ErrorKind::Unavailable, "unavailable", message).with_binding(binding)
    }

    pub(crate) fn configuration(
        binding: Option<&str>,
        code: &str,
        message: impl Into<String>,
    ) -> Self {
        Self::new(ErrorKind::Configuration, code, message).with_binding(binding)
    }
}

impl fmt::Debug for Error {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        fmt::Debug::fmt(&self.inner, f)
    }
}

/// Cloudflare's number of an `images_<code>` error code.
fn images_number(code: &str) -> Option<u32> {
    prefixed_number(code, "images_")
}

/// The number of a `<prefix><digits>` error code.
fn prefixed_number(code: &str, prefix: &str) -> Option<u32> {
    let n = code.strip_prefix(prefix)?;
    if n.is_empty() || !n.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    n.parse().ok()
}

impl fmt::Display for Error {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        if let Some(code) = self.images_code() {
            return write!(f, "IMAGES_TRANSFORM_ERROR {code}: {}", self.inner.message);
        }
        if self.inner.kind == ErrorKind::Object {
            return write!(f, "{}: {}", self.inner.code, self.inner.message);
        }
        let text = if self.inner.message.is_empty() {
            &self.inner.code
        } else {
            &self.inner.message
        };
        match &self.inner.binding {
            Some(b) => write!(f, "opngw: binding {b}: {text} ({})", self.inner.code),
            None => write!(f, "opngw: {text} ({})", self.inner.code),
        }
    }
}

impl std::error::Error for Error {
    fn source(&self) -> Option<&(dyn std::error::Error + 'static)> {
        self.inner
            .source
            .as_deref()
            .map(|e| e as &(dyn std::error::Error + 'static))
    }
}

/// Turns a "does not exist" error into `Ok(None)`:
/// `kv.get("flags", None).await.optional()?`.
pub trait OptionalExt<T> {
    /// `Ok(Some(value))`, `Ok(None)` for [`Error::is_not_found`] errors other than
    /// [`ErrorKind::BindingNotFound`], else the error.
    fn optional(self) -> Result<Option<T>>;
}

impl<T> OptionalExt<T> for Result<T> {
    fn optional(self) -> Result<Option<T>> {
        match self {
            Ok(v) => Ok(Some(v)),
            Err(e) if e.is_not_found() && e.kind() != ErrorKind::BindingNotFound => Ok(None),
            Err(e) => Err(e),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn kinds_and_display() {
        assert_eq!(ErrorKind::of_code("busy", false), ErrorKind::Busy);
        assert_eq!(ErrorKind::of_code("busy", true), ErrorKind::Sqlite);
        assert_eq!(ErrorKind::of_code("invalid", true), ErrorKind::Invalid);
        assert_eq!(ErrorKind::of_code("sql", true), ErrorKind::Sqlite);
        assert_eq!(ErrorKind::of_code("whatever", false), ErrorKind::Other);
        assert_eq!(
            ErrorKind::of_code("message_not_found", false),
            ErrorKind::MessageNotFound
        );
        assert!(ErrorKind::MessageNotFound.is_not_found());
        assert_eq!(
            ErrorKind::of_code("recipient_suppressed", false),
            ErrorKind::Rejected
        );
        assert_eq!(
            ErrorKind::of_code("queue_full", false),
            ErrorKind::RateLimited
        );
        assert_eq!(
            ErrorKind::of_code("E_RATE_LIMIT_EXCEEDED", false),
            ErrorKind::Email
        );
        assert_eq!(ErrorKind::of_code("E_", false), ErrorKind::Other);
        let e = Error::invalid(Some("files"), "bad key");
        assert_eq!(e.to_string(), "opngw: binding files: bad key (invalid)");
        let e = Error::new(ErrorKind::Other, "x", "");
        assert_eq!(e.to_string(), "opngw: x (x)");
        let missing: Result<u8> = Err(Error::new(ErrorKind::KeyNotFound, "key_not_found", ""));
        assert!(missing.optional().unwrap().is_none());
        let binding: Result<u8> = Err(Error::new(
            ErrorKind::BindingNotFound,
            "binding_not_found",
            "",
        ));
        assert!(binding.optional().is_err());
    }
}
