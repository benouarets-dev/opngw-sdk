"""KV namespaces (kind ``kv``), like Workers KV (opngw ADR-0090).

Values by key with metadata and an expiration, listed in the order of their bytes. Reads are
strongly consistent on opngw (one database per namespace); ``cache_ttl`` lets the runner's proxy
keep a value that long::

    config = env.kv("config")
    config.put("flags", '{"beta": true}', expiration_ttl=3600)
    flags = config.get("flags").json()   # KeyNotFoundError when missing
"""

from __future__ import annotations

import datetime as dt
import json
from collections.abc import Sequence
from dataclasses import dataclass
from typing import TYPE_CHECKING, Any
from urllib.parse import quote, unquote, urlencode

from ._errors import KeyNotFoundError, invalid, too_large
from ._http import Call, Response, decode_json, response_error

if TYPE_CHECKING:
    from ._env import BindingConfig, Env

__all__ = ["KV", "KVKey", "KVList", "KVValue", "Seconds"]

MAX_KEY = 512
MAX_VALUE = 2 << 20
MAX_METADATA = 1024
_METADATA_HEADER = "x-opngw-kv-metadata"
_EXPIRATION_HEADER = "x-opngw-kv-expiration"

Seconds = int | float | dt.timedelta
"""A duration: seconds, or a ``timedelta``."""

_MISSING: Any = object()


def seconds(value: Seconds) -> float:
    return value.total_seconds() if isinstance(value, dt.timedelta) else float(value)


def _from_epoch(value: object) -> dt.datetime | None:
    if isinstance(value, int | float) and not isinstance(value, bool):
        return dt.datetime.fromtimestamp(value, dt.timezone.utc)
    if isinstance(value, str):
        try:
            return dt.datetime.fromtimestamp(int(value), dt.timezone.utc)
        except ValueError:
            return None
    return None


@dataclass(frozen=True)
class KVValue:
    """A stored value with its metadata."""

    value: bytes
    #: The JSON stored with the value, decoded; ``None`` without.
    metadata: Any = None
    #: When the key expires; ``None`` without.
    expiration: dt.datetime | None = None

    def text(self, encoding: str = "utf-8") -> str:
        return self.value.decode(encoding)

    def json(self) -> Any:
        return json.loads(self.value)


@dataclass(frozen=True)
class KVKey:
    """One key of a list."""

    name: str
    expiration: dt.datetime | None = None
    metadata: Any = None


@dataclass(frozen=True)
class KVList:
    """A page of keys; ``cursor`` continues it while not ``list_complete``."""

    keys: list[KVKey]
    list_complete: bool
    cursor: str | None


class KV:
    """A KV namespace binding. Safe for concurrent use."""

    def __init__(self, env: Env, name: str, config: BindingConfig) -> None:
        self._env = env
        self.name = name
        self._config = config

    def _check_key(self, key: str) -> None:
        if not key:
            raise invalid(self.name, "a key is not empty")
        if "\x00" in key:
            raise invalid(self.name, "a key has no NUL")
        if len(key.encode("utf-8", "surrogatepass")) > MAX_KEY:
            raise too_large(self.name, "a key has at most 512 bytes")

    def _send(self, call: Call) -> Response:
        call.binding = self.name
        response = self._env.http.send(call)
        if response.status >= 300:
            raise response_error(response, call)
        return response

    def _url(self, rest: str, query: dict[str, str] | None = None) -> str:
        base = self._env.base_url(self.name, self._config.url)
        url = f"{base}/v1/kv/{quote(self.name, safe='')}/{rest}"
        return url + "?" + urlencode(query) if query else url

    def get(self, key: str, *, cache_ttl: Seconds | None = None) -> KVValue:
        """Reads a value; a missing or expired key raises :class:`KeyNotFoundError`.

        ``cache_ttl`` (at least 30 s) lets the runner's proxy serve the value (or its absence)
        from its cache that long.
        """
        self._check_key(key)
        query = None
        if cache_ttl is not None:
            ttl = int(seconds(cache_ttl))
            if ttl < 30:
                raise invalid(self.name, "cache_ttl is at least 30 seconds")
            query = {"cache_ttl": str(ttl)}
        response = self._send(
            Call("GET", self._url("values/" + quote(key, safe=""), query), key=True)
        )
        value = response.body.read()
        metadata = None
        raw = response.headers.get(_METADATA_HEADER)
        if raw:
            try:
                metadata = json.loads(unquote(raw, errors="strict"))
            except ValueError:
                metadata = None
        return KVValue(value, metadata, _from_epoch(response.headers.get(_EXPIRATION_HEADER)))

    def get_many(
        self, keys: Sequence[str], *, cache_ttl: Seconds | None = None
    ) -> dict[str, KVValue | None]:
        """Reads up to 100 keys at once (Workers KV's ``get`` with a list of keys); a missing or
        expired key maps to ``None``."""
        if len(keys) > 100:
            raise invalid(self.name, "get_many takes at most 100 keys")
        out: dict[str, KVValue | None] = {}
        for key in keys:
            try:
                out[key] = self.get(key, cache_ttl=cache_ttl)
            except KeyNotFoundError:
                out[key] = None
        return out

    def put(
        self,
        key: str,
        value: str | bytes | bytearray | memoryview,
        *,
        expiration: dt.datetime | int | None = None,
        expiration_ttl: Seconds | None = None,
        metadata: Any = _MISSING,
    ) -> None:
        """Stores ``value`` (text as UTF-8, at most 2 MiB) under ``key``; the last write wins.

        ``expiration`` (a datetime or seconds since the epoch) or ``expiration_ttl`` (seconds
        from now) must lie at least 60 s ahead. ``metadata`` is any JSON value (at most 1024
        bytes as JSON).
        """
        self._check_key(key)
        data = value.encode() if isinstance(value, str) else bytes(value)
        if len(data) > MAX_VALUE:
            raise too_large(self.name, "a value has at most 2 MiB")
        query: dict[str, str] = {}
        if expiration is not None:
            at = expiration.timestamp() if isinstance(expiration, dt.datetime) else expiration
            query["expiration"] = str(int(at))
        if expiration_ttl is not None:
            query["expiration_ttl"] = str(int(seconds(expiration_ttl)))
        headers = {"Content-Type": "application/octet-stream"}
        if metadata is not _MISSING:
            try:
                text = json.dumps(metadata, separators=(",", ":"), ensure_ascii=False)
            except (TypeError, ValueError) as error:
                raise invalid(self.name, f"the metadata is not JSON: {error}") from None
            if len(text.encode()) > MAX_METADATA:
                raise too_large(self.name, "metadata has at most 1024 bytes as JSON")
            headers[_METADATA_HEADER] = quote(text, safe="")
        url = self._url("values/" + quote(key, safe=""), query)
        self._send(Call("PUT", url, headers=headers, body=data)).body.read()

    def delete(self, key: str) -> None:
        """Removes ``key``; a missing key is no error."""
        self._check_key(key)
        self._send(Call("DELETE", self._url("values/" + quote(key, safe="")))).body.read()

    def list(
        self, *, prefix: str | None = None, cursor: str | None = None, limit: int | None = None
    ) -> KVList:
        """A page of keys (``limit`` 1–1000, default 1000) in the order of their bytes."""
        query: dict[str, str] = {}
        if prefix:
            query["prefix"] = prefix
        if cursor:
            query["cursor"] = cursor
        if limit is not None:
            if not 1 <= limit <= 1000:
                raise invalid(self.name, "limit is 1 to 1000")
            query["limit"] = str(limit)
        response = self._send(Call("GET", self._url("keys", query)))
        body = decode_json(response, self.name)
        keys = [
            KVKey(
                name=str(k.get("name", "")),
                expiration=_from_epoch(k.get("expiration")),
                metadata=k.get("metadata"),
            )
            for k in body.get("keys") or []
        ]
        return KVList(keys, bool(body.get("list_complete")), body.get("cursor") or None)

    def __repr__(self) -> str:
        return f"KV({self.name!r})"
