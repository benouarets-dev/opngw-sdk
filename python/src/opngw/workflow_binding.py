"""Workflow bindings (kind ``workflow``), like a Cloudflare Workflows binding (opngw ADR-0091).

Start and steer instances of a workflow of the same application and environment from code.
Writing the workflow itself is :mod:`opngw.workflows` and :class:`opngw.Invocations`::

    checkout = env.workflow("checkout")
    instance = checkout.create(id="order-7", params={"order": 7})
    instance.status().status   # "queued", "running", …, "complete"
"""

from __future__ import annotations

import json
import re
from collections.abc import Mapping, Sequence
from dataclasses import dataclass
from typing import TYPE_CHECKING, Any
from urllib.parse import quote

from ._errors import InstanceExistsError, UnavailableError, invalid, too_large
from ._http import Call, decode_json, response_error

if TYPE_CHECKING:
    from ._env import BindingConfig, Env

__all__ = [
    "InstanceError",
    "InstanceStatus",
    "InstanceStatusName",
    "WorkflowBinding",
    "WorkflowInstance",
    "valid_instance_id",
]

MAX_ID = 100
MAX_BATCH = 100
MAX_JSON = 1 << 20
MAX_EVENT_TYPE = 256
_ID = re.compile(r"^[A-Za-z0-9_][A-Za-z0-9_-]{0,99}$")

InstanceStatusName = str
"""One of Cloudflare's statuses: ``queued``, ``running``, ``waiting``, ``paused``,
``waitingForPause``, ``complete``, ``errored``, ``terminated``; a newer engine may add others,
passed on as they are."""

_NO_PARAMS: Any = object()


def valid_instance_id(instance_id: str) -> bool:
    """Whether ``instance_id`` can be an instance's id: 1–100 characters of ``[A-Za-z0-9_-]``,
    not starting with ``-``."""
    return _ID.fullmatch(instance_id) is not None


@dataclass(frozen=True)
class InstanceError:
    """Why an instance errored."""

    name: str
    message: str


@dataclass(frozen=True)
class InstanceStatus:
    """What :meth:`WorkflowInstance.status` returns."""

    status: InstanceStatusName
    #: The workflow's result once it is complete (decoded JSON), else ``None``.
    output: Any = None
    #: Why it failed once it errored, else ``None``.
    error: InstanceError | None = None


class WorkflowInstance:
    """An instance of a workflow."""

    def __init__(self, binding: WorkflowBinding, instance_id: str) -> None:
        self._binding = binding
        self.id = instance_id

    def _path(self, action: str = "") -> str:
        path = "/" + quote(self.id, safe="")
        return f"{path}/{action}" if action else path

    def status(self) -> InstanceStatus:
        """The status, with the output once complete and the error once errored.

        Raises :class:`InstanceNotFoundError` for an instance that does not exist.
        """
        out = self._binding._call("GET", self._path())
        error = out.get("error")
        return InstanceStatus(
            status=str(out.get("status", "")),
            output=out.get("output"),
            error=InstanceError(str(error.get("name", "")), str(error.get("message", "")))
            if isinstance(error, dict)
            else None,
        )

    def pause(self) -> None:
        """Pauses the instance (a call in flight finishes first: ``waitingForPause``).

        Raises :class:`InstanceFinishedError` once the instance ended.
        """
        self._binding._call("POST", self._path("pause"), {})

    def resume(self) -> None:
        """Resumes a paused instance; :class:`InstanceFinishedError` once it ended."""
        self._binding._call("POST", self._path("resume"), {})

    def terminate(self) -> None:
        """Ends the instance as ``terminated``."""
        self._binding._call("POST", self._path("terminate"), {})

    def restart(self) -> None:
        """Starts the instance again with its params, dropping its steps and events (also once
        it ended); :class:`BusyError` while a call of the engine holds it."""
        self._binding._call("POST", self._path("restart"), {})

    def send_event(self, type: str, payload: Any = _NO_PARAMS) -> None:  # noqa: A002
        """Delivers an event to a ``wait_for_event`` of that type (1–256 characters).

        The payload (any JSON value, at most 1 MiB; omitted: none) is kept until a step waits
        for it. Raises :class:`InstanceFinishedError` once the instance ended.
        """
        b = self._binding
        if not type.strip() or len(type) > MAX_EVENT_TYPE:
            raise invalid(b.name, "an event's type has 1–256 characters")
        body: dict[str, Any] = {"type": type}
        if payload is not _NO_PARAMS:
            body["payload"] = b._json(payload, "an event's payload")
        b._call("POST", self._path("events"), body, expect_json=False)

    def __repr__(self) -> str:
        return f"WorkflowInstance({self.id!r})"


class WorkflowBinding:
    """A workflow binding. Safe for concurrent use."""

    def __init__(self, env: Env, name: str, config: BindingConfig) -> None:
        self._env = env
        self.name = name
        self._config = config

    def _json(self, value: Any, what: str) -> Any:
        try:
            text = json.dumps(value, separators=(",", ":"), ensure_ascii=False)
        except (TypeError, ValueError) as error:
            raise invalid(self.name, f"{what} is not JSON: {error}") from None
        if len(text.encode()) > MAX_JSON:
            raise too_large(self.name, f"{what} has at most 1 MiB as JSON")
        return value

    def _call(
        self, method: str, rest: str, body: Any = None, *, expect_json: bool = True
    ) -> dict[str, Any]:
        base = self._env.base_url(self.name, self._config.url)
        url = f"{base}/v1/workflow/{quote(self.name, safe='')}/instances{rest}"
        call = Call(method, url, self.name)
        if body is not None:
            call.headers = {"Content-Type": "application/json"}
            call.body = json.dumps(body, separators=(",", ":"), ensure_ascii=False).encode()
        response = self._env.http.send(call)
        if response.status >= 300:
            raise response_error(response, call)
        if not expect_json:
            response.body.read()
            return {}
        out = decode_json(response, self.name)
        return out if isinstance(out, dict) else {}

    def _check_id(self, instance_id: str) -> None:
        if not valid_instance_id(instance_id):
            raise invalid(
                self.name,
                "an instance id has 1–100 characters of [A-Za-z0-9_-] and does not start with -",
            )

    def _body(self, instance_id: str | None, params: Any) -> dict[str, Any]:
        body: dict[str, Any] = {}
        if instance_id is not None:
            self._check_id(instance_id)
            body["id"] = instance_id
        if params is not _NO_PARAMS:
            body["params"] = self._json(params, "params")
        return body

    def _create(self, body: dict[str, Any]) -> WorkflowInstance:
        out = self._call("POST", "", body)
        instance_id = out.get("id")
        if not isinstance(instance_id, str) or not instance_id:
            raise UnavailableError(
                "the proxy returned no instance id", code="unavailable", binding=self.name
            )
        return WorkflowInstance(self, instance_id)

    def create(self, *, id: str | None = None, params: Any = _NO_PARAMS) -> WorkflowInstance:  # noqa: A002
        """Starts an instance; without ``id`` the engine's UUID is the id.

        Raises :class:`InstanceExistsError` when the id is taken, :class:`WorkflowNotFoundError`
        when no live deployment has the workflow, :class:`InvalidRequestError` for a bad id.
        """
        return self._create(self._body(id, params))

    def create_batch(self, batch: Sequence[Mapping[str, Any]]) -> list[WorkflowInstance]:
        """Starts up to 100 instances (``{"id"?, "params"?}`` each), one after another.

        Like Cloudflare's ``createBatch`` it is idempotent: an id that exists already gives that
        instance instead of an error.
        """
        if len(batch) > MAX_BATCH:
            raise invalid(self.name, "create_batch takes at most 100 instances")
        bodies = [self._body(b.get("id"), b.get("params", _NO_PARAMS)) for b in batch]
        instances = []
        for body in bodies:
            try:
                instances.append(self._create(body))
            except InstanceExistsError:
                if "id" not in body:
                    raise
                instances.append(WorkflowInstance(self, body["id"]))
        return instances

    def get(self, id: str) -> WorkflowInstance:  # noqa: A002
        """The instance of that id, after asking for its status: a missing one raises
        :class:`InstanceNotFoundError`."""
        self._check_id(id)
        instance = WorkflowInstance(self, id)
        instance.status()
        return instance

    def __repr__(self) -> str:
        return f"WorkflowBinding({self.name!r})"
