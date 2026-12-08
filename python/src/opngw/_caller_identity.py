"""Caller tokens between the components of an application (opngw ADR-0162, addendum 2026-12-08).

A component signs a short-lived token for one target with the key of its identity
(``OPNGW_IDENTITY_DIR``: ``tls.crt``, ``tls.key``, ``ca.pem``), and the target verifies it
against the installation root and its ``OPNGW_CALLERS``::

    token = opngw.caller_token("pay")
    httpx.post(url, headers={"Authorization": opngw.caller_authorization(token)})

    # in pay
    token = opngw.parse_caller_authorization(request.headers.get("authorization", ""))
    caller = opngw.verify_caller(token or "")  # RejectedError (code unauthorized) if refused

ECDSA uses the ``cryptography`` package when it is installed, else a pure-Python implementation
(no dependency; a few milliseconds per token, not constant-time: install ``cryptography`` for
signing in production).
"""

from __future__ import annotations

import base64
import binascii
import calendar
import hashlib
import json
import os
import re
import secrets
import ssl
import threading
import time
from collections.abc import Callable, Mapping
from dataclasses import dataclass
from typing import Any

from . import _mtls
from ._errors import ConfigurationError, RejectedError

__all__ = [
    "CALLER_AUTHORIZATION_SCHEME",
    "CALLER_METADATA_KEY",
    "Caller",
    "CallerIdentity",
    "caller_authorization",
    "caller_token",
    "parse_caller_authorization",
    "parse_callers",
    "verify_caller",
]

#: The Authorization scheme of a caller token on HTTP: ``Authorization: Opngw-Identity <token>``.
CALLER_AUTHORIZATION_SCHEME = "Opngw-Identity"
#: The gRPC metadata key of a caller token.
CALLER_METADATA_KEY = "opngw-identity"

_DIR_VARIABLE = "OPNGW_IDENTITY_DIR"
_DEFAULT_DIR = "/etc/opngw-identity"
_CALLERS = "OPNGW_CALLERS"
_PREFIX = "spiffe://opngw/component/"
_WORKLOAD_CA = "opngw workload CA"
_LIFETIME = 300
_SKEW = 60
_REPLAY_CAPACITY = 100_000


@dataclass(frozen=True)
class Caller:
    """A component that called with a verified token, named by its SPIFFE ID."""

    id: str
    """``spiffe://opngw/component/<application>/<environment>/<component>``."""
    application: str
    """The application's id."""
    environment: str
    """The environment's name."""
    component: str
    """The component's name."""

    @property
    def is_gateway(self) -> bool:
        """Whether this is one of the tenant's gateways, as :meth:`CallerIdentity.peer_caller`
        returns it: ``id`` is ``spiffe://opngw/gateway/<node>`` or ``spiffe://opngw/edge/<node>``,
        and ``application``, ``environment`` and ``component`` are empty."""
        return self.id.startswith(("spiffe://opngw/gateway/", "spiffe://opngw/edge/"))


def _refused(reason: str) -> RejectedError:
    return RejectedError(f"caller token: {reason}", code="unauthorized")


def _unavailable(message: str) -> ConfigurationError:
    return ConfigurationError(f"identity: {message}", code="identity_unavailable")


def _callers_error(message: str) -> ConfigurationError:
    return ConfigurationError(f"{_CALLERS}: {message}", code="invalid")


def _component_id(value: str) -> Caller | None:
    if not value.startswith(_PREFIX):
        return None
    parts = value[len(_PREFIX) :].split("/")
    if len(parts) != 3 or not all(parts):
        return None
    return Caller(id=value, application=parts[0], environment=parts[1], component=parts[2])


def caller_authorization(token: str) -> str:
    """The Authorization header value for a caller token."""
    return f"{CALLER_AUTHORIZATION_SCHEME} {token}"


def parse_caller_authorization(value: str) -> str | None:
    """The token of an ``Opngw-Identity <token>`` Authorization value (scheme in any case)."""
    scheme, sep, rest = value.strip().partition(" ")
    if not sep or scheme.lower() != CALLER_AUTHORIZATION_SCHEME.lower():
        return None
    token = rest.lstrip(" \t")
    if not token or " " in token or "\t" in token:
        return None
    return token


def parse_callers(text: str | None) -> list[str] | None:
    """Parses ``OPNGW_CALLERS``: ``{"version": 1, "callers": ["spiffe://…/", …]}``.

    A pattern ending in ``/`` matches every ID it prefixes, any other pattern one ID. Missing or
    empty text is ``None`` (no callers); malformed JSON and a version newer than 1 raise
    :class:`ConfigurationError` with the code ``invalid``.
    """
    if text is None or not text.strip():
        return None
    try:
        raw = json.loads(text)
    except ValueError:
        raise _callers_error("not a valid JSON object") from None
    if not isinstance(raw, dict):
        raise _callers_error("not a valid JSON object")
    version = raw.get("version")
    if version is not None:
        if not isinstance(version, int) or isinstance(version, bool):
            raise _callers_error("version must be an integer")
        if version > 1:
            raise _callers_error(f"version {version} is newer than this SDK understands (1)")
    callers = raw.get("callers")
    if callers is None:
        return []
    if not isinstance(callers, list) or not all(isinstance(c, str) for c in callers):
        raise _callers_error("callers must be an array of strings")
    return list(callers)


def _allowed(patterns: list[str], caller_id: str) -> bool:
    return any(p == caller_id or (p.endswith("/") and caller_id.startswith(p)) for p in patterns)


# --- DER ----------------------------------------------------------------------------------------


class _DerError(ValueError):
    pass


def _tlv(data: bytes, pos: int) -> tuple[int, int, int]:
    """Returns (tag, content start, content end) of the element at pos."""
    if pos + 2 > len(data):
        raise _DerError("truncated")
    tag, length = data[pos], data[pos + 1]
    pos += 2
    if length & 0x80:
        n = length & 0x7F
        if n == 0 or n > 4 or pos + n > len(data):
            raise _DerError("bad length")
        length = int.from_bytes(data[pos : pos + n], "big")
        pos += n
    if pos + length > len(data):
        raise _DerError("truncated")
    return tag, pos, pos + length


def _children(data: bytes, start: int, end: int) -> list[tuple[int, int, int, int]]:
    """(tag, element start, content start, content end) of each element in data[start:end]."""
    out = []
    pos = start
    while pos < end:
        tag, cs, ce = _tlv(data, pos)
        if ce > end:
            raise _DerError("overflow")
        out.append((tag, pos, cs, ce))
        pos = ce
    return out


def _expect(item: tuple[int, int, int, int], tag: int) -> tuple[int, int, int, int]:
    if item[0] != tag:
        raise _DerError(f"expected tag {tag:#x}")
    return item


_OID_ECDSA_SHA256 = bytes.fromhex("2a8648ce3d040302")
_OID_ECDSA_SHA384 = bytes.fromhex("2a8648ce3d040303")
_OID_EC_PUBLIC_KEY = bytes.fromhex("2a8648ce3d0201")
_OID_P256 = bytes.fromhex("2a8648ce3d030107")
_OID_P384 = bytes.fromhex("2b81040022")
_OID_CN = bytes.fromhex("550403")
_OID_SAN = bytes.fromhex("551d11")
_OID_BASIC_CONSTRAINTS = bytes.fromhex("551d13")
_OID_EXT_KEY_USAGE = bytes.fromhex("551d25")


def _time(data: bytes, item: tuple[int, int, int, int]) -> float:
    tag, _, cs, ce = item
    text = data[cs:ce].decode("ascii")
    if tag == 0x17 and re.fullmatch(r"\d{12}Z", text):
        year = int(text[:2])
        year += 1900 if year >= 50 else 2000
        rest = text[2:]
    elif tag == 0x18 and re.fullmatch(r"\d{14}Z", text):
        year = int(text[:4])
        rest = text[4:]
    else:
        raise _DerError("bad time")
    month, day, hour, minute, second = (int(rest[i : i + 2]) for i in range(0, 10, 2))
    return float(calendar.timegm((year, month, day, hour, minute, second, 0, 0, 0)))


def _common_name(data: bytes, start: int, end: int) -> str | None:
    for _, _, ss, se in _children(data, start, end):  # SET
        for _, _, as_, ae in _children(data, ss, se):  # AttributeTypeAndValue
            parts = _children(data, as_, ae)
            if (
                len(parts) == 2
                and parts[0][0] == 0x06
                and data[parts[0][2] : parts[0][3]] == _OID_CN
            ):
                return data[parts[1][2] : parts[1][3]].decode("utf-8", "replace")
    return None


@dataclass
class _Cert:
    der: bytes
    tbs: bytes
    sig_hash: str
    signature: bytes
    issuer: bytes
    subject: bytes
    subject_cn: str | None
    not_before: float
    not_after: float
    curve: str | None
    point: bytes
    uris: list[str]
    is_ca: bool
    ext_key_usage: list[bytes]


def _parse_cert(der: bytes) -> _Cert:
    tag, cs, ce = _tlv(der, 0)
    if tag != 0x30 or ce != len(der):
        raise _DerError("not a certificate")
    top = _children(der, cs, ce)
    if len(top) != 3:
        raise _DerError("not a certificate")
    tbs_item = _expect(top[0], 0x30)
    alg = _children(der, _expect(top[1], 0x30)[2], top[1][3])
    if not alg or alg[0][0] != 0x06:
        raise _DerError("no signature algorithm")
    oid = der[alg[0][2] : alg[0][3]]
    sig_hash = {_OID_ECDSA_SHA256: "sha256", _OID_ECDSA_SHA384: "sha384"}.get(oid, "")
    bits = _expect(top[2], 0x03)
    if bits[3] - bits[2] < 1 or der[bits[2]] != 0:
        raise _DerError("bad signature")
    signature = der[bits[2] + 1 : bits[3]]
    fields = _children(der, tbs_item[2], tbs_item[3])
    i = 1 if fields and fields[0][0] == 0xA0 else 0
    if len(fields) < i + 6:
        raise _DerError("short tbsCertificate")
    issuer = _expect(fields[i + 2], 0x30)
    validity = _children(der, _expect(fields[i + 3], 0x30)[2], fields[i + 3][3])
    subject = _expect(fields[i + 4], 0x30)
    spki = _children(der, _expect(fields[i + 5], 0x30)[2], fields[i + 5][3])
    if len(validity) != 2 or len(spki) != 2:
        raise _DerError("bad validity or key")
    key_alg = _children(der, _expect(spki[0], 0x30)[2], spki[0][3])
    curve = None
    if len(key_alg) == 2 and der[key_alg[0][2] : key_alg[0][3]] == _OID_EC_PUBLIC_KEY:
        curve = {_OID_P256: "P-256", _OID_P384: "P-384"}.get(der[key_alg[1][2] : key_alg[1][3]])
    key_bits = _expect(spki[1], 0x03)
    if key_bits[3] - key_bits[2] < 1 or der[key_bits[2]] != 0:
        raise _DerError("bad key")
    uris: list[str] = []
    is_ca = False
    ext_key_usage: list[bytes] = []
    for tag, _, xs, _ in fields[i + 6 :]:
        if tag != 0xA3:
            continue
        exts = _expect(_tlv_item(der, xs), 0x30)
        for _, _, es, ee in _children(der, exts[2], exts[3]):
            ext = _children(der, es, ee)
            if not ext or ext[0][0] != 0x06:
                continue
            ext_oid = der[ext[0][2] : ext[0][3]]
            value = _expect(ext[-1], 0x04)
            if ext_oid == _OID_SAN:
                seq = _expect(_tlv_item(der, value[2]), 0x30)
                for name in _children(der, seq[2], seq[3]):
                    if name[0] == 0x86:
                        uris.append(der[name[2] : name[3]].decode("ascii", "replace"))
            elif ext_oid == _OID_BASIC_CONSTRAINTS:
                seq = _expect(_tlv_item(der, value[2]), 0x30)
                inner = _children(der, seq[2], seq[3])
                is_ca = bool(
                    inner and inner[0][0] == 0x01 and der[inner[0][2] : inner[0][3]] != b"\x00"
                )
            elif ext_oid == _OID_EXT_KEY_USAGE:
                seq = _expect(_tlv_item(der, value[2]), 0x30)
                for usage in _children(der, seq[2], seq[3]):
                    if usage[0] == 0x06:
                        ext_key_usage.append(der[usage[2] : usage[3]])
    return _Cert(
        der=der,
        tbs=der[tbs_item[1] : tbs_item[3]],
        sig_hash=sig_hash,
        signature=signature,
        issuer=der[issuer[1] : issuer[3]],
        subject=der[subject[1] : subject[3]],
        subject_cn=_common_name(der, subject[2], subject[3]),
        not_before=_time(der, validity[0]),
        not_after=_time(der, validity[1]),
        curve=curve,
        point=der[key_bits[2] + 1 : key_bits[3]],
        uris=uris,
        is_ca=is_ca,
        ext_key_usage=ext_key_usage,
    )


def _tlv_item(data: bytes, pos: int) -> tuple[int, int, int, int]:
    tag, cs, ce = _tlv(data, pos)
    return tag, pos, cs, ce


def _parse_ecdsa_der(sig: bytes) -> tuple[int, int] | None:
    try:
        tag, cs, ce = _tlv(sig, 0)
        if tag != 0x30 or ce != len(sig):
            return None
        parts = _children(sig, cs, ce)
        if len(parts) != 2 or parts[0][0] != 0x02 or parts[1][0] != 0x02:
            return None
        return (
            int.from_bytes(sig[parts[0][2] : parts[0][3]], "big"),
            int.from_bytes(sig[parts[1][2] : parts[1][3]], "big"),
        )
    except _DerError:
        return None


def _parse_pkcs8(der: bytes) -> tuple[str, int]:
    tag, cs, ce = _tlv(der, 0)
    if tag != 0x30:
        raise _DerError("not PKCS#8")
    top = _children(der, cs, ce)
    if len(top) < 3:
        raise _DerError("not PKCS#8")
    alg = _children(der, _expect(top[1], 0x30)[2], top[1][3])
    if len(alg) != 2 or der[alg[0][2] : alg[0][3]] != _OID_EC_PUBLIC_KEY:
        raise _DerError("not an EC key")
    curve = {_OID_P256: "P-256", _OID_P384: "P-384"}.get(der[alg[1][2] : alg[1][3]], "")
    octets = _expect(top[2], 0x04)
    seq = _expect(_tlv_item(der, octets[2]), 0x30)
    inner = _children(der, seq[2], seq[3])
    if len(inner) < 2 or inner[1][0] != 0x04:
        raise _DerError("bad ECPrivateKey")
    return curve, int.from_bytes(der[inner[1][2] : inner[1][3]], "big")


# --- ECDSA --------------------------------------------------------------------------------------


@dataclass(frozen=True)
class _Curve:
    p: int
    a: int
    b: int
    g: tuple[int, int]
    n: int
    size: int


_P256_P = 0xFFFFFFFF00000001000000000000000000000000FFFFFFFFFFFFFFFFFFFFFFFF
_P384_P = int(
    "FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFEFFFFFFFF0000000000000000FFFFFFFF",
    16,
)
_CURVES = {
    "P-256": _Curve(
        p=_P256_P,
        a=_P256_P - 3,
        b=0x5AC635D8AA3A93E7B3EBBD55769886BC651D06B0CC53B0F63BCE3C3E27D2604B,
        g=(
            0x6B17D1F2E12C4247F8BCE6E563A440F277037D812DEB33A0F4A13945D898C296,
            0x4FE342E2FE1A7F9B8EE7EB4A7C0F9E162BCE33576B315ECECBB6406837BF51F5,
        ),
        n=0xFFFFFFFF00000000FFFFFFFFFFFFFFFFBCE6FAADA7179E84F3B9CAC2FC632551,
        size=32,
    ),
    "P-384": _Curve(
        p=_P384_P,
        a=_P384_P - 3,
        b=int(
            "B3312FA7E23EE7E4988E056BE3F82D19181D9C6EFE8141120314088F5013875A"
            "C656398D8A2ED19D2A85C8EDD3EC2AEF",
            16,
        ),
        g=(
            int(
                "AA87CA22BE8B05378EB1C71EF320AD746E1D3B628BA79B9859F741E082542A38"
                "5502F25DBF55296C3A545E3872760AB7",
                16,
            ),
            int(
                "3617DE4A96262C6F5D9E98BF9292DC29F8F41DBD289A147CE9DA3113B5F0B8C0"
                "0A60B1CE1D7E819D7A431D7C90EA0E5F",
                16,
            ),
        ),
        n=int(
            "FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFC7634D81F4372DDF"
            "581A0DB248B0A77AECEC196ACCC52973",
            16,
        ),
        size=48,
    ),
}

_Jac = tuple[int, int, int] | None


def _jdouble(c: _Curve, pt: _Jac) -> _Jac:
    if pt is None or pt[1] == 0:
        return None
    x, y, z = pt
    p = c.p
    yy = y * y % p
    s = 4 * x * yy % p
    m = (3 * x * x + c.a * pow(z, 4, p)) % p
    x3 = (m * m - 2 * s) % p
    y3 = (m * (s - x3) - 8 * yy * yy) % p
    return x3, y3, 2 * y * z % p


def _jadd(c: _Curve, a: _Jac, b: _Jac) -> _Jac:
    if a is None:
        return b
    if b is None:
        return a
    p = c.p
    x1, y1, z1 = a
    x2, y2, z2 = b
    z1z1, z2z2 = z1 * z1 % p, z2 * z2 % p
    u1, u2 = x1 * z2z2 % p, x2 * z1z1 % p
    s1, s2 = y1 * z2 * z2z2 % p, y2 * z1 * z1z1 % p
    if u1 == u2:
        return _jdouble(c, a) if s1 == s2 else None
    h, r = (u2 - u1) % p, (s2 - s1) % p
    hh = h * h % p
    hhh = h * hh % p
    x3 = (r * r - hhh - 2 * u1 * hh) % p
    y3 = (r * (u1 * hh - x3) - s1 * hhh) % p
    return x3, y3, h * z1 * z2 % p


def _jmul(c: _Curve, k: int, pt: tuple[int, int]) -> _Jac:
    result: _Jac = None
    addend: _Jac = (pt[0], pt[1], 1)
    while k:
        if k & 1:
            result = _jadd(c, result, addend)
        addend = _jdouble(c, addend)
        k >>= 1
    return result


def _affine_x(c: _Curve, pt: _Jac) -> int | None:
    if pt is None:
        return None
    zi = pow(pt[2], -1, c.p)
    return pt[0] * zi * zi % c.p


def _decode_point(c: _Curve, data: bytes) -> tuple[int, int] | None:
    if len(data) == 1 + 2 * c.size and data[0] == 4:
        x = int.from_bytes(data[1 : 1 + c.size], "big")
        y = int.from_bytes(data[1 + c.size :], "big")
    elif len(data) == 1 + c.size and data[0] in (2, 3):
        x = int.from_bytes(data[1:], "big")
        y = pow((x * x * x + c.a * x + c.b) % c.p, (c.p + 1) // 4, c.p)
        if y & 1 != data[0] & 1:
            y = c.p - y
    else:
        return None
    if x >= c.p or y >= c.p or (y * y - (x * x * x + c.a * x + c.b)) % c.p:
        return None
    return x, y


def _e(c: _Curve, digest: bytes) -> int:
    e = int.from_bytes(digest, "big")
    excess = 8 * len(digest) - c.n.bit_length()
    return e >> excess if excess > 0 else e


def _verify_pure(curve: str, point: bytes, digest: bytes, r: int, s: int) -> bool:
    c = _CURVES[curve]
    q = _decode_point(c, point)
    if q is None or not (0 < r < c.n and 0 < s < c.n):
        return False
    w = pow(s, -1, c.n)
    e = _e(c, digest)
    x = _affine_x(c, _jadd(c, _jmul(c, e * w % c.n, c.g), _jmul(c, r * w % c.n, q)))
    return x is not None and x % c.n == r


def _sign_pure(curve: str, d: int, digest: bytes) -> tuple[int, int]:
    c = _CURVES[curve]
    e = _e(c, digest)
    while True:
        k = secrets.randbelow(c.n - 1) + 1
        x = _affine_x(c, _jmul(c, k, c.g))
        if x is None:
            continue
        r = x % c.n
        s = pow(k, -1, c.n) * (e + r * d) % c.n
        if r and s:
            return r, s


def _crypto() -> Any:
    """The cryptography package's EC primitives, or None."""
    try:
        from cryptography.exceptions import (  # type: ignore[import-not-found,unused-ignore]  # noqa: PLC0415
            InvalidSignature,
        )
        from cryptography.hazmat.primitives import (  # type: ignore[import-not-found,unused-ignore]  # noqa: PLC0415
            hashes,
        )
        from cryptography.hazmat.primitives.asymmetric import (  # type: ignore[import-not-found,unused-ignore]  # noqa: PLC0415
            ec,
            utils,
        )
    except ImportError:
        return None
    return InvalidSignature, hashes, ec, utils


#: False turns the cryptography fast path off (tests).
_fast = True


def _hash_of(digest: bytes, mod: Any) -> Any:
    return mod.SHA256() if len(digest) == 32 else mod.SHA384()


def _verify(curve: str, point: bytes, digest: bytes, r: int, s: int) -> bool:
    lib = _crypto() if _fast else None
    if lib is None:
        return _verify_pure(curve, point, digest, r, s)
    invalid, hashes, ec, utils = lib
    try:
        crv = ec.SECP256R1() if curve == "P-256" else ec.SECP384R1()
        key = ec.EllipticCurvePublicKey.from_encoded_point(crv, point)
        key.verify(
            utils.encode_dss_signature(r, s),
            digest,
            ec.ECDSA(utils.Prehashed(_hash_of(digest, hashes))),
        )
    except (invalid, ValueError):
        return False
    return True


def _sign(d: int, digest: bytes) -> tuple[int, int]:
    lib = _crypto() if _fast else None
    if lib is None:
        return _sign_pure("P-256", d, digest)
    _, hashes, ec, utils = lib
    key = ec.derive_private_key(d, ec.SECP256R1())
    der = key.sign(digest, ec.ECDSA(utils.Prehashed(hashes.SHA256())))
    r, s = utils.decode_dss_signature(der)
    return int(r), int(s)


def _check_signature(cert: _Cert, parent: _Cert) -> bool:
    if parent.curve is None or not cert.sig_hash:
        return False
    rs = _parse_ecdsa_der(cert.signature)
    if rs is None:
        return False
    digest = hashlib.new(cert.sig_hash, cert.tbs).digest()
    return _verify(parent.curve, parent.point, digest, rs[0], rs[1])


# --- encoding helpers ---------------------------------------------------------------------------

_B64URL = re.compile(r"[A-Za-z0-9_-]*")


def _b64url(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode("ascii")


def _unb64url(part: str) -> bytes:
    if not _B64URL.fullmatch(part) or len(part) % 4 == 1:
        raise ValueError("not base64url")
    return base64.urlsafe_b64decode(part + "=" * (-len(part) % 4))


def _pem_blocks(text: str, kind: str) -> list[bytes]:
    out = []
    pattern = rf"-----BEGIN {kind}-----(.*?)-----END {kind}-----"
    for body in re.findall(pattern, text, re.S):
        try:
            out.append(base64.b64decode("".join(body.split()), validate=True))
        except (binascii.Error, ValueError):
            continue
    return out


def _cert_component(cert: _Cert) -> Caller | None:
    found = []
    for uri in cert.uris:
        parsed = _component_id(uri)
        if parsed is not None:
            found.append(parsed)
        elif uri.startswith(_PREFIX):
            return None
    return found[0] if len(found) == 1 else None


# --- the identity -------------------------------------------------------------------------------


@dataclass
class _Loaded:
    leaf: _Cert
    chain: list[bytes]
    key: int | None
    key_error: ConfigurationError | None
    roots: list[_Cert]
    caller: Caller


_Stamp = tuple[int, int] | None
_FILES = ("tls.crt", "tls.key", "ca.pem")


class CallerIdentity:
    """Signs and verifies caller tokens with the component's identity.

    It re-reads the identity's files when they change, and remembers the tokens it accepted until
    they expire, so a token is accepted once. Thread-safe.

    :param dir: holds ``tls.crt``, ``tls.key`` and ``ca.pem``; default ``OPNGW_IDENTITY_DIR``,
        else ``/etc/opngw-identity``.
    :param now: the clock in Unix seconds; default :func:`time.time`.
    :param environ: where ``OPNGW_CALLERS``, ``OPNGW_APPLICATION`` and ``OPNGW_ENVIRONMENT``
        (and ``OPNGW_IDENTITY_DIR``) are read; default :data:`os.environ`.
    """

    def __init__(
        self,
        dir: str | os.PathLike[str] | None = None,  # noqa: A002
        *,
        now: Callable[[], float] | None = None,
        environ: Mapping[str, str] | None = None,
    ) -> None:
        self._environ: Mapping[str, str] = os.environ if environ is None else environ
        self._now = now or time.time
        if dir is None:
            dir = self._environ.get(_DIR_VARIABLE) or _DEFAULT_DIR  # noqa: A001
        self._dir = os.fspath(dir)
        self._lock = threading.Lock()
        self._stamp: tuple[_Stamp, ...] = ()
        self._loaded: _Loaded | None = None
        self._seen: dict[str, int] = {}

    # -- files

    def _stamps(self) -> tuple[_Stamp, ...]:
        out: list[_Stamp] = []
        for name in _FILES:
            try:
                st = os.stat(os.path.join(self._dir, name))
            except OSError:
                out.append(None)
            else:
                out.append((st.st_mtime_ns, st.st_size))
        return tuple(out)

    def _load(self) -> _Loaded:
        stamp = self._stamps()
        if self._loaded is not None and stamp == self._stamp:
            return self._loaded
        self._loaded = None
        loaded = self._read()
        self._loaded, self._stamp = loaded, stamp
        return loaded

    def _read_text(self, name: str) -> str:
        path = os.path.join(self._dir, name)
        try:
            with open(path, encoding="ascii", errors="replace") as f:
                return f.read()
        except OSError as e:
            raise _unavailable(f"cannot read {path} (OPNGW_IDENTITY_DIR): {e}") from None

    def _read(self) -> _Loaded:
        crt_path = os.path.join(self._dir, "tls.crt")
        chain = _pem_blocks(self._read_text("tls.crt"), "CERTIFICATE")
        if len(chain) < 2:
            raise _unavailable(f"{crt_path} must hold the certificate and the workload CA")
        chain = chain[:2]
        try:
            leaf = _parse_cert(chain[0])
        except (_DerError, ValueError) as e:
            raise _unavailable(f"{crt_path}: {e}") from None
        own = _cert_component(leaf)
        if own is None:
            raise _unavailable(f"{crt_path} names no component (spiffe://opngw/component/…)")
        ca_path = os.path.join(self._dir, "ca.pem")
        roots = []
        for der in _pem_blocks(self._read_text("ca.pem"), "CERTIFICATE"):
            try:
                roots.append(_parse_cert(der))
            except (_DerError, ValueError):
                continue
        if not roots:
            raise _unavailable(f"{ca_path} holds no certificate")
        key: int | None = None
        key_error: ConfigurationError | None = None
        key_path = os.path.join(self._dir, "tls.key")
        try:
            blocks = _pem_blocks(self._read_text("tls.key"), "PRIVATE KEY")
            if not blocks:
                key_error = _unavailable(f"{key_path} holds no PKCS#8 private key")
            else:
                curve, d = _parse_pkcs8(blocks[0])
                if curve != "P-256" or not 0 < d < _CURVES["P-256"].n:
                    key_error = _unavailable(f"{key_path} is not a P-256 key")
                else:
                    key = d
        except ConfigurationError as e:
            key_error = e
        except (_DerError, ValueError) as e:
            key_error = _unavailable(f"{key_path}: {e}")
        return _Loaded(
            leaf=leaf, chain=chain, key=key, key_error=key_error, roots=roots, caller=own
        )

    # -- API

    def id(self) -> str:
        """This component's own SPIFFE ID, from ``tls.crt``."""
        with self._lock:
            return self._load().caller.id

    def mtls_mode(self) -> _mtls.MtlsMode | None:
        """``OPNGW_MTLS`` as this identity's environment has it; see :func:`opngw.mtls_mode`."""
        return _mtls.mode_of(self._environ.get("OPNGW_MTLS"))

    def server_context(self, mode: _mtls.MtlsMode) -> ssl.SSLContext:
        """A server :class:`ssl.SSLContext` (TLS 1.2 or newer) for mTLS (opngw ADR-0162 §3).

        It presents ``tls.crt`` and ``tls.key``, asks for a client certificate (``optional``) or
        requires one (``required``), and accepts one only when its chain leads to ``ca.pem``
        through the workload CA (a component) or through the tenant mTLS CA with
        ``spiffe://opngw/gateway|edge/<node>`` (a gateway); other peers are disconnected right
        after the handshake, before any data. Every new connection uses the files as they are
        then. Learn who called with :meth:`peer_caller`.
        """
        return _mtls.server_context(self, mode)

    def client_context(self, component: str) -> ssl.SSLContext:
        """A client :class:`ssl.SSLContext` for the sibling component of that name.

        It presents ``tls.crt`` (re-read for new connections when it changes), trusts only
        ``ca.pem``, checks the server's name against ``component`` whatever host the
        connection was made to, and accepts only a server certificate of the workload CA. Use
        it with ``httpx`` (``verify=``), ``urllib`` (``context=``) or
        :func:`asyncio.open_connection` (``ssl=``); ALPN offers ``h2`` and ``http/1.1``.
        """
        return _mtls.client_context(self, component)

    def peer_caller(self, conn: ssl.SSLSocket | ssl.SSLObject) -> Caller | None:
        """Who is on the other end of a connection of :meth:`server_context`.

        ``None`` without a client certificate; a gateway (:attr:`Caller.is_gateway`); or a
        component, admitted by ``OPNGW_CALLERS`` as in :meth:`verify`. A component that is not
        among the callers raises :class:`RejectedError` (code ``unauthorized``). With asyncio,
        pass ``transport.get_extra_info("ssl_object")``.
        """
        return _mtls.peer(self, conn)

    def _audience(self, audience: str, own: Caller) -> str:
        if audience.startswith("spiffe://"):
            if _component_id(audience) is None:
                raise ConfigurationError(
                    f"caller token: audience {audience} is not a component's SPIFFE ID",
                    code="invalid",
                )
            return audience
        if not audience or "/" in audience:
            raise ConfigurationError(
                "caller token: audience must be a component name or a SPIFFE ID", code="invalid"
            )
        app = self._environ.get("OPNGW_APPLICATION") or own.application
        env = self._environ.get("OPNGW_ENVIRONMENT") or own.environment
        return f"{_PREFIX}{app}/{env}/{audience}"

    def token(self, audience: str) -> str:
        """Signs a token for ``audience``, valid for 300 seconds.

        ``audience`` is a sibling component's name (in ``OPNGW_APPLICATION`` and
        ``OPNGW_ENVIRONMENT``, else this component's own) or a full SPIFFE ID.
        """
        with self._lock:
            loaded = self._load()
        if loaded.key_error is not None:
            raise loaded.key_error
        assert loaded.key is not None
        now = self._now()
        if now > loaded.leaf.not_after:
            raise _unavailable(
                f"the certificate in {os.path.join(self._dir, 'tls.crt')} expired at "
                + time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime(loaded.leaf.not_after))
            )
        target = self._audience(audience, loaded.caller)
        iat = int(now // 1)
        header = {
            "alg": "ES256",
            "typ": "JWT",
            "x5c": [base64.b64encode(der).decode("ascii") for der in loaded.chain],
        }
        claims = {
            "iss": loaded.caller.id,
            "sub": loaded.caller.id,
            "aud": target,
            "iat": iat,
            "exp": iat + _LIFETIME,
            "jti": _b64url(secrets.token_bytes(16)),
        }
        return _sign_token(loaded.key, header, claims)

    def verify(self, token: str) -> Caller:
        """Verifies a caller token for this component and returns the caller.

        Checks the chain to the installation root through the workload CA, the signature,
        ``sub`` = ``iss`` = the certificate's SPIFFE ID, ``aud`` = this component's ID, the
        lifetime (±60 s), a ``jti`` not seen before and ``OPNGW_CALLERS``. A refused token raises
        :class:`RejectedError` with the code ``unauthorized``.
        """
        parts = token.split(".")
        if len(parts) != 3:
            raise _refused("not a compact JWS")
        try:
            header = json.loads(_unb64url(parts[0]))
        except ValueError:
            raise _refused("malformed header") from None
        if not isinstance(header, dict):
            raise _refused("malformed header")
        if header.get("alg") != "ES256":
            raise _refused("alg must be ES256")
        x5c = header.get("x5c")
        if not isinstance(x5c, list) or len(x5c) != 2 or not all(isinstance(x, str) for x in x5c):
            raise _refused("x5c must hold the certificate and the workload CA")
        certs = []
        for b in x5c:
            try:
                der = base64.b64decode(b, validate=True)
            except (binascii.Error, ValueError):
                raise _refused("x5c is not base64") from None
            try:
                certs.append(_parse_cert(der))
            except (_DerError, ValueError):
                raise _refused("x5c holds no valid certificate") from None
        leaf, inter = certs

        with self._lock:
            loaded = self._load()
            now = self._now()
            if inter.subject_cn != _WORKLOAD_CA or not inter.is_ca:
                raise _refused("the intermediate is not the workload CA")
            if not any(
                inter.issuer == root.subject and _check_signature(inter, root)
                for root in loaded.roots
            ):
                raise _refused("the chain does not lead to the installation root")
            if leaf.issuer != inter.subject or not _check_signature(leaf, inter):
                raise _refused("the certificate is not signed by the workload CA")
            for cert in certs:
                if now + _SKEW < cert.not_before or now - _SKEW > cert.not_after:
                    raise _refused("a certificate is not valid now")
            if leaf.curve != "P-256":
                raise _refused("the certificate's key is not P-256")
            try:
                sig = _unb64url(parts[2])
            except ValueError:
                raise _refused("malformed signature") from None
            if len(sig) != 64:
                raise _refused("malformed signature")
            digest = hashlib.sha256(f"{parts[0]}.{parts[1]}".encode("ascii")).digest()
            r, s = int.from_bytes(sig[:32], "big"), int.from_bytes(sig[32:], "big")
            if not _verify("P-256", leaf.point, digest, r, s):
                raise _refused("invalid signature")
            caller = _cert_component(leaf)
            if caller is None:
                raise _refused("the certificate names no component")
            try:
                claims = json.loads(_unb64url(parts[1]))
            except ValueError:
                raise _refused("malformed claims") from None
            if not isinstance(claims, dict):
                raise _refused("malformed claims")
            if claims.get("sub") != caller.id or claims.get("iss") != caller.id:
                raise _refused("sub and iss must be the certificate's SPIFFE ID")
            if claims.get("aud") != loaded.caller.id:
                raise _refused("the token is for another component")
            iat, exp = claims.get("iat"), claims.get("exp")
            if not isinstance(iat, int) or isinstance(iat, bool):
                raise _refused("iat and exp must be integers")
            if not isinstance(exp, int) or isinstance(exp, bool):
                raise _refused("iat and exp must be integers")
            t = int(now // 1)
            if exp < iat or exp - iat > _LIFETIME:
                raise _refused("the token lives longer than 300 seconds")
            if iat > t + _SKEW:
                raise _refused("the token is issued in the future")
            if exp < t - _SKEW:
                raise _refused("the token expired")
            jti = claims.get("jti")
            if not isinstance(jti, str) or not jti:
                raise _refused("no jti")
            patterns = parse_callers(self._environ.get(_CALLERS))
            if patterns is None:
                raise _refused(f"{_CALLERS} is not set")
            if not _allowed(patterns, caller.id):
                raise _refused(f"{caller.id} is not among the callers")
            forget = self._seen.get(jti)
            if forget is not None and forget >= t:
                raise _refused("the token was used before")
            if len(self._seen) >= _REPLAY_CAPACITY:
                self._seen = {k: v for k, v in self._seen.items() if v >= t}
                if len(self._seen) >= _REPLAY_CAPACITY:
                    raise _refused("too many tokens to remember")
            self._seen[jti] = exp + _SKEW
            return caller


def _sign_token(d: int, header: Mapping[str, Any], claims: Mapping[str, Any]) -> str:
    def part(value: Mapping[str, Any]) -> str:
        return _b64url(json.dumps(value, separators=(",", ":"), ensure_ascii=False).encode())

    signing_input = f"{part(header)}.{part(claims)}"
    r, s = _sign(d, hashlib.sha256(signing_input.encode("ascii")).digest())
    return f"{signing_input}.{_b64url(r.to_bytes(32, 'big') + s.to_bytes(32, 'big'))}"


_default: CallerIdentity | None = None
_default_lock = threading.Lock()


def _identity() -> CallerIdentity:
    global _default
    with _default_lock:
        if _default is None:
            _default = CallerIdentity()
        return _default


def caller_token(audience: str) -> str:
    """Signs a caller token for ``audience`` with the identity in ``OPNGW_IDENTITY_DIR``.

    Send it as :func:`caller_authorization` or under :data:`CALLER_METADATA_KEY`.
    """
    return _identity().token(audience)


def verify_caller(token: str) -> Caller:
    """Verifies a caller token for this component; see :meth:`CallerIdentity.verify`."""
    return _identity().verify(token)
