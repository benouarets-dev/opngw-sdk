"""The values of Durable Object RPC and storage across languages (opngw ADR-0121 §4).

JSON with tagged values, a subset of structured clone every SDK can represent:

====================================  ==========================================
Python                                wire
====================================  ==========================================
None, bool, int, float, str           themselves (ints beyond ±(2^53 − 1) as bigint)
bytes, bytearray, memoryview          ``{"$opngw": "bytes", "v": "<base64>"}``
datetime.datetime                     ``{"$opngw": "date", "v": <unix ms>}``
:data:`UNDEFINED`                     ``{"$opngw": "undefined"}``
dict with str keys / other keys       objects / ``{"$opngw": "map", "v": [[k, v], …]}``
set, frozenset                        ``{"$opngw": "set", "v": […]}``
list, tuple                           arrays
an exception                          ``{"$opngw": "error", "name", "message"}``
====================================  ==========================================

An object with a ``$opngw`` key travels as ``{"$opngw": "object", "v": {…}}``. Other values
(functions, instances of classes, …) raise :class:`UnsupportedError` (``unsupported_value``).
"""

from __future__ import annotations

import base64
import datetime as dt
import math
from typing import Any, Final

from ._errors import ObjectError, UnsupportedError

__all__ = ["UNDEFINED", "Undefined", "decode_value", "encode_value"]

_TAG: Final = "$opngw"
_MAX_SAFE: Final = (1 << 53) - 1


class Undefined:
    """JavaScript's ``undefined``; its only value is :data:`UNDEFINED`."""

    _instance: Undefined | None = None

    def __new__(cls) -> Undefined:
        if cls._instance is None:
            cls._instance = super().__new__(cls)
        return cls._instance

    def __repr__(self) -> str:
        return "UNDEFINED"

    def __bool__(self) -> bool:
        return False


#: JavaScript's ``undefined``.
UNDEFINED: Final = Undefined()


def _unsupported(message: str) -> UnsupportedError:
    return UnsupportedError(f"{message} (opngw ADR-0121 §4)", code="unsupported_value")


def encode_value(value: Any, _depth: int = 0) -> Any:
    """Turns a value into the tagged JSON of ADR-0121 §4 (a structure for ``json.dumps``)."""
    if _depth > 256:
        raise _unsupported("the value nests deeper than 256 levels")
    if value is None or isinstance(value, (bool, str)):
        return value
    if isinstance(value, Undefined):
        return {_TAG: "undefined"}
    if isinstance(value, int):
        if -_MAX_SAFE <= value <= _MAX_SAFE:
            return value
        return {_TAG: "bigint", "v": str(value)}
    if isinstance(value, float):
        if not math.isfinite(value):
            raise _unsupported("NaN and infinities have no JSON form")
        return value
    if isinstance(value, (bytes, bytearray, memoryview)):
        return {_TAG: "bytes", "v": base64.b64encode(bytes(value)).decode()}
    if isinstance(value, dt.datetime):
        at = value if value.tzinfo else value.replace(tzinfo=dt.timezone.utc)
        return {_TAG: "date", "v": math.floor(at.timestamp() * 1000)}
    if isinstance(value, ObjectError):
        return {_TAG: "error", "name": value.name or "Error", "message": value.message}
    if isinstance(value, BaseException):
        return {_TAG: "error", "name": type(value).__name__, "message": str(value)}
    if isinstance(value, (list, tuple)):
        return [encode_value(v, _depth + 1) for v in value]
    if isinstance(value, (set, frozenset)):
        return {_TAG: "set", "v": [encode_value(v, _depth + 1) for v in value]}
    if isinstance(value, dict):
        if all(isinstance(k, str) for k in value):
            out = {k: encode_value(v, _depth + 1) for k, v in value.items()}
            return {_TAG: "object", "v": out} if _TAG in value else out
        return {
            _TAG: "map",
            "v": [
                [encode_value(k, _depth + 1), encode_value(v, _depth + 1)] for k, v in value.items()
            ],
        }
    raise _unsupported(f"a value of type {type(value).__name__} cannot be sent")


def _hashable(value: Any) -> Any:
    if isinstance(value, list):
        return tuple(_hashable(v) for v in value)
    if isinstance(value, (dict, set)):
        raise _unsupported("a map key or set item that is an object or set has no Python form")
    return value


def decode_value(wire: Any) -> Any:
    """Reads the tagged JSON of ADR-0121 §4 (as ``json.loads`` gives it) back into a value."""
    if isinstance(wire, list):
        return [decode_value(v) for v in wire]
    if not isinstance(wire, dict):
        return wire
    if _TAG not in wire:
        return {k: decode_value(v) for k, v in wire.items()}
    tag = wire[_TAG]
    v = wire.get("v")
    if tag == "bigint":
        if not isinstance(v, str):
            raise _unsupported(f"bigint {v!r}")
        try:
            return int(v)
        except ValueError:
            raise _unsupported(f"bigint {v!r}") from None
    if tag == "bytes":
        if not isinstance(v, str):
            raise _unsupported("bytes without base64 text")
        return base64.b64decode(v)
    if tag == "date":
        if not isinstance(v, (int, float)) or isinstance(v, bool):
            raise _unsupported("date without a number")
        return dt.datetime.fromtimestamp(v / 1000, dt.timezone.utc)
    if tag == "undefined":
        return UNDEFINED
    if tag == "map":
        if not isinstance(v, list):
            raise _unsupported("map without entries")
        out: dict[Any, Any] = {}
        for pair in v:
            if not isinstance(pair, list) or len(pair) != 2:
                raise _unsupported("a map entry is not a pair")
            out[_hashable(decode_value(pair[0]))] = decode_value(pair[1])
        return out
    if tag == "set":
        if not isinstance(v, list):
            raise _unsupported("set without items")
        return {_hashable(decode_value(x)) for x in v}
    if tag == "error":
        name = wire.get("name")
        message = wire.get("message")
        return ObjectError(
            name if isinstance(name, str) else "Error", message if isinstance(message, str) else ""
        )
    if tag == "object":
        if not isinstance(v, dict):
            raise _unsupported("object tag without an object")
        return {k: decode_value(x) for k, x in v.items()}
    raise _unsupported(f"unknown tag {tag!r}")
