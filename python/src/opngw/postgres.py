"""PostgreSQL bindings (kind ``postgres``), like Hyperdrive (opngw ADR-0083).

The binding hands your driver the connection through the pooling bindings proxy; no driver is
bundled::

    import psycopg
    db = env.postgres("db")
    with psycopg.connect(db.connection_string(), prepare_threshold=None) as conn:
        ...

The proxy pools by transaction: session state (``SET`` without ``LOCAL``, ``LISTEN``, advisory
locks across transactions, temporary tables) does not survive between transactions, and a client
that prepares named statements keeps its server connection for the rest of its session. With
psycopg 3, pass ``prepare_threshold=None`` to stay pooled.
"""

from __future__ import annotations

import json
import threading
from collections.abc import Mapping
from dataclasses import dataclass, field
from typing import TYPE_CHECKING, Any, Literal
from urllib.parse import quote, unquote, urlsplit

from ._errors import ConfigurationError, UnavailableError, invalid
from ._http import Call, decode_json, response_error

if TYPE_CHECKING:
    from ._env import BindingConfig, Env
    from .identity import Identity

__all__ = [
    "CLAIMS_SETTING",
    "ConnInfo",
    "Postgres",
    "Role",
    "claims_statement",
    "identity_claims",
    "parse_connection_string",
]

Role = Literal["app", "owner"]
"""``app``: the application role (row-level security applies). ``owner``: for migrations."""


@dataclass(frozen=True)
class ConnInfo:
    """Everything a PostgreSQL driver needs."""

    #: A ``postgres://`` URL (psycopg, asyncpg, SQLAlchemy with ``postgresql+psycopg://``).
    connection_string: str = field(repr=False)
    host: str
    port: int
    database: str
    user: str
    password: str = field(repr=False)

    def kwargs(self) -> dict[str, str | int]:
        """Keyword arguments in libpq's names (``psycopg.connect(**info.kwargs())``)."""
        return {
            "host": self.host,
            "port": self.port,
            "dbname": self.database,
            "user": self.user,
            "password": self.password,
            "sslmode": "disable",
        }


def parse_connection_string(connection_string: str) -> ConnInfo:
    """Reads a ``postgres://`` (or ``postgresql://``) URL into its parts."""
    try:
        parts = urlsplit(connection_string)
        port = parts.port
    except ValueError:
        raise invalid(None, "the port of the connection string is not a number") from None
    if parts.scheme not in ("postgres", "postgresql") or not parts.hostname:
        raise invalid(
            None, "not a PostgreSQL connection string (postgres://user:password@host:port/database)"
        )
    return ConnInfo(
        connection_string=connection_string,
        host=parts.hostname,
        port=port or 5432,
        database=unquote(parts.path.removeprefix("/")),
        user=unquote(parts.username or ""),
        password=unquote(parts.password or ""),
    )


def _conn_info(
    host: str, port: int | None, database: str, user: str, password: str, given: str | None
) -> ConnInfo:
    """Keeps the proxy's connection string when it reads back to the same values (it may carry
    parameters of its own); builds a correctly escaped one otherwise."""
    port = port or 5432
    if given:
        try:
            parsed = parse_connection_string(given)
        except ValueError:
            parsed = None
        if parsed and (parsed.host, parsed.database, parsed.user, parsed.password) == (
            host,
            database,
            user,
            password,
        ):
            return ConnInfo(given, host, port, database, user, password)
    netloc = f"[{host}]" if ":" in host else host
    # The environment's network is private; the proxy answers SSLRequest with N.
    url = (
        f"postgres://{quote(user, safe='')}:{quote(password, safe='')}@{netloc}:{port}"
        f"/{quote(database, safe='')}?sslmode=disable"
    )
    return ConnInfo(url, host, port, database, user, password)


class Postgres:
    """A PostgreSQL binding. Safe for concurrent use; answers are kept per role."""

    def __init__(self, env: Env, name: str, config: BindingConfig) -> None:
        self._env = env
        self.name = name
        self._config = config
        self._password = config.password or env.getenv(password_variable(name)) or None
        self._lock = threading.Lock()
        self._cache: dict[str, ConnInfo] = {}
        if config.connection_string:
            try:
                info = parse_connection_string(config.connection_string)
            except ValueError as error:
                raise ConfigurationError(str(error), code="invalid", binding=name) from None
            self._cache = {"app": info, "owner": info}

    def connection_string(self, role: Role = "app") -> str:
        """The role's connection string."""
        return self.info(role).connection_string

    def info(self, role: Role = "app") -> ConnInfo:
        """The connection values of a role.

        For the application role they come from the environment without a call when
        ``OPNGW_BINDINGS`` describes the entry and ``OPNGW_BINDING_<NAME>_PASSWORD`` is set
        (always so for an application's own instance); otherwise, and for the owner role, from
        the proxy (``GET /v1/postgres/{name}?role=``).
        """
        if role not in ("app", "owner"):
            raise invalid(self.name, f"role is app or owner, not {role!r}")
        with self._lock:
            cached = self._cache.get(role)
        if cached is not None:
            return cached
        c = self._config
        if role == "app" and c.host and c.database and c.user and self._password:
            info = _conn_info(c.host, c.port, c.database, c.user, self._password, None)
        else:
            info = self._fetch(role)
        with self._lock:
            self._cache[role] = info
        return info

    def _fetch(self, role: str) -> ConnInfo:
        base = self._env.base_url(self.name, self._config.url)
        call = Call("GET", f"{base}/v1/postgres/{quote(self.name, safe='')}?role={role}", self.name)
        response = self._env.http.send(call)
        if response.status != 200:
            raise response_error(response, call)
        body = decode_json(response, self.name)
        if not isinstance(body, dict):
            body = {}
        host, database, user = body.get("host"), body.get("database"), body.get("user")
        given = body.get("connection_string")
        if not (host and database and user):
            try:
                return parse_connection_string(str(given or ""))
            except ValueError:
                raise UnavailableError(
                    "the proxy's answer has no usable connection values",
                    code="unavailable",
                    binding=self.name,
                ) from None
        try:
            port = int(body.get("port") or 5432)
        except (TypeError, ValueError):
            port = 5432
        return _conn_info(
            str(host), port, str(database), str(user), str(body.get("password") or ""), given
        )

    def __repr__(self) -> str:
        return f"Postgres({self.name!r})"


def password_variable(name: str) -> str:
    """The variable of a PostgreSQL entry's password: ``OPNGW_BINDING_<NAME>_PASSWORD``."""
    return "OPNGW_BINDING_" + name.replace("-", "_").replace(".", "_").upper() + "_PASSWORD"


# --- claims for row-level security (opngw ADR-0129) ---------------------------------------------

#: The setting that carries the claims (``auth.uid()``, ``auth.role()`` and ``auth.jwt()``).
CLAIMS_SETTING = "request.jwt.claims"
_CLAIMS_SQL = {
    "numeric": "SELECT set_config('request.jwt.claims', $1, true)",
    "format": "SELECT set_config('request.jwt.claims', %s, true)",
}


def identity_claims(identity: Identity) -> dict[str, Any]:
    """The claims of an identity :func:`verify_identity` returned: ``sub``,
    ``role: "authenticated"``, ``auth_method``, ``scopes``, ``permissions``, and ``iss``,
    ``tenant``, ``organization``, ``key_id`` and ``client_id`` when the identity has them. Never
    build claims from the unverified header."""
    claims: dict[str, Any] = {"sub": identity.subject, "role": "authenticated"}
    if identity.issuer:
        claims["iss"] = identity.issuer
    claims["auth_method"] = identity.auth_method
    if identity.tenant:
        claims["tenant"] = identity.tenant
    if identity.organization:
        claims["organization"] = identity.organization
    claims["scopes"] = list(identity.scopes)
    claims["permissions"] = list(identity.permissions)
    if identity.key_id:
        claims["key_id"] = identity.key_id
    if identity.client_id:
        claims["client_id"] = identity.client_id
    return claims


def claims_statement(
    claims: Mapping[str, Any], paramstyle: Literal["numeric", "format"] = "numeric"
) -> tuple[str, list[str]]:
    """``SELECT set_config('request.jwt.claims', $1, true)`` and its parameter, the claims as JSON
    text: run it first in a transaction, then its queries see the claims (local to the
    transaction, safe with the proxy's pool). ``paramstyle`` ``"numeric"`` (``$1``, asyncpg) or
    ``"format"`` (``%s``, psycopg)::

        with conn.transaction():  # psycopg
            conn.execute(*claims_statement(identity_claims(identity), "format"))
            rows = conn.execute("select * from orders").fetchall()

    Raises :class:`InvalidRequestError` when ``claims`` is not a mapping and :class:`ValueError`
    for another ``paramstyle``."""
    sql = _CLAIMS_SQL.get(paramstyle)
    if sql is None:
        raise ValueError(f"paramstyle {paramstyle!r}: numeric or format")
    if not isinstance(claims, Mapping):
        raise invalid(None, "claims are a JSON object")
    return sql, [json.dumps(dict(claims), separators=(",", ":"), ensure_ascii=False)]
