"""Service bindings (kind ``service``), like a Workers service binding (opngw ADR-0087).

An HTTP request to another application's component of the same tenant, without a public route.
It goes through the bindings proxy (``ANY /v1/service/{name}/{path}``) to a ready instance of the
target, which sees ``host: <component>`` and ``x-opngw-caller: <application id>/<environment>``::

    payments = env.service("payments")
    with payments.fetch("http://payments/charges", method="POST", json={"amount": 7}) as res:
        res.status, res.json()
"""

from __future__ import annotations

import json as jsonlib
from collections.abc import Iterable, Mapping
from dataclasses import dataclass
from typing import IO, TYPE_CHECKING, Any
from urllib.parse import quote, urlsplit

from ._errors import ConfigurationError
from ._http import ERROR_HEADER, Body, Call, Headers, response_error

if TYPE_CHECKING:
    from ._env import BindingConfig, Env

__all__ = ["Service", "ServiceResponse"]

#: Codes only the proxy answers on a service call; every other answer is the target's.
_FAILURES = frozenset(
    ["binding_not_found", "wrong_kind", "unknown_call", "invalid", "unavailable", "timeout"]
)

RequestContent = str | bytes | bytearray | memoryview | IO[bytes] | Iterable[bytes] | None


@dataclass
class ServiceResponse:
    """The target's answer, with a streamed body; close it, or use ``with``."""

    status: int
    headers: Headers
    body: Body

    def read(self) -> bytes:
        return self.body.read()

    def text(self, encoding: str = "utf-8") -> str:
        return self.body.read().decode(encoding)

    def json(self) -> Any:
        return jsonlib.loads(self.body.read())

    def close(self) -> None:
        self.body.close()

    def __enter__(self) -> ServiceResponse:
        return self

    def __exit__(self, *_: object) -> None:
        self.close()


class Service:
    """A service binding. Safe for concurrent use."""

    def __init__(self, env: Env, name: str, config: BindingConfig) -> None:
        self._env = env
        self.name = name
        self._target: str | None = None
        self._override = config.url
        if config.target:
            parts = urlsplit(config.target)
            if parts.scheme not in ("http", "https") or not parts.netloc:
                raise ConfigurationError(
                    "the service binding's target is not an absolute URL",
                    code="invalid",
                    binding=name,
                )
            self._target = config.target.rstrip("/")

    def fetch(
        self,
        url: str,
        *,
        method: str = "GET",
        headers: Mapping[str, str] | None = None,
        body: RequestContent = None,
        json: Any = None,
        length: int | None = None,
    ) -> ServiceResponse:
        """Sends a request to the bound component and returns its answer.

        Only the path and query of ``url`` count (``http://payments/charges`` is the usual
        form; a bare ``/charges`` works too). ``body`` is text, bytes, a binary file or an
        iterable of chunks (streamed; ``length`` sets its content-length), ``json`` a value to
        send as JSON. Redirects are not followed. The target's answers, error statuses included,
        come back as they are; failures of the binding itself raise
        :class:`BindingNotFoundError`, :class:`WrongKindError`, or :class:`UnavailableError`
        when no instance of the target became ready within 30 s or the proxy was not reached.
        """
        parts = urlsplit(url)
        path = parts.path or "/"
        if not path.startswith("/"):
            path = "/" + path
        query = f"?{parts.query}" if parts.query else ""
        if self._target:
            target = self._target + path + query
        else:
            base = self._env.base_url(self.name, self._override)
            target = f"{base}/v1/service/{quote(self.name, safe='')}{path}{query}"
        out_headers = dict(headers or {})
        content: Any = body.encode() if isinstance(body, str) else body
        if json is not None:
            content = jsonlib.dumps(json, separators=(",", ":"), ensure_ascii=False).encode()
            if not any(k.lower() == "content-type" for k in out_headers):
                out_headers["Content-Type"] = "application/json"
        call = Call(method.upper(), target, self.name, out_headers, content, length)
        response = self._env.http.send(call)
        if self._target is None and response.headers.get(ERROR_HEADER) in _FAILURES:
            raise response_error(response, call)
        return ServiceResponse(response.status, response.headers, response.body)

    def __repr__(self) -> str:
        return f"Service({self.name!r})"
