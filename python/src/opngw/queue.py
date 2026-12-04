"""Queues (kind ``queue``), like Cloudflare Queues (opngw ADR-0090).

A producer binding (``send``, ``send_batch``), pull consumers (``pull``, ``ack``) and the
:class:`MessageBatch` a push consumer gets through :class:`opngw.Invocations`::

    jobs = env.queue("jobs")
    jobs.send({"order": 7})
    jobs.send_batch([QueueMessage("zwei", content_type="text"), QueueMessage(b"\\x00\\x01")])
"""

from __future__ import annotations

import base64
import datetime as dt
import json
from collections.abc import Callable, Sequence
from dataclasses import dataclass, field
from typing import TYPE_CHECKING, Any, Literal
from urllib.parse import quote

from ._errors import UnavailableError, invalid, too_large
from ._http import Call, decode_json, response_error
from .kv import Seconds, seconds

if TYPE_CHECKING:
    from ._env import BindingConfig, Env

__all__ = ["Message", "MessageBatch", "Queue", "QueueMessage", "Retry"]

MAX_MESSAGE = 128 << 10
MAX_BATCH = 100
MAX_BATCH_BYTES = 256 << 10
MAX_DELAY = 12 * 3600

ContentType = Literal["json", "text", "bytes", "v8"]


@dataclass(frozen=True)
class QueueMessage:
    """A message to send: ``bytes`` (content type ``bytes``), ``str`` with ``content_type="text"``,
    or any JSON value (``json``, the default)."""

    body: Any
    content_type: ContentType | None = None
    #: Seconds (or a timedelta) before the message can be delivered, at most 12 hours.
    delay: Seconds | None = None


@dataclass(frozen=True)
class Retry:
    """A pulled message to return to the queue after ``delay``."""

    lease_id: str
    delay: Seconds | None = None


def _delay_seconds(binding: str | None, delay: Seconds | None) -> int | None:
    if delay is None:
        return None
    value = seconds(delay)
    if not 0 <= value <= MAX_DELAY:
        raise invalid(binding, "a delay is 0 to 12 hours")
    return int(value)


def _ms(value: object) -> dt.datetime:
    ms = value if isinstance(value, int | float) and not isinstance(value, bool) else 0
    return dt.datetime.fromtimestamp(ms / 1000, dt.timezone.utc)


@dataclass
class Message:
    """A delivered message: pulled (``lease_id`` set) or part of a pushed batch."""

    id: str
    timestamp: dt.datetime
    attempts: int
    content_type: str
    #: The body as it travelled: JSON for json, a JSON string for text and bytes (base64).
    raw: Any
    lease_id: str | None = None
    _decide: Callable[[bool, int | None], None] | None = field(default=None, repr=False)

    @property
    def body(self) -> Any:
        """The body: the JSON value, the text, or the bytes."""
        if self.content_type == "bytes" and isinstance(self.raw, str):
            return base64.b64decode(self.raw)
        return self.raw

    def ack(self) -> None:
        """Acknowledges a message of a pushed batch (the first decision wins)."""
        if self._decide is not None:
            self._decide(True, None)

    def retry(self, delay: Seconds | None = None) -> None:
        """Returns a message of a pushed batch to the queue after ``delay`` (default: the
        consumer's ``retry_delay``); the first decision wins."""
        if self._decide is not None:
            self._decide(False, _delay_seconds(None, delay) if delay else None)


class MessageBatch:
    """A batch pushed to a consumer, like Cloudflare's ``MessageBatch``.

    Each message is acknowledged or retried once (the first decision wins); ``ack_all`` and
    ``retry_all`` decide the rest. Undecided messages are acknowledged when the handler returns
    and retried when it raises.
    """

    def __init__(self, queue: str, messages: Sequence[dict[str, Any]]) -> None:
        self.queue = queue
        self._decided: dict[str, tuple[bool, int | None]] = {}
        self._order: list[str] = []
        self.messages: list[Message] = []
        for m in messages:
            mid = str(m.get("id", ""))
            self._order.append(mid)
            self.messages.append(
                Message(
                    id=mid,
                    timestamp=_ms(m.get("timestamp")),
                    attempts=int(m.get("attempts") or 0),
                    content_type=str(m.get("content_type") or "json"),
                    raw=m.get("body"),
                    _decide=self._decider(mid),
                )
            )

    def _decider(self, mid: str) -> Callable[[bool, int | None], None]:
        def decide(ack: bool, delay: int | None) -> None:
            self._decided.setdefault(mid, (ack, delay))

        return decide

    @classmethod
    def from_json(cls, body: Any) -> MessageBatch:
        """Reads the body of ``POST /.opngw/v1/queue``."""
        if not isinstance(body, dict) or not isinstance(body.get("messages", []), list):
            raise ValueError("the body is not a queue batch")
        messages = [m for m in body.get("messages", []) if isinstance(m, dict)]
        return cls(str(body.get("queue") or ""), messages)

    def ack_all(self) -> None:
        """Acknowledges every message not decided yet."""
        for m in self.messages:
            m.ack()

    def retry_all(self, delay: Seconds | None = None) -> None:
        """Retries every message not decided yet after ``delay``."""
        for m in self.messages:
            m.retry(delay)

    def answer(self, error: BaseException | None = None) -> dict[str, Any]:
        """The consumer's answer after the handler returned (``error`` ``None``) or raised."""
        out: dict[str, Any] = {"ack": [], "retry": []}
        for mid in self._order:
            ack, delay = self._decided.get(mid, (error is None, None))
            if ack:
                out["ack"].append(mid)
            else:
                out["retry"].append(
                    {"id": mid} if delay is None else {"id": mid, "delay_seconds": delay}
                )
        if error is not None:
            out["error"] = (str(error) or type(error).__name__)[:4096]
        return out


class Queue:
    """A queue binding. Safe for concurrent use."""

    def __init__(self, env: Env, name: str, config: BindingConfig) -> None:
        self._env = env
        self.name = name
        self._config = config

    def _wire(self, m: QueueMessage) -> tuple[dict[str, Any], int]:
        ct = m.content_type
        is_bytes = isinstance(m.body, bytes | bytearray | memoryview)
        if ct in (None, "v8"):
            ct = "bytes" if is_bytes else "json"
        if ct == "bytes":
            if not is_bytes:
                raise invalid(self.name, "a bytes message's body is bytes")
            raw = bytes(m.body)
            body: Any = base64.b64encode(raw).decode("ascii")
            size = len(raw)
        elif ct == "text":
            if not isinstance(m.body, str):
                raise invalid(self.name, "a text message's body is a str")
            body, size = m.body, len(m.body.encode())
        elif ct == "json":
            try:
                text = json.dumps(m.body, separators=(",", ":"), ensure_ascii=False)
            except (TypeError, ValueError) as error:
                raise invalid(self.name, f"the body is not JSON: {error}") from None
            body, size = m.body, len(text.encode())
        else:
            raise invalid(self.name, f"content type {ct} is not json, text or bytes")
        if size > MAX_MESSAGE:
            raise too_large(self.name, "a message has at most 128 KiB")
        wire: dict[str, Any] = {"body": body, "content_type": ct}
        delay = _delay_seconds(self.name, m.delay)
        if delay is not None:
            wire["delay_seconds"] = delay
        return wire, size

    def _post(self, path: str, payload: dict[str, Any]) -> Any:
        base = self._env.base_url(self.name, self._config.url)
        data = json.dumps(payload, separators=(",", ":"), ensure_ascii=False).encode()
        call = Call(
            "POST",
            f"{base}/v1/queue/{quote(self.name, safe='')}/{path}",
            self.name,
            {"Content-Type": "application/json"},
            data,
        )
        response = self._env.http.send(call)
        if response.status >= 300:
            raise response_error(response, call)
        return decode_json(response, self.name)

    def send(
        self,
        body: Any,
        *,
        content_type: ContentType | None = None,
        delay: Seconds | None = None,
    ) -> str:
        """Sends one message and returns its id; it is stored durably when ``send`` returns."""
        ids = self.send_batch([QueueMessage(body, content_type, delay)])
        if not ids:
            raise UnavailableError(
                "the proxy returned no id", code="unavailable", binding=self.name
            )
        return ids[0]

    def send_batch(
        self, messages: Sequence[QueueMessage], *, delay: Seconds | None = None
    ) -> list[str]:
        """Sends up to 100 messages (256 KiB together), all or none, and returns their ids.

        ``delay`` applies to the messages without one of their own.
        """
        if not messages:
            return []
        if len(messages) > MAX_BATCH:
            raise too_large(self.name, "a batch has at most 100 messages")
        wire, total = [], 0
        for message in messages:
            m = message
            if delay is not None and m.delay is None:
                m = QueueMessage(m.body, m.content_type, delay)
            w, size = self._wire(m)
            wire.append(w)
            total += size
        if total > MAX_BATCH_BYTES:
            raise too_large(self.name, "a batch has at most 256 KiB")
        out = self._post("messages", {"messages": wire})
        return [str(i) for i in (out.get("ids") or [])]

    def pull(
        self, *, batch_size: int | None = None, visibility_timeout: Seconds | None = None
    ) -> list[Message]:
        """Leases up to ``batch_size`` (1–100, default 10) messages for a pull consumer.

        Messages not acknowledged within ``visibility_timeout`` (default 30 s) are delivered
        again; settle them with :meth:`ack`.
        """
        payload: dict[str, Any] = {}
        if batch_size is not None:
            payload["batch_size"] = batch_size
        if visibility_timeout is not None:
            payload["visibility_timeout_ms"] = round(seconds(visibility_timeout) * 1000)
        out = self._post("pull", payload)
        return [
            Message(
                id=str(m.get("id", "")),
                lease_id=str(m.get("lease_id", "")),
                timestamp=_ms(m.get("timestamp")),
                attempts=int(m.get("attempts") or 0),
                content_type=str(m.get("content_type") or "json"),
                raw=m.get("body"),
            )
            for m in out.get("messages") or []
        ]

    def ack(self, acks: Sequence[str] = (), retries: Sequence[Retry] = ()) -> tuple[int, int]:
        """Deletes acknowledged pulled messages and returns retried ones to the queue.

        Leases that ran out are skipped. Returns how many it acknowledged and retried.
        """
        wire = []
        for r in retries:
            entry: dict[str, Any] = {"lease_id": r.lease_id}
            d = _delay_seconds(self.name, r.delay)
            if d:
                entry["delay_seconds"] = d
            wire.append(entry)
        out = self._post("ack", {"acks": list(acks), "retries": wire})
        return int(out.get("acked") or 0), int(out.get("retried") or 0)

    def __repr__(self) -> str:
        return f"Queue({self.name!r})"
