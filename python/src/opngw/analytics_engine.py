"""Analytics Engine bindings (opngw ADR-0140).

Data points written into a dataset of the tenant, like Cloudflare Workers Analytics Engine's
``analytics_engine_datasets``. Points are checked with Cloudflare's limits when they are written
and sent in the background; the runner's bindings proxy stores them below
``/v1/analytics_engine/{name}/write``. Data is read with the control plane's SQL API, never
through the binding::

    events = env.analytics_engine("events")
    events.write_data_point({"blobs": ["GET", "/"], "doubles": [1.0], "indexes": ["tenant-1"]})
    events.flush()  # before the process exits
"""

from __future__ import annotations

import base64
import json
import logging
import math
import threading
from collections.abc import Mapping, Sequence
from typing import TYPE_CHECKING, Any, TypedDict
from urllib.parse import quote

from ._errors import invalid
from ._http import Call, response_error

if TYPE_CHECKING:
    from ._env import BindingConfig, Env

_log = logging.getLogger("opngw")

#: Cloudflare's limits of a data point and of one request.
MAX_BLOBS = 20
MAX_DOUBLES = 20
MAX_INDEXES = 1
MAX_INDEX_BYTES = 96
MAX_BLOB_BYTES = 16000
MAX_POINTS = 250

#: A blob or index: text, bytes or ``None`` (stored as ``""``).
Value = str | bytes | bytearray | memoryview | None


class DataPoint(TypedDict, total=False):
    """One data point like Cloudflare's ``AnalyticsEngineDataPoint``."""

    blobs: Sequence[Value]
    doubles: Sequence[float]
    indexes: Sequence[Value]


def _value(binding: str, value: object, what: str) -> tuple[Any, int]:
    if value is None:
        return None, 0
    if isinstance(value, str):
        return value, len(value.encode("utf-8", "surrogatepass"))
    if isinstance(value, (bytes, bytearray, memoryview)):
        data = bytes(value)
        return {"base64": base64.b64encode(data).decode("ascii")}, len(data)
    raise invalid(binding, f"writeDataPoint(): {what} is a string, bytes or null")


def encode_data_point(binding: str, point: Mapping[str, Any] | None) -> dict[str, Any]:
    """Checks a point with Cloudflare's limits and messages; its wire form."""
    point = point or {}
    blobs = point.get("blobs")
    doubles = point.get("doubles")
    indexes = point.get("indexes")
    if doubles is not None and len(doubles) > MAX_DOUBLES:
        raise invalid(binding, f"writeDataPoint(): Maximum of {MAX_DOUBLES} doubles supported.")
    if blobs is not None and len(blobs) > MAX_BLOBS:
        raise invalid(binding, f"writeDataPoint(): Maximum of {MAX_BLOBS} blobs supported.")
    if indexes is not None and len(indexes) > MAX_INDEXES:
        raise invalid(binding, f"writeDataPoint(): Maximum of {MAX_INDEXES} indexes supported.")
    out: dict[str, Any] = {}
    if blobs is not None:
        wire = [_value(binding, b, "a blob") for b in blobs]
        if sum(n for _, n in wire) > MAX_BLOB_BYTES:
            raise invalid(
                binding,
                f"writeDataPoint(): Cumulative size of blobs exceeds {MAX_BLOB_BYTES} bytes).",
            )
        out["blobs"] = [w for w, _ in wire]
    if indexes is not None:
        wire = [_value(binding, i, "an index") for i in indexes]
        if wire and wire[0][1] > MAX_INDEX_BYTES:
            raise invalid(
                binding, f"writeDataPoint(): Size of indexes[0] exceeds {MAX_INDEX_BYTES} bytes)."
            )
        out["indexes"] = [w for w, _ in wire]
    if doubles is not None:
        values: list[float] = []
        for d in doubles:
            if isinstance(d, bool) or not isinstance(d, (int, float)) or not math.isfinite(d):
                raise invalid(binding, "writeDataPoint(): doubles are finite numbers")
            values.append(float(d))
        out["doubles"] = values
    return out


class AnalyticsEngineDataset:
    """An Analytics Engine binding. Safe for concurrent use.

    :meth:`write_data_point` raises only :class:`opngw.InvalidRequestError` (Cloudflare's
    message) for a point that breaks a limit; points written while a send is pending go together
    (at most 250 per request), and failed sends are logged (logger ``opngw``), never raised.
    :meth:`flush` waits for them.
    """

    def __init__(self, env: Env, name: str, config: BindingConfig) -> None:
        self._env = env
        self.name = name
        self._config = config
        self._cond = threading.Condition()
        self._pending: list[dict[str, Any]] = []
        self._running = False
        self._aio: Any = None

    def write_data_point(self, point: DataPoint | Mapping[str, Any] | None = None) -> None:
        """Checks the point and sends it in the background, like Cloudflare's writeDataPoint."""
        wire = encode_data_point(self.name, point)
        with self._cond:
            self._pending.append(wire)
            if not self._running:
                self._running = True
                threading.Thread(
                    target=self._drain, name=f"opngw-analytics-{self.name}", daemon=True
                ).start()

    def _drain(self) -> None:
        while True:
            with self._cond:
                if not self._pending:
                    self._running = False
                    self._cond.notify_all()
                    return
                batch = self._pending[:MAX_POINTS]
                del self._pending[:MAX_POINTS]
            try:
                self.send(batch)
            except Exception as error:  # logged, never raised
                _log.warning(
                    "analytics engine %s: %d data points not written: %s",
                    self.name,
                    len(batch),
                    error,
                )

    def send(self, points: list[dict[str, Any]]) -> None:
        """Sends checked points (their wire form) in one request now; raises on failure."""
        base = self._env.base_url(self.name, self._config.url)
        call = Call(
            "POST",
            f"{base}/v1/analytics_engine/{quote(self.name, safe='')}/write",
            self.name,
        )
        call.headers = {"Content-Type": "application/json"}
        call.body = json.dumps(
            {"data_points": points}, separators=(",", ":"), ensure_ascii=False
        ).encode()
        response = self._env.http.send(call)
        if response.status >= 300:
            raise response_error(response, call)
        response.read()

    def flush(self, timeout: float | None = None) -> bool:
        """Waits until every point written so far is sent (or its failure logged); ``False``
        when ``timeout`` (seconds) ends first. Cloudflare has none."""
        with self._cond:
            return self._cond.wait_for(lambda: not self._running, timeout)
