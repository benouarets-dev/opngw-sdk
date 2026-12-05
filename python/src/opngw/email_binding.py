"""Email bindings (kind ``email``): send mail from code (opngw ADR-0108 §8, §9).

Shaped so Cloudflare's ``send_email`` binding maps onto it: a structured message or a raw MIME
message, and the status of a sent message with its delivery events. Received mail is
:class:`opngw.EmailMessage` (:mod:`opngw.email`)::

    mail = env.email("mail")
    sent = mail.send(OutgoingEmail(from_="noreply@example.com", to=["a@example.com"],
                                   subject="Hi", text="Hello"))
    mail.status(sent.id).events
"""

from __future__ import annotations

import base64
import json
from collections.abc import Mapping, Sequence
from dataclasses import dataclass, field
from typing import TYPE_CHECKING, Any, Literal
from urllib.parse import quote

from ._errors import UnavailableError, invalid
from ._http import Call, decode_json, response_error

if TYPE_CHECKING:
    from ._env import BindingConfig, Env

__all__ = [
    "EmailBinding",
    "EmailEvent",
    "EmailSendResult",
    "EmailStatus",
    "OutgoingAttachment",
    "OutgoingEmail",
    "RawEmail",
]

MAX_IDEMPOTENCY_KEY = 255
IDEMPOTENCY_HEADER = "Idempotency-Key"
REPLAYED_HEADER = "Idempotent-Replayed"


@dataclass(frozen=True)
class OutgoingAttachment:
    """An attachment of a structured message; ``content`` is bytes or UTF-8 text (the SDK
    base64-encodes it)."""

    filename: str
    content: bytes | str
    #: Default ``application/octet-stream`` (the server's).
    content_type: str | None = None
    disposition: Literal["attachment", "inline"] | None = None
    #: The ``Content-ID`` an inline attachment is referenced by (``cid:…``).
    content_id: str | None = None


@dataclass(frozen=True)
class OutgoingEmail:
    """A structured message; opngw builds, signs and sends the MIME message."""

    from_: str
    to: str | Sequence[str]
    subject: str
    text: str | None = None
    html: str | None = None
    cc: Sequence[str] = ()
    bcc: Sequence[str] = ()
    reply_to: str | None = None
    headers: Mapping[str, str] = field(default_factory=dict)
    attachments: Sequence[OutgoingAttachment] = ()
    #: One-click unsubscribe (RFC 8058) for a message with exactly one recipient.
    unsubscribe: bool = False
    #: 1–255 characters; a repeated send with the same key and body answers the first message.
    idempotency_key: str | None = None


@dataclass(frozen=True)
class RawEmail:
    """A raw MIME message (Cloudflare's ``EmailMessage(from, to, raw)``): ``from_`` is the envelope
    sender and must equal the address of the ``From`` header, ``to`` the envelope recipients."""

    from_: str
    to: str | Sequence[str]
    raw: bytes | str
    idempotency_key: str | None = None


@dataclass(frozen=True)
class EmailEvent:
    """A delivery event of a message (``queued``, ``sent``, ``deferred``, ``failed``,
    ``delivered``, ``bounced``, …)."""

    id: str
    type: str
    created_at: str
    recipient: str | None = None
    detail: str | None = None


@dataclass(frozen=True)
class EmailSendResult:
    """What :meth:`EmailBinding.send` returns: the message's view."""

    id: str
    #: ``queued``, ``deferred``, ``sent`` or ``failed``.
    status: str
    from_: str = ""
    recipients: list[str] = field(default_factory=list)
    size: int = 0
    attempts: int = 0
    last_error: str | None = None
    created_at: str = ""
    sent_at: str | None = None
    #: An idempotent replay: the message of an earlier send with the same key.
    replayed: bool = False
    #: The whole view as the proxy answered it.
    view: dict[str, Any] = field(default_factory=dict)


@dataclass(frozen=True)
class EmailStatus:
    """What :meth:`EmailBinding.status` returns: the message's view with its events."""

    id: str
    status: str
    from_: str = ""
    recipients: list[str] = field(default_factory=list)
    size: int = 0
    attempts: int = 0
    last_error: str | None = None
    created_at: str = ""
    sent_at: str | None = None
    events: list[EmailEvent] = field(default_factory=list)
    view: dict[str, Any] = field(default_factory=dict)


def _addresses(value: str | Sequence[str]) -> list[str]:
    return [value] if isinstance(value, str) else [str(a) for a in value]


def _b64(data: bytes | str) -> str:
    return base64.b64encode(data.encode() if isinstance(data, str) else bytes(data)).decode()


def _opt_str(value: Any) -> str | None:
    return value if isinstance(value, str) else None


def _int(value: Any) -> int:
    try:
        return int(value)
    except (TypeError, ValueError):
        return 0


def _view_fields(view: dict[str, Any]) -> dict[str, Any]:
    recipients = view.get("recipients")
    return {
        "id": str(view.get("id", "")),
        "status": str(view.get("status", "")),
        "from_": str(view.get("from", "")),
        "recipients": [str(r) for r in recipients] if isinstance(recipients, list) else [],
        "size": _int(view.get("size")),
        "attempts": _int(view.get("attempts")),
        "last_error": _opt_str(view.get("last_error")),
        "created_at": str(view.get("created_at", "")),
        "sent_at": _opt_str(view.get("sent_at")),
        "view": view,
    }


class EmailBinding:
    """An email binding. Safe for concurrent use."""

    def __init__(self, env: Env, name: str, config: BindingConfig) -> None:
        self._env = env
        self.name = name
        self._config = config

    def _url(self, rest: str = "") -> str:
        base = self._env.base_url(self.name, self._config.url)
        return f"{base}/v1/email/{quote(self.name, safe='')}/messages{rest}"

    def _check(self, from_: str, to: list[str], key: str | None) -> None:
        if not from_:
            raise invalid(self.name, "a message needs a from address")
        if not to or any(not a for a in to):
            raise invalid(self.name, "a message needs at least one to address")
        if key is not None and not 1 <= len(key) <= MAX_IDEMPOTENCY_KEY:
            raise invalid(self.name, "an idempotency key has 1–255 characters")

    def _post(self, body: dict[str, Any], key: str | None) -> EmailSendResult:
        call = Call("POST", self._url(), self.name)
        call.headers = {"Content-Type": "application/json"}
        if key is not None:
            call.headers[IDEMPOTENCY_HEADER] = key
        call.body = json.dumps(body, separators=(",", ":"), ensure_ascii=False).encode()
        response = self._env.http.send(call)
        if response.status >= 300:
            raise response_error(response, call)
        replayed = (
            response.status == 200 or response.headers.get(REPLAYED_HEADER, "").lower() == "true"
        )
        view = decode_json(response, self.name)
        if not isinstance(view, dict) or not view.get("id"):
            raise UnavailableError(
                "the proxy returned no message id", code="unavailable", binding=self.name
            )
        return EmailSendResult(**_view_fields(view), replayed=replayed)

    def send(self, message: OutgoingEmail | RawEmail) -> EmailSendResult:
        """Sends a structured :class:`OutgoingEmail` or a raw :class:`RawEmail`.

        Raises :class:`RejectedError` (``from_not_allowed``, ``destination_not_allowed``,
        ``domain_not_verified``, ``recipient_suppressed``), :class:`RateLimitedError` (with
        ``retry_after``), :class:`TooLargeError`, :class:`InvalidRequestError`.
        """
        if isinstance(message, RawEmail):
            return self.send_raw(
                message.from_, message.to, message.raw, idempotency_key=message.idempotency_key
            )
        to = _addresses(message.to)
        self._check(message.from_, to, message.idempotency_key)
        body: dict[str, Any] = {"from": message.from_, "to": to, "subject": message.subject}
        if message.cc:
            body["cc"] = list(message.cc)
        if message.bcc:
            body["bcc"] = list(message.bcc)
        if message.reply_to:
            body["reply_to"] = message.reply_to
        if message.text is not None:
            body["text"] = message.text
        if message.html is not None:
            body["html"] = message.html
        if message.headers:
            body["headers"] = dict(message.headers)
        if message.attachments:
            attachments = []
            for a in message.attachments:
                item: dict[str, Any] = {"filename": a.filename, "content": _b64(a.content)}
                if a.content_type:
                    item["content_type"] = a.content_type
                if a.disposition:
                    item["disposition"] = a.disposition
                if a.content_id:
                    item["content_id"] = a.content_id
                attachments.append(item)
            body["attachments"] = attachments
        if message.unsubscribe:
            body["unsubscribe"] = True
        return self._post(body, message.idempotency_key)

    def send_raw(
        self,
        from_: str,
        to: str | Sequence[str],
        raw: bytes | str,
        *,
        idempotency_key: str | None = None,
    ) -> EmailSendResult:
        """Sends a raw MIME message (bytes, or text sent as UTF-8)."""
        recipients = _addresses(to)
        self._check(from_, recipients, idempotency_key)
        if not raw:
            raise invalid(self.name, "a raw message must not be empty")
        body = {"from": from_, "to": recipients, "raw": _b64(raw)}
        return self._post(body, idempotency_key)

    def status(self, id: str) -> EmailStatus:  # noqa: A002
        """The message sent through this binding with its delivery events; raises
        :class:`MessageNotFoundError` for an unknown id."""
        if not id:
            raise invalid(self.name, "a message id must not be empty")
        call = Call("GET", self._url("/" + quote(id, safe="")), self.name)
        response = self._env.http.send(call)
        if response.status >= 300:
            raise response_error(response, call)
        view = decode_json(response, self.name)
        if not isinstance(view, dict):
            view = {}
        events = []
        for e in view.get("events") or []:
            if isinstance(e, dict):
                events.append(
                    EmailEvent(
                        id=str(e.get("id", "")),
                        type=str(e.get("type", "")),
                        created_at=str(e.get("created_at", "")),
                        recipient=_opt_str(e.get("recipient")),
                        detail=_opt_str(e.get("detail")),
                    )
                )
        return EmailStatus(**_view_fields(view), events=events)

    def __repr__(self) -> str:
        return f"EmailBinding({self.name!r})"
