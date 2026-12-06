"""The environment's bindings: ``OPNGW_BINDINGS_URL`` and ``OPNGW_BINDINGS`` (opngw ADR-0083)."""

from __future__ import annotations

import json
import os
import threading
from collections.abc import Callable, Mapping
from dataclasses import dataclass, field
from typing import TYPE_CHECKING, Any, Literal, TypeVar, cast

from ._errors import BindingNotFoundError, ConfigurationError, WrongKindError
from ._http import Call, HTTPClient, decode_json, response_error
from .analytics_engine import AnalyticsEngineDataset
from .browser import Browser
from .bucket import Bucket
from .durable_object import DurableObjectNamespace
from .email_binding import EmailBinding
from .images import ImagesBinding
from .kv import KV
from .media import MediaBinding
from .postgres import Postgres, password_variable
from .queue import Queue
from .realtime import RealtimeBinding
from .service import Service
from .sqlite import SQLite
from .stream import StreamBinding
from .vectorize import VectorizeIndex
from .workflow_binding import WorkflowBinding

if TYPE_CHECKING:
    from .aio import AsyncEnv

__all__ = [
    "KINDS",
    "BindingConfig",
    "Env",
    "Kind",
    "from_env",
    "parse_bindings",
    "password_variable",
]

Kind = Literal[
    "sqlite",
    "bucket",
    "postgres",
    "service",
    "kv",
    "queue",
    "workflow",
    "durable_object",
    "email",
    "vectorize",
    "images",
    "browser",
    "stream",
    "media",
    "realtime",
    "analytics_engine",
]
"""The kind of a binding. Other strings may come from a newer runner."""

KINDS: tuple[str, ...] = (
    "sqlite",
    "bucket",
    "postgres",
    "service",
    "kv",
    "queue",
    "workflow",
    "durable_object",
    "email",
    "vectorize",
    "images",
    "browser",
    "stream",
    "media",
    "realtime",
    "analytics_engine",
)

_B = TypeVar("_B")


@dataclass(frozen=True)
class BindingConfig:
    """How one binding is reached: an entry of ``OPNGW_BINDINGS``.

    ``kind`` alone uses the bindings RPC, which is what the runner injects. The other fields are
    for local development and tests; their JSON names are those of the TypeScript and Go SDKs,
    so one local configuration serves all of them.
    """

    kind: str
    #: Overrides the bindings RPC endpoint (``OPNGW_BINDINGS_URL``) for this binding.
    url: str | None = None
    # PostgreSQL: the application role's values, which OPNGW_BINDINGS carries for PostgreSQL
    # entries; the password comes from OPNGW_BINDING_<NAME>_PASSWORD.
    host: str | None = None
    port: int | None = None
    database: str | None = None
    user: str | None = None
    password: str | None = field(default=None, repr=False)
    #: A PostgreSQL server reached directly (``postgres://user:password@host:port/database``).
    connection_string: str | None = field(default=None, repr=False)
    #: A database node's SQLite query API reached directly (ADR-0064) with its bearer token.
    query_url: str | None = None
    token: str | None = field(default=None, repr=False)
    #: A service binding to a server reached directly (``http://localhost:8081``).
    target: str | None = None
    # A Durable Object namespace: its class, its component, where it runs ("isolate" or
    # "container") and its storage key, from which ids are computed (ADR-0121 §6).
    class_name: str | None = None
    component: str | None = None
    runtime: str | None = None
    unique_key: str | None = None
    #: The workflow component a workflow binding starts instances of.
    workflow: str | None = None
    #: An Analytics Engine binding's dataset (ADR-0140).
    dataset: str | None = None
    # Local targets for development and tests: a SQLite file (":memory:" for an in-memory
    # database), an in-memory bucket, KV namespace or queue; served by opngw.dev.
    file: str | None = None
    memory: bool = False

    @classmethod
    def from_json(cls, name: str, value: object) -> BindingConfig:
        """Reads one entry of ``OPNGW_BINDINGS`` (or of ``GET /v1/bindings``)."""
        if not isinstance(value, dict) or not isinstance(value.get("kind"), str):
            raise ConfigurationError(
                "OPNGW_BINDINGS: the entry has no kind or is not valid",
                code="invalid",
                binding=name,
            )
        v = cast(dict[str, Any], value)

        def text(key: str) -> str | None:
            x = v.get(key)
            return x if isinstance(x, str) and x != "" else None

        port = v.get("port")
        return cls(
            kind=v["kind"],
            url=text("url"),
            host=text("host"),
            port=port if isinstance(port, int) and not isinstance(port, bool) else None,
            database=text("database"),
            user=text("user"),
            connection_string=text("connectionString"),
            query_url=text("queryUrl"),
            token=text("token"),
            target=text("target"),
            class_name=text("class_name"),
            component=text("component"),
            runtime=text("runtime"),
            unique_key=text("unique_key"),
            workflow=text("workflow"),
            dataset=text("dataset"),
            file=text("file"),
            memory=v.get("memory") is True,
        )


def parse_bindings(text: str) -> dict[str, BindingConfig]:
    """Parses the value of ``OPNGW_BINDINGS``: ``{"<name>": {"kind": …}, …}``."""
    try:
        raw = json.loads(text)
    except ValueError:
        raw = None
    if not isinstance(raw, dict):
        raise ConfigurationError("OPNGW_BINDINGS is not a JSON object", code="invalid")
    return {name: BindingConfig.from_json(name, value) for name, value in raw.items()}


class Env:
    """The bindings of an environment. Safe for concurrent use; bindings are built on first use.

    >>> env = opngw.from_env()          # OPNGW_BINDINGS_URL, OPNGW_BINDINGS
    >>> cache = env.sqlite("cache")     # like D1
    """

    def __init__(
        self,
        *,
        url: str | None = None,
        bindings: Mapping[str, BindingConfig | Mapping[str, Any]] | None = None,
        environ: Mapping[str, str] | None = None,
        timeout: float | None = None,
    ) -> None:
        """Builds the bindings from ``environ`` (default ``os.environ``) and ``bindings``.

        ``url`` overrides ``OPNGW_BINDINGS_URL``; ``bindings`` add to (and override) the entries
        of ``OPNGW_BINDINGS``, as :class:`BindingConfig` or as their JSON form. ``timeout`` (in
        seconds) bounds every network operation of a call; default none (bodies stream).
        """
        self._environ: Mapping[str, str] = os.environ if environ is None else environ
        self._url = url or self._environ.get("OPNGW_BINDINGS_URL") or None
        self._lock = threading.Lock()
        self._configs: dict[str, BindingConfig] = {}
        self._bindings: dict[str, object] = {}
        self.http = HTTPClient(timeout)
        text = self._environ.get("OPNGW_BINDINGS", "")
        if text.strip():
            self._configs.update(parse_bindings(text))
        for name, config in (bindings or {}).items():
            self._configs[name] = (
                config
                if isinstance(config, BindingConfig)
                else BindingConfig.from_json(name, dict(config))
            )

    # --- configuration -----------------------------------------------------------------------

    @property
    def url(self) -> str | None:
        """The bindings RPC endpoint."""
        return self._url

    def names(self) -> list[str]:
        """The names of the configured bindings, sorted."""
        with self._lock:
            return sorted(self._configs)

    def kind(self, name: str) -> str | None:
        """The kind of a binding, ``None`` when there is none of that name."""
        with self._lock:
            config = self._configs.get(name)
        return config.kind if config else None

    def config(self, name: str) -> BindingConfig | None:
        """The configuration of a binding, ``None`` when there is none of that name."""
        with self._lock:
            return self._configs.get(name)

    def getenv(self, name: str) -> str | None:
        return self._environ.get(name)

    def discover(self) -> None:
        """Asks the proxy for its bindings (``GET /v1/bindings``) and adds those not configured.

        Useful where ``OPNGW_BINDINGS`` is missing; an application's own PostgreSQL instance is
        only in ``OPNGW_BINDINGS``, never in the answer.
        """
        call = Call("GET", self.base_url(None, None) + "/v1/bindings")
        response = self.http.send(call)
        if response.status != 200:
            raise response_error(response, call)
        listing = decode_json(response, None)
        found = listing.get("bindings") if isinstance(listing, dict) else None
        if not isinstance(found, dict):
            return
        parsed = {name: BindingConfig.from_json(name, value) for name, value in found.items()}
        with self._lock:
            for name, config in parsed.items():
                self._configs.setdefault(name, config)

    def base_url(self, name: str | None, override: str | None) -> str:
        """The RPC endpoint of a binding, without a trailing slash."""
        url = override or self._url
        if not url:
            raise ConfigurationError(
                "OPNGW_BINDINGS_URL is not set; outside opngw, configure the binding locally "
                "(bindings= or an OPNGW_BINDINGS entry with connectionString, queryUrl or target)",
                code="not_configured",
                binding=name,
            )
        return url.rstrip("/")

    def close(self) -> None:
        """Closes idle connections."""
        self.http.close()

    def __enter__(self) -> Env:
        return self

    def __exit__(self, *_: object) -> None:
        self.close()

    # --- bindings ----------------------------------------------------------------------------

    def _binding(self, name: str, kind: str, build: Callable[[BindingConfig], _B]) -> _B:
        with self._lock:
            config = self._configs.get(name)
            cached = self._bindings.get(name)
            known = sorted(self._configs)
        if config is None:
            message = (
                "no binding of that name; this environment has " + ", ".join(known)
                if known
                else "no binding of that name; this environment has no bindings "
                "(OPNGW_BINDINGS is not set)"
            )
            raise BindingNotFoundError(message, code="binding_not_found", binding=name)
        if config.kind != kind:
            raise WrongKindError(
                f"it is a {config.kind} binding, not {kind}", code="wrong_kind", binding=name
            )
        if cached is not None:
            return cast(_B, cached)
        if config.file or config.memory:
            from .dev import _serve_local  # noqa: PLC0415 (the dev runtime, loaded on demand)

            try:
                config = _serve_local(name, config)
            except ValueError as error:
                raise ConfigurationError(str(error), code="unsupported", binding=name) from None
        built = build(config)
        with self._lock:
            return cast(_B, self._bindings.setdefault(name, built))

    def sqlite(self, name: str) -> SQLite:
        """The SQLite binding of that name (like D1)."""
        return self._binding(name, "sqlite", lambda c: SQLite(self, name, c))

    def bucket(self, name: str) -> Bucket:
        """The bucket binding of that name (like R2)."""
        return self._binding(name, "bucket", lambda c: Bucket(self, name, c))

    def postgres(self, name: str) -> Postgres:
        """The PostgreSQL binding of that name (like Hyperdrive)."""
        return self._binding(name, "postgres", lambda c: Postgres(self, name, c))

    def kv(self, name: str) -> KV:
        """The KV namespace of that name (like Workers KV)."""
        return self._binding(name, "kv", lambda c: KV(self, name, c))

    def queue(self, name: str) -> Queue:
        """The queue of that name (like Cloudflare Queues)."""
        return self._binding(name, "queue", lambda c: Queue(self, name, c))

    def workflow(self, name: str) -> WorkflowBinding:
        """The workflow binding of that name (like a Cloudflare Workflows binding)."""
        return self._binding(name, "workflow", lambda c: WorkflowBinding(self, name, c))

    def email(self, name: str) -> EmailBinding:
        """The email binding of that name (like Cloudflare's ``send_email`` binding)."""
        return self._binding(name, "email", lambda c: EmailBinding(self, name, c))

    def vectorize(self, name: str) -> VectorizeIndex:
        """The vector index of that name (like a Cloudflare Vectorize binding, ADR-0126)."""
        return self._binding(name, "vectorize", lambda c: VectorizeIndex(self, name, c))

    def images(self, name: str) -> ImagesBinding:
        """The images binding of that name (like Cloudflare's ``images`` binding, ADR-0131)."""
        return self._binding(name, "images", lambda c: ImagesBinding(self, name, c))

    def browser(self, name: str) -> Browser:
        """The headless browser of that name (like Cloudflare's browser binding, ADR-0130)."""
        return self._binding(name, "browser", lambda c: Browser(self, name, c))

    def stream(self, name: str) -> StreamBinding:
        """The stream binding of that name (like Cloudflare's ``stream`` binding, ADR-0131 §7)."""
        return self._binding(name, "stream", lambda c: StreamBinding(self, name, c))

    def realtime(self, name: str) -> RealtimeBinding:
        """The realtime binding of that name (ADR-0156 §4): TURN, SFU calls and meetings."""
        return self._binding(name, "realtime", lambda c: RealtimeBinding(self, name, c))

    def analytics_engine(self, name: str) -> AnalyticsEngineDataset:
        """The Analytics Engine dataset binding of that name (ADR-0140), like Cloudflare's
        ``analytics_engine_datasets``."""
        return self._binding(
            name, "analytics_engine", lambda c: AnalyticsEngineDataset(self, name, c)
        )

    def media(self, name: str) -> MediaBinding:
        """The media binding of that name (like Cloudflare's ``media`` binding, ADR-0131 §7)."""
        return self._binding(name, "media", lambda c: MediaBinding(self, name, c))

    def service(self, name: str) -> Service:
        """The service binding of that name (like a Workers service binding)."""
        return self._binding(name, "service", lambda c: Service(self, name, c))

    def durable_object(self, name: str) -> DurableObjectNamespace:
        """The Durable Object namespace of that name (ADR-0091, ADR-0121), whether its class
        runs in an isolate or in a class host. Raises :class:`ConfigurationError` when
        ``OPNGW_BINDINGS`` has no ``unique_key`` for it."""
        return self._binding(
            name, "durable_object", lambda c: DurableObjectNamespace(self, name, c)
        )

    @property
    def aio(self) -> AsyncEnv:
        """The same bindings with ``async`` methods (see :mod:`opngw.aio`)."""
        from .aio import AsyncEnv  # noqa: PLC0415  # aio builds on this module

        return AsyncEnv(self)


def from_env(*, timeout: float | None = None) -> Env:
    """The environment's bindings from ``OPNGW_BINDINGS_URL`` and ``OPNGW_BINDINGS``.

    It makes no call; a binding that is not there fails when it is asked for.
    """
    return Env(timeout=timeout)
