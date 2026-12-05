"""HTTP/1.1 for the bindings RPC on the standard library's http.client.

The proxy sits in the environment's network (``http://opngw-bindings``): no HTTP proxy from the
environment applies (http.client ignores ``HTTP_PROXY``), bodies are not decompressed (objects
stored with ``content-encoding`` come back as stored), and connections are kept alive in a small
pool per host so concurrent threads each get their own.
"""

from __future__ import annotations

import contextlib
import http.client
import json
import re
import socket
import threading
from collections.abc import Iterable, Iterator, Mapping
from dataclasses import dataclass, field
from typing import IO, Any
from urllib.parse import urlsplit

from ._errors import (
    BindingNotFoundError,
    EmailSendError,
    MethodNotAllowedError,
    ObjectNotFoundError,
    OpngwError,
    RangeNotSatisfiableError,
    RateLimitedError,
    TimeoutError,  # noqa: A004
    UnavailableError,
    error_class,
)

ERROR_HEADER = "x-opngw-error"
_MAX_ERROR_BODY = 64 << 10
_CHUNK = 64 << 10
_IDLE_PER_HOST = 16

RequestBody = bytes | bytearray | memoryview | IO[bytes] | Iterable[bytes] | None


class Headers(Mapping[str, str]):
    """HTTP headers, case-insensitive; several values of a name are joined with ``, ``."""

    def __init__(self, items: Iterable[tuple[str, str]] = ()) -> None:
        self._items = [(k.lower(), v) for k, v in items]

    def __getitem__(self, name: str) -> str:
        values = self.get_all(name)
        if not values:
            raise KeyError(name)
        return ", ".join(values)

    def get_all(self, name: str) -> list[str]:
        """Every value of a header, in order."""
        name = name.lower()
        return [v for k, v in self._items if k == name]

    def __iter__(self) -> Iterator[str]:
        seen: list[str] = []
        for k, _ in self._items:
            if k not in seen:
                seen.append(k)
        return iter(seen)

    def __len__(self) -> int:
        return len({k for k, _ in self._items})

    def raw_items(self) -> list[tuple[str, str]]:
        """Every (name, value) pair as received, names in lower case."""
        return list(self._items)

    def __repr__(self) -> str:
        return f"Headers({self._items!r})"


@dataclass
class Call:
    """One request of the bindings RPC (or a direct call of a local target)."""

    method: str
    url: str
    binding: str | None = None
    headers: dict[str, str] = field(default_factory=dict)
    body: RequestBody = None
    length: int | None = None
    #: A SQLite call: unknown codes are SQLite errors.
    sqlite: bool = False
    #: A call on a bucket object (GET/HEAD): a bare 404 is the object.
    object: bool = False
    #: A call on a KV key: a bare 404 is the key.
    key: bool = False


class Body:
    """A streamed answer body: ``read()``, iteration in chunks, ``close()``; a context manager.

    Read it to the end or close it: the connection goes back to the pool only once the body is
    read completely.
    """

    def __init__(self, response: http.client.HTTPResponse, release: _Release) -> None:
        self._response = response
        self._release = release
        self._done = False

    @property
    def closed(self) -> bool:
        return self._done

    def read(self, size: int = -1) -> bytes:
        """Reads up to ``size`` bytes (all of the rest with -1); ``b""`` at the end."""
        if self._done:
            return b""
        try:
            data = self._response.read() if size is None or size < 0 else self._response.read(size)
        except (OSError, http.client.HTTPException) as error:
            self._finish(reuse=False)
            raise _network_error(None, error) from error
        if size is None or size < 0 or not data or self._response.isclosed():
            self._finish(reuse=True)
        return data

    def iter_chunks(self, size: int = _CHUNK) -> Iterator[bytes]:
        """Yields the body in chunks of at most ``size`` bytes."""
        while True:
            chunk = self.read(size)
            if not chunk:
                return
            yield chunk

    def __iter__(self) -> Iterator[bytes]:
        return self.iter_chunks()

    def close(self) -> None:
        """Drops the rest of the body (and its connection)."""
        if not self._done:
            self._finish(reuse=self._response.isclosed())

    def _finish(self, *, reuse: bool) -> None:
        if self._done:
            return
        self._done = True
        self._release(reuse and self._response.isclosed() and not self._response.will_close)

    def __enter__(self) -> Body:
        return self

    def __exit__(self, *_: object) -> None:
        self.close()

    def __del__(self) -> None:
        if not self._done:
            with contextlib.suppress(Exception):  # interpreter shutdown
                self._finish(reuse=False)


class _Release:
    def __init__(self, pool: _Pool, conn: http.client.HTTPConnection) -> None:
        self._pool = pool
        self._conn: http.client.HTTPConnection | None = conn

    def __call__(self, reuse: bool) -> None:
        conn, self._conn = self._conn, None
        if conn is None:
            return
        if reuse:
            self._pool.put(conn)
        else:
            conn.close()


@dataclass
class Response:
    """An answer whose body streams (``body``) or was read (``data``)."""

    status: int
    headers: Headers
    body: Body

    def read(self) -> bytes:
        return self.body.read()

    def json(self) -> Any:
        return json.loads(self.body.read())


class _Pool:
    def __init__(self, scheme: str, host: str, port: int | None, timeout: float | None) -> None:
        self.scheme, self.host, self.port, self.timeout = scheme, host, port, timeout
        self._idle: list[http.client.HTTPConnection] = []
        self._lock = threading.Lock()

    def get(self) -> tuple[http.client.HTTPConnection, bool]:
        with self._lock:
            if self._idle:
                return self._idle.pop(), True
        conn: http.client.HTTPConnection
        if self.scheme == "https":
            conn = http.client.HTTPSConnection(self.host, self.port, timeout=self.timeout)
        else:
            conn = http.client.HTTPConnection(self.host, self.port, timeout=self.timeout)
        return conn, False

    def put(self, conn: http.client.HTTPConnection) -> None:
        with self._lock:
            if len(self._idle) < _IDLE_PER_HOST:
                self._idle.append(conn)
                return
        conn.close()

    def close(self) -> None:
        with self._lock:
            idle, self._idle = self._idle, []
        for conn in idle:
            conn.close()


class HTTPClient:
    """Sends calls over pooled http.client connections; safe for concurrent threads."""

    def __init__(self, timeout: float | None = None) -> None:
        self.timeout = timeout
        self._pools: dict[tuple[str, str, int | None], _Pool] = {}
        self._lock = threading.Lock()

    def _pool(self, scheme: str, host: str, port: int | None) -> _Pool:
        key = (scheme, host, port)
        with self._lock:
            pool = self._pools.get(key)
            if pool is None:
                pool = self._pools[key] = _Pool(scheme, host, port, self.timeout)
            return pool

    def close(self) -> None:
        with self._lock:
            pools = list(self._pools.values())
        for pool in pools:
            pool.close()

    def send(self, call: Call) -> Response:
        """Sends the call and returns the answer, whatever its status; raises on network errors."""
        parts = urlsplit(call.url)
        if parts.scheme not in ("http", "https") or not parts.hostname:
            raise UnavailableError(
                f"not an http(s) URL: {call.url}", code="unavailable", binding=call.binding
            )
        pool = self._pool(parts.scheme, parts.hostname, parts.port)
        target = (parts.path or "/") + (f"?{parts.query}" if parts.query else "")
        headers = dict(call.headers)
        if call.length is not None and call.length >= 0 and _is_stream(call.body):
            headers["Content-Length"] = str(call.length)
        body: Any = call.body
        if isinstance(body, memoryview | bytearray):
            body = bytes(body)
        replayable = body is None or isinstance(body, bytes)
        for attempt in (0, 1):
            conn, reused = pool.get()
            try:
                try:
                    conn.request(call.method, target, body=body, headers=headers)
                except (BrokenPipeError, ConnectionResetError):
                    # The server may have answered before reading the whole body (a failed
                    # condition, a missing binding) and closed: its answer is the result.
                    if reused and replayable and attempt == 0:
                        raise
                    response = conn.getresponse()
                    response.will_close = True
                else:
                    response = conn.getresponse()
            except (
                http.client.RemoteDisconnected,
                ConnectionResetError,
                BrokenPipeError,
                http.client.BadStatusLine,
            ) as error:
                conn.close()
                # A kept-alive connection the server closed meanwhile: once more on a new one.
                if reused and replayable and attempt == 0:
                    continue
                raise _network_error(call.binding, error) from error
            except (OSError, http.client.HTTPException) as error:
                conn.close()
                raise _network_error(call.binding, error) from error
            headers_out = Headers((k, v) for k, v in response.getheaders())
            return Response(response.status, headers_out, Body(response, _Release(pool, conn)))
        raise AssertionError("unreachable")  # pragma: no cover


def _is_stream(body: object) -> bool:
    return body is not None and not isinstance(body, bytes | bytearray | memoryview)


def _network_error(binding: str | None, error: BaseException) -> OpngwError:
    if isinstance(error, socket.timeout):
        return TimeoutError(f"the call timed out: {error}", code="timeout", binding=binding)
    return UnavailableError(
        f"the bindings proxy was not reached: {error}", code="unavailable", binding=binding
    )


_UNSATISFIED_RANGE = re.compile(r"^bytes \*/(\d+)$")

_STATUS_TEXT = {
    304: "Not Modified",
    400: "Bad Request",
    403: "Forbidden",
    404: "Not Found",
    405: "Method Not Allowed",
    409: "Conflict",
    412: "Precondition Failed",
    413: "Content Too Large",
    416: "Range Not Satisfiable",
    422: "Unprocessable Content",
    429: "Too Many Requests",
    502: "Bad Gateway",
    503: "Service Unavailable",
    504: "Gateway Timeout",
    507: "Insufficient Storage",
}


def code_of_status(status: int, call: Call) -> str:
    """The code of an answer that names none (a HEAD answer)."""
    if status == 304:
        return "not_modified"
    if status == 400:
        return "sql" if call.sqlite else "invalid"
    if status == 404:
        if call.object:
            return "object_not_found"
        if call.key:
            return "key_not_found"
        return "binding_not_found"
    return {
        405: "method_not_allowed",
        409: "wrong_kind",
        412: "precondition_failed",
        413: "too_large",
        507: "full",
        416: "range_not_satisfiable",
        502: "unavailable",
        503: "unavailable",
        504: "timeout",
        408: "timeout",
        429: "rate_limited",
    }.get(status, f"http_{status}")


def response_error(response: Response, call: Call) -> OpngwError:
    """Turns an answer that is not a success into its error and closes the body."""
    code = message = ""
    try:
        if call.method != "HEAD":
            data = response.body.read(_MAX_ERROR_BODY)
            try:
                parsed = json.loads(data)
            except ValueError:
                parsed = None
            if isinstance(parsed, dict) and isinstance(parsed.get("error"), dict):
                code = str(parsed["error"].get("code") or "")
                message = str(parsed["error"].get("message") or "")
    finally:
        response.body.close()
    code = code or response.headers.get(ERROR_HEADER, "") or code_of_status(response.status, call)
    message = message or _STATUS_TEXT.get(response.status, f"HTTP {response.status}")
    cls = error_class(code, sqlite=call.sqlite)
    if code == "not_found":
        # Proxies before the codes of ADR-0083 answered not_found for a missing binding and a
        # missing object alike; only object calls have objects.
        cls = BindingNotFoundError
        if call.object and "binding" not in message.lower():
            cls = ObjectNotFoundError
    error = cls(message, code=code, status=response.status, binding=call.binding)
    if isinstance(error, RangeNotSatisfiableError):
        match = _UNSATISFIED_RANGE.match(response.headers.get("content-range", ""))
        if match:
            error.size = int(match.group(1))
    if isinstance(error, MethodNotAllowedError):
        error.allow = response.headers.get("allow")
    if isinstance(error, RateLimitedError | EmailSendError):
        with contextlib.suppress(ValueError):
            error.retry_after = float(response.headers.get("retry-after", ""))
    return error


def decode_json(response: Response, binding: str | None) -> Any:
    """Reads a JSON answer."""
    data = response.body.read()
    try:
        return json.loads(data)
    except ValueError as error:
        raise UnavailableError(
            f"the answer is not the expected JSON: {error}",
            code="unavailable",
            status=response.status,
            binding=binding,
        ) from error
