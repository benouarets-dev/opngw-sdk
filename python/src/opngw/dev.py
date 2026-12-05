# ruff: noqa: S608 (SQL text built only from constants of this module)
"""The local runtime for development and tests: a local opngw in this process.

SQLite bindings on files or in memory (D1's semantics), buckets with conditions, ranges,
metadata and versions, KV with expiration, queues with consumers, retries and dead-letter
queues, a workflow engine, cron, service and PostgreSQL bindings, all behind a bindings RPC
server (version 1). The SDK in this process (:meth:`Runtime.env`), any other SDK, or a container
(``OPNGW_BINDINGS_URL`` from :meth:`Runtime.environ`) uses it unchanged::

    from opngw import Invocations
    from opngw.dev import Binding, Consumer, Runtime

    with Runtime(
        bindings={
            "db": Binding("sqlite"),
            "jobs": Binding("queue", consumer=Consumer(retries=2, dead_letter="jobs-dlq")),
            "jobs-dlq": Binding("queue"),
        },
        invocations=Invocations(queue=handle_jobs),
    ) as dev:
        env = dev.env()
        env.queue("jobs").send({"id": 1})
        dev.drain()

State lives in memory, or under ``dir`` (``state.sqlite`` for buckets, KV and queues,
``<name>.sqlite`` per SQLite binding: the same tables in every SDK's dev runtime). Workflow
instances always live in memory. A :class:`Clock` (virtual) lets tests move time with
:meth:`Runtime.drain` and :meth:`Clock.advance`.
"""

from __future__ import annotations

import base64
import contextlib
import dataclasses
import datetime as dt
import email.utils
import hashlib
import http.client
import http.server
import json
import os
import re
import secrets
import sqlite3
import sys
import threading
import time
import urllib.parse
import uuid
from collections.abc import Callable, Mapping
from dataclasses import dataclass, field
from typing import Any

from ._env import BindingConfig, Env
from ._errors import (
    BusyError,
    InstanceExistsError,
    InstanceFinishedError,
    InvalidRequestError,
    OpngwError,
)
from .invocations import QUEUE_PATH, SCHEDULED_PATH, TOKEN_VARIABLE, WORKFLOW_PATH, Invocations
from .workflows import run_workflow

__all__ = [
    "Binding",
    "Clock",
    "Consumer",
    "Cron",
    "Delivery",
    "Runtime",
    "WorkflowEngine",
    "WorkflowInstance",
    "WorkflowStep",
]

_UTC = dt.timezone.utc
_MAX_SAFE = 2**53 - 1


# --- clock -------------------------------------------------------------------------------------


class Clock:
    """The runtime's time: the real clock (``Clock()``), or a virtual one (``Clock(start)``)
    that moves only with :meth:`set` and :meth:`advance`."""

    def __init__(self, start: dt.datetime | None = None) -> None:
        self._lock = threading.Lock()
        self._t = start
        self.virtual = start is not None

    def now(self) -> dt.datetime:
        if self._t is None:
            return dt.datetime.now(_UTC)
        with self._lock:
            return self._t

    def ms(self) -> int:
        return int(self.now().timestamp() * 1000)

    def set(self, t: dt.datetime) -> None:
        """Moves a virtual clock to ``t`` (never backwards)."""
        if self._t is None:
            return
        with self._lock:
            self._t = max(self._t, t)

    def advance(self, seconds: float) -> None:
        self.set(self.now() + dt.timedelta(seconds=seconds))


# --- configuration -----------------------------------------------------------------------------


@dataclass
class Consumer:
    """A queue's consumer (the manifest's ``triggers.queues`` entry). ``retries``, ``retry_delay``
    and ``dead_letter`` apply to pulled messages too."""

    batch_size: int = 10
    retries: int = 3
    #: Seconds a retried message waits that names no delay of its own.
    retry_delay: float = 0
    dead_letter: str | None = None


@dataclass
class Binding:
    """One binding of the dev runtime."""

    kind: str
    #: SQLite: the database file; default ``<dir>/<name>.sqlite``, or memory without ``dir``.
    file: str | None = None
    #: Bucket: keep every version of the objects (opngw ADR-0107).
    versioning: bool = False
    #: Queue: delivers batches to the runtime's invocations target.
    consumer: Consumer | None = None
    #: Queue: seconds every message is delayed that names no delay of its own.
    delivery_delay: float = 0
    #: Workflow: the name in each call; default the binding's name.
    workflow: str | None = None
    #: Workflow: the component's ``workflow.retries``.
    retries: int = 3
    #: Service: the URL a service binding reaches.
    target: str | None = None
    #: PostgreSQL: what ``GET /v1/postgres/{name}`` answers (and ``owner`` for role=owner).
    connection_string: str | None = None
    owner_connection_string: str | None = None
    #: Email: the From addresses (or bare domains for any address there) the binding may send
    #: from; ``None`` allows any.
    allowed_sender_addresses: list[str] | None = None
    #: Email: the one recipient every message must have (excludes the next field).
    destination_address: str | None = None
    #: Email: the recipients a message may have; ``None`` allows any.
    allowed_destination_addresses: list[str] | None = None


# --- errors and helpers ------------------------------------------------------------------------


class _Fail(Exception):
    def __init__(
        self, status: int, code: str, message: str = "", headers: dict[str, str] | None = None
    ) -> None:
        super().__init__(message)
        self.status, self.code, self.message, self.headers = status, code, message, headers or {}


def _invalid(message: str) -> _Fail:
    return _Fail(400, "invalid", message)


def _finished(instance_id: str) -> InstanceFinishedError:
    return InstanceFinishedError(
        f"instance {instance_id} has ended", code="instance_finished", status=409
    )


def _random_id() -> str:
    return secrets.token_hex(16)


def _etag(body: bytes) -> str:
    return hashlib.sha256(body).digest()[:16].hex()


def _exact(value: int) -> int | str:
    return value if -_MAX_SAFE <= value <= _MAX_SAFE else str(value)


def _http_date(ms: int) -> str:
    return email.utils.formatdate(ms / 1000, usegmt=True)


def _iso(ms: int) -> str:
    t = dt.datetime.fromtimestamp(ms / 1000, _UTC)
    return t.strftime("%Y-%m-%dT%H:%M:%S.") + f"{t.microsecond // 1000:03d}Z"


def _open_db(file: str | None) -> sqlite3.Connection:
    path = ":memory:"
    if file and file != ":memory:":
        os.makedirs(os.path.dirname(os.path.abspath(file)), exist_ok=True)
        path = file
    db = sqlite3.connect(path, check_same_thread=False, isolation_level=None, timeout=5)
    db.execute("PRAGMA foreign_keys = ON")
    if path != ":memory:":
        db.execute("PRAGMA journal_mode = WAL")
    return db


_STATE_SCHEMA = """
CREATE TABLE IF NOT EXISTS objects (
  seq INTEGER PRIMARY KEY AUTOINCREMENT,
  bucket TEXT NOT NULL, key TEXT NOT NULL, version_id TEXT,
  latest INTEGER NOT NULL, delete_marker INTEGER NOT NULL,
  body BLOB, size INTEGER NOT NULL, etag TEXT NOT NULL, uploaded INTEGER NOT NULL,
  http_metadata TEXT NOT NULL, custom_metadata TEXT NOT NULL);
CREATE INDEX IF NOT EXISTS objects_key ON objects (bucket, key, seq);
CREATE TABLE IF NOT EXISTS kv (
  namespace TEXT NOT NULL, key TEXT NOT NULL, value BLOB NOT NULL, metadata TEXT,
  expiration INTEGER, PRIMARY KEY (namespace, key));
CREATE TABLE IF NOT EXISTS messages (
  seq INTEGER PRIMARY KEY AUTOINCREMENT, queue TEXT NOT NULL, id TEXT NOT NULL UNIQUE,
  body BLOB NOT NULL, content_type TEXT NOT NULL, attempts INTEGER NOT NULL,
  enqueued_at INTEGER NOT NULL, visible_at INTEGER NOT NULL, lease TEXT, lease_until INTEGER);
CREATE INDEX IF NOT EXISTS messages_queue ON messages (queue, visible_at, seq);
"""


# --- SQLite bindings ---------------------------------------------------------------------------


_SESSION = re.compile(r"first-primary|first-unconstrained|[0-9a-f]{16}-[0-9a-f]{16}")


class _SQLiteDB:
    """A SQLite binding's database with the query API's semantics (D1-like)."""

    def __init__(self, file: str | None) -> None:
        self.db = _open_db(file)
        self.lock = threading.Lock()
        # Committed batches: the bookmark is 0000000000000000-<commits> (always the primary,
        # opngw ADR-0125).
        self.commits = 0

    @staticmethod
    def _param(value: Any) -> Any:
        if isinstance(value, bool):
            return int(value)
        if value is None or isinstance(value, (int, float, str)):
            return value
        if isinstance(value, dict) and isinstance(value.get("blob"), str):
            return base64.b64decode(value["blob"])
        raise _Fail(400, "sql", "a parameter is null, a number, a string or {'blob': base64}")

    @staticmethod
    def _wire(value: Any) -> Any:
        if isinstance(value, int):
            return _exact(value)
        if isinstance(value, bytes):
            return {"blob": base64.b64encode(value).decode()}
        return value

    def query(self, statements: list[dict[str, Any]]) -> tuple[list[dict[str, Any]], str]:
        """Runs the statements in one transaction; the results and the bookmark after it."""
        with self.lock:
            db = self.db
            db.execute("BEGIN")
            try:
                results = []
                for s in statements:
                    started = time.perf_counter()
                    before = db.total_changes
                    params = [self._param(p) for p in s.get("params") or []]
                    try:
                        cursor = db.execute(s["sql"], params)
                        rows = [[self._wire(v) for v in row] for row in cursor.fetchall()]
                    except sqlite3.Error as error:
                        raise _Fail(400, "sql", str(error)) from None
                    columns = [d[0] for d in cursor.description or []]
                    last = db.execute("SELECT last_insert_rowid()").fetchone()[0]
                    results.append(
                        {
                            "columns": columns,
                            "rows": rows,
                            "meta": {
                                "changes": db.total_changes - before,
                                "last_row_id": _exact(int(last)),
                                "duration_ms": (time.perf_counter() - started) * 1000,
                                "served_by_primary": True,
                            },
                        }
                    )
                db.execute("COMMIT")
                self.commits += 1
                return results, f"{0:016x}-{self.commits:016x}"
            except BaseException:
                db.execute("ROLLBACK")
                raise


# --- buckets, KV and queues --------------------------------------------------------------------

_HTTP_METADATA = (
    "content-type",
    "content-language",
    "content-disposition",
    "content-encoding",
    "cache-control",
)
_COLUMNS = (
    "seq, key, version_id, latest, delete_marker, body, size, etag, uploaded, "
    "http_metadata, custom_metadata"
)


@dataclass
class _Object:
    seq: int
    key: str
    version: str | None
    latest: bool
    marker: bool
    body: bytes
    size: int
    etag: str
    uploaded: int
    http: dict[str, str]
    custom: dict[str, str]

    @classmethod
    def of(cls, row: tuple[Any, ...]) -> _Object:
        return cls(
            row[0],
            row[1],
            row[2],
            row[3] == 1,
            row[4] == 1,
            row[5] or b"",
            row[6],
            row[7],
            row[8],
            json.loads(row[9]),
            json.loads(row[10]),
        )

    @property
    def version_id(self) -> str:
        return self.version if self.version is not None else "null"


def _etag_listed(text: str, etag: str) -> bool:
    for item in text.split(","):
        tag = item.strip()
        if tag == "*" or tag.removeprefix("W/").strip('"') == etag:
            return True
    return False


def _seconds(value: str, name: str) -> int:
    parsed = None
    with contextlib.suppress(TypeError, ValueError):
        parsed = email.utils.parsedate_to_datetime(value)
    if parsed is None or not value.strip().endswith("GMT"):
        raise _invalid(f"{name} is an HTTP date (Sun, 06 Nov 1994 08:49:37 GMT)")
    return int(parsed.timestamp())


def _evaluate(headers: Mapping[str, str], current: _Object | None, write: bool) -> int:
    """Conditions like the bindings proxy: 0 when they hold, else 412, or 304 on a read."""
    if_match = headers.get("if-match", "")
    if_none = headers.get("if-none-match", "")
    unmodified = modified = None
    if headers.get("if-unmodified-since"):
        unmodified = _seconds(headers["if-unmodified-since"], "if-unmodified-since")
    if headers.get("if-modified-since"):
        modified = _seconds(headers["if-modified-since"], "if-modified-since")
    uploaded = current.uploaded // 1000 if current else 0
    if if_match:
        if current is None or not _etag_listed(if_match, current.etag):
            return 412
    elif unmodified is not None and (current is None or uploaded > unmodified):
        return 412
    not_modified = 412 if write else 304
    if if_none:
        if current is not None and _etag_listed(if_none, current.etag):
            return not_modified
    elif modified is not None and (current is None or uploaded <= modified):
        return not_modified
    return 0


_RANGE = re.compile(r"^bytes=(\d*)-(\d*)$")


def _parse_range(header: str, size: int) -> tuple[int, int] | None:
    m = _RANGE.match(header.strip())
    if not m or (not m.group(1) and not m.group(2)):
        return None
    if not m.group(1):
        start, end = max(0, size - int(m.group(2))), size - 1
    else:
        start = int(m.group(1))
        end = min(int(m.group(2)), size - 1) if m.group(2) else size - 1
    if start >= size or end < start:
        return None
    return start, end


@dataclass
class _QueueSettings:
    retries: int = 3
    retry_delay: float = 0
    dead_letter: str | None = None
    delivery_delay: float = 0


class _State:
    """Buckets, KV and queues in one SQLite database; calls are serialized."""

    def __init__(self, directory: str | None, clock: Clock) -> None:
        self.db = _open_db(os.path.join(directory, "state.sqlite") if directory else None)
        self.db.executescript(_STATE_SCHEMA)
        self.lock = threading.RLock()
        self.clock = clock

    @contextlib.contextmanager
    def tx(self) -> Any:
        with self.lock:
            self.db.execute("BEGIN")
            try:
                yield self.db
                self.db.execute("COMMIT")
            except BaseException:
                self.db.execute("ROLLBACK")
                raise

    def _current(self, bucket: str, key: str) -> _Object | None:
        row = self.db.execute(
            f"SELECT {_COLUMNS} FROM objects WHERE bucket = ? AND key = ? AND latest = 1",
            (bucket, key),
        ).fetchone()
        obj = _Object.of(row) if row else None
        return None if obj is None or obj.marker else obj

    def _version(self, bucket: str, key: str, version: str) -> _Object | None:
        if version == "null":
            row = self.db.execute(
                f"SELECT {_COLUMNS} FROM objects WHERE bucket = ? AND key = ? "
                "AND version_id IS NULL",
                (bucket, key),
            ).fetchone()
        else:
            row = self.db.execute(
                f"SELECT {_COLUMNS} FROM objects WHERE bucket = ? AND key = ? AND version_id = ?",
                (bucket, key, version),
            ).fetchone()
        return _Object.of(row) if row else None

    def bucket_get(
        self, bucket: str, key: str, version: str | None, headers: Mapping[str, str]
    ) -> tuple[_Object, bytes, tuple[int, int] | None]:
        with self.lock:
            if version is not None:
                obj = self._version(bucket, key, version)
                if obj is not None and obj.marker:
                    raise _Fail(
                        404,
                        "object_not_found",
                        f"version {version} of {key} is a delete marker",
                        {"x-opngw-delete-marker": "true", "x-opngw-version-id": version},
                    )
            else:
                obj = self._current(bucket, key)
        if obj is None:
            raise _Fail(404, "object_not_found", f"no object {key}")
        verdict = _evaluate(headers, obj, False)
        if verdict == 412:
            raise _Fail(412, "precondition_failed", f"{key}: a condition does not hold")
        if verdict == 304:
            raise _Fail(
                304,
                "not_modified",
                "",
                {"etag": f'"{obj.etag}"', "last-modified": _http_date(obj.uploaded)},
            )
        part = None
        body = obj.body
        if headers.get("range"):
            part = _parse_range(headers["range"], obj.size)
            if part is None:
                raise _Fail(
                    416,
                    "range_not_satisfiable",
                    f"{key}: range {headers['range']} is not satisfiable",
                    {"content-range": f"bytes */{obj.size}"},
                )
            body = obj.body[part[0] : part[1] + 1]
        return obj, body, part

    def bucket_put(
        self,
        bucket: str,
        key: str,
        body: bytes,
        meta: dict[str, str],
        custom: dict[str, str],
        headers: Mapping[str, str],
        versioned: bool,
    ) -> dict[str, Any]:
        with self.tx() as db:
            current = self._current(bucket, key)
            conditional = any(
                headers.get(h)
                for h in ("if-match", "if-none-match", "if-unmodified-since", "if-modified-since")
            )
            if conditional and _evaluate(headers, current, True) != 0:
                raise _Fail(
                    412, "precondition_failed", f"{key}: a condition of the upload does not hold"
                )
            version = _random_id() if versioned else None
            if not versioned:
                db.execute(
                    "DELETE FROM objects WHERE bucket = ? AND key = ? AND version_id IS NULL",
                    (bucket, key),
                )
            db.execute("UPDATE objects SET latest = 0 WHERE bucket = ? AND key = ?", (bucket, key))
            etag = _etag(body)
            db.execute(
                "INSERT INTO objects (bucket, key, version_id, latest, delete_marker, body, size, "
                "etag, uploaded, http_metadata, custom_metadata) "
                "VALUES (?, ?, ?, 1, 0, ?, ?, ?, ?, ?, ?)",
                (
                    bucket,
                    key,
                    version,
                    body,
                    len(body),
                    etag,
                    self.clock.ms(),
                    json.dumps(meta),
                    json.dumps(custom),
                ),
            )
        return {"key": key, "size": len(body), "etag": etag, "version_id": version}

    def bucket_delete(
        self, bucket: str, key: str, version: str | None, versioned: bool
    ) -> tuple[str | None, bool]:
        relink = (
            "UPDATE objects SET latest = (seq = (SELECT max(seq) FROM objects "
            "WHERE bucket = ?1 AND key = ?2)) WHERE bucket = ?1 AND key = ?2"
        )
        with self.tx() as db:
            if version is not None:
                marker = False
                if version == "null":
                    db.execute(
                        "DELETE FROM objects WHERE bucket = ? AND key = ? AND version_id IS NULL",
                        (bucket, key),
                    )
                else:
                    row = db.execute(
                        "SELECT delete_marker FROM objects WHERE bucket = ? AND key = ? "
                        "AND version_id = ?",
                        (bucket, key, version),
                    ).fetchone()
                    marker = bool(row and row[0] == 1)
                    db.execute(
                        "DELETE FROM objects WHERE bucket = ? AND key = ? AND version_id = ?",
                        (bucket, key, version),
                    )
                db.execute(relink, (bucket, key))
                return version, marker
            if versioned:
                marker_id = _random_id()
                db.execute(
                    "UPDATE objects SET latest = 0 WHERE bucket = ? AND key = ?", (bucket, key)
                )
                db.execute(
                    "INSERT INTO objects (bucket, key, version_id, latest, delete_marker, body, "
                    "size, etag, uploaded, http_metadata, custom_metadata) "
                    "VALUES (?, ?, ?, 1, 1, NULL, 0, '', ?, '{}', '{}')",
                    (bucket, key, marker_id, self.clock.ms()),
                )
                return marker_id, True
            db.execute(
                "DELETE FROM objects WHERE bucket = ? AND key = ? AND version_id IS NULL",
                (bucket, key),
            )
            db.execute(relink, (bucket, key))
            return None, False

    def bucket_list(
        self, bucket: str, prefix: str, delimiter: str, cursor: str, limit: int
    ) -> dict[str, Any]:
        with self.lock:
            rows = self.db.execute(
                f"SELECT {_COLUMNS} FROM objects WHERE bucket = ? AND latest = 1 "
                "AND delete_marker = 0 AND substr(key, 1, length(?)) = ? AND key > ? ORDER BY key",
                (bucket, prefix, prefix, cursor),
            ).fetchall()
        objects: list[dict[str, Any]] = []
        prefixes: list[str] = []
        last = ""
        truncated = False
        for row in rows:
            obj = _Object.of(row)
            entry, is_prefix = obj.key, False
            if delimiter:
                at = obj.key.find(delimiter, len(prefix))
                if at >= 0:
                    entry, is_prefix = obj.key[: at + len(delimiter)], True
            if is_prefix and entry in prefixes:
                last = obj.key
                continue
            if len(objects) + len(prefixes) >= limit:
                truncated = True
                break
            if is_prefix:
                prefixes.append(entry)
            else:
                objects.append(
                    {
                        "key": obj.key,
                        "size": obj.size,
                        "etag": obj.etag,
                        "uploaded": _iso(obj.uploaded),
                    }
                )
            last = obj.key
        return {
            "objects": objects,
            "prefixes": prefixes,
            "truncated": truncated,
            "cursor": last if truncated else None,
        }

    def bucket_versions(self, bucket: str, prefix: str, cursor: str, limit: int) -> dict[str, Any]:
        with self.lock:
            rows = self.db.execute(
                f"SELECT {_COLUMNS} FROM objects WHERE bucket = ? AND "
                "substr(key, 1, length(?)) = ? AND key > ? ORDER BY key, seq DESC",
                (bucket, prefix, prefix, cursor),
            ).fetchall()
        versions: list[dict[str, Any]] = []
        keys: set[str] = set()
        truncated, last = False, ""
        for row in rows:
            obj = _Object.of(row)
            if obj.key not in keys:
                if len(keys) >= limit:
                    truncated = True
                    break
                keys.add(obj.key)
            versions.append(
                {
                    "key": obj.key,
                    "version_id": obj.version_id,
                    "latest": obj.latest,
                    "delete_marker": obj.marker,
                    "size": obj.size,
                    "etag": None if obj.marker else obj.etag,
                    "uploaded": _iso(obj.uploaded),
                }
            )
            last = obj.key
        return {"versions": versions, "truncated": truncated, "cursor": last if truncated else None}

    # KV

    def _now_s(self) -> int:
        return int(self.clock.now().timestamp())

    def kv_get(self, ns: str, key: str) -> tuple[bytes, str | None, int | None]:
        with self.lock:
            row = self.db.execute(
                "SELECT value, metadata, expiration FROM kv WHERE namespace = ? AND key = ? "
                "AND (expiration IS NULL OR expiration > ?)",
                (ns, key, self._now_s()),
            ).fetchone()
        if row is None:
            raise _Fail(404, "key_not_found", f"no key {key}")
        return bytes(row[0]), row[1], row[2]

    def kv_put(
        self, ns: str, key: str, value: bytes, metadata: str | None, expiration: int, ttl: int
    ) -> None:
        if len(value) > 2 << 20:
            raise _Fail(413, "too_large", "a value has at most 2 MiB")
        if metadata is not None:
            if len(metadata.encode()) > 1024:
                raise _Fail(413, "too_large", "metadata has at most 1024 bytes")
            try:
                json.loads(metadata)
            except ValueError:
                raise _invalid("metadata is not JSON") from None
        now = self._now_s()
        if ttl:
            if ttl < 60:
                raise _invalid("expiration_ttl is at least 60 seconds")
            expiration = now + ttl
        elif expiration and expiration < now + 60:
            raise _invalid("expiration is at least 60 seconds ahead")
        with self.lock:
            self.db.execute(
                "INSERT OR REPLACE INTO kv (namespace, key, value, metadata, expiration) "
                "VALUES (?, ?, ?, ?, ?)",
                (ns, key, value, metadata, expiration or None),
            )

    def kv_delete(self, ns: str, key: str) -> None:
        with self.lock:
            self.db.execute("DELETE FROM kv WHERE namespace = ? AND key = ?", (ns, key))

    def kv_list(self, ns: str, prefix: str, cursor: str, limit: int) -> dict[str, Any]:
        with self.lock:
            rows = self.db.execute(
                "SELECT key, metadata, expiration FROM kv WHERE namespace = ? AND "
                "substr(key, 1, length(?)) = ? AND key > ? AND "
                "(expiration IS NULL OR expiration > ?) ORDER BY key LIMIT ?",
                (ns, prefix, prefix, cursor, self._now_s(), limit + 1),
            ).fetchall()
        keys: list[dict[str, Any]] = []
        for name, metadata, expiration in rows[:limit]:
            k: dict[str, Any] = {"name": name}
            if expiration is not None:
                k["expiration"] = expiration
            if metadata is not None:
                k["metadata"] = json.loads(metadata)
            keys.append(k)
        complete = len(rows) <= limit
        return {
            "keys": keys,
            "list_complete": complete,
            "cursor": None if complete else keys[-1]["name"],
        }

    # queues

    def queue_send(
        self, queue: str, messages: list[dict[str, Any]], settings: _QueueSettings
    ) -> list[str]:
        if not 1 <= len(messages) <= 100:
            raise _invalid("1 to 100 messages")
        bodies = []
        for m in messages:
            kind = m.get("content_type") or "json"
            raw = m.get("body")
            if kind == "json":
                data = json.dumps(raw, separators=(",", ":")).encode()
            elif kind == "text" and isinstance(raw, str):
                data = raw.encode()
            elif kind == "bytes" and isinstance(raw, str):
                data = base64.b64decode(raw)
            else:
                raise _invalid("content_type is json, text or bytes with a matching body")
            if len(data) > 128 << 10:
                raise _Fail(413, "too_large", "a message has at most 128 KiB")
            delay = m.get("delay_seconds")
            if delay is not None and not 0 <= delay <= 43200:
                raise _invalid("delay_seconds is 0 to 43200")
            bodies.append((data, kind, delay))
        if sum(len(b[0]) for b in bodies) > 256 << 10:
            raise _Fail(413, "too_large", "a batch has at most 256 KiB")
        ids = []
        now = self.clock.ms()
        with self.tx() as db:
            for data, kind, delay in bodies:
                wait = delay * 1000 if delay is not None else settings.delivery_delay * 1000
                message_id = str(uuid.uuid4())
                ids.append(message_id)
                db.execute(
                    "INSERT INTO messages (queue, id, body, content_type, attempts, enqueued_at, "
                    "visible_at) VALUES (?, ?, ?, ?, 0, ?, ?)",
                    (queue, message_id, data, kind, now, now + int(wait)),
                )
        return ids

    def _bury(self, db: sqlite3.Connection, message_id: str, s: _QueueSettings, now: int) -> None:
        if s.dead_letter:
            db.execute(
                "UPDATE messages SET queue = ?, attempts = 0, visible_at = ?, lease = NULL, "
                "lease_until = NULL WHERE id = ?",
                (s.dead_letter, now, message_id),
            )
        else:
            db.execute("DELETE FROM messages WHERE id = ?", (message_id,))

    def queue_pull(
        self, queue: str, size: int, visibility_ms: int, s: _QueueSettings
    ) -> list[dict[str, Any]]:
        now = self.clock.ms()
        with self.tx() as db:
            for message_id, attempts in db.execute(
                "SELECT id, attempts FROM messages WHERE queue = ? AND lease IS NOT NULL "
                "AND lease_until <= ?",
                (queue, now),
            ).fetchall():
                if attempts >= s.retries + 1:
                    self._bury(db, message_id, s, now)
                else:
                    db.execute(
                        "UPDATE messages SET lease = NULL, lease_until = NULL WHERE id = ?",
                        (message_id,),
                    )
            rows = db.execute(
                "SELECT id, body, content_type, attempts, enqueued_at FROM messages "
                "WHERE queue = ? AND lease IS NULL AND visible_at <= ? ORDER BY seq LIMIT ?",
                (queue, now, size),
            ).fetchall()
            out: list[dict[str, Any]] = []
            total = 0
            for message_id, data, kind, attempts, enqueued in rows:
                if out and total + len(data) > 640 << 10:
                    break
                total += len(data)
                if kind == "text":
                    body: Any = bytes(data).decode()
                elif kind == "bytes":
                    body = base64.b64encode(bytes(data)).decode()
                else:
                    body = json.loads(bytes(data))
                lease = _random_id()
                db.execute(
                    "UPDATE messages SET attempts = ?, lease = ?, lease_until = ? WHERE id = ?",
                    (attempts + 1, lease, now + visibility_ms, message_id),
                )
                out.append(
                    {
                        "id": message_id,
                        "lease_id": lease,
                        "timestamp": enqueued,
                        "attempts": attempts + 1,
                        "content_type": kind,
                        "body": body,
                    }
                )
        return out

    def queue_ack(
        self,
        queue: str,
        acks: list[str],
        retries: list[dict[str, Any]],
        s: _QueueSettings,
    ) -> tuple[int, int]:
        now = self.clock.ms()
        acked = retried = 0
        with self.tx() as db:
            for lease in acks:
                acked += db.execute(
                    "DELETE FROM messages WHERE queue = ? AND lease = ? AND lease_until > ?",
                    (queue, lease, now),
                ).rowcount
            for r in retries:
                row = db.execute(
                    "SELECT id, attempts FROM messages WHERE queue = ? AND lease = ? "
                    "AND lease_until > ?",
                    (queue, r.get("lease_id"), now),
                ).fetchone()
                if row is None:
                    continue
                retried += 1
                if row[1] >= s.retries + 1:
                    self._bury(db, row[0], s, now)
                    continue
                delay = r.get("delay_seconds")
                wait = delay * 1000 if delay is not None else s.retry_delay * 1000
                db.execute(
                    "UPDATE messages SET lease = NULL, lease_until = NULL, visible_at = ? "
                    "WHERE id = ?",
                    (now + int(wait), row[0]),
                )
        return acked, retried

    def queue_next(self, queue: str) -> int | None:
        with self.lock:
            row = self.db.execute(
                "SELECT min(CASE WHEN lease IS NULL THEN visible_at ELSE lease_until END) "
                "FROM messages WHERE queue = ?",
                (queue,),
            ).fetchone()
        return row[0] if row else None


# --- cron --------------------------------------------------------------------------------------


class Cron:
    """A cron expression as opngw evaluates it (opngw ADR-0087): five fields with ``*``, numbers,
    lists, ranges and steps; day of week 0 and 7 are Sunday; when both day fields are
    restricted, either matches; in UTC."""

    _BOUNDS = ((0, 59), (0, 23), (1, 31), (1, 12), (0, 7))

    def __init__(self, expression: str) -> None:
        fields = expression.split()
        if len(fields) != 5:
            raise ValueError(f"cron {expression!r}: five fields")
        self.expression = expression
        sets = [
            self._field(f, lo, hi, expression)
            for f, (lo, hi) in zip(fields, self._BOUNDS, strict=False)
        ]
        self.minute, self.hour, self.dom, self.month, self.dow = sets
        if 7 in self.dow:
            self.dow.add(0)
        self.dom_restricted = fields[2] != "*"
        self.dow_restricted = fields[4] != "*"

    @staticmethod
    def _field(text: str, lo: int, hi: int, expression: str) -> set[int]:
        out: set[int] = set()
        for part in text.split(","):
            rng, _, step_text = part.partition("/")
            try:
                step = int(step_text) if step_text else 1
                if rng == "*":
                    start, end = lo, hi
                elif "-" in rng:
                    a, b = rng.split("-", 1)
                    start, end = int(a), int(b)
                else:
                    start = int(rng)
                    end = hi if step_text else start
            except ValueError:
                raise ValueError(f"cron {expression!r}: bad field {part!r}") from None
            if step < 1 or start > end or start < lo or end > hi:
                raise ValueError(f"cron {expression!r}: {part!r} is outside {lo}-{hi}")
            out.update(range(start, end + 1, step))
        return out

    def _day(self, t: dt.datetime) -> bool:
        dom = t.day in self.dom
        dow = (t.isoweekday() % 7) in self.dow
        if self.dom_restricted and self.dow_restricted:
            return dom or dow
        return dom and dow

    def matches(self, t: dt.datetime) -> bool:
        """Whether the minute of ``t`` (UTC) is a fire."""
        t = t.astimezone(_UTC)
        return (
            t.minute in self.minute
            and t.hour in self.hour
            and t.month in self.month
            and self._day(t)
        )

    def next(self, after: dt.datetime) -> dt.datetime | None:
        """The first fire after ``after``, within five years."""
        m = after.astimezone(_UTC).replace(second=0, microsecond=0) + dt.timedelta(minutes=1)
        end = m + dt.timedelta(days=5 * 366)
        while m < end:
            if m.month not in self.month:
                m = (m.replace(day=1, hour=0, minute=0) + dt.timedelta(days=32)).replace(day=1)
                continue
            if not self._day(m):
                m = m.replace(hour=0, minute=0) + dt.timedelta(days=1)
                continue
            if m.hour not in self.hour:
                m = m.replace(minute=0) + dt.timedelta(hours=1)
                continue
            if m.minute in self.minute:
                return m
            m += dt.timedelta(minutes=1)
        return None


# --- workflows ---------------------------------------------------------------------------------

_RETRY_DELAY = 10.0
_MIN_RETRY = 1.0
_MAX_RETRY = 3600.0
_MAX_STEP_RETRIES = 100
_MAX_CALLS = 10_000
_WAIT_TIMEOUT = 86400.0
_MAX_SLEEP = 365 * 86400.0
_ENDED = ("complete", "errored", "terminated")


def _clamp(seconds: float) -> float:
    return min(max(seconds, _MIN_RETRY), _MAX_RETRY)


def _backoff(base: float, backoff: str, attempt: int) -> float:
    n = max(attempt, 1)
    start = _clamp(base)
    if backoff == "constant":
        return start
    if backoff == "linear":
        return _clamp(start * n)
    return _clamp(start * 2 ** min(n - 1, 30))


@dataclass
class WorkflowStep:
    """A step as the engine recorded it."""

    name: str
    #: ``complete``, ``failed``, ``sleeping`` or ``waiting``.
    status: str
    output: Any = None
    error: str | None = None
    attempts: int = 1


#: One engine call: the body of ``POST /.opngw/v1/workflow`` → (status, answer).
WorkflowCaller = Callable[[dict[str, Any]], "tuple[int, Any]"]


class WorkflowInstance:
    """One instance of a workflow in a :class:`WorkflowEngine`."""

    def __init__(self, engine: WorkflowEngine, instance_id: str, params: Any) -> None:
        self.engine = engine
        self.id = instance_id
        self.params = params
        self.created_at = engine.clock.now()
        #: ``queued``, ``running``, ``sleeping``, ``waiting``, ``retrying``, ``paused``,
        #: ``complete``, ``errored`` or ``terminated``.
        self.status = "queued"
        self.output: Any = None
        self.error: str | None = None
        self.attempt = 0
        self.calls = 0
        self.next_at: dt.datetime | None = self.created_at
        self.wait_step: str | None = None
        self.wait_event: str | None = None
        self.steps: dict[str, WorkflowStep] = {}
        self.events: list[tuple[str, Any]] = []
        self.answers: list[dict[str, Any]] = []
        self._paused_from = "queued"
        self._busy = False
        self._lock = threading.RLock()

    @property
    def ended(self) -> bool:
        return self.status in _ENDED

    def due(self) -> bool:
        with self._lock:
            if self._busy or self.ended or self.status == "paused" or self.next_at is None:
                return False
            return self.next_at <= self.engine.clock.now()

    def send_event(self, event_type: str, payload: Any = None) -> None:
        """Delivers an event, as ``POST …/instances/{id}/events`` does."""
        with self._lock:
            if self.ended:
                raise _finished(self.id)
            self.events.append((event_type, json.loads(json.dumps(payload))))
            if self.status == "waiting" and self.wait_event == event_type:
                self.next_at = self.engine.clock.now()

    def pause(self) -> None:
        with self._lock:
            if self.ended:
                raise _finished(self.id)
            if self.status != "paused":
                self._paused_from, self.status = self.status, "paused"

    def resume(self) -> None:
        with self._lock:
            if self.ended:
                raise _finished(self.id)
            if self.status == "paused":
                self.status = self._paused_from

    def terminate(self) -> None:
        with self._lock:
            if self.ended:
                raise _finished(self.id)
            self.status, self.next_at = "terminated", None

    def restart(self) -> None:
        with self._lock:
            if self._busy:
                raise BusyError(f"instance {self.id} is busy", code="busy", status=409)
            self.status, self.output, self.error, self.attempt, self.calls = (
                "queued",
                None,
                None,
                0,
                0,
            )
            self.next_at, self.wait_step, self.wait_event = self.engine.clock.now(), None, None
            self.steps, self.events, self.answers = {}, [], []

    def _record(self, step: WorkflowStep) -> None:
        self.steps[step.name] = step
        if len(self.steps) > 1024:
            raise RuntimeError("more than 1024 steps")

    def _take(self, event_type: str | None) -> tuple[bool, Any]:
        for i, (kind, payload) in enumerate(self.events):
            if kind == event_type:
                del self.events[i]
                return True, payload
        return False, None

    def _finish(self, status: str) -> None:
        self.status, self.next_at = status, None

    def call(self) -> None:
        """One call of the engine, and what follows from its answer."""
        with self._lock:
            if self._busy or self.ended or self.status == "paused":
                return
            now = self.engine.clock.now()
            if self.calls >= _MAX_CALLS:
                self.error = (
                    f"invocation_limit: the instance was called {self.calls} times, the most "
                    "one instance may be called; retry or restart it to go on"
                )
                self._finish("errored")
                return
            if self.wait_step is not None:
                name = self.wait_step
                if self.status == "sleeping":
                    self._record(WorkflowStep(name, "complete", None))
                elif self.status == "waiting":
                    found, payload = self._take(self.wait_event)
                    if found:
                        self._record(WorkflowStep(name, "complete", payload))
                    elif self.next_at is not None and self.next_at <= now:
                        self._record(WorkflowStep(name, "failed", error="timeout"))
                    else:
                        return
                self.wait_step = self.wait_event = None
            self.calls += 1
            self._busy = True
            self.status = "running"
            steps: dict[str, Any] = {}
            for s in self.steps.values():
                if s.status == "complete":
                    steps[s.name] = {"output": s.output}
                elif s.status == "failed":
                    steps[s.name] = (
                        {"attempts": s.attempts}
                        if s.error is None
                        else {"error": s.error, "attempts": s.attempts}
                    )
            created = self.created_at.astimezone(_UTC)
            body = {
                "version": 1,
                "workflow": self.engine.name,
                "instance": {
                    "id": self.id,
                    "params": self.params,
                    "created_at": _iso(int(created.timestamp() * 1000)),
                },
                "steps": steps,
            }
        answer: Any = None
        problem = ""
        try:
            status, answer = self.engine.caller(json.loads(json.dumps(body)))
            if status != 200:
                problem, answer = f"status {status}: {json.dumps(answer)}", None
        except Exception as error:  # the engine retries whatever went wrong
            problem = str(error) or type(error).__name__
        with self._lock:
            self._busy = False
            if self.status == "terminated":
                return
            paused = self.status == "paused"
            if not isinstance(answer, dict) or not isinstance(answer.get("next"), dict):
                self.attempt += 1
                self.error = problem or "invalid answer"
                if self.attempt > self.engine.retries:
                    self._finish("errored")
                else:
                    self.status = "retrying"
                    self.next_at = now + dt.timedelta(
                        seconds=_backoff(_RETRY_DELAY, "exponential", self.attempt)
                    )
            else:
                self.answers.append(answer)
                self.attempt, self.error = 0, None
                try:
                    self._apply(answer, now)
                except Exception as error:
                    self.error = str(error)
                    self._finish("errored")
            if paused and not self.ended:
                self._paused_from, self.status = self.status, "paused"

    def _apply(self, answer: dict[str, Any], now: dt.datetime) -> None:
        def attempts(name: str) -> int:
            return self.steps[name].attempts + 1 if name in self.steps else 1

        finished = 0
        for done in answer.get("steps") or []:
            name = done["name"]
            if name in self.steps and self.steps[name].status == "complete":
                continue
            self._record(WorkflowStep(name, "complete", done.get("output"), None, attempts(name)))
            finished += 1
        n = answer["next"]
        kind = n.get("kind")
        if kind == "continue":
            self.status = "queued"
            self.next_at = now if finished else now + dt.timedelta(seconds=_MIN_RETRY)
        elif kind == "sleep":
            until = dt.datetime.fromisoformat(str(n["until"]).replace("Z", "+00:00"))
            until = min(max(until, now), now + dt.timedelta(seconds=_MAX_SLEEP))
            self._record(WorkflowStep(n["name"], "sleeping", attempts=attempts(n["name"])))
            self.status, self.next_at, self.wait_step = "sleeping", until, n["name"]
        elif kind == "wait":
            found, payload = self._take(n["event"])
            if found:
                self._record(
                    WorkflowStep(n["name"], "complete", payload, None, attempts(n["name"]))
                )
                self.status, self.next_at = "queued", now
                return
            self._record(WorkflowStep(n["name"], "waiting", attempts=attempts(n["name"])))
            timeout = n["timeout_ms"] / 1000 if n.get("timeout_ms") is not None else _WAIT_TIMEOUT
            self.status = "waiting"
            self.next_at = now + dt.timedelta(seconds=min(timeout, _MAX_SLEEP))
            self.wait_step, self.wait_event = n["name"], n["event"]
        elif kind == "retry":
            name = n["name"]
            previous = self.steps.get(name)
            if previous and previous.status == "failed" and previous.error is not None:
                raise RuntimeError(
                    f"retries_exhausted: step {name!r} failed for good after {previous.attempts} "
                    f"attempts and was answered with retry again: {n.get('error')}"
                )
            if previous and previous.status == "complete":
                raise RuntimeError(f"step {name!r} finished already and cannot be retried")
            failed = attempts(name)
            retries = n.get("retries") or {}
            limit = min(retries.get("limit", self.engine.retries), _MAX_STEP_RETRIES)
            exhausted = failed > limit
            self._record(
                WorkflowStep(name, "failed", None, n.get("error") if exhausted else None, failed)
            )
            if exhausted:
                self.status, self.next_at = "queued", now
            else:
                self.status, self.error = "retrying", n.get("error")
                delay = retries.get("delay_ms", _RETRY_DELAY * 1000) / 1000
                self.next_at = now + dt.timedelta(
                    seconds=_backoff(delay, retries.get("backoff", "exponential"), failed)
                )
        elif kind == "complete":
            self.output = n.get("output")
            self._finish("complete")
        elif kind == "fail":
            self.error = n.get("error")
            self._finish("errored")
        else:
            raise RuntimeError(f"unknown next kind {kind!r}")

    def run(self, *, timeouts: bool = False, max_calls: int = _MAX_CALLS + 1) -> WorkflowInstance:
        """Calls the instance until it ends or waits for an event that has not come. On a virtual
        clock it moves the clock to each sleep's or retry's end; on the real clock it waits.
        ``timeouts`` lets a wait run into its timeout as well."""
        clock = self.engine.clock
        for _ in range(max_calls):
            if self.ended or self.status == "paused":
                return self
            pending = any(kind == self.wait_event for kind, _ in self.events)
            later = self.next_at is not None and self.next_at > clock.now()
            if self.status == "waiting" and not pending and not timeouts and later:
                return self
            if later and not (self.status == "waiting" and pending) and self.next_at:
                if clock.virtual:
                    clock.set(self.next_at)
                else:
                    time.sleep((self.next_at - clock.now()).total_seconds())
            self.call()
        if self.ended:
            return self
        raise RuntimeError(f"the workflow made more than {max_calls} calls")


class WorkflowEngine:
    """A local stand-in for opngw's workflow engine: it keeps each instance's steps, calls the
    workflow the way the engine does (replay plus new work) and applies the answer's ``next``
    (sleeps, waits, retries with backoff), on a :class:`Clock` (virtual by default).

    ``workflow`` is a workflow (a function ``run(event, step)`` or an object with ``run``), run in
    this process on the engine's clock, or a caller that sends each call itself.
    """

    def __init__(
        self,
        workflow: Any = None,
        *,
        caller: WorkflowCaller | None = None,
        name: str = "workflow",
        retries: int = 3,
        clock: Clock | None = None,
    ) -> None:
        self.name = name
        self.retries = retries
        self.clock = clock or Clock(dt.datetime.now(_UTC))
        self.instances: dict[str, WorkflowInstance] = {}
        self._lock = threading.Lock()
        if caller is not None:
            self.caller = caller
        elif workflow is not None:

            def call(body: dict[str, Any]) -> tuple[int, Any]:
                return 200, run_workflow(workflow, body, now=self.clock.now)

            self.caller = call
        else:
            raise ValueError("a workflow or a caller")

    def create(self, params: Any = None, *, id: str | None = None) -> WorkflowInstance:  # noqa: A002
        """Starts an instance with ``params``; ``id`` defaults to a random UUID."""
        instance_id = id or str(uuid.uuid4())
        if not re.fullmatch(r"[A-Za-z0-9_][A-Za-z0-9_-]{0,99}", instance_id):
            raise InvalidRequestError(
                f"{instance_id!r} is not an instance id", code="invalid", status=400
            )
        with self._lock:
            if instance_id in self.instances:
                raise InstanceExistsError(
                    f"instance {instance_id} exists", code="instance_exists", status=409
                )
            instance = WorkflowInstance(self, instance_id, json.loads(json.dumps(params)))
            self.instances[instance_id] = instance
        return instance

    def run_due(self) -> int:
        """Calls every instance due at the engine's time once; returns how many."""
        with self._lock:
            due = [i for i in self.instances.values() if i.due()]
        for instance in due:
            instance.call()
        return len(due)


_WIRE_STATUS = {"retrying": "running", "sleeping": "waiting"}


# --- the runtime -------------------------------------------------------------------------------


@dataclass
class Delivery:
    """What one queue batch came to."""

    messages: int = 0
    acked: int = 0
    retried: int = 0
    error: str | None = None


@dataclass
class _Bound:
    name: str
    config: Binding
    sqlite: _SQLiteDB | None = None
    engine: WorkflowEngine | None = None
    settings: _QueueSettings = field(default_factory=_QueueSettings)
    #: Email: the messages' views (with their MIME bytes under ``_raw``) by id.
    emails: dict[str, dict[str, Any]] = field(default_factory=dict)
    #: Email: idempotency key -> (request body, message id).
    idempotency: dict[str, tuple[bytes, str]] = field(default_factory=dict)
    #: Email: idempotency key -> (request body, answer) of send and send_raw.
    sent: dict[str, tuple[bytes, dict[str, Any]]] = field(default_factory=dict)
    #: Email: other names of a message (its id without dashes, its Message-ID) -> its id.
    aliases: dict[str, str] = field(default_factory=dict)


class _Handler(http.server.BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    runtime: Runtime

    def log_message(self, format: str, *args: Any) -> None:  # noqa: A002
        pass

    def _serve(self) -> None:
        length = int(self.headers.get("content-length") or 0)
        if self.headers.get("transfer-encoding", "").lower() == "chunked":
            chunks = []
            while True:
                size = int(self.rfile.readline().strip() or b"0", 16)
                if size == 0:
                    self.rfile.readline()
                    break
                chunks.append(self.rfile.read(size))
                self.rfile.readline()
            body = b"".join(chunks)
        else:
            if self.headers.get("expect", "").lower() == "100-continue":
                self.send_response_only(100)
                self.end_headers()
            body = self.rfile.read(length) if length else b""
        headers = {k.lower(): v for k, v in self.headers.items()}
        status, out_headers, out = self.runtime._answer(self.command, self.path, headers, body)
        self.send_response(status)
        for k, v in out_headers.items():
            self.send_header(k, v)
        if "content-length" not in {k.lower() for k in out_headers}:
            self.send_header("content-length", str(len(out)))
        self.end_headers()
        if self.command != "HEAD" and status not in (204, 304):
            self.wfile.write(out)

    do_GET = do_HEAD = do_PUT = do_POST = do_DELETE = do_PATCH = _serve


class Runtime:
    """A local opngw: bindings, queues, workflows and cron, behind a bindings RPC server.

    ``invocations`` is the component in this process that cron fires, queue batches and workflow
    calls reach; ``target`` a component's URL (a container) that answers
    ``POST /.opngw/v1/{scheduled,queue,workflow}`` instead. ``token`` is the invocation token
    (default ``OPNGW_INVOCATION_TOKEN``, else ``invocations.token``, else a random one, which
    is also set as ``invocations.token`` when that is empty). ``host`` and ``port`` are where the
    RPC listens (default a free loopback port; ``0.0.0.0`` serves containers).
    """

    def __init__(
        self,
        *,
        bindings: Mapping[str, Binding] | None = None,
        dir: str | None = None,  # noqa: A002
        crons: list[str] | None = None,
        invocations: Invocations | None = None,
        target: str | None = None,
        token: str | None = None,
        clock: Clock | None = None,
        host: str = "127.0.0.1",
        port: int = 0,
    ) -> None:
        self.dir = dir
        self.clock = clock or Clock()
        self.invocations = invocations
        self.target = target
        self.crons = [Cron(c) for c in crons or []]
        self.token = (
            token
            or os.environ.get(TOKEN_VARIABLE)
            or (invocations.token if invocations else None)
            or secrets.token_hex(24)
        )
        if (
            invocations is not None
            and not invocations.token
            and os.environ.get(TOKEN_VARIABLE) != self.token
        ):
            invocations.token = self.token
        self._state = _State(dir, self.clock)
        self._bindings: dict[str, _Bound] = {}
        self._fired: dict[str, dt.datetime] = {}
        self._lock = threading.Lock()
        self._wake = threading.Event()
        for name in sorted(bindings or {}):
            self._add(name, (bindings or {})[name])
        handler = type("Handler", (_Handler,), {"runtime": self})
        self._server = http.server.ThreadingHTTPServer((host, port), handler)
        self._server.daemon_threads = True
        bound = self._server.server_address
        shown = "127.0.0.1" if host in ("0.0.0.0", "") else host  # noqa: S104
        self.url = f"http://{shown}:{bound[1]}"
        self._thread = threading.Thread(target=self._server.serve_forever, daemon=True)
        self._thread.start()
        self._closed = False

    def _add(self, name: str, b: Binding) -> None:
        bound = _Bound(name, b)
        if b.kind == "sqlite":
            file = b.file or (os.path.join(self.dir, f"{name}.sqlite") if self.dir else None)
            bound.sqlite = _SQLiteDB(file)
        elif b.kind == "workflow":
            bound.engine = self._engine(name, b)
        elif b.kind == "email":
            if b.destination_address and b.allowed_destination_addresses:
                raise ValueError(
                    f"binding {name}: destination_address and allowed_destination_addresses "
                    "exclude each other"
                )
        elif b.kind not in ("bucket", "kv", "queue", "service", "postgres"):
            raise ValueError(f"binding {name}: kind {b.kind!r} is not served by the dev runtime")
        if b.consumer is not None and b.kind != "queue":
            raise ValueError(f"binding {name}: only a queue has a consumer")
        c = b.consumer
        bound.settings = _QueueSettings(
            retries=c.retries if c else 3,
            retry_delay=c.retry_delay if c else 0,
            dead_letter=c.dead_letter if c else None,
            delivery_delay=b.delivery_delay,
        )
        self._bindings[name] = bound

    def _engine(self, name: str, b: Binding) -> WorkflowEngine:
        workflow = b.workflow or name
        inv = self.invocations
        if inv is not None:
            found = inv.workflow or inv.workflows.get(workflow)
            if found is not None:
                return WorkflowEngine(found, name=workflow, retries=b.retries, clock=self.clock)

        def caller(body: dict[str, Any]) -> tuple[int, Any]:
            status, data = self._invoke(WORKFLOW_PATH, json.dumps(body).encode())
            return status, json.loads(data) if data else None

        return WorkflowEngine(caller=caller, name=workflow, retries=b.retries, clock=self.clock)

    # --- what other processes need ---------------------------------------------------------

    def bindings_json(self) -> str:
        """The value for ``OPNGW_BINDINGS``."""
        return json.dumps(self._discovery(), separators=(",", ":"), sort_keys=True)

    def _discovery(self) -> dict[str, Any]:
        out: dict[str, Any] = {}
        for name, b in self._bindings.items():
            entry: dict[str, Any] = {"kind": b.config.kind}
            if b.engine is not None:
                entry["workflow"] = b.engine.name
            out[name] = entry
        return out

    def environ(self) -> dict[str, str]:
        """``OPNGW_BINDINGS_URL``, ``OPNGW_BINDINGS`` and ``OPNGW_INVOCATION_TOKEN`` for a
        component in another process or a container (on another network, start the runtime
        with ``host="0.0.0.0"`` and use host.docker.internal as the URL's host)."""
        return {
            "OPNGW_BINDINGS_URL": self.url,
            "OPNGW_BINDINGS": self.bindings_json(),
            TOKEN_VARIABLE: self.token,
        }

    def env(self) -> Env:
        """An SDK environment whose bindings are the runtime's."""
        configs: dict[str, BindingConfig] = {}
        for name, b in self._bindings.items():
            configs[name] = BindingConfig(
                kind=b.config.kind,
                connection_string=b.config.connection_string
                if b.config.kind == "postgres"
                else None,
            )
        return Env(url=self.url, bindings=configs, environ={})

    def workflow(self, name: str) -> WorkflowEngine:
        """The engine of a workflow binding."""
        engine = self._bindings[name].engine
        if engine is None:
            raise KeyError(f"{name} is not a workflow binding")
        return engine

    # --- invocations -----------------------------------------------------------------------

    def _invoke(self, path: str, body: bytes) -> tuple[int, bytes]:
        headers = {"content-type": "application/json", "authorization": f"Bearer {self.token}"}
        if self.invocations is not None:
            answer = self.invocations.handle("POST", path, headers, body)
            if answer is None:
                return 404, b""
            return answer.status, answer.body
        if not self.target:
            raise RuntimeError("no invocations target (invocations= or target=)")
        parts = urllib.parse.urlsplit(self.target)
        connection = http.client.HTTPConnection(parts.hostname or "", parts.port or 80, timeout=900)
        try:
            connection.request("POST", parts.path.rstrip("/") + path, body, headers)
            response = connection.getresponse()
            return response.status, response.read()
        finally:
            connection.close()

    def scheduled(self, cron: str) -> None:
        """Fires a cron trigger now (``POST /.opngw/v1/scheduled``)."""
        self._fire(cron, self.clock.now().replace(second=0, microsecond=0))

    def _fire(self, cron: str, at: dt.datetime) -> None:
        body = {"cron": cron, "scheduled_time": int(at.timestamp() * 1000)}
        status, data = self._invoke(SCHEDULED_PATH, json.dumps(body).encode())
        if status != 200:
            raise RuntimeError(f"cron {cron!r}: status {status}: {data.decode(errors='replace')}")

    def deliver_queue(self, name: str) -> Delivery:
        """Hands one batch of a queue with a consumer to the invocations target, with opngw's
        semantics: ids neither acknowledged nor retried are acknowledged, any answer but 200
        retries the whole batch, a message retried after its last attempt is dead."""
        b = self._bindings[name]
        consumer = b.config.consumer
        if consumer is None:
            raise ValueError(f"queue {name} has no consumer")
        messages = self._state.queue_pull(
            name, min(max(consumer.batch_size, 1), 100), 15 * 60_000, b.settings
        )
        if not messages:
            return Delivery()
        leases = {m["id"]: m["lease_id"] for m in messages}
        wire = [{k: v for k, v in m.items() if k != "lease_id"} for m in messages]
        body = json.dumps({"version": 1, "queue": name, "messages": wire}).encode()
        delivery = Delivery(messages=len(messages))
        answer: Any = None
        try:
            status, data = self._invoke(QUEUE_PATH, body)
            if status == 200:
                answer = json.loads(data)
            else:
                delivery.error = f"status {status}: {data.decode(errors='replace')}"
        except Exception as error:
            delivery.error = str(error)
        acks: list[str] = []
        retries: list[dict[str, Any]] = []
        if not isinstance(answer, dict):
            retries = [{"lease_id": lease} for lease in leases.values()]
        else:
            delivery.error = answer.get("error")
            retried = set()
            for r in answer.get("retry") or []:
                if r.get("id") in leases and r["id"] not in retried:
                    retried.add(r["id"])
                    retries.append(
                        {"lease_id": leases[r["id"]], "delay_seconds": r.get("delay_seconds")}
                    )
            acks = [lease for i, lease in leases.items() if i not in retried]
        delivery.acked, delivery.retried = self._state.queue_ack(name, acks, retries, b.settings)
        return delivery

    def tick(self) -> bool:
        """Does what is due at the runtime's time once: cron fires of the current minute, one
        batch per queue with a consumer, a call of every due workflow instance. Returns whether
        it did anything; errors of fires and batches are printed, not raised."""
        did = False
        minute = self.clock.now().replace(second=0, microsecond=0)
        for c in self.crons:
            last = self._fired.get(c.expression)
            self._fired[c.expression] = minute
            if last is None:
                continue
            t = last + dt.timedelta(minutes=1)
            while t <= minute:
                if minute - t <= dt.timedelta(minutes=5) and c.matches(t):
                    did = True
                    try:
                        self._fire(c.expression, t)
                    except Exception as error:
                        print(f"opngw dev: {error}", file=sys.stderr)
                t += dt.timedelta(minutes=1)
        for name in sorted(self._bindings):
            b = self._bindings[name]
            if b.config.consumer is not None:
                did = self.deliver_queue(name).messages > 0 or did
            if b.engine is not None:
                did = b.engine.run_due() > 0 or did
        return did

    def _next_due(self) -> dt.datetime | None:
        found: list[dt.datetime] = []
        for name, b in self._bindings.items():
            if b.config.consumer is not None:
                at = self._state.queue_next(name)
                if at is not None:
                    found.append(dt.datetime.fromtimestamp(at / 1000, _UTC))
            if b.engine is not None:
                for i in list(b.engine.instances.values()):
                    if i.ended or i.status in ("paused", "waiting") or i.next_at is None:
                        continue
                    found.append(i.next_at)
        return min(found) if found else None

    def drain(self, max_ticks: int = 10_000) -> None:
        """Does all work until nothing is left but waits for events and future cron fires; on a
        virtual clock it moves the clock to the next delayed message, retry or sleep."""
        for _ in range(max_ticks):
            if self.tick():
                continue
            nxt = self._next_due()
            if nxt is None or not self.clock.virtual or nxt <= self.clock.now():
                return
            self.clock.set(nxt)
        raise RuntimeError(f"drain did not settle within {max_ticks} ticks")

    def run(self, stop: threading.Event | None = None) -> None:
        """Ticks every 250 ms (at once after a send, a new instance or an event) until ``stop``
        is set: what opngw's control plane and runners do, in this process."""
        stop = stop or threading.Event()
        while not stop.is_set() and not self._closed:
            try:
                self.tick()
            except Exception as error:
                print(f"opngw dev: {error}", file=sys.stderr)
            self._wake.wait(0.25)
            self._wake.clear()

    def start(self) -> threading.Event:
        """Runs :meth:`run` in a daemon thread; set the returned event to stop it."""
        stop = threading.Event()
        threading.Thread(target=self.run, args=(stop,), daemon=True).start()
        return stop

    def close(self) -> None:
        """Stops the server and closes the databases."""
        if self._closed:
            return
        self._closed = True
        self._server.shutdown()
        self._server.server_close()
        for b in self._bindings.values():
            if b.sqlite is not None:
                b.sqlite.db.close()
        self._state.db.close()

    def __enter__(self) -> Runtime:
        return self

    def __exit__(self, *_: object) -> None:
        self.close()

    # --- the bindings RPC ------------------------------------------------------------------

    def _answer(
        self, method: str, target: str, headers: dict[str, str], body: bytes
    ) -> tuple[int, dict[str, str], bytes]:
        try:
            return self._route(method, target, headers, body)
        except OpngwError as e:
            data = json.dumps({"error": {"code": e.code, "message": e.message}}).encode()
            out = {"x-opngw-error": e.code, "content-type": "application/json"}
            return e.status or 400, out, b"" if method == "HEAD" else data
        except _Fail as f:
            out = dict(f.headers)
            if f.status == 304:
                return 304, out, b""
            out["x-opngw-error"] = f.code
            out["content-type"] = "application/json"
            data = json.dumps({"error": {"code": f.code, "message": f.message}}).encode()
            return f.status, out, b"" if method == "HEAD" else data
        except Exception as error:  # an unexpected failure is the proxy's 502
            data = json.dumps({"error": {"code": "unavailable", "message": str(error)}}).encode()
            return 502, {"x-opngw-error": "unavailable", "content-type": "application/json"}, data

    @staticmethod
    def _json(status: int, value: Any, extra: dict[str, str] | None = None) -> Any:
        data = json.dumps(value, separators=(",", ":")).encode()
        return status, {"content-type": "application/json", **(extra or {})}, data

    @staticmethod
    def _body(body: bytes) -> Any:
        try:
            return json.loads(body or b"{}")
        except ValueError:
            raise _invalid("the body is not valid JSON") from None

    def _lookup(self, name: str, kind: str) -> _Bound:
        b = self._bindings.get(name)
        if b is None:
            raise _Fail(404, "binding_not_found", f"no binding {name}")
        if b.config.kind != kind:
            raise _Fail(409, "wrong_kind", f"{name} is a {b.config.kind} binding")
        return b

    def _route(
        self, method: str, target: str, headers: dict[str, str], body: bytes
    ) -> tuple[int, dict[str, str], bytes]:
        split = urllib.parse.urlsplit(target)
        query = dict(urllib.parse.parse_qsl(split.query, keep_blank_values=True))
        path = split.path
        if not path.startswith("/v1/"):
            raise _Fail(404, "unknown_call", "no such call")
        rest = path[4:]
        if rest == "bindings":
            if method != "GET":
                raise _Fail(405, "method_not_allowed", "use GET", {"allow": "GET"})
            return self._json(200, {"version": 1, "bindings": self._discovery()})  # type: ignore[no-any-return]
        area, _, rest = rest.partition("/")
        raw_name, slash, tail = rest.partition("/")
        name = urllib.parse.unquote(raw_name)
        kinds = {
            "sqlite": "sqlite",
            "buckets": "bucket",
            "postgres": "postgres",
            "service": "service",
            "kv": "kv",
            "queue": "queue",
            "workflow": "workflow",
            "email": "email",
        }
        if area not in kinds:
            raise _Fail(404, "unknown_call", "no such call")
        b = self._lookup(name, kinds[area])
        handler = getattr(self, f"_rpc_{kinds[area]}")
        return handler(method, b, tail if slash else None, query, headers, body, split.query)  # type: ignore[no-any-return]

    def _allow(self, method: str, allowed: str) -> None:
        if method not in allowed.split(", "):
            raise _Fail(405, "method_not_allowed", f"use {allowed}", {"allow": allowed})

    @staticmethod
    def _limit(query: dict[str, str], name: str = "limit") -> int:
        text = query.get(name)
        if not text:
            return 1000
        try:
            n = int(text)
        except ValueError:
            n = 0
        if not 1 <= n <= 1000:
            raise _invalid(f"{name} must be 1-1000")
        return n

    def _rpc_sqlite(
        self,
        method: str,
        b: _Bound,
        tail: str | None,
        query: Any,
        headers: Any,
        body: bytes,
        _: str,
    ) -> Any:
        if tail != "query":
            raise _Fail(404, "unknown_call", "no such call")
        self._allow(method, "POST")
        session = headers.get("x-opngw-session")
        if session is not None and not _SESSION.fullmatch(session):
            raise _invalid("x-opngw-session is first-primary, first-unconstrained or a bookmark")
        data = self._body(body)
        statements = data["batch"] if isinstance(data.get("batch"), list) else [data]
        if not 1 <= len(statements) <= 100:
            raise _invalid("1 to 100 statements")
        for s in statements:
            if not isinstance(s.get("sql"), str) or not s["sql"].strip():
                raise _invalid("sql is missing")
        assert b.sqlite is not None
        results, bookmark = b.sqlite.query(statements)
        return self._json(200, {"results": results, "bookmark": bookmark})

    def _rpc_bucket(
        self,
        method: str,
        b: _Bound,
        tail: str | None,
        query: dict[str, str],
        headers: dict[str, str],
        body: bytes,
        _: str,
    ) -> Any:
        state = self._state
        if tail in ("objects", "versions"):
            self._allow(method, "GET")
            limit = self._limit(query)
            if tail == "objects":
                return self._json(
                    200,
                    state.bucket_list(
                        b.name,
                        query.get("prefix", ""),
                        query.get("delimiter", ""),
                        query.get("cursor", ""),
                        limit,
                    ),
                )
            return self._json(
                200,
                state.bucket_versions(
                    b.name, query.get("prefix", ""), query.get("cursor", ""), limit
                ),
            )
        if tail is None or not tail.startswith("objects/"):
            raise _Fail(404, "unknown_call", "no such call")
        key = urllib.parse.unquote(tail[len("objects/") :], errors="strict")
        if not 0 < len(key.encode()) <= 1024:
            raise _invalid("a key has 1 to 1024 bytes")
        version = query.get("version_id")
        if version is not None and not 0 < len(version) <= 1024:
            raise _invalid("version_id is 1 to 1024 bytes")
        versioned = b.config.versioning
        if method in ("GET", "HEAD"):
            obj, data, part = state.bucket_get(b.name, key, version, headers)
            out = {
                "etag": f'"{obj.etag}"',
                "last-modified": _http_date(obj.uploaded),
                "content-length": str(len(data)),
                "accept-ranges": "bytes",
            }
            out.update({h: v for h, v in obj.http.items() if v})
            out.update({f"x-opngw-meta-{k}": v for k, v in obj.custom.items()})
            if versioned or obj.version is not None:
                out["x-opngw-version-id"] = obj.version_id
            if part is not None:
                out["content-range"] = f"bytes {part[0]}-{part[1]}/{obj.size}"
            return 206 if part else 200, out, data
        if method == "PUT":
            meta = {h: headers[h] for h in _HTTP_METADATA if headers.get(h)}
            custom: dict[str, str] = {}
            for h, v in headers.items():
                if h.startswith("x-opngw-meta-"):
                    if not all(c == "\t" or 0x20 <= ord(c) <= 0x7E for c in v):
                        raise _invalid("metadata values are ASCII")
                    custom[h[len("x-opngw-meta-") :]] = v
            if sum(len(k) + len(v) for k, v in custom.items()) > 2048:
                raise _Fail(413, "too_large", "custom metadata has at most 2 KiB")
            stored = state.bucket_put(b.name, key, body, meta, custom, headers, versioned)
            extra = {"x-opngw-version-id": stored["version_id"]} if stored["version_id"] else {}
            return self._json(200, stored, extra)
        if method == "DELETE":
            removed, marker = state.bucket_delete(b.name, key, version, versioned)
            out = {}
            if removed:
                out["x-opngw-version-id"] = removed
            if marker:
                out["x-opngw-delete-marker"] = "true"
            return 204, out, b""
        raise _Fail(
            405,
            "method_not_allowed",
            "use GET, HEAD, PUT, DELETE",
            {"allow": "GET, HEAD, PUT, DELETE"},
        )

    def _rpc_postgres(
        self,
        method: str,
        b: _Bound,
        tail: str | None,
        query: Any,
        headers: Any,
        body: bytes,
        _: str,
    ) -> Any:
        if tail is not None:
            raise _Fail(404, "unknown_call", "no such call")
        self._allow(method, "GET")
        role = query.get("role") or "app"
        if role not in ("app", "owner"):
            raise _invalid("role is app or owner")
        text = b.config.connection_string
        if role == "owner" and b.config.owner_connection_string:
            text = b.config.owner_connection_string
        if not text:
            raise _Fail(502, "unavailable", "the binding has no connection string")
        u = urllib.parse.urlsplit(text)
        return self._json(
            200,
            {
                "connection_string": text,
                "host": u.hostname,
                "port": u.port or 5432,
                "database": u.path.lstrip("/"),
                "user": urllib.parse.unquote(u.username or ""),
                "password": urllib.parse.unquote(u.password or ""),
            },
        )

    def _rpc_service(
        self,
        method: str,
        b: _Bound,
        tail: str | None,
        query: Any,
        headers: dict[str, str],
        body: bytes,
        raw_query: str,
    ) -> Any:
        if not b.config.target:
            raise _Fail(503, "unavailable", "the service binding has no target")
        u = urllib.parse.urlsplit(b.config.target)
        path = u.path.rstrip("/") + "/" + (tail or "") + (f"?{raw_query}" if raw_query else "")
        out_headers = {
            k: v
            for k, v in headers.items()
            if k not in ("host", "connection", "transfer-encoding", "content-length", "expect")
        }
        out_headers["x-opngw-caller"] = "dev/local"
        connection = http.client.HTTPConnection(u.hostname or "", u.port or 80, timeout=300)
        try:
            connection.request(method, path, body or None, out_headers)
            response = connection.getresponse()
            data = response.read()
            back = {
                k: v
                for k, v in response.getheaders()
                if k.lower() not in ("connection", "transfer-encoding", "content-length")
            }
            return response.status, back, data
        except OSError as error:
            raise _Fail(503, "unavailable", str(error)) from None
        finally:
            connection.close()

    def _rpc_kv(
        self,
        method: str,
        b: _Bound,
        tail: str | None,
        query: dict[str, str],
        headers: dict[str, str],
        body: bytes,
        _: str,
    ) -> Any:
        state = self._state
        if tail == "keys":
            self._allow(method, "GET")
            return self._json(
                200,
                state.kv_list(
                    b.name, query.get("prefix", ""), query.get("cursor", ""), self._limit(query)
                ),
            )
        if tail is None or not tail.startswith("values/"):
            raise _Fail(404, "unknown_call", "no such call")
        key = urllib.parse.unquote(tail[len("values/") :])
        if not 0 < len(key.encode()) <= 512 or "\0" in key:
            raise _invalid("a key has 1 to 512 bytes of UTF-8 and no NUL")
        if method == "GET":
            value, metadata, expiration = state.kv_get(b.name, key)
            out = {"content-type": "application/octet-stream"}
            if metadata is not None:
                out["x-opngw-kv-metadata"] = urllib.parse.quote(metadata, safe="")
            if expiration is not None:
                out["x-opngw-kv-expiration"] = str(expiration)
            return 200, out, value
        if method == "PUT":
            try:
                expiration = int(query.get("expiration") or 0)
                ttl = int(query.get("expiration_ttl") or 0)
            except ValueError:
                raise _invalid("expiration and expiration_ttl are seconds") from None
            meta = headers.get("x-opngw-kv-metadata")
            state.kv_put(
                b.name, key, body, urllib.parse.unquote(meta) if meta else None, expiration, ttl
            )
            return 204, {}, b""
        if method == "DELETE":
            state.kv_delete(b.name, key)
            return 204, {}, b""
        raise _Fail(
            405, "method_not_allowed", "use GET, PUT, DELETE", {"allow": "GET, PUT, DELETE"}
        )

    def _rpc_queue(
        self,
        method: str,
        b: _Bound,
        tail: str | None,
        query: Any,
        headers: Any,
        body: bytes,
        _: str,
    ) -> Any:
        self._allow(method, "POST")
        data = self._body(body)
        if tail == "messages":
            ids = self._state.queue_send(b.name, list(data.get("messages") or []), b.settings)
            self._wake.set()
            return self._json(200, {"ids": ids})
        if tail == "pull":
            size = data.get("batch_size", 10)
            visibility = data.get("visibility_timeout_ms", 30_000)
            if not isinstance(size, int) or not 1 <= size <= 100:
                raise _invalid("batch_size is 1 to 100")
            if not isinstance(visibility, int) or not 1 <= visibility <= 12 * 3600_000:
                raise _invalid("visibility_timeout_ms is at most 12 hours")
            messages = self._state.queue_pull(b.name, size, visibility, b.settings)
            return self._json(200, {"messages": messages})
        if tail == "ack":
            acked, retried = self._state.queue_ack(
                b.name, list(data.get("acks") or []), list(data.get("retries") or []), b.settings
            )
            return self._json(200, {"acked": acked, "retried": retried})
        raise _Fail(404, "unknown_call", "no such call")

    def _rpc_workflow(
        self,
        method: str,
        b: _Bound,
        tail: str | None,
        query: Any,
        headers: Any,
        body: bytes,
        _: str,
    ) -> Any:
        engine = b.engine
        assert engine is not None
        parts = (tail or "").split("/")
        if parts[0] != "instances":
            raise _Fail(404, "unknown_call", "no such call")
        if len(parts) == 1:
            self._allow(method, "POST")
            data = self._body(body)
            if len(json.dumps(data.get("params"))) > 1 << 20:
                raise _Fail(413, "too_large", "params have at most 1 MiB")
            instance = engine.create(data.get("params"), id=data.get("id"))
            self._wake.set()
            return self._json(201, {"id": instance.id, "status": "queued"})
        instance_id = urllib.parse.unquote(parts[1])
        found = engine.instances.get(instance_id)
        if found is None:
            raise _Fail(404, "instance_not_found", f"no instance {instance_id}")
        status = _WIRE_STATUS.get(found.status, found.status)
        if len(parts) == 2:
            self._allow(method, "GET")
            out: dict[str, Any] = {"id": instance_id, "status": status}
            if found.status == "complete":
                out["output"] = found.output
            if found.status == "errored":
                out["error"] = {"name": "Error", "message": found.error or "failed"}
            return self._json(200, out)
        if len(parts) != 3:
            raise _Fail(404, "unknown_call", "no such call")
        self._allow(method, "POST")
        action = parts[2]
        if action == "events":
            data = self._body(body)
            kind = data.get("type")
            if not isinstance(kind, str) or not 1 <= len(kind) <= 256:
                raise _invalid("type has 1 to 256 characters")
            found.send_event(kind, data.get("payload"))
            self._wake.set()
            return 204, {}, b""
        actions = {
            "pause": found.pause,
            "resume": found.resume,
            "terminate": found.terminate,
            "restart": found.restart,
        }
        if action not in actions:
            raise _Fail(404, "unknown_call", "no such call")
        actions[action]()
        self._wake.set()
        return self._json(
            200, {"id": instance_id, "status": _WIRE_STATUS.get(found.status, found.status)}
        )

    def _rpc_email(
        self,
        method: str,
        b: _Bound,
        tail: str | None,
        query: Any,
        headers: dict[str, str],
        body: bytes,
        _: str,
    ) -> Any:
        if tail in ("send", "send_raw"):
            self._allow(method, "POST")
            return self._send_email(b, tail == "send_raw", headers, body)
        parts = (tail or "").split("/")
        if parts[0] != "messages" or len(parts) > 2:
            raise _Fail(404, "unknown_call", "no such call")
        if len(parts) == 2:
            self._allow(method, "GET")
            message_id = urllib.parse.unquote(parts[1])
            with self._lock:
                message_id = b.aliases.get(message_id.lower(), message_id)
                view = b.emails.get(message_id)
            if view is None:
                raise _Fail(404, "message_not_found", f"no message {message_id}")
            out = {k: v for k, v in view.items() if k != "_raw"}
            out["events"] = [
                {"id": f"{message_id}-1", "type": "queued", "created_at": view["created_at"]},
                {"id": f"{message_id}-2", "type": "sent", "created_at": view["created_at"]},
            ]
            return self._json(200, out)
        self._allow(method, "POST")
        if len(body) > _MAX_EMAIL_BODY:
            raise _Fail(413, "too_large", "the message is too large")
        key = headers.get("idempotency-key")
        if key is not None and not 1 <= len(key) <= 255:
            raise _invalid("Idempotency-Key has 1 to 255 characters")
        if key is not None:
            with self._lock:
                seen = b.idempotency.get(key)
            if seen is not None:
                if seen[0] != body:
                    raise _Fail(
                        409, "idempotency_conflict", "the key was used with another message"
                    )
                view = b.emails[seen[1]]
                out = {k: v for k, v in view.items() if k != "_raw"}
                return self._json(200, out, {"idempotent-replayed": "true"})
        data = self._body(body)
        if not isinstance(data, dict):
            raise _invalid("the body is a JSON object")
        sender, recipients, cc, bcc = _email_envelope(data)
        _email_policy(b.config, sender, recipients + cc + bcc)
        message_id = str(uuid.uuid4())
        if "raw" in data:
            raw = _b64decode(data["raw"], "raw")
        else:
            raw = _email_mime(data, message_id, sender, recipients, cc, self.clock.now())
        view = self._keep_email(b, message_id, sender, recipients + cc + bcc, raw, key)
        with self._lock:
            if key is not None:
                b.idempotency[key] = (body, message_id)
        return self._json(202, view)

    def _keep_email(
        self,
        b: _Bound,
        message_id: str,
        sender: str,
        recipients: list[str],
        raw: bytes,
        key: str | None,
        extra: dict[str, Any] | None = None,
    ) -> dict[str, Any]:
        """Records a message: its view, the ``.eml`` file and the log line."""
        now = _iso(self.clock.ms())
        view: dict[str, Any] = {
            "id": message_id,
            "status": "sent",
            "from": sender,
            "recipients": recipients,
            "size": len(raw),
            "attempts": 1,
            "last_error": None,
            "idempotency_key": key,
            "created_at": now,
            "updated_at": now,
            "sent_at": now,
            **(extra or {}),
        }
        path = None
        if self.dir:
            folder = os.path.join(self.dir, "email", b.name)
            os.makedirs(folder, exist_ok=True)
            path = os.path.join(folder, f"{message_id}.eml")
            with open(path, "wb") as f:
                f.write(raw)
        with self._lock:
            b.emails[message_id] = {**view, "_raw": raw}
        line = (
            f"opngw dev: email {b.name}: {message_id} from {sender} to "
            f"{', '.join(recipients)} ({len(raw)} bytes)"
        )
        print(line + (f" -> {path}" if path else ""), file=sys.stderr)
        return view

    def _send_email(self, b: _Bound, raw: bool, headers: dict[str, str], body: bytes) -> Any:
        """``send`` and ``send_raw`` (opngw ADR-0117 §1, §2, §5): the email service's checks and
        ``E_*`` codes, answered ``{message_id, queued, suppressed_recipients}``."""
        if len(body) > _MAX_EMAIL_BODY:
            raise _refuse("E_CONTENT_TOO_LARGE", "the request is too large", 413)
        key = headers.get("idempotency-key")
        if key is not None and not 1 <= len(key) <= 255:
            raise _refuse("E_VALIDATION_ERROR", "Idempotency-Key has 1 to 255 characters")
        if key is not None:
            with self._lock:
                seen = b.sent.get(key)
            if seen is not None:
                if seen[0] != body:
                    raise _refuse("E_VALIDATION_ERROR", "the key was used for another message", 409)
                return self._json(200, seen[1], {"idempotent-replayed": "true"})
        try:
            data = json.loads(body)
        except ValueError:
            raise _refuse("E_VALIDATION_ERROR", "the body is not valid JSON") from None
        if not isinstance(data, dict):
            raise _refuse("E_VALIDATION_ERROR", "the body is a JSON object")
        now = self.clock.now()
        parsed = _parse_raw(data) if raw else _parse_builder(data, now)
        message_id = str(uuid.uuid4())
        simple = message_id.replace("-", "")
        header_id = parsed.message_id or f"<{simple}@{parsed.sender.rpartition('@')[2]}>"
        mime = parsed.mime(header_id)
        if len(mime) > _MAX_MESSAGE_BYTES:
            raise _refuse("E_CONTENT_TOO_LARGE", "the message is larger than 25 MiB")
        _email_policy(b.config, parsed.sender, parsed.recipients, cloudflare=True)
        self._keep_email(
            b, message_id, parsed.sender, parsed.recipients, mime, key, {"message_id": header_id}
        )
        answer = {
            "message_id": header_id,
            "queued": parsed.recipients,
            "suppressed_recipients": [],
        }
        with self._lock:
            b.aliases[simple] = message_id
            b.aliases[header_id.lower()] = message_id
            if key is not None:
                b.sent[key] = (body, answer)
        return self._json(200, answer)


# --- email -------------------------------------------------------------------------------------

_MAX_EMAIL_BODY = 52 << 20
#: Limits of the email service (opngw ADR-0117 §5).
_MAX_MESSAGE_BYTES = 25 << 20
_MAX_RECIPIENTS = 50
_MAX_ATTACHMENTS = 32
_MAX_HEADER_VALUE = 2048
_MAX_HEADERS_BYTES = 16 * 1024
_MAX_LISTED_HEADERS = 20
_MAX_X_HEADER_NAME = 100
#: Headers a message may carry besides ``X-…`` ones (Cloudflare's allowlist).
_ALLOWED_HEADERS = frozenset(
    {
        "in-reply-to",
        "references",
        "thread-index",
        "thread-topic",
        "list-unsubscribe",
        "list-unsubscribe-post",
        "list-id",
        "list-archive",
        "list-help",
        "list-owner",
        "list-post",
        "list-subscribe",
        "precedence",
        "auto-submitted",
        "content-language",
        "keywords",
        "comments",
        "importance",
        "priority",
        "sensitivity",
        "organization",
        "require-recipient-valid-since",
        "expires",
        "reply-by",
        "archived-at",
        "otp-token",
    }
)
#: Headers the builder's own fields set.
_API_FIELD_HEADERS = frozenset({"from", "to", "cc", "bcc", "subject", "reply-to"})
#: The words some headers take (compared without case).
_HEADER_VALUES = {
    "precedence": ("bulk", "list", "junk"),
    "importance": ("high", "normal", "low"),
    "priority": ("normal", "non-urgent", "urgent"),
    "sensitivity": ("personal", "private", "company-confidential"),
}
_HEADER_NAME = re.compile(r"[\x21-\x39\x3b-\x7e]+")
_X_HEADER_NAME = re.compile(r"x-[a-z0-9_-]+")
_UNSUBSCRIBE_URI = re.compile(r"<(https://|mailto:)[^<>\s]+>", re.IGNORECASE)
_ADDRESS = re.compile(r'[^\s@<>(),;:"]+@[^\s@<>(),;:"]+')
_NAMED_ADDRESS = re.compile(r"\s*(.*?)\s*<([^<>]+)>\s*")
_HEADER_LINE = re.compile(r"[\x21-\x39\x3b-\x7e]+:")
_BASE64 = re.compile(r"[A-Za-z0-9+/\s]*={0,2}\s*")


def _refuse(code: str, message: str, status: int = 400) -> _Fail:
    """A refusal with the email service's code (opngw ADR-0117 §3)."""
    return _Fail(status, code, message)


def _check_headers(headers: dict[str, Any]) -> None:
    """Cloudflare's header rules (opngw ADR-0117 §5)."""
    total = listed = otp = 0
    unsubscribe = ""
    unsubscribe_post = False
    for name, value in headers.items():
        if not _HEADER_NAME.fullmatch(name):
            raise _refuse("E_HEADER_NAME_INVALID", f"invalid header name {name!r}")
        lower = name.lower()
        if lower in _API_FIELD_HEADERS:
            raise _refuse("E_HEADER_USE_API_FIELD", f"set {name} with the message's own field")
        if lower.startswith("x-"):
            if lower.startswith("x-opngw-"):
                raise _refuse("E_HEADER_NOT_ALLOWED", f"{name}: X-Opngw-* headers are reserved")
            if not _X_HEADER_NAME.fullmatch(lower) or len(name.encode()) > _MAX_X_HEADER_NAME:
                raise _refuse("E_HEADER_NAME_INVALID", f"invalid header name {name}")
        elif lower in _ALLOWED_HEADERS:
            listed += 1
            if lower == "otp-token":
                otp += 1
                if otp > 1:
                    raise _refuse("E_HEADER_NOT_ALLOWED", "at most one OTP-Token header")
        else:
            raise _refuse("E_HEADER_NOT_ALLOWED", f"header {name} is not allowed")
        if not isinstance(value, str) or not value.strip() or "\r" in value or "\n" in value:
            raise _refuse("E_HEADER_VALUE_INVALID", f"{name}: a value is one non-empty line")
        size = len(value.encode())
        if size > _MAX_HEADER_VALUE:
            raise _refuse("E_HEADER_VALUE_TOO_LONG", f"{name}: a value has at most 2048 bytes")
        words = _HEADER_VALUES.get(lower)
        if words and value.strip().lower() not in words:
            raise _refuse("E_HEADER_VALUE_INVALID", f"{name} is one of {', '.join(words)}")
        if lower == "list-unsubscribe":
            if not all(_UNSUBSCRIBE_URI.fullmatch(u.strip()) for u in value.split(",")):
                raise _refuse(
                    "E_HEADER_VALUE_INVALID", f"{name} lists <https://…> or <mailto:…> URIs"
                )
            unsubscribe = value
        if lower == "list-unsubscribe-post":
            if value.strip() != "List-Unsubscribe=One-Click":
                raise _refuse("E_HEADER_VALUE_INVALID", f"{name} is List-Unsubscribe=One-Click")
            unsubscribe_post = True
        total += len(name.encode()) + size
    if unsubscribe_post and "<https://" not in unsubscribe.lower():
        raise _refuse(
            "E_HEADER_VALUE_INVALID", "List-Unsubscribe-Post needs an https List-Unsubscribe"
        )
    if total > _MAX_HEADERS_BYTES:
        raise _refuse("E_HEADERS_TOO_LARGE", "custom headers have at most 16 KB together")
    if listed > _MAX_LISTED_HEADERS:
        raise _refuse("E_HEADERS_TOO_MANY", "at most 20 headers besides X-… ones")


def _parse_address(value: Any, what: str) -> tuple[str, str]:
    """One address (``a@x``, ``Name <a@x>`` or ``{address|email, name?}``): the address and how
    a header shows it."""
    name: str | None = None
    if isinstance(value, str):
        match = _NAMED_ADDRESS.fullmatch(value)
        address = (match.group(2) if match else value).strip()
        if match and match.group(1):
            name = match.group(1).strip('"')
    elif isinstance(value, dict):
        address = value.get("address", value.get("email"))
        if not isinstance(address, str):
            raise _refuse("E_VALIDATION_ERROR", f"{what} needs an address")
        address = address.strip()
        raw_name = value.get("name")
        if raw_name is not None and not isinstance(raw_name, str):
            raise _refuse("E_VALIDATION_ERROR", f"{what}: name is a string")
        name = raw_name or None
    else:
        raise _refuse("E_VALIDATION_ERROR", f"{what} is an address")
    if not _ADDRESS.fullmatch(address):
        raise _refuse("E_VALIDATION_ERROR", f"{what}: {address!r} is not an address")
    if name:
        quoted = name.replace("\\", "\\\\").replace('"', '\\"')
        return address, f'"{quoted}" <{address}>'
    return address, address


def _parse_addresses(value: Any, what: str) -> list[tuple[str, str]]:
    if value is None:
        return []
    items = value if isinstance(value, list) else [value]
    return [_parse_address(v, what) for v in items]


def _distinct(addresses: list[str]) -> list[str]:
    """Recipients without repeats (by address, without case): 1 to 50 of them."""
    seen: set[str] = set()
    out: list[str] = []
    for a in addresses:
        if a.lower() not in seen:
            seen.add(a.lower())
            out.append(a)
    if not out:
        raise _refuse("E_VALIDATION_ERROR", "a message needs at least one recipient")
    if len(out) > _MAX_RECIPIENTS:
        raise _refuse("E_TOO_MANY_RECIPIENTS", f"at most {_MAX_RECIPIENTS} recipients")
    return out


@dataclass
class _ParsedEmail:
    sender: str
    recipients: list[str]
    mime: Callable[[str], bytes]
    message_id: str | None = None


def _attachment_part(value: Any, i: int) -> tuple[list[str], str]:
    what = f"attachments[{i}]"
    if not isinstance(value, dict):
        raise _refuse("E_VALIDATION_ERROR", f"{what} is an object")
    filename, kind = value.get("filename"), value.get("type")
    disposition, content_id = value.get("disposition"), value.get("content_id")
    content = value.get("content")
    if not isinstance(filename, str) or not filename.strip():
        raise _refuse("E_VALIDATION_ERROR", f"{what} needs a filename")
    if not isinstance(kind, str) or not kind.strip():
        raise _refuse("E_VALIDATION_ERROR", f"{what} needs a type")
    if disposition not in ("attachment", "inline"):
        raise _refuse("E_VALIDATION_ERROR", f"{what}: disposition is attachment or inline")
    if disposition == "inline" and not (isinstance(content_id, str) and content_id):
        raise _refuse("E_VALIDATION_ERROR", f"{what}: an inline attachment needs a content_id")
    if not isinstance(content, str) or not _BASE64.fullmatch(content):
        raise _refuse("E_VALIDATION_ERROR", f"{what}: content is base64")
    try:
        data = base64.b64decode("".join(content.split()), validate=True)
    except ValueError:
        raise _refuse("E_VALIDATION_ERROR", f"{what}: content is base64") from None
    safe_name = filename.replace('"', "")
    head = [f"Content-Type: {kind}", f'Content-Disposition: {disposition}; filename="{safe_name}"']
    if isinstance(content_id, str) and content_id:
        head.append(f"Content-ID: <{content_id}>")
    head.append("Content-Transfer-Encoding: base64")
    encoded = base64.b64encode(data).decode()
    return head, "".join(encoded[i : i + 76] + "\r\n" for i in range(0, len(encoded), 76))


def _mime_of(head: list[str], parts: list[tuple[list[str], str]], message_id: str) -> bytes:
    def crlf(text: str) -> str:
        return text.replace("\r\n", "\n").replace("\n", "\r\n")

    if len(parts) == 1:
        h, text = parts[0]
        return ("\r\n".join([*head, *h]) + "\r\n\r\n" + crlf(text)).encode()
    boundary = "opngw-" + re.sub(r"[^A-Za-z0-9]", "", message_id)
    out = "\r\n".join([*head, f'Content-Type: multipart/mixed; boundary="{boundary}"']) + "\r\n\r\n"
    for h, text in parts:
        out += f"--{boundary}\r\n" + "\r\n".join(h) + "\r\n\r\n" + crlf(text) + "\r\n"
    out += f"--{boundary}--\r\n"
    return out.encode()


def _parse_builder(data: dict[str, Any], now: dt.datetime) -> _ParsedEmail:
    """Cloudflare's builder (opngw ADR-0117 §1)."""
    sender, sender_shown = _parse_address(data.get("from"), "from")
    to = _parse_addresses(data.get("to"), "to")
    cc = _parse_addresses(data.get("cc"), "cc")
    bcc = _parse_addresses(data.get("bcc"), "bcc")
    recipients = _distinct([a for a, _ in to + cc + bcc])
    reply_to = data.get("reply_to")
    reply_to_shown = None if reply_to is None else _parse_address(reply_to, "reply_to")[1]
    subject = data.get("subject")
    if (
        not isinstance(subject, str)
        or not subject.strip()
        or len(subject) > 998
        or "\r" in subject
        or "\n" in subject
    ):
        raise _refuse("E_VALIDATION_ERROR", "subject is one line of 1–998 characters")
    bodies: dict[str, str] = {}
    for kind in ("text", "html"):
        value = data.get(kind)
        if value is not None and not isinstance(value, str):
            raise _refuse("E_VALIDATION_ERROR", f"{kind} is a string")
        if value:
            bodies[kind] = value
    if not bodies:
        raise _refuse("E_VALIDATION_ERROR", "a message needs text or html")
    headers = data.get("headers")
    if headers is None:
        headers = {}
    if not isinstance(headers, dict):
        raise _refuse("E_VALIDATION_ERROR", "headers is an object")
    _check_headers(headers)
    attachments = data.get("attachments")
    if attachments is None:
        attachments = []
    if not isinstance(attachments, list):
        raise _refuse("E_VALIDATION_ERROR", "attachments is a list")
    if len(attachments) > _MAX_ATTACHMENTS:
        raise _refuse("E_TOO_MANY_ATTACHMENTS", f"at most {_MAX_ATTACHMENTS} attachments")
    parts: list[tuple[list[str], str]] = []
    for kind, text in bodies.items():
        subtype = "plain" if kind == "text" else "html"
        content_type = f"Content-Type: text/{subtype}; charset=utf-8"
        parts.append(([content_type, "Content-Transfer-Encoding: 8bit"], text))
    parts += [_attachment_part(a, i) for i, a in enumerate(attachments)]
    unsubscribe = data.get("unsubscribe")
    if unsubscribe is not None and not isinstance(unsubscribe, bool):
        raise _refuse("E_VALIDATION_ERROR", "unsubscribe is a boolean")
    if unsubscribe and len(recipients) != 1:
        raise _refuse("E_VALIDATION_ERROR", "unsubscribe needs exactly one recipient")

    def mime(message_id: str) -> bytes:
        head = [f"From: {sender_shown}"]
        if to:
            head.append("To: " + ", ".join(shown for _, shown in to))
        if cc:
            head.append("Cc: " + ", ".join(shown for _, shown in cc))
        if reply_to_shown:
            head.append(f"Reply-To: {reply_to_shown}")
        head += [
            f"Subject: {subject}",
            f"Date: {email.utils.format_datetime(now.astimezone(_UTC))}",
            f"Message-ID: {message_id}",
            "MIME-Version: 1.0",
        ]
        head += [f"{k}: {v}" for k, v in headers.items()]
        return _mime_of(head, parts, message_id)

    return _ParsedEmail(sender, recipients, mime)


def _parse_raw(data: dict[str, Any]) -> _ParsedEmail:
    """A raw message ``{from, recipients, mime_message}`` (opngw ADR-0117 §2)."""
    if not isinstance(data.get("from"), str):
        raise _refuse("E_VALIDATION_ERROR", "from is an address")
    sender, _ = _parse_address(data["from"], "from")
    listed = data.get("recipients")
    if not isinstance(listed, list) or not all(isinstance(r, str) for r in listed):
        raise _refuse("E_VALIDATION_ERROR", "recipients is a list of addresses")
    recipients = _distinct([_parse_address(r, "recipients")[0] for r in listed])
    text = data.get("mime_message")
    if not isinstance(text, str) or not text:
        raise _refuse("E_VALIDATION_ERROR", "mime_message is the MIME message")
    raw = text.encode()
    if len(raw) > _MAX_MESSAGE_BYTES:
        raise _refuse("E_CONTENT_TOO_LARGE", "the message is larger than 25 MiB")
    head = re.split(r"\r?\n\r?\n", text, maxsplit=1)[0]
    lines = re.split(r"\r?\n", head)
    if not _HEADER_LINE.match(lines[0]) or not all(
        _HEADER_LINE.match(line) or line[:1] in (" ", "\t") for line in lines
    ):
        raise _refuse("E_VALIDATION_ERROR", "mime_message is not a MIME message")
    if not any(line.lower().startswith("from:") for line in lines):
        raise _refuse("E_FIELD_MISSING", "the message has no From header")
    existing = next(
        (line.split(":", 1)[1].strip() for line in lines if line.lower().startswith("message-id:")),
        None,
    )

    def mime(message_id: str) -> bytes:
        return raw if existing else f"Message-ID: {message_id}\r\n".encode() + raw

    return _ParsedEmail(sender, recipients, mime, existing)


def _b64decode(value: Any, what: str) -> bytes:
    if not isinstance(value, str):
        raise _invalid(f"{what} is base64 text")
    try:
        return base64.b64decode(value, validate=True)
    except ValueError:
        raise _invalid(f"{what} is not valid base64") from None


def _address_list(value: Any, what: str) -> list[str]:
    if value is None:
        return []
    items = [value] if isinstance(value, str) else value
    if not isinstance(items, list) or not all(isinstance(a, str) and a for a in items):
        raise _invalid(f"{what} is an address or a list of addresses")
    return list(items)


def _email_envelope(data: dict[str, Any]) -> tuple[str, list[str], list[str], list[str]]:
    sender = data.get("from")
    if not isinstance(sender, str) or not sender:
        raise _invalid("from is required")
    to = _address_list(data.get("to"), "to")
    if not to:
        raise _invalid("to names at least one recipient")
    if "raw" in data:
        return sender, to, [], []
    subject = data.get("subject")
    if not isinstance(subject, str) or not subject:
        raise _invalid("subject is required")
    if not isinstance(data.get("text"), str) and not isinstance(data.get("html"), str):
        raise _invalid("a message has text, html or both")
    return sender, to, _address_list(data.get("cc"), "cc"), _address_list(data.get("bcc"), "bcc")


def _email_policy(
    config: Binding, sender: str, recipients: list[str], *, cloudflare: bool = False
) -> None:
    """The binding's policy; ``cloudflare`` picks ADR-0117's codes over ADR-0108's."""
    sender_code = "E_SENDER_NOT_VERIFIED" if cloudflare else "from_not_allowed"
    recipient_code = "E_RECIPIENT_NOT_ALLOWED" if cloudflare else "destination_not_allowed"
    allowed = config.allowed_sender_addresses
    if allowed:
        low = sender.lower()
        domain = low.rpartition("@")[2]
        if not any(a.lower() == low or ("@" not in a and a.lower() == domain) for a in allowed):
            raise _Fail(403, sender_code, f"{sender} is not an allowed sender")
    fixed = config.destination_address
    if fixed and any(r.lower() != fixed.lower() for r in recipients):
        raise _Fail(403, recipient_code, f"every recipient must be {fixed}")
    listed = config.allowed_destination_addresses
    if listed:
        lows = {a.lower() for a in listed}
        refused = [r for r in recipients if r.lower() not in lows]
        if refused:
            raise _Fail(403, recipient_code, f"not allowed recipients: {', '.join(refused)}")


def _email_mime(
    data: dict[str, Any],
    message_id: str,
    sender: str,
    to: list[str],
    cc: list[str],
    now: dt.datetime,
) -> bytes:
    lines = [f"From: {sender}", f"To: {', '.join(to)}"]
    if cc:
        lines.append(f"Cc: {', '.join(cc)}")
    if isinstance(data.get("reply_to"), str):
        lines.append(f"Reply-To: {data['reply_to']}")
    lines += [
        f"Subject: {data['subject']}",
        f"Date: {email.utils.format_datetime(now.astimezone(_UTC))}",
        f"Message-ID: <{message_id}@opngw.dev>",
        "MIME-Version: 1.0",
    ]
    extra = data.get("headers")
    if isinstance(extra, dict):
        lines += [f"{k}: {v}" for k, v in extra.items()]
    parts: list[tuple[list[str], str]] = []
    for kind in ("text", "html"):
        if isinstance(data.get(kind), str):
            content_type = "text/plain" if kind == "text" else "text/html"
            parts.append(
                (
                    [
                        f"Content-Type: {content_type}; charset=utf-8",
                        "Content-Transfer-Encoding: 8bit",
                    ],
                    data[kind].replace("\r\n", "\n").replace("\n", "\r\n"),
                )
            )
    attachments = data.get("attachments") or []
    if not isinstance(attachments, list):
        raise _invalid("attachments is a list")
    for a in attachments:
        if not isinstance(a, dict) or not isinstance(a.get("filename"), str):
            raise _invalid("an attachment has a filename and content")
        content = _b64decode(a.get("content"), "an attachment's content")
        disposition = a.get("disposition") or "attachment"
        head = [
            f"Content-Type: {a.get('content_type') or 'application/octet-stream'}",
            f'Content-Disposition: {disposition}; filename="{a["filename"]}"',
        ]
        if a.get("content_id"):
            head.append(f"Content-ID: <{a['content_id']}>")
        head.append("Content-Transfer-Encoding: base64")
        encoded = base64.b64encode(content).decode()
        parts.append((head, "\r\n".join(encoded[i : i + 76] for i in range(0, len(encoded), 76))))
    if len(parts) == 1 and not attachments:
        head, text = parts[0]
        return "\r\n".join([*lines, *head, "", text]).encode()
    boundary = f"opngw-{message_id}"
    out = [*lines, f'Content-Type: multipart/mixed; boundary="{boundary}"', ""]
    for head, text in parts:
        out += [f"--{boundary}", *head, "", text]
    out += [f"--{boundary}--", ""]
    return "\r\n".join(out).encode()


# --- local targets of BindingConfig ------------------------------------------------------------

_local_lock = threading.Lock()
_local: list[Runtime] = []


def _serve_local(name: str, config: BindingConfig) -> BindingConfig:
    """Serves a binding configured with ``file`` (SQLite) or ``memory`` (bucket, KV, queue) on a
    runtime of its own, for the life of the process, and points the binding at it."""
    if config.kind == "sqlite" and config.file:
        binding = Binding("sqlite", file=config.file)
    elif config.kind in ("bucket", "kv", "queue") and config.memory:
        binding = Binding(config.kind)
    else:
        raise ValueError(
            f"a {config.kind} binding has no local target (file is for sqlite, memory for "
            "bucket, kv and queue)"
        )
    runtime = Runtime(bindings={name: binding})
    with _local_lock:
        _local.append(runtime)
    return dataclasses.replace(config, url=runtime.url, file=None, memory=False)
