"""Workflows against a small copy of opngw's engine (replay and apply, as workflows.rs does)."""

from __future__ import annotations

import asyncio
import datetime as dt
import json
import threading
import time
from collections.abc import Callable
from concurrent.futures import ThreadPoolExecutor
from typing import Any

import pytest

import opngw
from opngw.workflows import AsyncStep, Step, WorkflowEvent, duration_seconds

NOW = dt.datetime(2026, 12, 4, 10, 0, tzinfo=dt.timezone.utc)


class Engine:
    def __init__(
        self,
        workflow: Any,
        params: Any = None,
        events: dict[str, Any] | None = None,
        use_async: bool = False,
    ) -> None:
        self.workflow = workflow
        self.params = params
        self.events = events or {}
        self.use_async = use_async
        self.steps: dict[str, Any] = {}
        self.attempts: dict[str, int] = {}
        self.log: list[dict[str, Any]] = []

    def body(self) -> bytes:
        return json.dumps(
            {
                "version": 1,
                "workflow": "checkout",
                "instance": {
                    "id": "i1",
                    "params": self.params,
                    "created_at": "2026-12-04T09:00:00.000Z",
                },
                "steps": self.steps,
            }
        ).encode()

    def call(self) -> dict[str, Any]:
        if self.use_async:
            return asyncio.run(
                opngw.run_workflow_async(self.workflow, self.body(), now=lambda: NOW)
            )
        return opngw.run_workflow(self.workflow, self.body(), now=lambda: NOW)

    def run(self, calls: int = 30) -> dict[str, Any]:
        for _ in range(calls):
            answer = self.call()
            for s in answer["steps"]:
                assert s["name"] not in self.steps, f"step {s['name']} ran twice"
                self.steps[s["name"]] = {"output": s["output"]}
            nxt: dict[str, Any] = answer["next"]
            self.log.append(nxt)
            kind = nxt["kind"]
            if kind in ("complete", "fail"):
                return nxt
            if kind == "sleep":
                self.steps[nxt["name"]] = {"output": None}
            elif kind == "wait":
                if nxt["event"] in self.events:
                    self.steps[nxt["name"]] = {"output": self.events[nxt["event"]]}
                else:
                    self.steps[nxt["name"]] = {"error": "timeout", "attempts": 1}
            elif kind == "retry":
                name = nxt["name"]
                self.attempts[name] = self.attempts.get(name, 0) + 1
                limit = nxt.get("retries", {}).get("limit", 2)
                if self.attempts[name] > limit:
                    self.steps[name] = {"error": nxt["error"], "attempts": self.attempts[name]}
        raise AssertionError("the workflow did not end")


def counter() -> tuple[dict[str, int], Callable[[str, Any], Callable[[], Any]]]:
    counts: dict[str, int] = {}

    def make(name: str, value: Any) -> Callable[[], Any]:
        def fn() -> Any:
            counts[name] = counts.get(name, 0) + 1
            return value

        return fn

    return counts, make


@pytest.mark.parametrize("use_async", [False, True])
def test_steps_sleep_wait_and_complete(use_async: bool) -> None:
    counts, make = counter()

    def sync_flow(event: WorkflowEvent, step: Step) -> Any:
        reservation = step.do("reserve", make("reserve", {"id": event.payload["order"]}))
        step.sleep("cool-off", "10 minutes")
        approval = step.wait_for_event("approval", type="approved", timeout="1 day")
        step.sleep_until("later", NOW + dt.timedelta(days=1))
        return {
            "reservation": reservation,
            "by": approval.payload["by"],
            "instance": event.instance_id,
            "workflow": event.workflow,
            "created": event.timestamp.isoformat(),
        }

    async def async_flow(event: WorkflowEvent, step: AsyncStep) -> Any:
        reservation = await step.do("reserve", make("reserve", {"id": event.payload["order"]}))
        await step.sleep("cool-off", "10 minutes")
        approval = await step.wait_for_event("approval", type="approved", timeout="1 day")
        await step.sleep_until("later", NOW + dt.timedelta(days=1))
        return {
            "reservation": reservation,
            "by": approval.payload["by"],
            "instance": event.instance_id,
            "workflow": event.workflow,
            "created": event.timestamp.isoformat(),
        }

    engine = Engine(
        async_flow if use_async else sync_flow, {"order": 7}, {"approved": {"by": "ops"}}, use_async
    )
    assert engine.run() == {
        "kind": "complete",
        "output": {
            "reservation": {"id": 7},
            "by": "ops",
            "instance": "i1",
            "workflow": "checkout",
            "created": "2026-12-04T09:00:00+00:00",
        },
    }
    assert counts == {"reserve": 1}
    assert engine.log[:3] == [
        {"kind": "sleep", "name": "cool-off", "until": "2026-12-04T10:10:00.000Z"},
        {"kind": "wait", "name": "approval", "event": "approved", "timeout_ms": 86_400_000},
        {"kind": "sleep", "name": "later", "until": "2026-12-05T10:00:00.000Z"},
    ]


@pytest.mark.parametrize("use_async", [False, True])
def test_retries_and_failures(use_async: bool) -> None:
    tries = {"flaky": 0, "fatal": 0}

    def flaky() -> int:
        tries["flaky"] += 1
        raise ValueError(f"flaky {tries['flaky']}")

    def fatal() -> int:
        tries["fatal"] += 1
        raise opngw.NonRetryableError("no way")

    def sync_flow(event: WorkflowEvent, step: Step) -> Any:
        try:
            step.do(
                "flaky",
                flaky,
                config={"retries": {"limit": 2, "delay": "30 seconds", "backoff": "linear"}},
            )
        except opngw.WorkflowStepError as error:
            caught = [error.step, error.message, error.attempts]
        try:
            step.wait_for_event("never", type="nothing", timeout=60)
        except opngw.WorkflowStepError as error:
            assert error.is_timeout  # noqa: PT017
        step.do("fatal", fatal)
        return caught

    async def async_flow(event: WorkflowEvent, step: AsyncStep) -> Any:
        try:
            await step.do(
                "flaky",
                flaky,
                config={"retries": {"limit": 2, "delay": "30 seconds", "backoff": "linear"}},
            )
        except opngw.WorkflowStepError as error:
            caught = [error.step, error.message, error.attempts]
        try:
            await step.wait_for_event("never", type="nothing", timeout=60)
        except opngw.WorkflowStepError as error:
            assert error.is_timeout  # noqa: PT017
        await step.do("fatal", fatal)
        return caught

    engine = Engine(async_flow if use_async else sync_flow, use_async=use_async)
    assert engine.run() == {"kind": "fail", "error": "step fatal: no way"}
    assert tries == {"flaky": 3, "fatal": 1}
    assert engine.log[0] == {
        "kind": "retry",
        "name": "flaky",
        "error": "flaky 1",
        "retries": {"limit": 2, "delay_ms": 30_000, "backoff": "linear"},
    }
    assert engine.log[3] == {
        "kind": "wait",
        "name": "never",
        "event": "nothing",
        "timeout_ms": 60_000,
    }
    assert engine.log[4] == {
        "kind": "retry",
        "name": "fatal",
        "error": "no way",
        "retries": {"limit": 0},
    }
    assert engine.steps["flaky"] == {"error": "flaky 3", "attempts": 3}


@pytest.mark.parametrize("use_async", [False, True])
def test_timeouts_and_outputs(use_async: bool) -> None:
    def slow() -> str:
        time.sleep(0.3)
        return "late"

    async def slow_async() -> str:
        await asyncio.sleep(0.3)
        return "late"

    def sync_flow(event: WorkflowEvent, step: Step) -> Any:
        step.do("slow", slow, config={"timeout": 0.05, "retries": {"limit": 0}})
        return None

    async def async_flow(event: WorkflowEvent, step: AsyncStep) -> Any:
        await step.do(
            "slow",
            slow_async,
            config={"timeout": dt.timedelta(milliseconds=50), "retries": {"limit": 0}},
        )
        return None

    engine = Engine(async_flow if use_async else sync_flow, use_async=use_async)
    first = engine.call()["next"]
    assert first["kind"] == "retry"
    assert "took longer than" in first["error"]

    def not_json(event: WorkflowEvent, step: Step) -> Any:
        step.do("set", lambda: {1, 2})
        return None

    assert Engine(not_json).call()["next"]["retries"] == {"limit": 0}

    def bad_output(event: WorkflowEvent, step: Step) -> Any:
        return float("nan")

    assert Engine(bad_output).call()["next"]["kind"] == "fail"

    def none_output(event: WorkflowEvent, step: Step) -> Any:
        return None

    assert Engine(none_output).call()["next"] == {"kind": "complete", "output": None}


def test_parallel_steps_in_threads() -> None:
    started = threading.Barrier(2, timeout=5)

    def work(name: str) -> Callable[[], str]:
        def fn() -> str:
            started.wait()
            if name == "b":
                raise ValueError("b failed")
            time.sleep(0.05)
            return name

        return fn

    def flow(event: WorkflowEvent, step: Step) -> Any:
        with ThreadPoolExecutor(2) as pool:
            futures = [pool.submit(step.do, n, work(n)) for n in ("a", "b")]
            return [f.result() for f in futures]

    answer = Engine(flow).call()
    # b's failure suspends the call, a still finishes and its output is kept.
    assert answer["steps"] == [{"name": "a", "output": "a"}]
    assert answer["next"]["kind"] == "retry"
    assert answer["next"]["name"] == "b"


def test_parallel_async_steps_and_decorators() -> None:
    order: list[str] = []

    async def a() -> str:
        await asyncio.sleep(0.05)
        order.append("a")
        return "a"

    async def b() -> str:
        order.append("b")
        raise ValueError("b failed")

    async def flow(event: WorkflowEvent, step: AsyncStep) -> Any:
        @step.do("decorated")
        async def decorated() -> int:
            return 1

        first = await decorated()
        same = await step.do("decorated", lambda: 2)
        results = await asyncio.gather(step.do("a", a), step.do("b", b))
        return [first, same, *results]

    engine = Engine(flow, use_async=True)
    answer = engine.call()
    assert answer["steps"] == [{"name": "decorated", "output": 1}, {"name": "a", "output": "a"}]
    assert answer["next"]["name"] == "b"
    assert order == ["b", "a"]


def test_sync_decorator_entrypoint_and_events() -> None:
    class Checkout(opngw.WorkflowEntrypoint):
        def run(self, event: WorkflowEvent, step: Step) -> Any:
            @step.do("double", config={"retries": {"limit": 1}})
            def double() -> int:
                return int(event.payload) * 2

            return [double(), self.env]

    assert Engine(Checkout("env"), 21).run() == {"kind": "complete", "output": [42, "env"]}


def test_output_budget_and_answer_size() -> None:
    big = "x" * (200 << 10)

    def flow(event: WorkflowEvent, step: Step) -> Any:
        return [len(step.do(f"s{i}", lambda: big)) for i in range(4)]

    engine = Engine(flow)
    first = engine.call()
    assert [s["name"] for s in first["steps"]] == ["s0", "s1"]
    assert first["next"] == {"kind": "continue"}
    assert engine.run() == {"kind": "complete", "output": [len(big)] * 4}

    huge = "y" * (700 << 10)

    def flow2(event: WorkflowEvent, step: Step) -> Any:
        step.do("one", lambda: huge)
        step.do("two", lambda: huge)
        return None

    # The second step starts (the budget is per new output so far) but does not fit the answer.
    answer = Engine(flow2).call()
    assert [s["name"] for s in answer["steps"]] == ["one"]
    assert answer["next"] == {"kind": "continue"}


def test_bad_calls() -> None:
    def flow(event: WorkflowEvent, step: Step) -> Any:
        return 1

    with pytest.raises(ValueError, match="version"):
        opngw.run_workflow(flow, {"version": 2, "instance": {}})
    with pytest.raises(ValueError, match="instance"):
        opngw.run_workflow(flow, {"version": 1})
    with pytest.raises(ValueError, match="JSON"):
        opngw.run_workflow(flow, b"{")
    with pytest.raises(TypeError):
        opngw.run_workflow(42, {"version": 1, "instance": {}})

    def bad_name(event: WorkflowEvent, step: Step) -> Any:
        return step.do("", lambda: 1)

    assert Engine(bad_name).call()["next"]["kind"] == "fail"
    assert duration_seconds("1.5 hours") == 5400
    assert duration_seconds("500 milliseconds") == 0.5
    assert duration_seconds(dt.timedelta(minutes=1)) == 60
    for bad in ("soon", -1, "1 fortnight"):
        with pytest.raises(ValueError, match="duration"):
            duration_seconds(bad)
