"""Component discovery from ``OPNGW_COMPONENTS`` (opngw ADR-0162 §1).

The runner names the environment's other components, reachable inside its private network::

    api = opngw.component("api")
    httpx.get(f"{api.url}/health")
    grpc.insecure_channel(opngw.component("rpc").address)

The names resolve only inside that network, never from a browser.
"""

from __future__ import annotations

import json
import os
from dataclasses import dataclass
from typing import Any

from ._errors import ConfigurationError

_VARIABLE = "OPNGW_COMPONENTS"


@dataclass(frozen=True)
class Component:
    """One component of the environment's private network."""

    host: str
    """Host name inside the private network, e.g. ``api``."""
    port: int
    """Port the component listens on."""
    protocol: str
    """``http``, ``http2``, ``grpc`` or ``tcp``."""
    url: str | None = None
    """Base URL (``http://api:8080``, ``https://api:8080`` with TLS); ``None`` for ``tcp``."""
    tls: bool = False
    """Whether the component serves mTLS (``components.<c>.mtls``, opngw ADR-0162 §3): call it
    with :func:`opngw.mtls_client_context`."""

    @property
    def address(self) -> str:
        """``host:port``, e.g. the target of a gRPC channel."""
        return f"{self.host}:{self.port}"


def _invalid(message: str) -> ConfigurationError:
    return ConfigurationError(f"{_VARIABLE}: {message}", code="invalid")


def _entry(name: str, value: Any) -> Component:
    if not isinstance(value, dict):
        raise _invalid(f"component {name} is not an object")
    host, port = value.get("host"), value.get("port")
    protocol, url = value.get("protocol"), value.get("url")
    if not isinstance(host, str) or not host:
        raise _invalid(f"component {name} has no host")
    if not isinstance(port, int) or isinstance(port, bool) or not 1 <= port <= 65535:
        raise _invalid(f"component {name} has no valid port")
    if not isinstance(protocol, str) or not protocol:
        raise _invalid(f"component {name} has no protocol")
    if url is not None and not isinstance(url, str):
        raise _invalid(f"component {name} has a url that is not a string")
    tls = value.get("tls")
    if tls is not None and not isinstance(tls, bool):
        raise _invalid(f"component {name} has a tls that is not a boolean")
    return Component(host=host, port=port, protocol=protocol, url=url or None, tls=tls is True)


def parse_components(text: str | None) -> dict[str, Component]:
    """Parses ``OPNGW_COMPONENTS``: ``{"version": 1, "components": {"<name>": {…}}}``.

    Missing or empty text means no components; unknown fields are ignored. Malformed JSON and a
    version newer than 1 raise :class:`ConfigurationError`.
    """
    if text is None or not text.strip():
        return {}
    try:
        raw = json.loads(text)
    except ValueError:
        raise _invalid("not valid JSON") from None
    if not isinstance(raw, dict):
        raise _invalid("must be a JSON object")
    version = raw.get("version")
    if version is not None:
        if not isinstance(version, int) or isinstance(version, bool):
            raise _invalid("version must be an integer")
        if version > 1:
            raise _invalid(f"version {version} is newer than this SDK understands (1)")
    entries = raw.get("components")
    if entries is None:
        return {}
    if not isinstance(entries, dict):
        raise _invalid("components must be a JSON object")
    return {name: _entry(name, value) for name, value in entries.items()}


def components() -> dict[str, Component]:
    """The components the runner names in ``OPNGW_COMPONENTS``; none where it is unset."""
    return parse_components(os.environ.get(_VARIABLE))


def component(name: str) -> Component:
    """The component of that name; raises :class:`ConfigurationError` if it is unknown."""
    found = components()
    if name not in found:
        names = ", ".join(sorted(found))
        hint = f"components: {names}" if names else f"{_VARIABLE} is not set"
        raise ConfigurationError(
            f"{_VARIABLE}: no component {name} ({hint})", code="component_not_found"
        )
    return found[name]
