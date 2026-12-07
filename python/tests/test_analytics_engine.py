"""Analytics Engine (kind analytics_engine, opngw ADR-0140): Cloudflare's checks, batched
background writes below /v1/analytics_engine/{name}/write, flush, the async wrapper and the dev
runtime's rows in state.sqlite."""

from __future__ import annotations

import asyncio
import datetime as dt
import json
import logging
import sqlite3
import threading
import time
import urllib.error
import urllib.request
from pathlib import Path
from typing import Any

import pytest
from conftest import Answer, FakeProxy, Request, error

import opngw
from opngw.aio import AsyncAnalyticsEngineDataset, AsyncEnv
from opngw.dev import Binding, Clock, Runtime

BINDINGS = {"events": {"kind": "analytics_engine", "dataset": "ev"}, "cache": {"kind": "sqlite"}}
PATH = "/v1/analytics_engine/events/write"


def sizes(proxy: FakeProxy) -> list[int]:
    return [len(r.json()["data_points"]) for r in proxy.requests]


def test_accessor(proxy: FakeProxy) -> None:
    env = proxy.env(BINDINGS)
    assert "analytics_engine" in opngw.KINDS
    events = env.analytics_engine("events")
    assert isinstance(events, opngw.AnalyticsEngineDataset)
    assert env.analytics_engine("events") is events
    assert opngw.parse_bindings(json.dumps(BINDINGS))["events"].dataset == "ev"
    with pytest.raises(opngw.WrongKindError):
        env.analytics_engine("cache")
    with pytest.raises(opngw.BindingNotFoundError):
        env.analytics_engine("nope")


@pytest.mark.parametrize(
    ("point", "message"),
    [
        ({"blobs": ["x"] * 21}, "writeDataPoint(): Maximum of 20 blobs supported."),
        (
            {"blobs": ["x" * 8000, b"y" * 8001]},
            "writeDataPoint(): Cumulative size of blobs exceeds 16000 bytes).",
        ),
        ({"doubles": [1.0] * 21}, "writeDataPoint(): Maximum of 20 doubles supported."),
        ({"indexes": ["a", "b"]}, "writeDataPoint(): Maximum of 1 indexes supported."),
        ({"indexes": ["é" * 49]}, "writeDataPoint(): Size of indexes[0] exceeds 96 bytes)."),
        ({"doubles": [float("nan")]}, "writeDataPoint(): doubles are finite numbers"),
        ({"doubles": [float("inf")]}, "writeDataPoint(): doubles are finite numbers"),
        ({"doubles": ["1"]}, "writeDataPoint(): doubles are finite numbers"),
        ({"blobs": [1]}, "writeDataPoint(): a blob is a string, bytes or null"),
        ({"indexes": [True]}, "writeDataPoint(): an index is a string, bytes or null"),
    ],
)
def test_cloudflare_limits(proxy: FakeProxy, point: dict[str, Any], message: str) -> None:
    events = proxy.env(BINDINGS).analytics_engine("events")
    with pytest.raises(opngw.InvalidRequestError) as raised:
        events.write_data_point(point)
    assert raised.value.message == message
    assert proxy.requests == []


def test_batches_and_flush(proxy: FakeProxy) -> None:
    release = threading.Event()

    def answer(_: Request) -> Answer:
        release.wait(5)
        return Answer(204)

    proxy.on("POST", PATH, answer)
    events = proxy.env(BINDINGS).analytics_engine("events")
    events.write_data_point({"blobs": ["a", None, b"hi"], "doubles": [1, 2.5], "indexes": ["k"]})
    deadline = time.monotonic() + 5
    while not proxy.requests and time.monotonic() < deadline:
        time.sleep(0.001)
    # The first send waits at the proxy; points written meanwhile go together, 250 at most.
    for i in range(300):
        events.write_data_point({"doubles": [i]})
    assert events.flush(timeout=0.02) is False
    release.set()
    assert events.flush() is True
    assert sizes(proxy) == [1, 250, 50]
    assert proxy.requests[0].json()["data_points"][0] == {
        "blobs": ["a", None, {"base64": "aGk="}],
        "doubles": [1.0, 2.5],
        "indexes": ["k"],
    }
    assert proxy.requests[1].json()["data_points"][0] == {"doubles": [0.0]}
    # At the limits: accepted.
    events.write_data_point(
        {"blobs": ["x" * 800] * 20, "doubles": [0.0] * 20, "indexes": ["x" * 96]}
    )
    events.write_data_point()
    events.flush()


def test_failed_sends_are_logged(proxy: FakeProxy, caplog: pytest.LogCaptureFixture) -> None:
    proxy.on("POST", PATH, error(503, "unavailable", "down"))
    events = proxy.env(BINDINGS).analytics_engine("events")
    with caplog.at_level(logging.WARNING, logger="opngw"):
        events.write_data_point({"blobs": ["a"]})
        events.flush()
    assert "not written" in caplog.text


def test_async_batches_a_turn(proxy: FakeProxy) -> None:
    proxy.on("POST", PATH, Answer(204))
    env = AsyncEnv(proxy.env(BINDINGS))
    events = env.analytics_engine("events")
    assert isinstance(events, AsyncAnalyticsEngineDataset)
    assert env.analytics_engine("events") is events

    async def main() -> None:
        for i in range(3):
            events.write_data_point({"doubles": [i]})
        await events.flush()
        assert sizes(proxy) == [3]
        for i in range(300):
            events.write_data_point({"doubles": [i]})
        await events.flush()
        assert sizes(proxy) == [3, 250, 50]
        with pytest.raises(opngw.InvalidRequestError):
            events.write_data_point({"indexes": ["a", "b"]})

    asyncio.run(main())


def test_dev_runtime_stores_rows(tmp_path: Path) -> None:
    clock = Clock(dt.datetime(2026, 12, 4, 10, 0, tzinfo=dt.timezone.utc))
    bindings = {
        "events": Binding("analytics_engine"),
        "other": Binding("analytics_engine", dataset="named"),
    }
    with Runtime(bindings=bindings, dir=str(tmp_path), clock=clock) as dev:
        discovery = json.loads(dev.environ()["OPNGW_BINDINGS"])
        assert discovery["events"] == {"kind": "analytics_engine", "dataset": "events"}
        assert discovery["other"]["dataset"] == "named"
        events = dev.env().analytics_engine("events")
        events.write_data_point(
            {"blobs": ["GET", None, b"hi"], "doubles": [1.5, 2], "indexes": ["k"]}
        )
        events.write_data_point()
        events.flush()
        url = dev.environ()["OPNGW_BINDINGS_URL"] + PATH

        def post(body: Any) -> tuple[int, str]:
            request = urllib.request.Request(
                url,
                data=json.dumps(body).encode(),
                headers={"content-type": "application/json"},
                method="POST",
            )
            try:
                with urllib.request.urlopen(request) as res:
                    return res.status, ""
            except urllib.error.HTTPError as raised:
                return raised.code, json.loads(raised.read())["error"]["message"]

        assert post({"data_points": [{"blobs": ["a"]}, {"indexes": ["a", "b"]}]}) == (
            400,
            "writeDataPoint(): Maximum of 1 indexes supported.",
        )
        assert post({"data_points": []}) == (400, "1 to 250 data points per request")
        assert post({"data_points": [{"doubles": ["1"]}]}) == (
            400,
            "writeDataPoint(): doubles are finite numbers",
        )
        assert post({"data_points": [{"blobs": [{"base64": "/w=="}]}]}) == (204, "")
    db = sqlite3.connect(tmp_path / "state.sqlite")
    rows = db.execute(
        "SELECT dataset, timestamp, index1, blob1, blob2, blob3, blob4, double1, double2, "
        "double3 FROM data_points ORDER BY rowid"
    ).fetchall()
    db.close()
    ts = 1796378400000
    assert rows == [
        ("events", ts, "k", "GET", "", "hi", "", 1.5, 2.0, 0.0),
        ("events", ts, "", "", "", "", "", 0.0, 0.0, 0.0),
        ("events", ts, "", "�", "", "", "", 0.0, 0.0, 0.0),
    ]
