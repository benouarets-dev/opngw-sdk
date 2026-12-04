"""Durable workflows (opngw ADR-0087), shaped like Cloudflare Workflows.

A workflow is a function ``run(event, step)`` (or an object with a ``run`` method, e.g. a
subclass of :class:`WorkflowEntrypoint`); ``step.do``, ``step.sleep``, ``step.sleep_until`` and
``step.wait_for_event`` mark the durable points. Write it with ``def`` and a :class:`Step`, or
with ``async def`` and an :class:`AsyncStep`::

    async def checkout(event: WorkflowEvent, step: AsyncStep) -> object:
        reservation = await step.do("reserve", lambda: reserve(event.payload))
        await step.sleep("cool-off", "10 minutes")
        approval = await step.wait_for_event("approval", type="approved", timeout="1 day")
        return await step.do("pay", lambda: pay(reservation), config={"retries": {"limit": 5}})

The control plane keeps all state. Each call (``POST /.opngw/v1/workflow``) carries the
instance's params and the recorded steps; :func:`run_workflow` runs the workflow from the start,
returns recorded outputs without calling a step's function again, runs new steps until the first
one that sleeps, waits or fails, and answers with the steps it finished and what comes next.

Code outside ``step.do`` runs on every call: keep side effects and anything non-deterministic
(time, random values) inside steps. A suspended call ends the workflow function with an internal
``BaseException`` (like ``asyncio.CancelledError``): don't swallow ``BaseException``.
"""

from __future__ import annotations

import asyncio
import datetime as dt
import functools
import inspect
import json
import math
import re
import threading
from collections.abc import Awaitable, Callable
from dataclasses import dataclass
from typing import Any, Literal, TypedDict, TypeVar, cast, overload

__all__ = [
    "AsyncStep",
    "Duration",
    "NonRetryableError",
    "RetryConfig",
    "Step",
    "StepConfig",
    "StepEvent",
    "WorkflowEntrypoint",
    "WorkflowEvent",
    "WorkflowStepError",
    "run_workflow",
    "run_workflow_async",
]

MAX_INVOCATION_BODY = 1 << 20
MAX_STEP_NAME = 256
#: Largest output of one step (JSON): the answer must fit in 1 MiB with its envelope.
MAX_STEP_OUTPUT = MAX_INVOCATION_BODY - 4096
#: Once new steps of a call produced this much output, the next new step waits for a new call.
_CALL_OUTPUT_BUDGET = 256 << 10

T = TypeVar("T")

Duration = int | float | dt.timedelta | str
"""A duration: seconds (as ``time.sleep``), a ``timedelta``, or a text like ``"10 seconds"``,
``"5 minutes"``, ``"1 day"``."""

Backoff = Literal["constant", "linear", "exponential"]


class RetryConfig(TypedDict, total=False):
    """A step's retries, as on Cloudflare: ``limit`` (required), ``delay``, ``backoff``."""

    limit: int
    delay: Duration
    backoff: Backoff


class StepConfig(TypedDict, total=False):
    """A step's own settings: ``retries`` (default: the component's ``workflow.retries``, 10 s,
    exponential) and ``timeout`` (the longest one attempt may take)."""

    retries: RetryConfig
    timeout: Duration


_UNITS = {
    "millisecond": 0.001,
    "second": 1,
    "minute": 60,
    "hour": 3600,
    "day": 86400,
    "week": 7 * 86400,
    "month": 30 * 86400,
    "year": 365 * 86400,
}
_DURATION = re.compile(r"^\s*(\d+(?:\.\d+)?)\s*([a-z]+?)s?\s*$", re.IGNORECASE)


def duration_seconds(duration: Duration) -> float:
    """A duration in seconds."""
    if isinstance(duration, dt.timedelta):
        value = duration.total_seconds()
    elif isinstance(duration, int | float) and not isinstance(duration, bool):
        value = float(duration)
    elif isinstance(duration, str):
        match = _DURATION.match(duration)
        unit = _UNITS.get(match.group(2).lower()) if match else None
        if not match or unit is None:
            raise ValueError(f"invalid duration {duration!r}")
        value = float(match.group(1)) * unit
    else:
        raise TypeError(f"invalid duration {duration!r}")
    if value < 0 or math.isnan(value):
        raise ValueError(f"invalid duration {duration!r}")
    return value


def _ms(duration: Duration) -> int:
    return round(duration_seconds(duration) * 1000)


class NonRetryableError(Exception):
    """Raised in a step (or in ``run``): the step is not retried; the instance fails unless
    ``run`` handles the :class:`WorkflowStepError` it gets."""


class WorkflowStepError(Exception):
    """A step that failed for good (its retries are used up, or its wait timed out), raised again
    in every later call at the step's place; ``run`` may handle it."""

    def __init__(self, step: str, message: str, attempts: int) -> None:
        super().__init__(message)
        self.step = step
        self.message = message
        self.attempts = attempts

    @property
    def is_timeout(self) -> bool:
        """Whether a ``wait_for_event`` ran out of time."""
        return self.message == "timeout"

    def __str__(self) -> str:
        return f"step {self.step}: {self.message}"


@dataclass(frozen=True)
class WorkflowEvent:
    """What ``run`` gets: the instance and its params."""

    #: The instance's params (decoded JSON; ``None`` without).
    payload: Any
    #: When the instance was created.
    timestamp: dt.datetime
    instance_id: str
    #: The workflow's (the component's) name.
    workflow: str = ""


@dataclass(frozen=True)
class StepEvent:
    """What ``wait_for_event`` returns."""

    type: str
    payload: Any


class WorkflowEntrypoint:
    """An optional base class of a workflow, as on Cloudflare: subclass it and define
    ``run(self, event, step)`` (``def`` with :class:`Step` or ``async def`` with
    :class:`AsyncStep`). ``env`` is what the handler was given (default ``None``)."""

    def __init__(self, env: Any = None) -> None:
        self.env = env


class _Suspended(BaseException):
    """Ends the workflow function once the call knows what comes next."""


def _message(error: BaseException) -> str:
    return (str(error) or type(error).__name__)[:4096]


def _check_name(name: object) -> str:
    if not isinstance(name, str) or not 0 < len(name) <= MAX_STEP_NAME:
        raise ValueError(f"step names are strings of 1–{MAX_STEP_NAME} characters")
    return name


def _normalize(name: str, value: Any) -> tuple[int, Any]:
    """An output through JSON and back, so a first run returns what a replay will."""
    try:
        text = json.dumps(value, separators=(",", ":"), ensure_ascii=False, allow_nan=False)
    except (TypeError, ValueError) as error:
        raise NonRetryableError(f"the output of step {name} is not JSON: {error}") from None
    size = len(text.encode())
    if size > MAX_STEP_OUTPUT:
        raise NonRetryableError(f"the output of step {name} is larger than 1 MiB")
    return size, json.loads(text)


def _until(at: dt.datetime) -> str:
    if at.tzinfo is None:
        at = at.replace(tzinfo=dt.timezone.utc)
    return at.astimezone(dt.timezone.utc).isoformat(timespec="milliseconds").replace("+00:00", "Z")


def _parse_time(text: object) -> dt.datetime:
    if isinstance(text, str):
        try:
            return dt.datetime.fromisoformat(text.replace("Z", "+00:00"))
        except ValueError:
            pass
    return dt.datetime.now(dt.timezone.utc)


class _Call:
    """The state of one call of the engine, shared by :class:`Step` and :class:`AsyncStep`."""

    def __init__(self, body: Any, now: Callable[[], dt.datetime] | None) -> None:
        if not isinstance(body, dict):
            raise ValueError("the workflow call is not a JSON object")
        if body.get("version") != 1:
            raise ValueError(f"workflow call version {body.get('version')} is not supported")
        instance = body.get("instance")
        if not isinstance(instance, dict):
            raise ValueError("the workflow call has no instance")
        steps = body.get("steps")
        self.recorded: dict[str, Any] = steps if isinstance(steps, dict) else {}
        self.event = WorkflowEvent(
            payload=instance.get("params"),
            timestamp=_parse_time(instance.get("created_at")),
            instance_id=str(instance.get("id", "")),
            workflow=str(body.get("workflow") or ""),
        )
        self.now = now or (lambda: dt.datetime.now(dt.timezone.utc))
        self.lock = threading.Lock()
        self.idle = threading.Condition(self.lock)
        self.done: list[tuple[str, Any, int]] = []
        self.outputs: dict[str, Any] = {}
        self.spent = 0
        self.running = 0
        self.next: dict[str, Any] | None = None

    def replayed(self, name: str) -> tuple[bool, Any]:
        with self.lock:
            if name in self.outputs:
                return True, self.outputs[name]
        step = self.recorded.get(name)
        if isinstance(step, dict):
            if "output" in step:
                return True, step["output"]
            if step.get("error") is not None:
                attempts = step.get("attempts") or 1
                raise WorkflowStepError(name, str(step["error"]), int(attempts))
        return False, None

    def suspend(self, what: dict[str, Any]) -> _Suspended:
        with self.lock:
            if self.next is None:
                self.next = what
        return _Suspended()

    def succeeded(self, name: str, size: int, value: Any) -> None:
        # Kept even when another step suspended the call meanwhile: it ran.
        self.done.append((name, value, size + len(name) + 32))
        self.outputs[name] = value
        self.spent += size

    @staticmethod
    def failure(name: str, error: BaseException, config: StepConfig) -> dict[str, Any]:
        out: dict[str, Any] = {"kind": "retry", "name": name, "error": _message(error)}
        if isinstance(error, NonRetryableError):
            # Limit 0: the engine records the error at once and the next call raises it here.
            out["retries"] = {"limit": 0}
            return out
        retries = config.get("retries")
        if retries:
            wire: dict[str, Any] = {"limit": int(retries["limit"])}
            if retries.get("delay") is not None:
                wire["delay_ms"] = _ms(retries["delay"])
            if retries.get("backoff"):
                wire["backoff"] = retries["backoff"]
            out["retries"] = wire
        return out

    def sleep_next(self, name: str, at: dt.datetime) -> dict[str, Any]:
        return {"kind": "sleep", "name": name, "until": _until(at)}

    @staticmethod
    def wait_next(name: str, type: str, timeout: Duration | None) -> dict[str, Any]:  # noqa: A002
        if not isinstance(type, str) or not 0 < len(type) <= MAX_STEP_NAME:
            raise ValueError(f"wait_for_event {name}: a type of 1–{MAX_STEP_NAME} characters")
        out: dict[str, Any] = {"kind": "wait", "name": name, "event": type}
        if timeout is not None:
            out["timeout_ms"] = _ms(timeout)
        return out

    def answer(self, outcome: tuple[bool, Any] | None) -> dict[str, Any]:
        """The answer once the workflow function returned (True, value), raised (False, error)
        or was suspended (None)."""
        with self.lock:
            nxt = self.next
            done = list(self.done)
        result: dict[str, Any]
        if nxt is not None:
            result = nxt
        elif outcome is None:
            result = {"kind": "continue"}
        elif outcome[0]:
            try:
                text = json.dumps(outcome[1], separators=(",", ":"), allow_nan=False)
            except (TypeError, ValueError) as error:
                result = {"kind": "fail", "error": f"the output is not JSON: {error}"}
            else:
                if len(text) > MAX_STEP_OUTPUT:
                    result = {"kind": "fail", "error": "the output is larger than 1 MiB"}
                else:
                    result = {"kind": "complete", "output": json.loads(text)}
        else:
            result = {"kind": "fail", "error": _message(outcome[1])}
        # Keep the answer within 1 MiB: steps that do not fit run again in the next call.
        size = sum(s for _, _, s in done) + len(json.dumps(result, default=str)) + 64
        while size > MAX_INVOCATION_BODY and len(done) > 1:
            size -= done.pop()[2]
            result = {"kind": "continue"}
        return {"steps": [{"name": n, "output": o} for n, o, _ in done], "next": result}


def _decorator(
    run: Callable[[Callable[[], Any]], Any],
) -> Callable[[Callable[[], Any]], Callable[[], Any]]:
    def wrap(fn: Callable[[], Any]) -> Callable[[], Any]:
        @functools.wraps(fn)
        def call() -> Any:
            return run(fn)

        return call

    return wrap


class Step:
    """The durable points of a synchronous workflow. Safe to use from several threads."""

    def __init__(self, call: _Call) -> None:
        self._call = call
        self._started: dict[str, threading.Event] = {}

    @overload
    def do(self, name: str, fn: Callable[[], T], *, config: StepConfig | None = None) -> T: ...
    @overload
    def do(
        self, name: str, fn: None = None, *, config: StepConfig | None = None
    ) -> Callable[[Callable[[], T]], Callable[[], T]]: ...
    def do(
        self, name: str, fn: Callable[[], Any] | None = None, *, config: StepConfig | None = None
    ) -> Any:
        """Runs ``fn`` once as the step ``name`` (with retries) and returns its output; later
        calls return the recorded output without calling ``fn``. A step out of retries raises
        :class:`WorkflowStepError` here, in this and every later call. The output goes through
        JSON, so the first run returns what a replay will.

        Without ``fn`` it is a decorator, as on Cloudflare: ``@step.do("name")`` turns a
        function into one that runs the step when called.
        """
        _check_name(name)
        if fn is None:
            return _decorator(lambda f: self.do(name, f, config=config))
        call = self._call
        while True:
            found, value = call.replayed(name)
            if found:
                return value
            with call.lock:
                if call.next is not None:
                    raise _Suspended()
                started = self._started.get(name)
                if started is None:
                    if call.spent >= _CALL_OUTPUT_BUDGET:
                        call.next = call.next or {"kind": "continue"}
                        raise _Suspended()
                    started = self._started[name] = threading.Event()
                    call.running += 1
                    break
            # The same name runs in another thread: its outcome is this one's.
            started.wait()
        return self._attempt(name, fn, config or {}, started)

    def _attempt(
        self, name: str, fn: Callable[[], Any], config: StepConfig, finished: threading.Event
    ) -> Any:
        call = self._call
        failure: BaseException | None = None
        value: Any = None
        size = 0
        try:
            timeout = config.get("timeout")
            if timeout is not None:
                value = _call_with_timeout(name, fn, duration_seconds(timeout))
            else:
                value = fn()
            size, value = _normalize(name, value)
        except Exception as error:
            failure = error
        finally:
            with call.lock:
                if failure is None and size:
                    call.succeeded(name, size, value)
                call.running -= 1
                call.idle.notify_all()
            finished.set()
        if failure is not None:
            raise call.suspend(_Call.failure(name, failure, config))
        return value

    def sleep(self, name: str, duration: Duration) -> None:
        """Sleeps for ``duration`` (at most 365 days); nothing runs meanwhile."""
        _check_name(name)
        if self._call.replayed(name)[0]:
            return
        at = self._call.now() + dt.timedelta(seconds=duration_seconds(duration))
        raise self._call.suspend(self._call.sleep_next(name, at))

    def sleep_until(self, name: str, timestamp: dt.datetime | float) -> None:
        """Sleeps until ``timestamp`` (a datetime, naive counts as UTC, or epoch seconds)."""
        _check_name(name)
        if self._call.replayed(name)[0]:
            return
        raise self._call.suspend(self._call.sleep_next(name, _at(timestamp)))

    def wait_for_event(
        self,
        name: str,
        *,
        type: str,  # noqa: A002
        timeout: Duration | None = None,
    ) -> StepEvent:
        """Waits for an event of ``type`` sent to the instance (``send_event``); after
        ``timeout`` (default 24 hours) it raises :class:`WorkflowStepError` (``is_timeout``)."""
        _check_name(name)
        wait = _Call.wait_next(name, type, timeout)
        found, payload = self._call.replayed(name)
        if found:
            return StepEvent(type, payload)
        raise self._call.suspend(wait)


class AsyncStep:
    """The durable points of an ``async`` workflow. Steps may run concurrently
    (``asyncio.gather``); a step's function may be sync or async."""

    def __init__(self, call: _Call) -> None:
        self._call = call
        self._started: dict[str, asyncio.Task[tuple[bool, Any]]] = {}

    @overload
    def do(
        self, name: str, fn: Callable[[], Awaitable[T]], *, config: StepConfig | None = None
    ) -> Awaitable[T]: ...
    @overload
    def do(
        self, name: str, fn: Callable[[], T], *, config: StepConfig | None = None
    ) -> Awaitable[T]: ...
    @overload
    def do(
        self, name: str, fn: None = None, *, config: StepConfig | None = None
    ) -> Callable[[Callable[[], Any]], Callable[[], Awaitable[Any]]]: ...
    def do(
        self, name: str, fn: Callable[[], Any] | None = None, *, config: StepConfig | None = None
    ) -> Any:
        """Runs ``fn`` (sync or async) once as the step ``name`` (with retries); await the
        result for its output. Later calls return the recorded output without calling ``fn``;
        see :meth:`Step.do`. Without ``fn`` it is a decorator, as on Cloudflare: after
        ``@step.do("name")`` awaiting the function runs the step."""
        _check_name(name)
        if fn is None:

            def wrap(f: Callable[[], Any]) -> Callable[[], Awaitable[Any]]:
                @functools.wraps(f)
                async def run() -> Any:
                    return await self._do(name, f, config or {})

                return run

            return wrap
        return self._do(name, fn, config or {})

    async def _do(self, name: str, fn: Callable[[], Any], config: StepConfig) -> Any:
        call = self._call
        found, value = call.replayed(name)
        if found:
            return value
        task = self._started.get(name)
        if task is None:
            if call.next is not None:
                raise _Suspended()
            if call.spent >= _CALL_OUTPUT_BUDGET:
                raise call.suspend({"kind": "continue"})
            task = asyncio.ensure_future(self._attempt(name, fn, config))
            self._started[name] = task
        ok, result = await asyncio.shield(task)
        if not ok:
            raise call.suspend(result)
        return result

    async def _attempt(
        self, name: str, fn: Callable[[], Any], config: StepConfig
    ) -> tuple[bool, Any]:
        call = self._call
        timeout = config.get("timeout")
        seconds = duration_seconds(timeout) if timeout is not None else None
        try:
            if seconds is not None and not inspect.iscoroutinefunction(fn):
                work: Awaitable[Any] = asyncio.to_thread(fn)
            else:
                result = fn()
                work = result if inspect.isawaitable(result) else _ready(result)
            value = await (asyncio.wait_for(work, seconds) if seconds is not None else work)
            size, value = _normalize(name, value)
        except asyncio.TimeoutError:
            error = TimeoutError(f"step {name} took longer than {timeout}")
            return False, _Call.failure(name, error, config)
        except Exception as error:
            return False, _Call.failure(name, error, config)
        with call.lock:
            call.succeeded(name, size, value)
        return True, value

    async def sleep(self, name: str, duration: Duration) -> None:
        """Sleeps for ``duration`` (at most 365 days); nothing runs meanwhile."""
        _check_name(name)
        if self._call.replayed(name)[0]:
            return
        at = self._call.now() + dt.timedelta(seconds=duration_seconds(duration))
        raise self._call.suspend(self._call.sleep_next(name, at))

    async def sleep_until(self, name: str, timestamp: dt.datetime | float) -> None:
        """Sleeps until ``timestamp`` (a datetime, naive counts as UTC, or epoch seconds)."""
        _check_name(name)
        if self._call.replayed(name)[0]:
            return
        raise self._call.suspend(self._call.sleep_next(name, _at(timestamp)))

    async def wait_for_event(
        self,
        name: str,
        *,
        type: str,  # noqa: A002
        timeout: Duration | None = None,
    ) -> StepEvent:
        """Waits for an event of ``type``; see :meth:`Step.wait_for_event`."""
        _check_name(name)
        wait = _Call.wait_next(name, type, timeout)
        found, payload = self._call.replayed(name)
        if found:
            return StepEvent(type, payload)
        raise self._call.suspend(wait)

    async def _settle(self) -> None:
        if self._started:
            await asyncio.gather(*self._started.values(), return_exceptions=True)


async def _ready(value: T) -> T:
    return value


def _at(timestamp: dt.datetime | float) -> dt.datetime:
    if isinstance(timestamp, dt.datetime):
        return timestamp
    if isinstance(timestamp, int | float) and not isinstance(timestamp, bool):
        return dt.datetime.fromtimestamp(timestamp, dt.timezone.utc)
    raise TypeError(f"invalid time {timestamp!r}")


def _call_with_timeout(name: str, fn: Callable[[], Any], seconds: float) -> Any:
    """Runs ``fn`` in a thread and gives up after ``seconds`` (the thread is left to finish)."""
    box: dict[str, Any] = {}

    def target() -> None:
        try:
            box["value"] = fn()
        except BaseException as error:
            box["error"] = error

    thread = threading.Thread(target=target, name=f"opngw-step-{name}", daemon=True)
    thread.start()
    thread.join(seconds)
    if thread.is_alive():
        raise TimeoutError(f"step {name} took longer than {seconds:g} s")
    if "error" in box:
        raise box["error"]
    return box.get("value")


def _runner(workflow: Any) -> Callable[..., Any]:
    run = getattr(workflow, "run", None)
    if callable(run):
        return cast(Callable[..., Any], run)
    if callable(workflow):
        return cast(Callable[..., Any], workflow)
    raise TypeError("a workflow is a function run(event, step) or has a run method")


def is_async_workflow(workflow: Any) -> bool:
    """Whether the workflow's ``run`` is ``async def``."""
    return inspect.iscoroutinefunction(_runner(workflow))


def _decode(body: bytes | str | dict[str, Any]) -> Any:
    if isinstance(body, bytes | str):
        try:
            return json.loads(body)
        except ValueError as error:
            raise ValueError(f"the workflow call is not valid JSON: {error}") from None
    return body


def run_workflow(
    workflow: Any,
    body: bytes | str | dict[str, Any],
    *,
    now: Callable[[], dt.datetime] | None = None,
) -> dict[str, Any]:
    """Answers one call of the engine (the body of ``POST /.opngw/v1/workflow``).

    It replays the workflow against the recorded steps and runs new work until the first step
    that sleeps, waits or fails. An ``async`` workflow runs in a new event loop
    (``asyncio.run``); from async code use :func:`run_workflow_async`. :class:`Invocations`
    calls these; use them directly to serve the path yourself.
    """
    if is_async_workflow(workflow):
        return asyncio.run(run_workflow_async(workflow, body, now=now))
    call = _Call(_decode(body), now)
    step = Step(call)
    outcome: tuple[bool, Any] | None
    try:
        outcome = (True, _runner(workflow)(call.event, step))
    except _Suspended:
        outcome = None
    except Exception as error:
        outcome = (False, error)
    # Steps still running (in other threads) finish first, so their outputs are kept.
    with call.idle:
        call.idle.wait_for(lambda: call.running == 0)
    return call.answer(outcome)


async def run_workflow_async(
    workflow: Any,
    body: bytes | str | dict[str, Any],
    *,
    now: Callable[[], dt.datetime] | None = None,
) -> dict[str, Any]:
    """:func:`run_workflow` for async code: an ``async`` workflow runs on the current loop, a
    synchronous one in a thread (``asyncio.to_thread``)."""
    if not is_async_workflow(workflow):
        return await asyncio.to_thread(run_workflow, workflow, body, now=now)
    call = _Call(_decode(body), now)
    step = AsyncStep(call)
    outcome: tuple[bool, Any] | None
    try:
        outcome = (True, await _runner(workflow)(call.event, step))
    except _Suspended:
        outcome = None
    except Exception as error:
        outcome = (False, error)
    # Steps still running finish first, so their outputs are kept.
    await step._settle()
    return call.answer(outcome)
