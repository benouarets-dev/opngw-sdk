"""The calls opngw makes to a component (opngw ADR-0087, ADR-0090, ADR-0111).

Cron fires (``POST /.opngw/v1/scheduled``), queue batches (``POST /.opngw/v1/queue``), received
mail (``POST /.opngw/v1/email``) and workflow calls (``POST /.opngw/v1/workflow``). The runner
sends them to the component's own port, never through a route, with
``authorization: Bearer $OPNGW_INVOCATION_TOKEN``.

:class:`Invocations` answers them framework-neutrally (:meth:`Invocations.handle`,
:meth:`Invocations.handle_async`) and as ASGI or WSGI middleware in front of an application::

    invocations = opngw.Invocations(scheduled=clean_up, queue=ship, workflow=checkout)
    app = invocations.asgi(fastapi_app)             # FastAPI, Starlette, any ASGI app
    flask_app.wsgi_app = invocations.wsgi(flask_app.wsgi_app)   # Flask, any WSGI app
"""

from __future__ import annotations

import asyncio
import datetime as dt
import hmac
import inspect
import json
import os
from collections.abc import Awaitable, Callable, Iterable, Mapping
from dataclasses import dataclass, field
from typing import Any

from .email import EMAIL_PATH, EmailMessage
from .queue import MessageBatch
from .workflows import is_async_workflow, run_workflow, run_workflow_async

__all__ = [
    "EMAIL_PATH",
    "MAX_INVOCATION_BODY",
    "QUEUE_PATH",
    "SCHEDULED_PATH",
    "TOKEN_VARIABLE",
    "WORKFLOW_PATH",
    "InvocationResponse",
    "Invocations",
    "ScheduledController",
    "is_invocation",
]

SCHEDULED_PATH = "/.opngw/v1/scheduled"
WORKFLOW_PATH = "/.opngw/v1/workflow"
QUEUE_PATH = "/.opngw/v1/queue"
#: The variable that holds the token the runner sends.
TOKEN_VARIABLE = "OPNGW_INVOCATION_TOKEN"  # noqa: S105
#: The largest body of an invocation, in each direction.
MAX_INVOCATION_BODY = 1 << 20

_PATHS = (SCHEDULED_PATH, WORKFLOW_PATH, QUEUE_PATH, EMAIL_PATH)


@dataclass(frozen=True)
class ScheduledController:
    """A cron fire, like ``ScheduledController`` on Workers."""

    #: The trigger's expression, e.g. ``"*/15 * * * *"``.
    cron: str
    #: The minute the fire was due.
    scheduled_time: dt.datetime


@dataclass(frozen=True)
class InvocationResponse:
    """An answer to an invocation."""

    status: int
    body: bytes
    headers: list[tuple[str, str]] = field(
        default_factory=lambda: [("content-type", "application/json")]
    )

    def json(self) -> Any:
        return json.loads(self.body)


ScheduledHandler = Callable[[ScheduledController], Awaitable[None] | None]
QueueHandler = Callable[[MessageBatch], Awaitable[None] | None]
EmailHandler = Callable[[EmailMessage], Awaitable[None] | None]


def is_invocation(method: str, path: str) -> bool:
    """Whether a request is one of opngw's invocations (by method and path only)."""
    return method.upper() == "POST" and path in _PATHS


def _problem(status: int, code: str, message: str) -> InvocationResponse:
    return InvocationResponse(
        status, json.dumps({"error": {"code": code, "message": message}}).encode()
    )


def _ok(value: Any) -> InvocationResponse:
    return InvocationResponse(200, json.dumps(value, separators=(",", ":")).encode())


def _text(error: BaseException) -> str:
    return (str(error) or type(error).__name__)[:4096]


def _header(headers: Mapping[str, str] | Iterable[tuple[str, str]], name: str) -> str:
    items = headers.items() if isinstance(headers, Mapping) else headers
    for k, v in items:
        if k.lower() == name:
            return v
    return ""


class Invocations:
    """Answers opngw's invocations; every handler may be ``def`` or ``async def``.

    The bearer token is compared in constant time with ``token`` (default the variable
    ``OPNGW_INVOCATION_TOKEN``, read per request); a missing or wrong token, or none configured,
    is 401. A fire answers ``200 {"ok": true}`` when ``scheduled`` returns and 500 with the error
    when it raises (a failed fire is not retried; the next fire is the next attempt); a missing
    handler is 501.
    """

    def __init__(
        self,
        *,
        scheduled: ScheduledHandler | None = None,
        queue: QueueHandler | None = None,
        email: EmailHandler | None = None,
        workflow: Any = None,
        workflows: Mapping[str, Any] | None = None,
        token: str | None = None,
    ) -> None:
        """``scheduled`` is called for cron fires with a :class:`ScheduledController`.

        ``queue`` gets a :class:`MessageBatch` for the queues the component consumes
        (``triggers.queues``); messages it neither acknowledged nor retried are acknowledged
        when it returns and retried when it raises. ``email`` gets an :class:`EmailMessage` for
        received mail (``triggers.email: true``, ADR-0111); its ``set_reject``, ``forward`` and
        ``reply`` calls become the answer when it returns, an exception is a temporary failure
        (the sender delivers again). ``workflow`` runs the component's workflow
        (a function ``run(event, step)`` or an object with ``run``; see :mod:`opngw.workflows`),
        ``workflows`` several by name (``workflow`` wins).
        """
        self.scheduled = scheduled
        self.queue = queue
        self.email = email
        self.workflow = workflow
        self.workflows = dict(workflows or {})
        self.token = token

    # --- the framework-neutral core ----------------------------------------------------------

    def _check(
        self, headers: Mapping[str, str] | Iterable[tuple[str, str]], body: bytes
    ) -> InvocationResponse | Any:
        token = self.token or os.environ.get(TOKEN_VARIABLE, "")
        given = _header(headers, "authorization")
        if not token or not hmac.compare_digest(
            given.encode("utf-8", "replace"), f"Bearer {token}".encode()
        ):
            return _problem(401, "unauthorized", "the invocation token is missing or wrong")
        if len(body) > MAX_INVOCATION_BODY:
            return _problem(413, "too_large", "the body is larger than 1 MiB")
        try:
            fields = json.loads(body)
        except ValueError:
            fields = None
        if not isinstance(fields, dict):
            return _problem(400, "bad_request", "the body is not a JSON object")
        return fields

    def _email(self, fields: dict[str, Any]) -> EmailMessage | InvocationResponse:
        if self.email is None:
            return _problem(501, "no_handler", "this component has no email handler")
        try:
            return EmailMessage.from_json(fields)
        except (ValueError, TypeError):
            return _problem(400, "bad_request", "the body is not a received message")

    def _workflow(self, fields: dict[str, Any]) -> Any:
        if self.workflow is not None:
            return self.workflow
        name = fields.get("workflow")
        found = self.workflows.get(name) if isinstance(name, str) else None
        if found is None and self.workflows:
            return _problem(500, "failed", f"no workflow named {name} in this component")
        if found is None:
            return _problem(501, "no_handler", "this component has no workflow handler")
        return found

    def handle(
        self,
        method: str,
        path: str,
        headers: Mapping[str, str] | Iterable[tuple[str, str]],
        body: bytes,
    ) -> InvocationResponse | None:
        """Answers an invocation; ``None`` for any other request (pass it to the application).

        Async handlers run in a new event loop (``asyncio.run``); from async code use
        :meth:`handle_async`.
        """
        if not is_invocation(method, path):
            return None
        fields = self._check(headers, body)
        if isinstance(fields, InvocationResponse):
            return fields
        if path == SCHEDULED_PATH:
            if self.scheduled is None:
                return _problem(501, "no_handler", "this component has no scheduled handler")
            try:
                _run_sync(self.scheduled(_controller(fields)))
            except Exception as error:
                return _problem(500, "failed", _text(error))
            return _ok({"ok": True})
        if path == QUEUE_PATH:
            if self.queue is None:
                return _problem(501, "no_handler", "this component has no queue handler")
            try:
                batch = MessageBatch.from_json(fields)
            except ValueError:
                return _problem(400, "bad_request", "the body is not a queue batch")
            failure: Exception | None = None
            try:
                _run_sync(self.queue(batch))
            except Exception as error:
                failure = error
            return _ok(batch.answer(failure))
        if path == EMAIL_PATH:
            message = self._email(fields)
            if isinstance(message, InvocationResponse):
                return message
            assert self.email is not None
            try:
                _run_sync(self.email(message))
            except Exception as error:
                return _problem(500, "failed", _text(error))
            return _ok(message.answer())
        workflow = self._workflow(fields)
        if isinstance(workflow, InvocationResponse):
            return workflow
        try:
            return _ok(run_workflow(workflow, fields))
        except Exception as error:
            return _problem(500, "failed", _text(error))

    async def handle_async(
        self,
        method: str,
        path: str,
        headers: Mapping[str, str] | Iterable[tuple[str, str]],
        body: bytes,
    ) -> InvocationResponse | None:
        """:meth:`handle` for async code: async handlers run on the current loop, synchronous
        ones in a thread (``asyncio.to_thread``)."""
        if not is_invocation(method, path):
            return None
        fields = self._check(headers, body)
        if isinstance(fields, InvocationResponse):
            return fields
        if path == SCHEDULED_PATH:
            if self.scheduled is None:
                return _problem(501, "no_handler", "this component has no scheduled handler")
            try:
                await _run_async(self.scheduled, _controller(fields))
            except Exception as error:
                return _problem(500, "failed", _text(error))
            return _ok({"ok": True})
        if path == QUEUE_PATH:
            if self.queue is None:
                return _problem(501, "no_handler", "this component has no queue handler")
            try:
                batch = MessageBatch.from_json(fields)
            except ValueError:
                return _problem(400, "bad_request", "the body is not a queue batch")
            failure: Exception | None = None
            try:
                await _run_async(self.queue, batch)
            except Exception as error:
                failure = error
            return _ok(batch.answer(failure))
        if path == EMAIL_PATH:
            message = self._email(fields)
            if isinstance(message, InvocationResponse):
                return message
            assert self.email is not None
            try:
                await _run_async(self.email, message)
            except Exception as error:
                return _problem(500, "failed", _text(error))
            return _ok(message.answer())
        workflow = self._workflow(fields)
        if isinstance(workflow, InvocationResponse):
            return workflow
        try:
            if is_async_workflow(workflow):
                return _ok(await run_workflow_async(workflow, fields))
            return _ok(await asyncio.to_thread(run_workflow, workflow, fields))
        except Exception as error:
            return _problem(500, "failed", _text(error))

    # --- ASGI and WSGI -----------------------------------------------------------------------

    def asgi(self, app: Any = None) -> Callable[..., Awaitable[None]]:
        """An ASGI application that answers invocations and passes everything else to ``app``
        (404 without one); lifespan events go to ``app``."""
        return _ASGI(self, app)

    def wsgi(self, app: Any = None) -> Callable[..., Iterable[bytes]]:
        """A WSGI application that answers invocations and passes everything else to ``app``
        (404 without one)."""
        return _WSGI(self, app)


def _controller(fields: dict[str, Any]) -> ScheduledController:
    cron = fields.get("cron")
    ms = fields.get("scheduled_time")
    if isinstance(ms, int | float) and not isinstance(ms, bool) and ms > 0:
        at = dt.datetime.fromtimestamp(ms / 1000, dt.timezone.utc)
    else:
        at = dt.datetime.now(dt.timezone.utc)
    return ScheduledController(cron if isinstance(cron, str) else "", at)


def _run_sync(result: Any) -> Any:
    if inspect.isawaitable(result):
        return asyncio.run(_await(result))
    return result


async def _await(value: Awaitable[Any]) -> Any:
    return await value


async def _run_async(handler: Callable[[Any], Any], arg: Any) -> Any:
    if inspect.iscoroutinefunction(handler) or inspect.iscoroutinefunction(
        getattr(handler, "__call__", None)  # noqa: B004
    ):
        return await handler(arg)
    result = await asyncio.to_thread(handler, arg)
    if inspect.isawaitable(result):
        return await result
    return result


class _ASGI:
    def __init__(self, invocations: Invocations, app: Any) -> None:
        self.invocations = invocations
        self.app = app

    async def __call__(self, scope: dict[str, Any], receive: Any, send: Any) -> None:
        if scope.get("type") == "http" and is_invocation(
            scope.get("method", ""), scope.get("path", "")
        ):
            body = bytearray()
            while True:
                message = await receive()
                if message.get("type") == "http.disconnect":
                    return
                body += message.get("body", b"")
                if len(body) > MAX_INVOCATION_BODY:
                    break
                if not message.get("more_body"):
                    break
            headers = [(k.decode("latin-1"), v.decode("latin-1")) for k, v in scope["headers"]]
            answer = await self.invocations.handle_async(
                scope["method"], scope["path"], headers, bytes(body)
            )
            assert answer is not None
            await send(
                {
                    "type": "http.response.start",
                    "status": answer.status,
                    "headers": [
                        (k.encode("latin-1"), v.encode("latin-1")) for k, v in answer.headers
                    ],
                }
            )
            await send({"type": "http.response.body", "body": answer.body})
            return
        if self.app is not None:
            await self.app(scope, receive, send)
            return
        if scope.get("type") == "lifespan":
            while True:
                message = await receive()
                kind = message.get("type", "")
                if kind == "lifespan.startup":
                    await send({"type": "lifespan.startup.complete"})
                elif kind == "lifespan.shutdown":
                    await send({"type": "lifespan.shutdown.complete"})
                    return
        if scope.get("type") == "http":
            await send(
                {
                    "type": "http.response.start",
                    "status": 404,
                    "headers": [(b"content-type", b"text/plain")],
                }
            )
            await send({"type": "http.response.body", "body": b"not found"})


_REASONS = {
    200: "OK",
    400: "Bad Request",
    401: "Unauthorized",
    404: "Not Found",
    413: "Content Too Large",
    500: "Internal Server Error",
    501: "Not Implemented",
}


class _WSGI:
    def __init__(self, invocations: Invocations, app: Any) -> None:
        self.invocations = invocations
        self.app = app

    def __call__(self, environ: dict[str, Any], start_response: Any) -> Iterable[bytes]:
        method = environ.get("REQUEST_METHOD", "GET")
        path = environ.get("PATH_INFO", "")
        if not is_invocation(method, path):
            if self.app is not None:
                result: Iterable[bytes] = self.app(environ, start_response)
                return result
            start_response("404 Not Found", [("content-type", "text/plain")])
            return [b"not found"]
        try:
            length = int(environ.get("CONTENT_LENGTH") or 0)
        except ValueError:
            length = 0
        stream = environ.get("wsgi.input")
        limit = MAX_INVOCATION_BODY + 1
        body = b""
        if stream is not None and length > 0:
            body = stream.read(min(length, limit))
        elif stream is not None and environ.get("wsgi.input_terminated"):
            body = stream.read(limit)
        headers = [
            (k[5:].replace("_", "-").lower(), str(v))
            for k, v in environ.items()
            if k.startswith("HTTP_")
        ]
        answer = self.invocations.handle(method, path, headers, body)
        assert answer is not None
        reason = _REASONS.get(answer.status, "")
        start_response(f"{answer.status} {reason}".strip(), list(answer.headers))
        return [answer.body]
