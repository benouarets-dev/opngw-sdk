"""Errors of every binding call (opngw ADR-0083, ADR-0090, ADR-0091).

Every error is an :class:`OpngwError` with ``code``, ``message``, ``status`` (0 before or without
an answer) and ``binding``. Its class is its category, as Go's ``errors.Is`` sentinels:
``except opngw.ObjectNotFoundError`` matches ``404 object_not_found``.
"""

from __future__ import annotations

import builtins
import re

__all__ = [
    "BindingNotFoundError",
    "BusyError",
    "ConfigurationError",
    "EmailSendError",
    "FullError",
    "InstanceExistsError",
    "InstanceFinishedError",
    "InstanceNotFoundError",
    "InvalidRequestError",
    "KeyNotFoundError",
    "MessageNotFoundError",
    "MethodNotAllowedError",
    "NotFoundError",
    "NotModifiedError",
    "ObjectError",
    "ObjectNotFoundError",
    "OpngwError",
    "PreconditionFailedError",
    "RangeNotSatisfiableError",
    "RateLimitedError",
    "RejectedError",
    "SQLiteError",
    "TimeoutError",
    "TooLargeError",
    "UnavailableError",
    "UnknownCallError",
    "UnsupportedError",
    "WorkflowNotFoundError",
    "WrongKindError",
]


class OpngwError(Exception):
    """An error of a binding call; its subclass is the category."""

    code: str
    message: str
    status: int
    binding: str | None

    def __init__(
        self,
        message: str,
        *,
        code: str = "error",
        status: int = 0,
        binding: str | None = None,
    ) -> None:
        super().__init__(message)
        self.code = code
        self.message = message
        self.status = status
        self.binding = binding

    def __str__(self) -> str:
        text = self.message or self.code
        if self.binding:
            return f"opngw: binding {self.binding}: {text} ({self.code})"
        return f"opngw: {text} ({self.code})"

    def __repr__(self) -> str:
        return (
            f"{type(self).__name__}(code={self.code!r}, status={self.status}, "
            f"binding={self.binding!r}, message={self.message!r})"
        )


class NotFoundError(OpngwError):
    """Something the call names does not exist (the 404 codes)."""


class BindingNotFoundError(NotFoundError):
    """The environment has no binding of that name (``404 binding_not_found``)."""


class ObjectNotFoundError(NotFoundError):
    """A bucket object does not exist (``404 object_not_found``)."""


class KeyNotFoundError(NotFoundError):
    """A KV key does not exist or expired (``404 key_not_found``)."""


class InstanceNotFoundError(NotFoundError):
    """A workflow instance does not exist (``404 instance_not_found``)."""


class WorkflowNotFoundError(NotFoundError):
    """No live deployment has the bound workflow (``404 workflow_not_found``)."""


class MessageNotFoundError(NotFoundError):
    """A message sent through an email binding does not exist (``404 message_not_found``)."""


class RejectedError(OpngwError):
    """The email binding's policy or the sending setup refused the message: ``403
    from_not_allowed``, ``destination_not_allowed``, ``422 domain_not_verified``,
    ``recipient_suppressed``; ``code`` says which."""


class RateLimitedError(OpngwError):
    """Too many messages (``429 rate_limited``) or a full send queue (``429 queue_full``);
    ``retry_after`` is the answer's ``Retry-After`` in seconds, when it had one."""

    retry_after: float | None = None


class EmailSendError(OpngwError):
    """The email service refused a message sent through an email binding (opngw ADR-0117 §3),
    like the errors of Cloudflare's ``send_email`` binding: ``code`` is one of Cloudflare's
    ``E_*`` codes (``E_VALIDATION_ERROR``, ``E_TOO_MANY_RECIPIENTS``, ``E_SENDER_NOT_VERIFIED``,
    ``E_RATE_LIMIT_EXCEEDED``, ``E_HEADER_NOT_ALLOWED``, …); ``retry_after`` is the answer's
    ``Retry-After`` in seconds, when it had one."""

    retry_after: float | None = None


class UnknownCallError(OpngwError):
    """The proxy does not know the call (``404 unknown_call``): an SDK newer than the proxy."""


class MethodNotAllowedError(OpngwError):
    """The path exists, the method does not (``405 method_not_allowed``)."""

    allow: str | None = None


class WrongKindError(OpngwError):
    """The binding has another kind (``409 wrong_kind``)."""


class InvalidRequestError(OpngwError, ValueError):
    """The request was refused (``400 invalid``), or the SDK refused it before sending."""


class InstanceExistsError(OpngwError):
    """An instance with that id exists already (``409 instance_exists``)."""


class InstanceFinishedError(OpngwError):
    """Pause, resume or an event after the instance ended (``409 instance_finished``)."""


class BusyError(OpngwError):
    """A call of the workflow engine holds the instance; restart it later (``409 busy``)."""


class PreconditionFailedError(OpngwError):
    """``if_match`` or ``uploaded_before`` did not hold (``412 precondition_failed``)."""


class NotModifiedError(OpngwError):
    """A condition (``if_none_match``, ``uploaded_after``) did not hold (``304``)."""


class RangeNotSatisfiableError(OpngwError):
    """The range lies outside the object (``416 range_not_satisfiable``); ``size`` is its size."""

    size: int | None = None


class TooLargeError(OpngwError):
    """A body, value or result over a limit (``413 too_large``)."""


class FullError(OpngwError):
    """A KV namespace's or queue's database reached its size limit (``507 full``)."""


class UnavailableError(OpngwError):
    """The data service or the bindings proxy was not reached (``502 unavailable``, network)."""


class TimeoutError(OpngwError, builtins.TimeoutError):  # noqa: A001
    """The call took too long (``504 timeout``, ``408 timeout``, the client's timeout)."""


class SQLiteError(OpngwError):
    """An error of the SQLite query API, passed on by the proxy (``400 sql``, ``denied``, …)."""


class UnsupportedError(OpngwError):
    """A value Durable Object RPC and storage cannot carry (``unsupported_value``, opngw
    ADR-0121 §4: functions, arbitrary objects, …), refused by the SDK or the proxy."""


class ObjectError(Exception):
    """An exception a Durable Object's method raised (opngw ADR-0121 §6): the remote ``name``
    (``Error``, ``TypeError``, a class of the application, …) and ``message``. It is also what an
    error value decodes to; a method that raises one sends that name."""

    def __init__(self, name: str, message: str) -> None:
        super().__init__(f"{name}: {message}" if name else message)
        self.name = name
        self.message = message


class ConfigurationError(OpngwError):
    """The environment's configuration is missing or invalid (no ``OPNGW_BINDINGS_URL``, …)."""


_BY_CODE: dict[str, type[OpngwError]] = {
    "binding_not_found": BindingNotFoundError,
    "object_not_found": ObjectNotFoundError,
    "key_not_found": KeyNotFoundError,
    "wrong_kind": WrongKindError,
    "invalid": InvalidRequestError,
    "precondition_failed": PreconditionFailedError,
    "not_modified": NotModifiedError,
    "range_not_satisfiable": RangeNotSatisfiableError,
    "too_large": TooLargeError,
    "unavailable": UnavailableError,
    "overloaded": UnavailableError,
    "unsupported_value": UnsupportedError,
    "timeout": TimeoutError,
    "unknown_call": UnknownCallError,
    "method_not_allowed": MethodNotAllowedError,
}

# Codes that only count outside SQLite calls: on a SQLite call every other code is a SQLite
# error (a SQLite "busy" or "full" stays SQLiteError).
_BY_CODE_NOT_SQLITE: dict[str, type[OpngwError]] = {
    "full": FullError,
    "instance_not_found": InstanceNotFoundError,
    "workflow_not_found": WorkflowNotFoundError,
    "instance_exists": InstanceExistsError,
    "instance_finished": InstanceFinishedError,
    "busy": BusyError,
    "message_not_found": MessageNotFoundError,
    "from_not_allowed": RejectedError,
    "destination_not_allowed": RejectedError,
    "domain_not_verified": RejectedError,
    "recipient_suppressed": RejectedError,
    "rate_limited": RateLimitedError,
    "queue_full": RateLimitedError,
    "too_many_sessions": RateLimitedError,
}


#: The email service's codes (opngw ADR-0117 §3).
_EMAIL_CODE = re.compile(r"E_[A-Z0-9_]+")


def error_class(code: str, *, sqlite: bool = False) -> type[OpngwError]:
    """The class of an RPC error code."""
    if _EMAIL_CODE.fullmatch(code):
        return EmailSendError
    cls = _BY_CODE.get(code)
    if cls is not None:
        return cls
    if sqlite:
        return SQLiteError
    return _BY_CODE_NOT_SQLITE.get(code, OpngwError)


def invalid(binding: str | None, message: str) -> InvalidRequestError:
    return InvalidRequestError(message, code="invalid", binding=binding)


def too_large(binding: str | None, message: str) -> TooLargeError:
    return TooLargeError(message, code="too_large", binding=binding)
