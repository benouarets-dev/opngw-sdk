"""The Durable Object client (opngw ADR-0091, ADR-0121 §6), for classes in isolates and in class
hosts alike: ids computed from the namespace's ``unique_key`` as workerd computes them, and stubs
whose ``fetch`` and RPC calls go through the bindings proxy (``/v1/objects/{binding}/{id}/…``)::

    counters = env.durable_object("counters")
    stub = counters.get_by_name("lobby")
    n = stub.call("increment", 1)      # or stub.increment(1)
"""

from __future__ import annotations

import contextvars
import hashlib
import hmac
import json as jsonlib
import os
from collections.abc import Mapping
from typing import TYPE_CHECKING, Any
from urllib.parse import quote, urlsplit

from ._errors import ConfigurationError, ObjectError, invalid
from ._http import ERROR_HEADER, Call, response_error
from ._rpcvalue import UNDEFINED, decode_value, encode_value
from .service import RequestContent, ServiceResponse

if TYPE_CHECKING:
    from ._env import BindingConfig, Env

__all__ = ["DurableObjectId", "DurableObjectNamespace", "DurableObjectStub", "object_chain"]

_FAILURES = frozenset(
    [
        "binding_not_found",
        "wrong_kind",
        "unknown_call",
        "invalid",
        "unavailable",
        "timeout",
        "overloaded",
    ]
)

#: The chain of the object event the current code runs in (``x-opngw-object-chain``, ADR-0121
#: §3); class hosts set it, stubs send it.
object_chain: contextvars.ContextVar[str | None] = contextvars.ContextVar(
    "opngw_object_chain", default=None
)


def encode_object_name(name: str) -> str:
    """Percent-encodes every UTF-8 byte outside RFC 3986's unreserved characters."""
    return quote(name, safe="-._~")


class DurableObjectId:
    """An object's id: 64 lowercase hex digits (``str(id)``), and the name it was made from."""

    def __init__(self, hex_id: str, name: str | None = None) -> None:
        self._hex = hex_id
        self.name = name

    def __str__(self) -> str:
        return self._hex

    def __repr__(self) -> str:
        return f"DurableObjectId({self._hex!r}, name={self.name!r})"

    def __eq__(self, other: object) -> bool:
        return isinstance(other, DurableObjectId) and other._hex == self._hex

    def __hash__(self) -> int:
        return hash(self._hex)

    def equals(self, other: DurableObjectId) -> bool:
        return self == other


class DurableObjectNamespace:
    """The client of a Durable Object namespace. Safe for concurrent use. Location hints and
    jurisdictions are accepted and ignored."""

    def __init__(self, env: Env, name: str, config: BindingConfig) -> None:
        if not config.unique_key:
            raise ConfigurationError(
                "OPNGW_BINDINGS has no unique_key for this namespace (the runner's agent is "
                "older than 0.1.6)",
                code="not_configured",
                binding=name,
            )
        self._env = env
        self._override = config.url
        self.name = name
        self.class_name = config.class_name
        self.component = config.component
        self.runtime = config.runtime
        self.unique_key = config.unique_key
        self._key = hashlib.sha256(config.unique_key.encode()).digest()

    def _mac(self, data: bytes) -> bytes:
        return hmac.new(self._key, data, hashlib.sha256).digest()[:16]

    def _id_of(self, first: bytes, name: str | None = None) -> DurableObjectId:
        return DurableObjectId((first + self._mac(first)).hex(), name)

    def id_from_name(self, name: str) -> DurableObjectId:
        """The id of the object with that name, the same workerd computes."""
        return self._id_of(self._mac(name.encode()), name)

    def new_unique_id(self, **_options: Any) -> DurableObjectId:
        """The id of a new object: 16 random bytes and their check."""
        return self._id_of(os.urandom(16))

    def id_from_string(self, hex_id: str) -> DurableObjectId:
        """Parses an id's hex form and checks that it belongs to this namespace."""
        text = hex_id.lower()
        try:
            raw = bytes.fromhex(text)
        except ValueError:
            raw = b""
        if len(raw) != 32:
            raise invalid(self.name, "an object id is 64 hex digits")
        if not hmac.compare_digest(raw[16:], self._mac(raw[:16])):
            raise invalid(self.name, "the id does not belong to this namespace")
        return DurableObjectId(text)

    def get(self, object_id: DurableObjectId, **_options: Any) -> DurableObjectStub:
        """The stub of the object with that id. It makes no call."""
        return DurableObjectStub(self, object_id)

    def get_by_name(self, name: str, **options: Any) -> DurableObjectStub:
        """``get(id_from_name(name))``."""
        return self.get(self.id_from_name(name), **options)

    def endpoint(self, object_id: DurableObjectId) -> str:
        """The proxy's URL of an object, ``/v1/objects/{binding}/{id}``: the root of its routes."""
        base = self._env.base_url(self.name, self._override)
        return f"{base}/v1/objects/{quote(self.name, safe='')}/{object_id}"

    def headers(self, object_id: DurableObjectId) -> dict[str, str]:
        """The headers of a call to an object: its name and the current event's chain."""
        out: dict[str, str] = {}
        if object_id.name is not None:
            out["x-opngw-object-name"] = encode_object_name(object_id.name)
        chain = object_chain.get()
        if chain:
            out["x-opngw-object-chain"] = chain
        return out

    def call(self, object_id: DurableObjectId, method: str, args: tuple[Any, ...]) -> Any:
        """An RPC call: the decoded result, or :class:`ObjectError` with the remote name."""
        body = jsonlib.dumps(
            {"args": [encode_value(a) for a in args]}, separators=(",", ":"), ensure_ascii=False
        ).encode()
        headers = {"Content-Type": "application/json", **self.headers(object_id)}
        url = f"{self.endpoint(object_id)}/rpc/{quote(method, safe='')}"
        call = Call("POST", url, self.name, headers, body, len(body))
        response = self._env.http.send(call)
        if response.status != 200:
            raise response_error(response, call)
        answer = response.json()
        if not isinstance(answer, dict):
            answer = {}
        exception = answer.get("exception")
        if isinstance(exception, dict):
            name = exception.get("name")
            message = exception.get("message")
            raise ObjectError(
                name if isinstance(name, str) and name else "Error",
                message if isinstance(message, str) else "",
            )
        if "result" not in answer:
            return UNDEFINED
        return decode_value(answer["result"])

    def fetch(
        self,
        object_id: DurableObjectId,
        url: str,
        *,
        method: str = "GET",
        headers: Mapping[str, str] | None = None,
        body: RequestContent = None,
        json: Any = None,
        length: int | None = None,
    ) -> ServiceResponse:
        """The object's ``fetch``: the URL's path and query route it, the whole URL reaches the
        object. The object's answers come back as they are; failures of the call raise."""
        parts = urlsplit(url)
        path = parts.path or "/"
        if not path.startswith("/"):
            path = "/" + path
        query = f"?{parts.query}" if parts.query else ""
        target = f"{self.endpoint(object_id)}/fetch{path}{query}"
        out = dict(headers or {})
        content: Any = body.encode() if isinstance(body, str) else body
        if json is not None:
            content = jsonlib.dumps(json, separators=(",", ":"), ensure_ascii=False).encode()
            if not any(k.lower() == "content-type" for k in out):
                out["Content-Type"] = "application/json"
        full = url if parts.scheme else f"http://{self.name}{path}{query}"
        out["x-opngw-object-url"] = full
        out.update(self.headers(object_id))
        call = Call(method.upper(), target, self.name, out, content, length)
        response = self._env.http.send(call)
        if response.headers.get(ERROR_HEADER) in _FAILURES:
            raise response_error(response, call)
        return ServiceResponse(response.status, response.headers, response.body)

    def __repr__(self) -> str:
        return f"DurableObjectNamespace({self.name!r})"


class DurableObjectStub:
    """One object: ``id``, ``name``, ``fetch(url, …)``, ``call(method, *args)`` and the object's
    methods as attributes (``stub.increment(1)``)."""

    def __init__(self, namespace: DurableObjectNamespace, object_id: DurableObjectId) -> None:
        self.namespace = namespace
        self.id = object_id
        self.name = object_id.name

    def call(self, method: str, *args: Any) -> Any:
        """Calls the object's method; raises :class:`ObjectError` when it raised."""
        return self.namespace.call(self.id, method, args)

    def fetch(self, url: str, **kwargs: Any) -> ServiceResponse:
        """Sends a request to the object's ``fetch``; see :meth:`DurableObjectNamespace.fetch`."""
        return self.namespace.fetch(self.id, url, **kwargs)

    def __getattr__(self, method: str) -> Any:
        if method.startswith("__"):
            raise AttributeError(method)
        return lambda *args: self.call(method, *args)

    def __repr__(self) -> str:
        return f"DurableObjectStub({self.namespace.name!r}, {self.id})"
