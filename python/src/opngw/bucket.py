"""Bucket bindings (kind ``bucket``), shaped like Cloudflare R2 (opngw ADR-0083 and its addendum).

::

    files = env.bucket("files")
    files.put("receipts/1.pdf", data, http_metadata=HTTPMetadata(content_type="application/pdf"))
    with files.get("receipts/1.pdf", range=Range(offset=0, length=1024)) as obj:
        head = obj.body.read()
"""

from __future__ import annotations

import contextlib
import datetime as dt
import email.utils
import io
import json
import re
from collections.abc import Iterable, Iterator
from dataclasses import dataclass, field
from typing import IO, TYPE_CHECKING
from urllib.parse import quote, urlencode

from ._errors import invalid, too_large
from ._http import Body, Call, Headers, Response, decode_json, response_error

if TYPE_CHECKING:
    from ._env import BindingConfig, Env

__all__ = [
    "Bucket",
    "HTTPMetadata",
    "Listing",
    "Object",
    "ObjectBody",
    "ObjectRange",
    "PutBody",
    "Range",
]

MAX_KEY = 1024
MAX_METADATA = 2048
_META_PREFIX = "x-opngw-meta-"
_TOKEN = re.compile(r"^[!#$%&'*+\-.^_`|~0-9A-Za-z]+$")
_CONTENT_RANGE = re.compile(r"^bytes (\d+)-(\d+)/(\d+|\*)$")

PutBody = str | bytes | bytearray | memoryview | IO[bytes] | Iterable[bytes] | None
"""What :meth:`Bucket.put` stores: text (UTF-8), bytes, a binary file or an iterable of chunks."""


@dataclass(frozen=True)
class HTTPMetadata:
    """The HTTP headers stored with an object (R2's ``httpMetadata``)."""

    content_type: str | None = None
    content_language: str | None = None
    content_disposition: str | None = None
    content_encoding: str | None = None
    cache_control: str | None = None

    def headers(self) -> dict[str, str]:
        """The metadata as response headers, e.g. to serve the object."""
        out = {
            "Content-Type": self.content_type,
            "Content-Language": self.content_language,
            "Content-Disposition": self.content_disposition,
            "Content-Encoding": self.content_encoding,
            "Cache-Control": self.cache_control,
        }
        return {k: v for k, v in out.items() if v}


@dataclass(frozen=True)
class ObjectRange:
    """The part of an object a ranged get returned."""

    offset: int
    length: int


@dataclass(frozen=True)
class Range:
    """Part of an object: ``length`` bytes from ``offset`` (``None``: to the end), or the last
    ``suffix`` bytes."""

    offset: int = 0
    length: int | None = None
    suffix: int | None = None

    def header(self) -> str:
        if self.offset < 0 or (self.length or 0) < 0 or (self.suffix or 0) < 0:
            raise ValueError("a range has no negative numbers")
        if self.suffix is not None:
            if self.offset or self.length is not None:
                raise ValueError("a suffix range has no offset or length")
            return f"bytes=-{self.suffix}"
        if self.length is None:
            return f"bytes={self.offset}-"
        if self.length == 0:
            raise ValueError("a range has at least one byte")
        return f"bytes={self.offset}-{self.offset + self.length - 1}"


@dataclass
class Object:
    """An object's metadata (R2's ``R2Object``)."""

    key: str
    size: int
    #: The entity tag without quotes; ``http_etag`` is the quoted form of the ETag header.
    etag: str
    http_etag: str
    uploaded: dt.datetime | None
    http_metadata: HTTPMetadata = field(default_factory=HTTPMetadata)
    #: The object's x-opngw-meta-<name> values, names in lower case (not filled in by list).
    custom_metadata: dict[str, str] = field(default_factory=dict)
    #: The part a ranged get returned, ``None`` for the whole object.
    range: ObjectRange | None = None
    #: The object's version (opngw ADR-0107) from get, head and put once the bucket has had
    #: versioning; ``None`` otherwise.
    version_id: str | None = None


@dataclass
class ObjectVersion:
    """One version of an object in :meth:`Bucket.list_versions`, or a delete marker."""

    key: str
    version_id: str
    #: The current version of its key.
    latest: bool
    #: A delete of a versioned bucket: no size, no entity tag.
    delete_marker: bool
    size: int
    etag: str | None
    uploaded: dt.datetime | None


@dataclass
class VersionListing:
    """One page of :meth:`Bucket.list_versions`: by key, newest first within a key."""

    versions: list[ObjectVersion]
    truncated: bool
    #: Continues the listing while ``truncated``.
    cursor: str | None = None


@dataclass
class ObjectBody(Object):
    """An object with its streamed body (R2's ``R2ObjectBody``); close it, or use ``with``."""

    body: Body = field(default=None, repr=False)  # type: ignore[assignment]

    def read(self) -> bytes:
        """The whole body."""
        return self.body.read()

    def text(self, encoding: str = "utf-8") -> str:
        return self.body.read().decode(encoding)

    def json(self) -> object:
        return json.loads(self.body.read())

    def close(self) -> None:
        self.body.close()

    def __enter__(self) -> ObjectBody:
        return self

    def __exit__(self, *_: object) -> None:
        self.close()


@dataclass(frozen=True)
class Listing:
    """One page of a bucket's objects."""

    objects: list[Object]
    #: Common prefixes up to the delimiter ("folders").
    delimited_prefixes: list[str]
    truncated: bool
    #: Continues the listing while ``truncated``.
    cursor: str | None


def encode_key(key: str) -> str:
    """Percent-encodes a key per segment: every byte but RFC 3986's unreserved ones; ``/`` stays."""
    return quote(key, safe="/~")


def _quote_etag(etag: str) -> str:
    if etag == "*" or etag.startswith(('"', 'W/"')):
        return etag
    return f'"{etag}"'


def _http_date(value: dt.datetime) -> str:
    if value.tzinfo is None:
        value = value.replace(tzinfo=dt.timezone.utc)
    return email.utils.format_datetime(value.astimezone(dt.timezone.utc), usegmt=True)


def _conditions(
    headers: dict[str, str],
    if_match: str | None,
    if_none_match: str | None,
    uploaded_before: dt.datetime | None,
    uploaded_after: dt.datetime | None,
) -> None:
    if if_match:
        headers["If-Match"] = _quote_etag(if_match)
    if if_none_match:
        headers["If-None-Match"] = _quote_etag(if_none_match)
    if uploaded_before is not None:
        headers["If-Unmodified-Since"] = _http_date(uploaded_before)
    if uploaded_after is not None:
        headers["If-Modified-Since"] = _http_date(uploaded_after)


def _parse_time(text: str | None) -> dt.datetime | None:
    if not text:
        return None
    try:
        return email.utils.parsedate_to_datetime(text).astimezone(dt.timezone.utc)
    except (TypeError, ValueError):
        return None


def _parse_iso(text: object) -> dt.datetime | None:
    if not isinstance(text, str) or not text:
        return None
    try:
        return dt.datetime.fromisoformat(text.replace("Z", "+00:00"))
    except ValueError:
        return None


def object_from_headers(key: str, headers: Headers) -> Object:
    etag = headers.get("etag", "").removeprefix("W/").strip('"')
    meta = HTTPMetadata(
        content_type=headers.get("content-type"),
        content_language=headers.get("content-language"),
        content_disposition=headers.get("content-disposition"),
        content_encoding=headers.get("content-encoding"),
        cache_control=headers.get("cache-control"),
    )
    size = 0
    with contextlib.suppress(ValueError):
        size = int(headers.get("content-length", "0"))
    custom = {
        name[len(_META_PREFIX) :]: value
        for name, value in headers.raw_items()
        if name.startswith(_META_PREFIX)
    }
    part = None
    match = _CONTENT_RANGE.match(headers.get("content-range", ""))
    if match:
        first, last = int(match.group(1)), int(match.group(2))
        part = ObjectRange(first, last - first + 1)
        if match.group(3) != "*":
            size = int(match.group(3))
    return Object(
        key=key,
        size=size,
        etag=etag,
        http_etag=f'"{etag}"',
        uploaded=_parse_time(headers.get("last-modified")),
        http_metadata=meta,
        custom_metadata=custom,
        range=part,
        version_id=headers.get("x-opngw-version-id") or None,
    )


class Bucket:
    """A bucket binding, like R2. Safe for concurrent use."""

    def __init__(self, env: Env, name: str, config: BindingConfig) -> None:
        self._env = env
        self.name = name
        self._config = config

    def _check_key(self, key: str) -> None:
        try:
            size = len(key.encode("utf-8"))
        except UnicodeEncodeError:
            raise invalid(self.name, "an object key is valid UTF-8") from None
        if not 0 < size <= MAX_KEY:
            raise invalid(self.name, f"an object key has 1 to {MAX_KEY} bytes")

    def _object(
        self,
        method: str,
        key: str,
        headers: dict[str, str] | None = None,
        body: PutBody = None,
        length: int | None = None,
        version_id: str | None = None,
    ) -> Response:
        self._check_key(key)
        base = self._env.base_url(self.name, self._config.url)
        url = f"{base}/v1/buckets/{quote(self.name, safe='')}/objects/{encode_key(key)}"
        if version_id is not None:
            if not version_id:
                raise invalid(self.name, "a version id is not empty")
            url += "?" + urlencode({"version_id": version_id})
        call = Call(
            method,
            url,
            self.name,
            headers or {},
            body.encode() if isinstance(body, str) else body,
            length,
            # Only GET and HEAD look for an existing object: a 404 on PUT or DELETE is the binding.
            object=method in ("GET", "HEAD"),
        )
        response = self._env.http.send(call)
        if response.status not in (200, 204, 206):
            raise response_error(response, call)
        return response

    def get(
        self,
        key: str,
        *,
        range: Range | None = None,  # noqa: A002
        if_match: str | None = None,
        if_none_match: str | None = None,
        uploaded_before: dt.datetime | None = None,
        uploaded_after: dt.datetime | None = None,
        version_id: str | None = None,
    ) -> ObjectBody:
        """The object with a streamed body; close it when done (or use ``with``).

        ``version_id`` reads that version instead of the current one (opngw ADR-0107).

        Raises :class:`ObjectNotFoundError` for a missing object,
        :class:`RangeNotSatisfiableError` (with the object's ``size``) for a range outside it,
        :class:`PreconditionFailedError` when ``if_match`` or ``uploaded_before`` does not hold
        and :class:`NotModifiedError` when ``if_none_match`` or ``uploaded_after`` does not
        (to the second; an entity tag condition wins over the date of its side, RFC 9110).
        """
        headers: dict[str, str] = {}
        if range is not None:
            try:
                headers["Range"] = range.header()
            except ValueError as error:
                raise invalid(self.name, str(error)) from None
        _conditions(headers, if_match, if_none_match, uploaded_before, uploaded_after)
        response = self._object("GET", key, headers, version_id=version_id)
        obj = object_from_headers(key, response.headers)
        return ObjectBody(**vars(obj), body=response.body)

    def head(self, key: str, *, version_id: str | None = None) -> Object:
        """The object's metadata; :class:`ObjectNotFoundError` for a missing object.

        ``version_id`` names a version (opngw ADR-0107); a missing one, or a delete marker, is
        :class:`ObjectNotFoundError` too.
        """
        response = self._object("HEAD", key, version_id=version_id)
        response.body.close()
        return object_from_headers(key, response.headers)

    def put(
        self,
        key: str,
        body: PutBody,
        *,
        http_metadata: HTTPMetadata | None = None,
        custom_metadata: dict[str, str] | None = None,
        size: int | None = None,
        if_match: str | None = None,
        if_none_match: str | None = None,
        uploaded_before: dt.datetime | None = None,
        uploaded_after: dt.datetime | None = None,
    ) -> Object:
        """Stores an object (at most 5 GiB).

        ``body`` is text (UTF-8), bytes, a binary file or an iterable of byte chunks; ``None``
        stores an empty object. A file or iterable streams: with ``size`` in one request,
        without it chunked (the proxy then stores a long body in parts of 8 MiB).

        Conditions on the object the upload replaces (R2's ``onlyIf``): ``if_match`` (``"*"``:
        an object exists), ``if_none_match`` (``"*"``: none exists), ``uploaded_before``,
        ``uploaded_after`` (an object must exist). When one does not hold, nothing is stored and
        :class:`PreconditionFailedError` is raised, also when the object changes meanwhile.
        """
        if size is not None and size < 0:
            raise invalid(self.name, "size must not be negative")
        meta = http_metadata or HTTPMetadata()
        headers = meta.headers()
        custom: dict[str, str] = {}
        total = 0
        for name, value in (custom_metadata or {}).items():
            if not _TOKEN.match(name):
                raise invalid(self.name, f"metadata name {name!r} is not an HTTP token")
            if not value.isascii() or not value.isprintable() or value != value.strip():
                raise invalid(
                    self.name,
                    f"metadata value of {name!r} is printable ASCII without surrounding spaces",
                )
            headers[_META_PREFIX + name.lower()] = value
            custom[name.lower()] = value
            total += len(name) + len(value)
        if total > MAX_METADATA:
            raise too_large(self.name, "custom metadata has at most 2 KiB of names and values")
        _conditions(headers, if_match, if_none_match, uploaded_before, uploaded_after)
        if body is None:
            body = b""
        if isinstance(body, io.BytesIO) and size is None:
            body = body.getvalue()[body.tell() :]
        response = self._object("PUT", key, headers, body, size)
        stored = decode_json(response, self.name)
        if not isinstance(stored, dict):
            stored = {}
        etag = str(stored.get("etag") or "").strip('"')
        return Object(
            key=str(stored.get("key") or key),
            size=int(stored.get("size") or 0),
            etag=etag,
            http_etag=f'"{etag}"',
            uploaded=dt.datetime.now(dt.timezone.utc),
            http_metadata=meta,
            custom_metadata=custom,
            version_id=stored.get("version_id") or response.headers.get("x-opngw-version-id"),
        )

    def delete(self, *keys: str) -> None:
        """Deletes objects; missing objects are not an error."""
        for key in keys:
            self._check_key(key)
        for key in keys:
            self._object("DELETE", key).body.read()

    def delete_version(self, key: str, version_id: str) -> None:
        """Removes one version of an object for good (opngw ADR-0107); the newest remaining
        version becomes current. A missing version is not an error."""
        self._object("DELETE", key, version_id=version_id).body.read()

    def list_versions(
        self,
        *,
        prefix: str | None = None,
        cursor: str | None = None,
        limit: int | None = None,
    ) -> VersionListing:
        """One page of every version and delete marker (opngw ADR-0107). ``limit`` (1–1000,
        default 1000) counts keys: a page ends after a key's last version. A bucket without
        versioning lists its objects with the version ``"null"``."""
        if limit is not None and not 1 <= limit <= 1000:
            raise invalid(self.name, "limit must be between 1 and 1000")
        query = {
            k: v
            for k, v in (
                ("prefix", prefix),
                ("cursor", cursor),
                ("limit", str(limit) if limit is not None else None),
            )
            if v
        }
        base = self._env.base_url(self.name, self._config.url)
        url = f"{base}/v1/buckets/{quote(self.name, safe='')}/versions"
        if query:
            url += "?" + urlencode(query)
        call = Call("GET", url, self.name)
        response = self._env.http.send(call)
        if response.status != 200:
            raise response_error(response, call)
        page = decode_json(response, self.name)
        versions = [
            ObjectVersion(
                key=str(v.get("key", "")),
                version_id=str(v.get("version_id", "")),
                latest=bool(v.get("latest")),
                delete_marker=bool(v.get("delete_marker")),
                size=int(v.get("size") or 0),
                etag=str(v["etag"]).strip('"') if v.get("etag") is not None else None,
                uploaded=_parse_iso(v.get("uploaded")),
            )
            for v in page.get("versions") or []
        ]
        return VersionListing(
            versions=versions,
            truncated=bool(page.get("truncated")),
            cursor=page.get("cursor") or None,
        )

    def list(
        self,
        *,
        prefix: str | None = None,
        delimiter: str | None = None,
        cursor: str | None = None,
        limit: int | None = None,
    ) -> Listing:
        """One page of objects (``limit`` 1–1000, default 1000); continue with ``cursor``."""
        if limit is not None and not 1 <= limit <= 1000:
            raise invalid(self.name, "limit must be between 1 and 1000")
        query = {
            k: v
            for k, v in (
                ("prefix", prefix),
                ("delimiter", delimiter),
                ("cursor", cursor),
                ("limit", str(limit) if limit is not None else None),
            )
            if v
        }
        base = self._env.base_url(self.name, self._config.url)
        url = f"{base}/v1/buckets/{quote(self.name, safe='')}/objects"
        if query:
            url += "?" + urlencode(query)
        call = Call("GET", url, self.name)
        response = self._env.http.send(call)
        if response.status != 200:
            raise response_error(response, call)
        page = decode_json(response, self.name)
        objects = []
        for o in page.get("objects") or []:
            etag = str(o.get("etag") or "").strip('"')
            objects.append(
                Object(
                    key=o.get("key", ""),
                    size=int(o.get("size") or 0),
                    etag=etag,
                    http_etag=f'"{etag}"',
                    uploaded=_parse_iso(o.get("uploaded")),
                )
            )
        return Listing(
            objects=objects,
            delimited_prefixes=list(page.get("prefixes") or []),
            truncated=bool(page.get("truncated")),
            cursor=page.get("cursor") or None,
        )

    def list_all(
        self,
        *,
        prefix: str | None = None,
        delimiter: str | None = None,
        cursor: str | None = None,
        limit: int | None = None,
    ) -> Iterator[Object]:
        """Every object, page by page (``limit`` per page), starting at ``cursor``."""
        while True:
            page = self.list(prefix=prefix, delimiter=delimiter, cursor=cursor, limit=limit)
            yield from page.objects
            if not page.truncated or not page.cursor:
                return
            cursor = page.cursor

    def __repr__(self) -> str:
        return f"Bucket({self.name!r})"
