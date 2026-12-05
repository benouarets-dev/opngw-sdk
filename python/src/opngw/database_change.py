"""Change events of a database (opngw ADR-0128), with Supabase's Database Webhooks names.

Every change of a captured table is one event; a webhook delivers it as a queue message body or
a workflow's ``params``. There is no binding: parse what the consumer received::

    def on_queue(batch: opngw.MessageBatch) -> None:
        for message in batch.messages:
            change = opngw.parse_database_change(message.body)
            if change.type == "INSERT":
                ...
"""

from __future__ import annotations

import json
from collections.abc import Mapping
from dataclasses import dataclass
from typing import Any, Literal, cast

from ._errors import invalid

__all__ = ["DatabaseChange", "parse_database_change"]

DatabaseEngine = Literal["sqlite", "postgres"]
DatabaseChangeType = Literal["INSERT", "UPDATE", "DELETE", "TRUNCATE"]

_ENGINES = ("sqlite", "postgres")
_TYPES = ("INSERT", "UPDATE", "DELETE", "TRUNCATE")


@dataclass(frozen=True)
class DatabaseChange:
    """One change of a captured table."""

    #: ``<resource>:<cursor>``, unique per environment.
    id: str
    #: Orders the events of one stream (compared as strings); treat it as opaque.
    cursor: str
    #: The database resource's name.
    database: str
    engine: DatabaseEngine
    #: ``TRUNCATE`` is PostgreSQL only (the row fields are ``None``).
    type: DatabaseChangeType
    #: ``main`` on SQLite.
    schema: str
    table: str
    #: RFC 3339 time of the commit.
    commit_timestamp: str
    #: The row's primary key columns; ``None`` for a table without one.
    primary_key: dict[str, Any] | None
    #: The row after the change; ``None`` for ``DELETE``, ``TRUNCATE`` and a too large event.
    #: Values as the bindings RPC gives them (ADR-0083).
    record: dict[str, Any] | None
    #: The primary key (or, with ``REPLICA IDENTITY FULL``, the whole row) before the change.
    old_record: dict[str, Any] | None
    #: The event exceeded 64 KiB: ``record`` and ``old_record`` were left out.
    too_large: bool = False
    #: The webhook that delivered the event.
    webhook: str | None = None


def parse_database_change(body: Mapping[str, Any] | str | bytes) -> DatabaseChange:
    """The change event in a queue message body or a workflow's ``params``: the decoded object,
    or its JSON as ``str`` or ``bytes``. Raises :class:`InvalidRequestError` when a field is
    missing or of another type."""
    value: Any = body
    if isinstance(value, (str, bytes, bytearray)):
        try:
            value = json.loads(value)
        except ValueError:  # also UnicodeDecodeError
            raise invalid(None, "database change: not JSON") from None
    if not isinstance(value, Mapping):
        raise invalid(None, "database change: not a JSON object")
    fields = cast("Mapping[str, Any]", value)

    def text(name: str) -> str:
        field = fields.get(name)
        if not isinstance(field, str):
            raise invalid(None, f"database change: {name} is not a string")
        return field

    def row(name: str) -> dict[str, Any] | None:
        field = fields.get(name)
        if field is None:
            return None
        if not isinstance(field, Mapping):
            raise invalid(None, f"database change: {name} is neither an object nor null")
        return dict(cast("Mapping[str, Any]", field))

    engine = text("engine")
    if engine not in _ENGINES:
        raise invalid(None, f"database change: unknown engine {engine!r}")
    kind = text("type")
    if kind not in _TYPES:
        raise invalid(None, f"database change: unknown type {kind!r}")
    too_large = fields.get("too_large")
    if too_large is not None and not isinstance(too_large, bool):
        raise invalid(None, "database change: too_large is not a boolean")
    return DatabaseChange(
        id=text("id"),
        cursor=text("cursor"),
        database=text("database"),
        engine=cast("DatabaseEngine", engine),
        type=cast("DatabaseChangeType", kind),
        schema=text("schema"),
        table=text("table"),
        commit_timestamp=text("commit_timestamp"),
        primary_key=row("primary_key"),
        record=row("record"),
        old_record=row("old_record"),
        too_large=bool(too_large),
        webhook=None if fields.get("webhook") is None else text("webhook"),
    )
