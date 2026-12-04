"""The signed identity header ``X-Opngw-Identity`` (opngw ADR-0011), verified.

On routes that are not public the gateway replaces the caller's credential with a compact JWS
(``alg: EdDSA``, ``typ: opngw-identity+jwt``) that names the caller, is meant for one target pool
(``aud``) and is valid for 60 seconds. Every gateway publishes its public keys at
``/.well-known/opngw/jwks.json``::

    keys = opngw.RemoteIdentityKeys("https://shop.example/.well-known/opngw/jwks.json")
    identity = opngw.verify_identity(request.headers.get("x-opngw-identity"),
                                     keys=keys, audience=os.environ["IDENTITY_AUDIENCE"])

Ed25519 uses the ``cryptography`` package when it is installed, else a pure-Python RFC 8032
verification (no dependency; a few milliseconds per token).
"""

from __future__ import annotations

import base64
import binascii
import hashlib
import json
import threading
import time
import urllib.request
from collections.abc import Callable, Mapping, Sequence
from dataclasses import dataclass, field
from typing import Any, Protocol

__all__ = [
    "IDENTITY_HEADER",
    "IDENTITY_LEEWAY",
    "Identity",
    "IdentityError",
    "IdentityKeys",
    "RemoteIdentityKeys",
    "verify_identity",
]

#: The header's name.
IDENTITY_HEADER = "X-Opngw-Identity"
#: Default clock skew tolerated for ``exp``, ``nbf`` and ``iat``, in seconds.
IDENTITY_LEEWAY = 5
_ISSUER = "opngw"
_TYPE = "opngw-identity+jwt"


@dataclass
class Identity:
    """The caller as the gateway authenticated it."""

    #: ``key:<id>`` for API keys, the subject in the directory otherwise.
    subject: str
    #: ``api_key``, ``oauth`` or ``zero_trust``.
    auth_method: str
    tenant: str | None = None
    issuer: str | None = None
    organization: str | None = None
    key_id: str | None = None
    client_id: str | None = None
    #: Granted scopes; on Zero Trust routes the person's groups.
    scopes: list[str] = field(default_factory=list)
    #: Permissions; on Zero Trust routes the person's roles.
    permissions: list[str] = field(default_factory=list)
    #: ``jti``, for replay detection.
    token_id: str | None = None
    request_id: str | None = None


class IdentityError(Exception):
    """Why a header was rejected (every reason is a 401 for the caller): ``missing``,
    ``malformed``, ``unknown_key``, ``invalid`` or ``expired``."""

    def __init__(self, reason: str) -> None:
        super().__init__(f"identity header: {reason}")
        self.reason = reason


class IdentityKeys(Protocol):
    """The gateways' keys; ``refresh`` asks for a fresh set (a token named an unknown key)."""

    def __call__(self, refresh: bool) -> Sequence[Mapping[str, Any]]: ...


# --- Ed25519 (RFC 8032) ------------------------------------------------------------------------

_P = 2**255 - 19
_L = 2**252 + 27742317777372353535851937790883648493
_D = -121665 * pow(121666, _P - 2, _P) % _P
_I = pow(2, (_P - 1) // 4, _P)
_Point = tuple[int, int, int, int]


def _add(a: _Point, b: _Point) -> _Point:
    x1, y1, z1, t1 = a
    x2, y2, z2, t2 = b
    aa = (y1 - x1) * (y2 - x2) % _P
    bb = (y1 + x1) * (y2 + x2) % _P
    c = 2 * t1 * t2 * _D % _P
    d = 2 * z1 * z2 % _P
    e, f, g, h = bb - aa, d - c, d + c, bb + aa
    return (e * f % _P, g * h % _P, f * g % _P, e * h % _P)


def _mul(s: int, p: _Point) -> _Point:
    q: _Point = (0, 1, 1, 0)
    while s:
        if s & 1:
            q = _add(q, p)
        p = _add(p, p)
        s >>= 1
    return q


def _decompress(data: bytes) -> _Point | None:
    if len(data) != 32:
        return None
    y = int.from_bytes(data, "little")
    sign = y >> 255
    y &= (1 << 255) - 1
    if y >= _P:
        return None
    x2 = (y * y - 1) * pow(_D * y * y + 1, _P - 2, _P) % _P
    if x2 == 0:
        if sign:
            return None
        x = 0
    else:
        x = pow(x2, (_P + 3) // 8, _P)
        if (x * x - x2) % _P:
            x = x * _I % _P
        if (x * x - x2) % _P:
            return None
        if x & 1 != sign:
            x = _P - x
    return (x, y, 1, x * y % _P)


def _equal(a: _Point, b: _Point) -> bool:
    return (a[0] * b[2] - b[0] * a[2]) % _P == 0 and (a[1] * b[2] - b[1] * a[2]) % _P == 0


_GY = 4 * pow(5, _P - 2, _P) % _P
_G = _decompress(_GY.to_bytes(32, "little"))


def _verify_pure(public: bytes, message: bytes, signature: bytes) -> bool:
    a = _decompress(public)
    if a is None or len(signature) != 64 or _G is None:
        return False
    r = _decompress(signature[:32])
    s = int.from_bytes(signature[32:], "little")
    if r is None or s >= _L:
        return False
    h = int.from_bytes(hashlib.sha512(signature[:32] + public + message).digest(), "little") % _L
    return _equal(_mul(s, _G), _add(r, _mul(h, a)))


def _verify_ed25519(public: bytes, message: bytes, signature: bytes) -> bool:
    try:
        from cryptography.exceptions import (  # type: ignore[import-not-found,unused-ignore]  # noqa: PLC0415
            InvalidSignature,
        )
        from cryptography.hazmat.primitives.asymmetric.ed25519 import (  # type: ignore[import-not-found,unused-ignore]  # noqa: PLC0415
            Ed25519PublicKey,
        )
    except ImportError:
        return _verify_pure(public, message, signature)
    try:
        Ed25519PublicKey.from_public_bytes(public).verify(signature, message)
    except (InvalidSignature, ValueError):
        return False
    return True


# --- the verifier ------------------------------------------------------------------------------


def _segment(part: str) -> bytes:
    if not part.isascii() or any(c not in _B64URL for c in part) or len(part) % 4 == 1:
        raise IdentityError("malformed")
    try:
        return base64.urlsafe_b64decode(part + "=" * (-len(part) % 4))
    except (binascii.Error, ValueError):
        raise IdentityError("malformed") from None


_B64URL = frozenset("ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_")


def _object(part: str) -> dict[str, Any]:
    try:
        value = json.loads(_segment(part))
    except ValueError:
        raise IdentityError("malformed") from None
    if not isinstance(value, dict):
        raise IdentityError("malformed")
    return value


def _find(keys: Sequence[Mapping[str, Any]], kid: str) -> bytes | None:
    for k in keys:
        if k.get("kid") != kid or k.get("kty") != "OKP" or k.get("crv") != "Ed25519":
            continue
        x = k.get("x")
        if isinstance(x, str):
            try:
                raw = base64.urlsafe_b64decode(x + "=" * (-len(x) % 4))
            except (binascii.Error, ValueError):
                continue
            if len(raw) == 32:
                return raw
    return None


def _keys(source: Any) -> Callable[[bool], Sequence[Mapping[str, Any]]]:
    if callable(source):
        return source  # type: ignore[no-any-return]
    found = source.get("keys", []) if isinstance(source, Mapping) else list(source)
    return lambda refresh: found


def _text(claims: Mapping[str, Any], name: str) -> str | None:
    value = claims.get(name)
    return value if isinstance(value, str) else None


def _strings(claims: Mapping[str, Any], name: str) -> list[str]:
    value = claims.get(name)
    return [v for v in value if isinstance(v, str)] if isinstance(value, list) else []


def verify_identity(
    token: str | None,
    *,
    keys: IdentityKeys | Mapping[str, Any] | Sequence[Mapping[str, Any]],
    audience: str,
    now: float | None = None,
    leeway: float = IDENTITY_LEEWAY,
) -> Identity:
    """Verifies an ``X-Opngw-Identity`` value: EdDSA and the token type, the signature with the
    key named by ``kid`` (a key source such as :class:`RemoteIdentityKeys` fetches its set once
    more for an unknown ``kid``), issuer ``opngw``, the audience (the target pool's id), and
    ``exp``, ``nbf`` and ``iat`` with a small leeway. ``keys`` is a key source, a key set
    (``{"keys": [...]}``) or its keys. Raises :class:`IdentityError`.
    """
    if not token or not token.strip():
        raise IdentityError("missing")
    parts = token.strip().split(".")
    if len(parts) != 3:
        raise IdentityError("malformed")
    header = _object(parts[0])
    kid = header.get("kid")
    if header.get("alg") != "EdDSA" or header.get("typ") != _TYPE or not isinstance(kid, str):
        raise IdentityError("malformed")
    claims = _object(parts[1])
    signature = _segment(parts[2])
    source = _keys(keys)
    public = _find(source(False), kid) or _find(source(True), kid)
    if public is None:
        raise IdentityError("unknown_key")
    if not _verify_ed25519(public, f"{parts[0]}.{parts[1]}".encode(), signature):
        raise IdentityError("invalid")
    if claims.get("iss") != _ISSUER or claims.get("aud") != audience:
        raise IdentityError("invalid")
    iat, exp, nbf = claims.get("iat"), claims.get("exp"), claims.get("nbf")
    subject, method = _text(claims, "sub"), _text(claims, "auth_method")
    numbers = (int, float)
    if not isinstance(iat, numbers) or not isinstance(exp, numbers) or not subject or not method:
        raise IdentityError("malformed")
    t = int(time.time() if now is None else now)
    if t > exp + leeway or iat > t + leeway or (isinstance(nbf, numbers) and nbf > t + leeway):
        raise IdentityError("expired")
    return Identity(
        subject=subject,
        auth_method=method,
        tenant=_text(claims, "tenant"),
        issuer=_text(claims, "issuer"),
        organization=_text(claims, "organization"),
        key_id=_text(claims, "key_id"),
        client_id=_text(claims, "client_id"),
        scopes=_strings(claims, "scopes"),
        permissions=_strings(claims, "permissions"),
        token_id=_text(claims, "jti"),
        request_id=_text(claims, "request_id"),
    )


class RemoteIdentityKeys:
    """The key set behind ``url`` (any gateway's ``https://<host>/.well-known/opngw/jwks.json``),
    kept for ``ttl`` seconds and fetched again for an unknown ``kid`` at most every
    ``refresh_gap`` seconds, so made-up ids cannot flood the gateway. Thread-safe; concurrent
    callers share one fetch. ``fetch`` (url → JSON) replaces the HTTP call."""

    def __init__(
        self,
        url: str,
        *,
        ttl: float = 300,
        refresh_gap: float = 30,
        fetch: Callable[[str], Any] | None = None,
    ) -> None:
        self.url, self.ttl, self.refresh_gap = url, ttl, refresh_gap
        self._fetch = fetch or self._get
        self._keys: list[Mapping[str, Any]] = []
        self._at: float | None = None
        self._lock = threading.Lock()

    @staticmethod
    def _get(url: str) -> Any:
        request = urllib.request.Request(url, headers={"Accept": "application/json"})
        with urllib.request.urlopen(request, timeout=10) as response:
            return json.loads(response.read(1 << 20))

    def __call__(self, refresh: bool) -> Sequence[Mapping[str, Any]]:
        with self._lock:
            limit = self.refresh_gap if refresh else self.ttl
            if self._at is not None and time.monotonic() - self._at < limit:
                return self._keys
            body = self._fetch(self.url)
            keys = body.get("keys") if isinstance(body, dict) else None
            self._keys = [k for k in keys if isinstance(k, dict)] if isinstance(keys, list) else []
            self._at = time.monotonic()
            return self._keys
