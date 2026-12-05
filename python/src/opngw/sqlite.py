"""SQLite bindings (kind ``sqlite``), shaped like Cloudflare D1 (opngw ADR-0083, ADR-0064).

Statements are prepared, bound and run; a batch runs in one transaction::

    cache = env.sqlite("cache")
    rows = cache.prepare("select * from carts where id = ?").bind(7).all().results
    cache.batch([cache.prepare("insert …").bind(1), cache.prepare("update …")])

A session (opngw ADR-0125, D1's ``withSession``) may read from read replicas and still sees at
least every state it has seen before::

    session = cache.with_session()  # or "first-primary", or an earlier session's bookmark
    session.prepare("select …").all()
    bookmark = session.bookmark
"""

from __future__ import annotations

import base64
import datetime as dt
import json
import math
import threading
from collections.abc import Sequence
from dataclasses import dataclass, field
from typing import TYPE_CHECKING, Any
from urllib.parse import quote

from ._errors import UnavailableError, invalid
from ._http import Call, decode_json, response_error
from ._split import split_statements

if TYPE_CHECKING:
    from ._env import BindingConfig, Env

__all__ = [
    "FIRST_PRIMARY",
    "FIRST_UNCONSTRAINED",
    "ExecResult",
    "Meta",
    "Result",
    "Row",
    "SQLite",
    "SQLiteValue",
    "Session",
    "Statement",
]

FIRST_PRIMARY = "first-primary"
"""A session whose first query goes to the primary."""
FIRST_UNCONSTRAINED = "first-unconstrained"
"""A session whose first query may read from any copy (the default)."""

SQLiteValue = int | float | str | bytes | None
"""A value of a result: integers outside ±(2^53 − 1) arrive as decimal strings (ADR-0083)."""

_MIN_INT, _MAX_INT = -(2**63), 2**63 - 1


@dataclass(frozen=True)
class Meta:
    """What a statement reports besides its rows (D1's meta)."""

    #: Rows the statement inserted, updated or deleted.
    changes: int = 0
    #: The rowid of the last inserted row.
    last_row_id: int = 0
    #: How long the database took, in milliseconds.
    duration_ms: float = 0.0
    #: Whether the primary answered (``False``: a read replica); ``None`` from servers before
    #: read replicas (opngw ADR-0125).
    served_by_primary: bool | None = None


class Row(dict[str, SQLiteValue]):
    """One row as a ``dict`` from column name to value (a later column of the same name wins)."""

    def get_int(self, column: str) -> int | None:
        """The column as an integer, also when it arrived as a decimal string (beyond 2^53 − 1)."""
        return to_int(self.get(column))


def to_int(value: object) -> int | None:
    """An integer result as ``int``: ``None`` stays ``None``, decimal strings are read exactly."""
    if value is None:
        return None
    if isinstance(value, bool):
        return int(value)
    if isinstance(value, int):
        return value
    if isinstance(value, float) and value.is_integer():
        return int(value)
    if isinstance(value, str):
        try:
            return int(value.strip())
        except ValueError:
            pass
    raise ValueError(f"not an integer: {value!r}")


@dataclass(frozen=True)
class Result:
    """The result of one statement."""

    columns: list[str]
    #: Rows as tuples, in the order of ``columns``.
    rows: list[tuple[SQLiteValue, ...]]
    meta: Meta = field(default_factory=Meta)

    @property
    def results(self) -> list[Row]:
        """Rows as dicts (D1's ``results``)."""
        return [Row(zip(self.columns, row, strict=False)) for row in self.rows]


@dataclass(frozen=True)
class ExecResult:
    """What :meth:`SQLite.exec` reports."""

    count: int
    duration_ms: float


class Statement:
    """A prepared statement. Statements are immutable: :meth:`bind` returns a new one."""

    def __init__(
        self, db: SQLite, sql: str, params: tuple[Any, ...] = (), session: Session | None = None
    ) -> None:
        self._db = db
        self.sql = sql
        self.params = params
        self._session = session

    def bind(self, *values: Any) -> Statement:
        """A statement with these parameters (replacing earlier ones).

        Supported: ``None``, ``bool`` (as 1/0), ``int`` (64 bits), ``float`` (stored as REAL),
        ``str``, ``bytes``/``bytearray``/``memoryview`` (a blob), ``datetime`` (ISO 8601 in UTC;
        naive values count as UTC) and ``date`` (ISO 8601).
        """
        return Statement(self._db, self.sql, values, self._session)

    def all(self) -> Result:
        """Runs the statement and returns all rows."""
        return self._db._query([self], self._session)[0]

    def first(self, column: str | None = None) -> Any:
        """The first row (a :class:`Row`), or that column's value; ``None`` without rows."""
        result = self.all()
        if not result.rows:
            return None
        row = result.results[0]
        if column is None:
            return row
        if column not in row:
            raise invalid(self._db.name, f"the statement has no column {column}")
        return row[column]

    def run(self) -> Result:
        """Runs the statement for its effect; its ``meta`` has the changes and the last rowid."""
        return self.all()

    def raw(self) -> list[tuple[SQLiteValue, ...]]:
        """Runs the statement and returns the rows as tuples."""
        return self.all().rows

    def _wire(self) -> dict[str, Any]:
        params = []
        for i, value in enumerate(self.params):
            try:
                params.append(encode_param(value))
            except (TypeError, ValueError) as error:
                raise invalid(self._db.name, f"parameter {i + 1}: {error}") from None
        return {"sql": self.sql, "params": params}

    def __repr__(self) -> str:
        return f"Statement({self.sql!r}, params={self.params!r})"


def encode_param(value: Any) -> Any:
    """A bound value in its JSON form on the wire."""
    if value is None or isinstance(value, str):
        return value
    if isinstance(value, bool):
        return 1 if value else 0
    if isinstance(value, int):
        if not _MIN_INT <= value <= _MAX_INT:
            raise ValueError(f"integer {value} does not fit in 64 bits")
        return int(value)
    if isinstance(value, float):
        if math.isnan(value) or math.isinf(value):
            raise ValueError(f"cannot bind {value}")
        return value
    if isinstance(value, bytes | bytearray | memoryview):
        return {"blob": base64.b64encode(bytes(value)).decode("ascii")}
    if isinstance(value, dt.datetime):
        if value.tzinfo is not None:
            value = value.astimezone(dt.timezone.utc).replace(tzinfo=None)
        return value.isoformat() + "Z"
    if isinstance(value, dt.date):
        return value.isoformat()
    raise TypeError(f"cannot bind a value of type {type(value).__name__}")


def decode_value(value: Any) -> SQLiteValue:
    """A value of a result: JSON booleans become 1/0, ``{"blob": …}`` becomes bytes."""
    if value is None or isinstance(value, str | float):
        return value
    if isinstance(value, bool):
        return 1 if value else 0
    if isinstance(value, int):
        return value
    if isinstance(value, dict) and len(value) == 1 and isinstance(value.get("blob"), str):
        return base64.b64decode(value["blob"], validate=True)
    raise ValueError(f"unexpected value in a SQLite result: {value!r}")


def _result(binding: str, raw: Any) -> Result:
    try:
        columns = [str(c) for c in raw.get("columns") or []]
        rows = [tuple(decode_value(v) for v in row) for row in raw.get("rows") or []]
        meta = raw.get("meta") or {}
        duration = meta.get("duration_ms") or 0
        primary = meta.get("served_by_primary")
        return Result(
            columns,
            rows,
            Meta(
                changes=to_int(meta.get("changes")) or 0,
                last_row_id=to_int(meta.get("last_row_id")) or 0,
                duration_ms=float(duration),
                served_by_primary=primary if isinstance(primary, bool) else None,
            ),
        )
    except (AttributeError, TypeError, ValueError) as error:
        raise UnavailableError(
            f"the SQLite result is not valid: {error}", code="unavailable", binding=binding
        ) from error


class SQLite:
    """A SQLite binding, like D1. Safe for concurrent use."""

    def __init__(self, env: Env, name: str, config: BindingConfig) -> None:
        self._env = env
        self.name = name
        self._config = config

    def prepare(self, sql: str) -> Statement:
        """A statement for ``sql``; bind its parameters with :meth:`Statement.bind`."""
        return Statement(self, sql)

    def batch(self, statements: Sequence[Statement]) -> list[Result]:
        """Runs the statements in one transaction: all of them or none."""
        return self._batch(statements, None)

    def with_session(self, constraint_or_bookmark: str | None = None) -> Session:
        """Starts a session (D1's ``withSession``, opngw ADR-0125).

        Its queries see at least the state of the session's earlier queries, while reads may be
        answered by a read replica. ``constraint_or_bookmark`` is :data:`FIRST_UNCONSTRAINED`
        (any copy; also for ``None``), :data:`FIRST_PRIMARY`, or an earlier session's
        :attr:`Session.bookmark` to continue at least from there. Queries outside a session
        always reach the primary.
        """
        return Session(self, constraint_or_bookmark or FIRST_UNCONSTRAINED)

    def _batch(self, statements: Sequence[Statement], session: Session | None) -> list[Result]:
        if not statements:
            return []
        for i, s in enumerate(statements):
            if s._db is not self:
                raise invalid(self.name, f"statement {i} belongs to binding {s._db.name}")
        return self._query(list(statements), session)

    def exec(self, sql: str) -> ExecResult:
        """Runs SQL text without parameters, split at top-level semicolons, as one transaction.

        Trigger bodies with inner semicolons are not split correctly: send those with prepare.
        """
        parts = split_statements(sql)
        if not parts:
            return ExecResult(0, 0.0)
        results = self._query([Statement(self, p) for p in parts])
        return ExecResult(len(results), sum(r.meta.duration_ms for r in results))

    def _query(self, statements: list[Statement], session: Session | None = None) -> list[Result]:
        wire = [s._wire() for s in statements]
        body = wire[0] if len(wire) == 1 else {"batch": wire}
        headers = {"Content-Type": "application/json"}
        if session is not None:
            headers["x-opngw-session"] = session._header()
        if self._config.query_url:
            url = self._config.query_url
            if self._config.token:
                headers["Authorization"] = f"Bearer {self._config.token}"
        else:
            base = self._env.base_url(self.name, self._config.url)
            url = f"{base}/v1/sqlite/{quote(self.name, safe='')}/query"
        data = json.dumps(body, separators=(",", ":"), ensure_ascii=False).encode()
        call = Call("POST", url, self.name, headers, data, sqlite=True)
        response = self._env.http.send(call)
        if response.status != 200:
            raise response_error(response, call)
        answer = decode_json(response, self.name)
        raw = answer.get("results") if isinstance(answer, dict) else None
        if not isinstance(raw, list) or len(raw) != len(statements):
            count = len(raw) if isinstance(raw, list) else 0
            raise UnavailableError(
                f"the SQLite query API returned {count} results for {len(statements)} statements",
                code="unavailable",
                binding=self.name,
            )
        results = [_result(self.name, r) for r in raw]
        bookmark = answer.get("bookmark")
        if session is not None and isinstance(bookmark, str) and bookmark:
            session._saw(bookmark)
        return results

    def __repr__(self) -> str:
        return f"SQLite({self.name!r})"


class Session:
    """A session of a SQLite binding (D1's ``D1DatabaseSession``, opngw ADR-0125).

    A sequence of queries with sequential consistency over read replicas: the session sends the
    largest bookmark it has seen with every query. Safe for concurrent use.
    """

    def __init__(self, db: SQLite, initial: str) -> None:
        self._db = db
        self._initial = initial
        self._bookmark: str | None = None
        self._lock = threading.Lock()

    def prepare(self, sql: str) -> Statement:
        """A statement that runs in this session."""
        return Statement(self._db, sql, session=self)

    def batch(self, statements: Sequence[Statement]) -> list[Result]:
        """Runs the statements in one transaction in this session."""
        return self._db._batch(statements, self)

    @property
    def bookmark(self) -> str | None:
        """The latest state the session has seen, for :meth:`SQLite.with_session`; ``None``
        before the first query (and from servers before read replicas)."""
        with self._lock:
            return self._bookmark

    def _header(self) -> str:
        with self._lock:
            if self._bookmark is None:
                return self._initial
            if (
                self._initial not in (FIRST_PRIMARY, FIRST_UNCONSTRAINED)
                and self._initial > self._bookmark
            ):
                return self._initial
            return self._bookmark

    def _saw(self, bookmark: str) -> None:
        with self._lock:
            if self._bookmark is None or bookmark > self._bookmark:
                self._bookmark = bookmark

    def __repr__(self) -> str:
        return f"Session({self._db.name!r}, bookmark={self.bookmark!r})"
