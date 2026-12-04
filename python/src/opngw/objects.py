"""Durable Object classes in Python, run in a class host (opngw ADR-0121).

The class host is the component's program, run once more by the runner with
``OPNGW_OBJECT_HOST=1``; it serves the object protocol (ADR-0121 §4) where the application
answers invocations::

    from opngw.objects import DurableObject

    class Counter(DurableObject):
        def increment(self, by: int) -> int:          # RPC method "increment"
            n = (self.ctx.storage.get("count") or 0) + by
            self.ctx.storage.put("count", n)
            return n

    app = opngw.Invocations(objects=[Counter]).asgi(fastapi_app)

Methods may be ``def`` or ``async def``. Storage is synchronous: one SQLite file per object in
workerd's layout (``sqlite3`` of the standard library) under ``OPNGW_OBJECTS_DIR`` or
``/var/lib/opngw-objects``. WebSockets use hibernation only: ``self.ctx.accept_web_socket(request,
tags=[…])`` in ``fetch``; the sockets live in the bindings proxy and their calls go to it.
"""

from __future__ import annotations

import asyncio
import contextlib
import datetime as dt
import inspect
import json
import os
import re
import sqlite3
import threading
from collections.abc import Callable, Iterable, Iterator, Mapping, Sequence
from dataclasses import dataclass, field
from pathlib import Path
from typing import TYPE_CHECKING, Any, Final
from urllib.parse import quote, unquote

from ._errors import ObjectError, OpngwError, TooLargeError, invalid
from ._http import Call, Headers, response_error
from ._rpcvalue import decode_value, encode_value
from .durable_object import DurableObjectId, DurableObjectNamespace, object_chain

if TYPE_CHECKING:
    from ._env import Env

__all__ = [
    "DEFAULT_OBJECTS_DIR",
    "OBJECTS_PATH",
    "AlarmInfo",
    "Cursor",
    "DurableObject",
    "ObjectHost",
    "ObjectResponse",
    "Request",
    "Response",
    "SqlStorage",
    "State",
    "Storage",
    "WebSocket",
    "check_statement",
    "is_object_host",
]

#: Where the runner mounts the environment's objects directory.
DEFAULT_OBJECTS_DIR: Final = "/var/lib/opngw-objects"
#: The root of the object protocol.
OBJECTS_PATH: Final = "/.opngw/v1/objects"

#: Timings of instances, as workerd's (changeable for tests).
timings = {"evict_after": 10.0, "block_timeout": 30.0}

_MAX_KEY: Final = 2048
_MAX_VALUE: Final = 2 << 20
_MAX_ATTACHMENT: Final = 2048
_OBJECT_ID = re.compile(r"^[0-9a-f]{64}$")
_HANDLERS = frozenset(
    ["fetch", "alarm", "web_socket_message", "web_socket_close", "web_socket_error", "ctx", "env"]
)


def is_object_host() -> bool:
    """Whether this process is a class host (``OPNGW_OBJECT_HOST=1``)."""
    return os.environ.get("OPNGW_OBJECT_HOST") == "1"


# --- requests and responses of fetch events ------------------------------------------------------


@dataclass
class Request:
    """The request of a fetch event: the caller's method, URL, headers and body."""

    method: str
    url: str
    headers: Headers
    body: bytes = b""
    _websocket_id: str | None = field(default=None, repr=False)
    _accepted: WebSocket | None = field(default=None, repr=False)

    def text(self, encoding: str = "utf-8") -> str:
        return self.body.decode(encoding)

    def json(self) -> Any:
        return json.loads(self.body)


@dataclass
class Response:
    """The answer of a fetch event; after an accepted WebSocket it is ignored."""

    body: bytes | str = b""
    status: int = 200
    headers: Mapping[str, str] | Sequence[tuple[str, str]] = ()

    @classmethod
    def json(cls, value: Any, status: int = 200) -> Response:
        return cls(
            json.dumps(value, separators=(",", ":"), ensure_ascii=False),
            status,
            [("content-type", "application/json")],
        )

    @classmethod
    def text(cls, text: str, status: int = 200) -> Response:
        return cls(text, status, [("content-type", "text/plain; charset=utf-8")])


@dataclass(frozen=True)
class AlarmInfo:
    """The ``alarm()`` handler's argument."""

    retry_count: int
    is_retry: bool


@dataclass(frozen=True)
class ObjectResponse:
    """An answer of the object protocol."""

    status: int
    body: bytes
    headers: list[tuple[str, str]]


def _answer(
    status: int, value: Any = None, headers: list[tuple[str, str]] | None = None
) -> ObjectResponse:
    out = list(headers or [])
    if value is None:
        return ObjectResponse(status, b"", out)
    out.append(("content-type", "application/json"))
    return ObjectResponse(
        status, json.dumps(value, separators=(",", ":"), ensure_ascii=False).encode(), out
    )


def _problem(status: int, code: str, message: str) -> ObjectResponse:
    return _answer(status, {"error": {"code": code, "message": message}})


def _exception(error: BaseException) -> dict[str, Any]:
    if isinstance(error, ObjectError):
        return {"exception": {"name": error.name or "Error", "message": error.message}}
    return {"exception": {"name": type(error).__name__, "message": str(error)}}


# --- SQL ---------------------------------------------------------------------------------------

_IDENT_START = re.compile(r"[A-Za-z_\u0080-￿]")
_IDENT_PART = re.compile(r"[A-Za-z0-9_$\u0080-￿]")


def check_statement(query: str) -> None:
    """Refuses what ``sql.exec`` does not run (ADR-0121 §5): a second statement, and names of the
    SDK's own tables (``_cf_…``, SQLITE_AUTH as workerd). Strings, comments and quoted names are
    read as SQLite reads them; every SDK does the same."""

    def check_name(name: str) -> None:
        if name.lower().startswith("_cf_"):
            raise ObjectError(
                "Error", f"not authorized: access to {name} is prohibited: SQLITE_AUTH"
            )

    def skip_quoted(start: int, closer: str) -> int:
        j = start + 1
        while j < n:
            if query[j] == closer:
                if closer != "]" and j + 1 < n and query[j + 1] == closer:
                    j += 2
                    continue
                return j + 1
            j += 1
        return j

    n = len(query)
    i = 0
    ended = False
    while i < n:
        c = query[i]
        if c.isspace():
            i += 1
            continue
        if c == "-" and query.startswith("--", i):
            while i < n and query[i] != "\n":
                i += 1
            continue
        if c == "/" and query.startswith("/*", i):
            end = query.find("*/", i + 2)
            i = n if end < 0 else end + 2
            continue
        if ended:
            if c == ";":
                i += 1
                continue
            raise ObjectError("Error", "sql.exec runs one statement per call")
        if c == ";":
            ended = True
            i += 1
        elif c == "'":
            i = skip_quoted(i, "'")
        elif c in '"`[':
            closer = "]" if c == "[" else c
            end = skip_quoted(i, closer)
            check_name(query[i + 1 : max(i + 1, end - 1)].replace(closer * 2, closer))
            i = end
        elif _IDENT_START.match(c):
            start = i
            while i < n and _IDENT_PART.match(query[i]):
                i += 1
            check_name(query[start:i])
        else:
            i += 1


SqlValue = int | float | str | bytes | None


class Cursor:
    """The rows of one statement, read at once; ``to_array``, ``raw`` and iteration consume what
    is left."""

    def __init__(
        self, column_names: list[str], rows: list[tuple[SqlValue, ...]], read: int, written: int
    ) -> None:
        self.column_names = column_names
        self._rows = rows
        self._position = 0
        self.rows_read = read
        self.rows_written = written

    def __iter__(self) -> Iterator[dict[str, SqlValue]]:
        return self

    def __next__(self) -> dict[str, SqlValue]:
        if self._position >= len(self._rows):
            raise StopIteration
        row = self._rows[self._position]
        self._position += 1
        return dict(zip(self.column_names, row, strict=False))

    def to_array(self) -> list[dict[str, SqlValue]]:
        return list(self)

    def one(self) -> dict[str, SqlValue]:
        """The only row; raises unless the statement returned exactly one."""
        rest = self.to_array()
        if len(rest) == 1:
            return rest[0]
        raise ObjectError(
            "Error",
            "Expected exactly one result from SQL query, but got no results."
            if not rest
            else "Expected exactly one result from SQL query, but got multiple results.",
        )

    def raw(self) -> list[tuple[SqlValue, ...]]:
        """The rows not read yet as tuples in column order."""
        rest = self._rows[self._position :]
        self._position = len(self._rows)
        return rest


def _sql_input(value: Any) -> Any:
    if isinstance(value, bool):
        return int(value)
    if isinstance(value, (bytearray, memoryview)):
        return bytes(value)
    if value is None or isinstance(value, (int, float, str, bytes)):
        return value
    raise TypeError(f"sql.exec cannot bind a value of type {type(value).__name__}")


class SqlStorage:
    """The object's own SQLite database (``ctx.storage.sql``)."""

    def __init__(self, storage: Storage) -> None:
        self._s = storage

    def exec(self, query: str, *bindings: Any) -> Cursor:
        """Runs one statement with its bindings; ``_cf_`` tables are refused."""
        check_statement(query)
        with self._s._lock:
            db = self._s._db
            before = db.total_changes
            cursor = db.execute(query, [_sql_input(b) for b in bindings])
            rows = cursor.fetchall()
            columns = [d[0] for d in cursor.description or ()]
            written = db.total_changes - before
        return Cursor(columns, rows, len(rows), written)

    @property
    def database_size(self) -> int:
        """The database's size in bytes."""
        with self._s._lock:
            pages = self._s._db.execute("PRAGMA page_count").fetchone()[0]
            size = self._s._db.execute("PRAGMA page_size").fetchone()[0]
        return int(pages) * int(size)


def _open(path: Path) -> sqlite3.Connection:
    db = sqlite3.connect(path, isolation_level=None, check_same_thread=False, timeout=5.0)
    db.execute("PRAGMA busy_timeout = 5000")
    db.execute("PRAGMA journal_mode = WAL")
    db.execute("PRAGMA synchronous = NORMAL")
    return db


def _check_key(key: str) -> None:
    if not isinstance(key, str):
        raise TypeError("a key is a str")
    if len(key.encode()) > _MAX_KEY:
        raise TooLargeError("a key has at most 2048 bytes", code="too_large")


class Storage:
    """An object's storage (ADR-0121 §5): key-value in ``_cf_KV``, ``sql``, transactions and the
    alarm. Every call is synchronous and committed when it returns."""

    def __init__(
        self,
        db: sqlite3.Connection,
        meta: sqlite3.Connection,
        meta_lock: threading.RLock,
        object_id: str,
        name: str | None,
    ) -> None:
        self._db = db
        self._meta = meta
        self._meta_lock = meta_lock
        self._id = object_id
        self._name = name
        self._lock = threading.RLock()
        self._depth = 0
        self.sql = SqlStorage(self)
        db.execute(
            "CREATE TABLE IF NOT EXISTS _cf_KV (key TEXT PRIMARY KEY, value BLOB) WITHOUT ROWID"
        )

    def _get_one(self, key: str) -> Any:
        _check_key(key)
        with self._lock:
            row = self._db.execute("SELECT value FROM _cf_KV WHERE key = ?", (key,)).fetchone()
        if row is None:
            return _MISSING
        data = row[0]
        return decode_value(json.loads(data if isinstance(data, str) else bytes(data).decode()))

    def get(self, key: str | Sequence[str], default: Any = None) -> Any:
        """The value of a key (``default`` when missing), or for a list of keys a dict of those
        that exist (at most 128)."""
        if isinstance(key, str):
            value = self._get_one(key)
            return default if value is _MISSING else value
        if len(key) > 128:
            raise invalid(None, "at most 128 keys")
        out: dict[str, Any] = {}
        for k in key:
            value = self._get_one(k)
            if value is not _MISSING:
                out[k] = value
        return out

    def _put_one(self, key: str, value: Any) -> None:
        _check_key(key)
        data = json.dumps(encode_value(value), separators=(",", ":"), ensure_ascii=False).encode()
        if len(data) > _MAX_VALUE:
            raise TooLargeError("a value has at most 2 MiB", code="too_large")
        with self._lock:
            self._db.execute(
                "INSERT OR REPLACE INTO _cf_KV (key, value) VALUES (?, ?)", (key, data)
            )

    def put(self, key: str | Mapping[str, Any], value: Any = None) -> None:
        """Stores a value under a key, or every entry of a dict (all or none, at most 128)."""
        if isinstance(key, str):
            self._put_one(key, value)
            return
        if len(key) > 128:
            raise invalid(None, "at most 128 entries")
        with self.transaction():
            for k, v in key.items():
                self._put_one(k, v)

    def _delete_one(self, key: str) -> bool:
        _check_key(key)
        with self._lock:
            return self._db.execute("DELETE FROM _cf_KV WHERE key = ?", (key,)).rowcount > 0

    def delete(self, key: str | Sequence[str]) -> Any:
        """Removes a key (whether it existed), or a list of keys (how many existed)."""
        if isinstance(key, str):
            return self._delete_one(key)
        if len(key) > 128:
            raise invalid(None, "at most 128 keys")
        with self.transaction():
            return sum(1 for k in key if self._delete_one(k))

    def delete_all(self) -> None:
        """Removes every key and every table of the object's own; the alarm stays."""
        with self.transaction(), self._lock:
            rows = self._db.execute(
                "SELECT type, name FROM sqlite_master "
                "WHERE name NOT LIKE '\\_cf\\_%' ESCAPE '\\' "
                "AND name NOT LIKE 'sqlite\\_%' ESCAPE '\\' "
                "AND type IN ('table', 'view', 'trigger')"
            ).fetchall()
            for kind, name in rows:
                quoted = name.replace('"', '""')
                self._db.execute(f'DROP {kind.upper()} IF EXISTS "{quoted}"')
            self._db.execute("DELETE FROM _cf_KV")

    def list(
        self,
        *,
        start: str | None = None,
        start_after: str | None = None,
        end: str | None = None,
        prefix: str | None = None,
        reverse: bool = False,
        limit: int | None = None,
    ) -> dict[str, Any]:
        """The entries in key order (bytes of UTF-8, as workerd)."""
        where: list[str] = []
        args: list[str] = []
        if start is not None:
            where.append("key >= ?")
            args.append(start)
        if start_after is not None:
            where.append("key > ?")
            args.append(start_after)
        if end is not None:
            where.append("key < ?")
            args.append(end)
        if prefix:
            where.append("substr(key, 1, length(?)) = ?")
            args += [prefix, prefix]
        query = "SELECT key, value FROM _cf_KV"
        if where:
            query += " WHERE " + " AND ".join(where)
        query += " ORDER BY key DESC" if reverse else " ORDER BY key"
        if limit is not None and limit > 0:
            query += f" LIMIT {int(limit)}"
        with self._lock:
            rows = self._db.execute(query, args).fetchall()
        return {
            k: decode_value(json.loads(v if isinstance(v, str) else bytes(v).decode()))
            for k, v in rows
        }

    @contextlib.contextmanager
    def transaction(self) -> Iterator[Storage]:
        """A transaction: committed when the block ends, rolled back when it raises. Nests."""
        with self._lock:
            self._depth += 1
            name = f"opngw_tx_{self._depth}"
            self._db.execute(f"SAVEPOINT {name}")
        try:
            yield self
        except BaseException:
            with self._lock:
                self._db.execute(f"ROLLBACK TO {name}")
                self._db.execute(f"RELEASE {name}")
                self._depth -= 1
            raise
        with self._lock:
            self._db.execute(f"RELEASE {name}")
            self._depth -= 1

    def sync(self) -> None:
        """Returns at once: writes are committed when they return."""

    # --- alarms --------------------------------------------------------------------------------

    def _alarm_nanos(self) -> int | None:
        with self._meta_lock:
            row = self._meta.execute(
                "SELECT scheduled_time FROM _cf_ALARM WHERE actor_id = ?", (self._id,)
            ).fetchone()
        return None if row is None else int(row[0])

    def get_alarm(self) -> int | None:
        """The alarm's time in milliseconds since the epoch, or ``None``."""
        ns = self._alarm_nanos()
        return None if ns is None else ns // 1_000_000

    def set_alarm(self, scheduled_time: dt.datetime | float) -> None:
        """Sets the object's alarm: a datetime, or milliseconds since the epoch."""
        if isinstance(scheduled_time, dt.datetime):
            at = (
                scheduled_time
                if scheduled_time.tzinfo
                else scheduled_time.replace(tzinfo=dt.timezone.utc)
            )
            ms = int(at.timestamp() * 1000)
        else:
            ms = int(scheduled_time)
        with self._meta_lock:
            self._meta.execute(
                "INSERT OR REPLACE INTO _cf_ALARM (actor_id, scheduled_time, actor_name) "
                "VALUES (?, ?, ?)",
                (self._id, ms * 1_000_000, self._name),
            )

    def delete_alarm(self) -> None:
        with self._meta_lock:
            self._meta.execute("DELETE FROM _cf_ALARM WHERE actor_id = ?", (self._id,))

    def _close(self) -> None:
        with self._lock:
            self._db.close()


_MISSING: Final = object()


# --- WebSockets --------------------------------------------------------------------------------


class WebSocket:
    """A hibernatable WebSocket the object accepted (ADR-0121 §7). The socket lives in the
    bindings proxy; ``send``, ``close`` and ``serialize_attachment`` call it."""

    def __init__(self, state: State, ws_id: str, tags: list[str], attachment: Any) -> None:
        self._state = state
        self.id = ws_id
        self.tags = list(tags)
        self._attachment = attachment
        self._pending = False

    def send(self, message: str | bytes | bytearray | memoryview) -> None:
        """Sends a text (str) or binary message."""
        if isinstance(message, str):
            self._state._callback(
                "POST",
                f"/websockets/{quote(self.id, safe='')}/send",
                message.encode(),
                "text/plain; charset=utf-8",
            )
        else:
            self._state._callback(
                "POST",
                f"/websockets/{quote(self.id, safe='')}/send",
                bytes(message),
                "application/octet-stream",
            )

    def close(self, code: int = 1000, reason: str = "") -> None:
        body = json.dumps({"code": code, "reason": reason}, separators=(",", ":")).encode()
        self._state._callback(
            "POST", f"/websockets/{quote(self.id, safe='')}/close", body, "application/json"
        )

    def serialize_attachment(self, value: Any) -> None:
        """Keeps a value (at most 2 KiB of ADR-0121 §4's JSON) with the socket."""
        wire = encode_value(value)
        data = json.dumps(wire, separators=(",", ":"), ensure_ascii=False).encode()
        if len(data) > _MAX_ATTACHMENT:
            raise ObjectError("Error", "a WebSocket attachment has at most 2 KiB")
        self._attachment = wire
        if self._pending:
            return
        self._state._callback(
            "PUT", f"/websockets/{quote(self.id, safe='')}/attachment", data, "application/json"
        )

    def deserialize_attachment(self) -> Any:
        return None if self._attachment is None else decode_value(self._attachment)


# --- state ---------------------------------------------------------------------------------------


class State:
    """An object's ``ctx``: id, storage, block_concurrency_while, wait_until and the WebSocket
    calls."""

    def __init__(
        self,
        instance: _Instance,
        object_id: DurableObjectId,
        storage: Storage,
        binding: DurableObjectNamespace | None,
        env: Env,
    ) -> None:
        self._instance = instance
        self.id = object_id
        self.storage = storage
        self._binding = binding
        self._env = env
        self._failed: BaseException | None = None

    def block_concurrency_while(self, fn: Callable[[], Any]) -> Any:
        """Runs ``fn`` and delivers no other event to the object until it returns, re-entrant
        calls included. When it raises or runs longer than 30 s the object is reset and the
        event fails. ``fn`` may be ``async``: with a running event loop the call returns a task
        to await (the constructor may leave it), otherwise it runs to the end."""
        instance = self._instance
        if instance.gate is not None:
            return _run(fn())
        gate = threading.Event()
        instance.gate = gate

        def done(error: BaseException | None) -> None:
            if error is not None:
                self._failed = error
                instance.reset()
            instance.gate = None
            gate.set()

        if inspect.iscoroutinefunction(fn):
            try:
                loop = asyncio.get_running_loop()
            except RuntimeError:
                loop = None
            if loop is not None:

                async def guarded() -> Any:
                    try:
                        result = await asyncio.wait_for(fn(), timings["block_timeout"])
                    except BaseException as error:
                        done(_timeout_error() if isinstance(error, asyncio.TimeoutError) else error)
                        raise
                    done(None)
                    return result

                return loop.create_task(guarded())
        box: dict[str, Any] = {}

        def work() -> None:
            try:
                box["result"] = _run(fn())
            except BaseException as error:
                box["error"] = error

        worker = threading.Thread(target=work, daemon=True)
        worker.start()
        worker.join(timings["block_timeout"])
        if worker.is_alive():
            error: BaseException = _timeout_error()
        else:
            error = box.get("error")  # type: ignore[assignment]
        done(error)
        if error is not None:
            raise error
        return box.get("result")

    def wait_until(self, work: Any) -> None:
        """Keeps the object in memory until ``work`` (a callable, run in a thread, or an
        awaitable on the running loop) is done."""
        instance = self._instance
        with instance.lock:
            instance.busy += 1

        def finish(*_: Any) -> None:
            with instance.lock:
                instance.busy -= 1
            instance.idle()

        if inspect.isawaitable(work):
            asyncio.ensure_future(work).add_done_callback(finish)
            return

        def run() -> None:
            try:
                _run(work())
            finally:
                finish()

        threading.Thread(target=run, daemon=True).start()

    def accept_web_socket(self, request: Request, tags: Sequence[str] = ()) -> WebSocket:
        """Accepts the WebSocket of a fetch event's upgrade request with tags (at most 10 of 256
        characters). The event then answers 101; what ``fetch`` returns afterwards is ignored."""
        if not request._websocket_id or request.headers.get("upgrade", "").lower() != "websocket":
            raise ObjectError(
                "TypeError", "accept_web_socket needs the fetch event's upgrade request"
            )
        if len(tags) > 10:
            raise ObjectError("Error", "a WebSocket has at most 10 tags")
        if any(len(t) > 256 for t in tags):
            raise ObjectError("Error", "a WebSocket tag has at most 256 characters")
        if request._accepted is not None:
            raise ObjectError("Error", "the WebSocket was accepted already")
        ws = WebSocket(self, request._websocket_id, list(tags), None)
        ws._pending = True
        request._accepted = ws
        return ws

    def get_tags(self, ws: WebSocket) -> list[str]:
        return list(ws.tags)

    def get_web_sockets(self, tag: str | None = None) -> list[WebSocket]:
        """The object's open sockets, those with ``tag`` when given."""
        path = "/websockets" + (f"?tag={quote(tag, safe='')}" if tag else "")
        body = self._callback("GET", path, None, None)
        listed = json.loads(body).get("websockets") or []
        return [WebSocket(self, w["id"], w.get("tags") or [], w.get("attachment")) for w in listed]

    def set_web_socket_auto_response(self, pair: tuple[str, str] | None = None) -> None:
        """Sets the automatic answer (request, response) the proxy gives without waking the
        object, or removes it with ``None``."""
        if pair is None:
            self._callback("DELETE", "/auto-response", None, None)
            return
        body = json.dumps(
            {"request": pair[0], "response": pair[1]}, separators=(",", ":"), ensure_ascii=False
        ).encode()
        self._callback("PUT", "/auto-response", body, "application/json")

    def get_web_socket_auto_response_timestamp(self, ws: WebSocket) -> dt.datetime | None:
        """When the proxy last answered ``ws`` automatically, or ``None``."""
        body = self._callback(
            "GET", f"/websockets/{quote(ws.id, safe='')}/auto-response-timestamp", None, None
        )
        ms = json.loads(body).get("time")
        return None if ms is None else dt.datetime.fromtimestamp(ms / 1000, dt.timezone.utc)

    def _callback(
        self, method: str, rest: str, body: bytes | None, content_type: str | None
    ) -> bytes:
        if self._binding is None:
            raise ObjectError(
                "Error",
                "no binding of OPNGW_BINDINGS names this object's namespace; its WebSockets "
                "cannot be reached",
            )
        headers = {"Content-Type": content_type} if content_type else {}
        call = Call(
            method,
            self._binding.endpoint(self.id) + rest,
            self._binding.name,
            headers,
            body,
            len(body) if body is not None else None,
        )
        response = self._env.http.send(call)
        if response.status >= 300:
            raise response_error(response, call)
        return response.read()


def _timeout_error() -> ObjectError:
    return ObjectError(
        "Error", "block_concurrency_while() did not finish within 30 s; the object was reset"
    )


def _run(result: Any) -> Any:
    """The value of a handler's result: awaitables run on the event loop of the event."""
    if not inspect.isawaitable(result):
        return result
    loop = _event_loop.loop
    if loop is not None:
        chain = object_chain.get()

        async def with_chain() -> Any:
            object_chain.set(chain)
            return await result

        return asyncio.run_coroutine_threadsafe(with_chain(), loop).result()

    async def wrap() -> Any:
        return await result

    return asyncio.run(wrap())


class _EventLoop(threading.local):
    loop: asyncio.AbstractEventLoop | None = None


_event_loop = _EventLoop()


# --- the base class ------------------------------------------------------------------------------


class DurableObject:
    """The base class of a Durable Object in a class host: ``ctx`` (:class:`State`) and
    ``env``; optional ``fetch``, ``alarm`` and the WebSocket handlers (``def`` or ``async def``).
    Its other public methods are RPC methods, named as written (``get_count``)."""

    def __init__(self, ctx: State, env: Env) -> None:
        self.ctx = ctx
        self.env = env


# --- instances -----------------------------------------------------------------------------------


class _Instance:
    def __init__(self, key: str, host: ObjectHost) -> None:
        self.key = key
        self.host = host
        self.lock = threading.Lock()
        self.ready = threading.Event()
        self.error: BaseException | None = None
        self.obj: Any = None
        self.state: State | None = None
        self.active = 0
        self.busy = 0
        self.gate: threading.Event | None = None
        self.dead = False
        self.timer: threading.Timer | None = None

    def release(self) -> None:
        with self.lock:
            self.active -= 1
        self.idle()

    def idle(self) -> None:
        with self.lock:
            if self.active > 0 or self.busy > 0:
                return
            if self.dead:
                close = True
            else:
                close = False
                if self.timer is not None:
                    self.timer.cancel()
                self.timer = threading.Timer(timings["evict_after"], self.evict)
                self.timer.daemon = True
                self.timer.start()
        if close and self.state is not None:
            self.state.storage._close()

    def evict(self) -> None:
        with self.lock:
            if self.active > 0 or self.busy > 0 or self.dead:
                return
            self.dead = True
        self.host._drop(self)
        if self.state is not None:
            self.state.storage._close()

    def reset(self) -> None:
        with self.lock:
            self.dead = True
        self.host._drop(self)

    def close(self) -> None:
        with self.lock:
            self.dead = True
            if self.timer is not None:
                self.timer.cancel()
        if self.state is not None:
            with contextlib.suppress(Exception):
                self.state.storage._close()


@dataclass
class _Event:
    class_name: str
    cls: type
    unique_key: str
    binding: DurableObjectNamespace | None
    object_id: str
    name: str | None
    chain: str | None


class ObjectHost:
    """The classes a class host serves and their live objects: the object protocol of
    ADR-0121 §4. :class:`opngw.Invocations` builds one from ``objects=[…]``; use it directly
    with :meth:`handle` or :meth:`handle_async` for requests whose token was checked."""

    def __init__(self, classes: Iterable[type], env: Env, *, directory: str | None = None) -> None:
        self._classes = {c.__name__: c for c in classes}
        self._env = env
        self._dir = Path(directory or os.environ.get("OPNGW_OBJECTS_DIR") or DEFAULT_OBJECTS_DIR)
        self._lock = threading.Lock()
        self._live: dict[str, _Instance] = {}
        self._metas: dict[str, tuple[sqlite3.Connection, threading.RLock]] = {}
        self._seen: set[str] = set()

    def class_names(self) -> list[str]:
        """The registered class names, sorted."""
        return sorted(self._classes)

    def close(self) -> None:
        """Evicts every object and closes the namespaces' metadata databases."""
        with self._lock:
            live = list(self._live.values())
            metas = list(self._metas.values())
            self._live.clear()
            self._metas.clear()
        for instance in live:
            instance.close()
        for db, _ in metas:
            db.close()

    def _drop(self, instance: _Instance) -> None:
        with self._lock:
            if self._live.get(instance.key) is instance:
                del self._live[instance.key]

    def _namespaces(self) -> list[DurableObjectNamespace]:
        out = []
        for name in self._env.names():
            if self._env.kind(name) != "durable_object":
                continue
            with contextlib.suppress(OpngwError):
                out.append(self._env.durable_object(name))
        return out

    def _namespace_of(
        self, class_name: str, unique_key: str
    ) -> tuple[str, DurableObjectNamespace | None]:
        component = os.environ.get("OPNGW_COMPONENT")
        by_class = None
        for ns in self._namespaces():
            if unique_key and ns.unique_key == unique_key:
                return unique_key, ns
            if (
                ns.class_name == class_name
                and ns.runtime == "container"
                and (not component or ns.component == component)
            ):
                by_class = ns
        key = unique_key or (by_class.unique_key if by_class else "")
        if not key or key in (".", "..") or any(c in key for c in "/\\\0"):
            raise ValueError("the event names no valid namespace (x-opngw-object-namespace)")
        return key, by_class

    def _meta(self, unique_key: str) -> tuple[sqlite3.Connection, threading.RLock]:
        with self._lock:
            found = self._metas.get(unique_key)
            if found is None:
                directory = self._dir / unique_key
                directory.mkdir(mode=0o700, parents=True, exist_ok=True)
                db = _open(directory / "metadata.sqlite")
                db.execute(
                    "CREATE TABLE IF NOT EXISTS _cf_ALARM (actor_id TEXT PRIMARY KEY, "
                    "scheduled_time INTEGER, actor_name TEXT) WITHOUT ROWID"
                )
                found = (db, threading.RLock())
                self._metas[unique_key] = found
            return found

    def open_storage(self, unique_key: str, object_id: str, name: str | None) -> Storage:
        """An object's storage (for tests and tools)."""
        meta, meta_lock = self._meta(unique_key)
        db = _open(self._dir / unique_key / f"{object_id}.sqlite")
        return Storage(db, meta, meta_lock, object_id, name)

    def _acquire(self, ev: _Event) -> _Instance:
        key = f"{ev.unique_key}/{ev.object_id}"
        while True:
            with self._lock:
                self._seen.add(ev.unique_key)
                instance = self._live.get(key)
                new = instance is None
                if instance is None:
                    instance = _Instance(key, self)
                    self._live[key] = instance
            if new:
                self._construct(instance, ev)
            instance.ready.wait()
            if instance.error is not None:
                self._drop(instance)
                raise instance.error
            while True:
                gate = instance.gate
                if gate is None or instance.dead:
                    break
                gate.wait()
            with instance.lock:
                if instance.dead:
                    continue
                instance.active += 1
                if instance.timer is not None:
                    instance.timer.cancel()
                    instance.timer = None
            return instance

    def _construct(self, instance: _Instance, ev: _Event) -> None:
        storage = None
        try:
            storage = self.open_storage(ev.unique_key, ev.object_id, ev.name)
            state = State(
                instance, DurableObjectId(ev.object_id, ev.name), storage, ev.binding, self._env
            )
            instance.state = state
            instance.obj = ev.cls(state, self._env)
            gate = instance.gate
            if gate is not None:
                gate.wait()
            if state._failed is not None:
                raise state._failed
        except BaseException as error:
            instance.error = error
            if storage is not None:
                storage._close()
        finally:
            instance.ready.set()

    # --- the protocol ----------------------------------------------------------------------------

    def handle(
        self,
        method: str,
        path: str,
        headers: Mapping[str, str] | Iterable[tuple[str, str]],
        body: bytes,
    ) -> ObjectResponse:
        """Answers a request of the object protocol; async methods run with ``asyncio.run``."""
        _event_loop.loop = None
        return self._handle(method, path, Headers(_items(headers)), body)

    async def handle_async(
        self,
        method: str,
        path: str,
        headers: Mapping[str, str] | Iterable[tuple[str, str]],
        body: bytes,
    ) -> ObjectResponse:
        """:meth:`handle` for async code: the event runs in a worker thread, ``async`` methods on
        the current event loop."""
        loop = asyncio.get_running_loop()

        def run() -> ObjectResponse:
            _event_loop.loop = loop
            try:
                return self._handle(method, path, Headers(_items(headers)), body)
            finally:
                _event_loop.loop = None

        return await asyncio.to_thread(run)

    def _handle(self, method: str, path: str, headers: Headers, body: bytes) -> ObjectResponse:
        path = path.partition("?")[0]
        rest = path[len(OBJECTS_PATH) :]
        if rest in ("", "/"):
            from . import __version__  # noqa: PLC0415  # the package imports this module

            if method != "GET":
                return _problem(405, "method_not_allowed", "GET only")
            return _answer(
                200,
                {
                    "sdk": {"language": "python", "version": __version__},
                    "classes": self.class_names(),
                },
            )
        if rest == "/alarms":
            if method != "GET":
                return _problem(405, "method_not_allowed", "GET only")
            return _answer(200, {"alarms": self._alarms()})
        parts = rest[1:].split("/")
        if len(parts) not in (3, 4):
            return _problem(404, "unknown_call", "not an object protocol path")
        class_name = unquote(parts[0])
        object_id, kind = parts[1], parts[2]
        name_of_method = unquote(parts[3]) if len(parts) == 4 else ""
        cls = self._classes.get(class_name)
        if cls is None:
            return _problem(
                404,
                "class_not_found",
                f"class {class_name} is not registered "
                f"(registered: {', '.join(self.class_names())})",
            )
        if not _OBJECT_ID.match(object_id):
            return _problem(400, "invalid", "an object id is 64 lowercase hex digits")
        post = method == "POST"
        known = (
            (kind == "fetch" and not name_of_method)
            or (kind == "rpc" and bool(name_of_method) and post)
            or (kind == "alarm" and not name_of_method and post)
            or (kind == "websocket" and name_of_method in ("message", "close", "error") and post)
        )
        if not known:
            return _problem(404, "unknown_call", "not an object protocol path")
        try:
            unique_key, binding = self._namespace_of(
                class_name, headers.get("x-opngw-object-namespace", "")
            )
        except ValueError as error:
            return _problem(400, "invalid", str(error))
        raw_name = headers.get("x-opngw-object-name")
        ev = _Event(
            class_name,
            cls,
            unique_key,
            binding,
            object_id,
            unquote(raw_name) if raw_name is not None else None,
            headers.get("x-opngw-object-chain") or None,
        )
        try:
            instance = self._acquire(ev)
        except BaseException as error:
            return _answer(500, _exception(error))
        token = object_chain.set(ev.chain)
        try:
            return self._deliver(instance, kind, name_of_method, method, headers, body)
        finally:
            object_chain.reset(token)
            instance.release()

    def _deliver(
        self,
        instance: _Instance,
        kind: str,
        name: str,
        method: str,
        headers: Headers,
        body: bytes,
    ) -> ObjectResponse:
        state = instance.state
        assert state is not None
        obj = instance.obj

        def answer(status: int, value: Any = None) -> ObjectResponse:
            if state._failed is not None:
                status, value = 500, _exception(state._failed)
            return _answer(status, value, [("x-opngw-alarm", _alarm_header(state.storage))])

        if kind == "fetch":
            return self._fetch(instance, method, headers, body)
        try:
            fields = json.loads(body or b"{}")
        except ValueError:
            fields = {}
        if not isinstance(fields, dict):
            fields = {}
        try:
            if kind == "rpc":
                fn = None if name in _HANDLERS or name.startswith("_") else getattr(obj, name, None)
                if not callable(fn):
                    raise ObjectError(
                        "TypeError", f'The RPC receiver does not implement the method "{name}".'
                    )
                args = [decode_value(a) for a in fields.get("args") or []]
                result = _run(fn(*args))
                return answer(200, {"result": encode_value(result)})
            if kind == "alarm":
                before = state.storage._alarm_nanos()
                handler = getattr(obj, "alarm", None)
                if callable(handler):
                    _run(
                        handler(
                            AlarmInfo(
                                int(fields.get("retry_count") or 0), bool(fields.get("is_retry"))
                            )
                        )
                    )
                after = state.storage._alarm_nanos()
                if after is not None and after == before:
                    state.storage.delete_alarm()
                return answer(204)
            described = fields.get("websocket")
            if not isinstance(described, dict) or not described.get("id"):
                return _problem(400, "invalid", "the body names no websocket")
            ws = WebSocket(
                state,
                str(described["id"]),
                described.get("tags") or [],
                described.get("attachment"),
            )
            if name == "message":
                handler = getattr(obj, "web_socket_message", None)
                if callable(handler):
                    message = decode_value(fields.get("message"))
                    if not isinstance(message, (str, bytes)):
                        raise ObjectError("TypeError", "a WebSocket message is text or bytes")
                    _run(handler(ws, message))
            elif name == "close":
                handler = getattr(obj, "web_socket_close", None)
                if callable(handler):
                    _run(
                        handler(
                            ws,
                            int(fields.get("code") or 1005),
                            str(fields.get("reason") or ""),
                            bool(fields.get("was_clean")),
                        )
                    )
            else:
                handler = getattr(obj, "web_socket_error", None)
                if callable(handler):
                    _run(handler(ws, ObjectError("Error", str(fields.get("error") or ""))))
            return answer(204)
        except Exception as error:
            return answer(200 if kind == "rpc" else 500, _exception(error))

    def _fetch(
        self, instance: _Instance, method: str, headers: Headers, body: bytes
    ) -> ObjectResponse:
        state = instance.state
        assert state is not None
        inner: list[tuple[str, str]] = []
        for k, v in headers.raw_items():
            lower = k.lower()
            if lower == "authorization" or lower.startswith("x-opngw-"):
                continue
            inner.append((k, v))
        authorization = headers.get("x-opngw-object-authorization")
        if authorization is not None:
            inner.append(("authorization", authorization))
        request = Request(
            method,
            headers.get("x-opngw-object-url") or "http://object/",
            Headers(inner),
            body,
            headers.get("x-opngw-websocket-id") or None,
        )
        failure: BaseException | None = None
        response: Any = None
        try:
            handler = getattr(instance.obj, "fetch", None)
            if not callable(handler):
                raise ObjectError("TypeError", "the object has no fetch() handler")
            response = _run(handler(request))
        except Exception as error:
            failure = error
        if failure is None and state._failed is not None:
            failure = state._failed
        alarm = ("x-opngw-alarm", _alarm_header(state.storage))
        if failure is not None:
            return _answer(500, _exception(failure), [alarm])
        if request._accepted is not None:
            ws = request._accepted
            ws._pending = False
            accept = json.dumps(
                {"tags": ws.tags, "attachment": ws._attachment},
                separators=(",", ":"),
                ensure_ascii=False,
            )
            return ObjectResponse(200, b"", [alarm, ("x-opngw-websocket-accept", accept)])
        if not isinstance(response, Response):
            return _answer(
                500,
                {
                    "exception": {
                        "name": "TypeError",
                        "message": "fetch() did not return a Response",
                    }
                },
                [alarm],
            )
        out = list(
            response.headers.items() if isinstance(response.headers, Mapping) else response.headers
        )
        out.append(alarm)
        data = response.body.encode() if isinstance(response.body, str) else bytes(response.body)
        return ObjectResponse(response.status, data, out)

    def _alarms(self) -> list[dict[str, Any]]:
        component = os.environ.get("OPNGW_COMPONENT")
        with self._lock:
            keys = set(self._seen)
        for ns in self._namespaces():
            if (
                ns.runtime == "container"
                and ns.class_name in self._classes
                and (not component or ns.component == component)
            ):
                keys.add(ns.unique_key)
        out: list[dict[str, Any]] = []
        for unique_key in sorted(keys):
            if not (self._dir / unique_key / "metadata.sqlite").exists():
                continue
            db, lock = self._meta(unique_key)
            with lock:
                rows = db.execute(
                    "SELECT actor_id, scheduled_time, actor_name FROM _cf_ALARM ORDER BY actor_id"
                ).fetchall()
            out += [
                {"namespace": unique_key, "id": i, "name": n, "time": int(t) // 1_000_000}
                for i, t, n in rows
            ]
        return out


def _alarm_header(storage: Storage) -> str:
    ns = storage._alarm_nanos()
    return "none" if ns is None else str(ns // 1_000_000)


def _items(headers: Mapping[str, str] | Iterable[tuple[str, str]]) -> list[tuple[str, str]]:
    if isinstance(headers, Mapping):
        return list(headers.items())
    return list(headers)
