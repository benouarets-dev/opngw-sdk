"""Email bindings (kind ``email``): Cloudflare's ``send_email`` binding (opngw ADR-0117 §4).

``send`` takes Cloudflare's message builder (:class:`EmailMessageBuilder`) or a raw MIME message
(:class:`RawEmail`, Cloudflare's ``EmailMessage(from, to, raw)``) and answers the message's
``Message-ID``. The email service's refusals raise :class:`opngw.EmailSendError` whose ``code`` is
Cloudflare's ``E_*`` code; an argument that does not match the interface raises ``TypeError``
before any request. Received mail is :class:`opngw.EmailMessage` (:mod:`opngw.email`)::

    mail = env.email("mail")
    sent = mail.send(EmailMessageBuilder(
        from_=EmailAddress("noreply@example.com", "Shop"), to="a@example.com",
        subject="Hi", text="Hello"))
    sent.message_id  # "<…@example.com>"
    mail.status(sent.message_id).events
"""

from __future__ import annotations

import base64
import json
import re
from collections.abc import Mapping, Sequence
from dataclasses import dataclass, field
from typing import TYPE_CHECKING, Any, Literal
from urllib.parse import quote

from ._errors import EmailSendError, TooLargeError, UnavailableError, invalid
from ._http import Call, decode_json, response_error

if TYPE_CHECKING:
    from ._env import BindingConfig, Env

__all__ = [
    "Attachment",
    "EmailAddress",
    "EmailBinding",
    "EmailEvent",
    "EmailMessageBuilder",
    "EmailSendResult",
    "EmailStatus",
    "OutgoingAttachment",
    "OutgoingEmail",
    "RawEmail",
]

MAX_IDEMPOTENCY_KEY = 255
IDEMPOTENCY_HEADER = "Idempotency-Key"

#: A ``Message-ID`` of opngw's form, ``<{uuid without dashes}@domain>``.
_OPNGW_MESSAGE_ID = re.compile(r"<?([0-9a-fA-F]{32})@[^<>@\s]+>?")


@dataclass(frozen=True)
class EmailAddress:
    """An address with a display name, as Cloudflare's ``EmailAddress``; both are required."""

    email: str
    name: str


#: One address: ``"a@example.com"``, ``"Shop <a@example.com>"`` or an :class:`EmailAddress`.
Address = str | EmailAddress


@dataclass(frozen=True)
class Attachment:
    """A file attached to an :class:`EmailMessageBuilder`, as Cloudflare's: ``bytes`` content is
    base64-encoded by the SDK, ``str`` content is base64 already. An ``inline`` part needs a
    ``content_id`` (the HTML references it as ``cid:``)."""

    content: bytes | str
    filename: str
    #: The media type (``image/png``, …).
    type: str
    disposition: Literal["attachment", "inline"] = "attachment"
    content_id: str | None = None


@dataclass(frozen=True, kw_only=True)
class EmailMessageBuilder:
    """Cloudflare's message builder: opngw builds, signs and sends the MIME message. At least one
    recipient in ``to``, ``cc`` or ``bcc`` (together at most 50), ``text``, ``html`` or both, at
    most 32 attachments, custom headers by Cloudflare's rules (opngw ADR-0117 §5)."""

    from_: Address
    subject: str
    to: Address | Sequence[Address] | None = None
    cc: Address | Sequence[Address] | None = None
    bcc: Address | Sequence[Address] | None = None
    reply_to: Address | None = None
    text: str | None = None
    html: str | None = None
    headers: Mapping[str, str] = field(default_factory=dict)
    attachments: Sequence[Attachment] = ()
    #: opngw: one-click unsubscribe (RFC 8058) for a message with exactly one recipient.
    unsubscribe: bool = False
    #: opngw: 1–255 characters; a repeated send with the same key and body within 24 hours
    #: answers the first message.
    idempotency_key: str | None = None


@dataclass(frozen=True)
class OutgoingAttachment:
    """ADR-0108's attachment; ``str`` content is sent as UTF-8.

    .. deprecated:: use :class:`Attachment`; removed in 0.3.0.
    """

    filename: str
    content: bytes | str
    content_type: str | None = None
    disposition: Literal["attachment", "inline"] | None = None
    content_id: str | None = None


@dataclass(frozen=True)
class OutgoingEmail:
    """ADR-0108's structured message.

    .. deprecated:: use :class:`EmailMessageBuilder`; removed in 0.3.0.
    """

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
    unsubscribe: bool = False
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
class EmailSendResult:
    """What :meth:`EmailBinding.send` returns, as Cloudflare's ``EmailSendResult``."""

    #: The message's ``Message-ID`` header (``<…@domain>``); :meth:`EmailBinding.status` takes
    #: it.
    message_id: str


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
class EmailStatus:
    """What :meth:`EmailBinding.status` returns (opngw's): the message's view with its events."""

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


def _opt_str(value: Any) -> str | None:
    return value if isinstance(value, str) else None


def _int(value: Any) -> int:
    try:
        return int(value)
    except (TypeError, ValueError):
        return 0


def _address(value: Any, what: str) -> str | dict[str, str]:
    """One address as the RPC takes it: a string, or ``{address, name}``."""
    if isinstance(value, str):
        if not value.strip():
            raise TypeError(f"{what} is an empty address")
        return value
    if isinstance(value, EmailAddress):
        if not isinstance(value.email, str) or not value.email.strip():
            raise TypeError(f"{what}: an EmailAddress needs an email")
        if not isinstance(value.name, str):
            raise TypeError(f"{what}: an EmailAddress needs a name")
        return {"address": value.email, "name": value.name}
    raise TypeError(f"{what} is a str or an EmailAddress")


def _addresses(value: Any, what: str) -> list[str | dict[str, str]]:
    if value is None:
        return []
    if isinstance(value, str | EmailAddress):
        return [_address(value, what)]
    if not isinstance(value, Sequence):
        raise TypeError(f"{what} is an address or a list of addresses")
    return [_address(v, what) for v in value]


def _attachment(value: Any, i: int) -> dict[str, Any]:
    what = f"attachments[{i}]"
    if not isinstance(value, Attachment):
        raise TypeError(f"{what} is an Attachment")
    if not isinstance(value.filename, str) or not value.filename:
        raise TypeError(f"{what} needs a filename")
    if not isinstance(value.type, str) or not value.type:
        raise TypeError(f"{what} needs a type")
    if value.disposition not in ("attachment", "inline"):
        raise TypeError(f"{what}: disposition is 'attachment' or 'inline'")
    if value.disposition == "inline" and not value.content_id:
        raise TypeError(f"{what}: an inline attachment needs a content_id")
    content = value.content
    if isinstance(content, bytes | bytearray | memoryview):
        encoded = base64.b64encode(bytes(content)).decode()
    elif isinstance(content, str):
        encoded = content  # Cloudflare's: a str is base64 already.
    else:
        raise TypeError(f"{what}: content is bytes or base64 text")
    out: dict[str, Any] = {
        "content": encoded,
        "filename": value.filename,
        "type": value.type,
        "disposition": value.disposition,
    }
    if value.content_id is not None:
        out["content_id"] = value.content_id
    return out


def _from_outgoing(message: OutgoingEmail) -> EmailMessageBuilder:
    """ADR-0108's shape as Cloudflare's builder."""
    return EmailMessageBuilder(
        from_=message.from_,
        to=message.to,
        cc=message.cc or None,
        bcc=message.bcc or None,
        reply_to=message.reply_to or None,
        subject=message.subject,
        text=message.text,
        html=message.html,
        headers=message.headers,
        attachments=[
            Attachment(
                content=a.content.encode() if isinstance(a.content, str) else a.content,
                filename=a.filename,
                type=a.content_type or "application/octet-stream",
                disposition=a.disposition or "attachment",
                content_id=a.content_id,
            )
            for a in message.attachments
        ],
        unsubscribe=message.unsubscribe,
        idempotency_key=message.idempotency_key,
    )


def _builder_body(message: EmailMessageBuilder) -> dict[str, Any]:
    """Cloudflare's builder as the RPC takes it (ADR-0117 §1)."""
    body: dict[str, Any] = {"from": _address(message.from_, "from_")}
    count = 0
    for name in ("to", "cc", "bcc"):
        value = getattr(message, name)
        if value is None:
            continue
        listed = _addresses(value, name)
        count += len(listed)
        body[name] = listed
    if count == 0:
        raise TypeError("a message needs at least one recipient in to, cc or bcc")
    if message.reply_to is not None:
        body["reply_to"] = _address(message.reply_to, "reply_to")
    if not isinstance(message.subject, str):
        raise TypeError("subject is a str")
    body["subject"] = message.subject
    for name in ("text", "html"):
        value = getattr(message, name)
        if value is not None:
            if not isinstance(value, str):
                raise TypeError(f"{name} is a str")
            body[name] = value
    if message.headers:
        if not isinstance(message.headers, Mapping) or not all(
            isinstance(k, str) and isinstance(v, str) for k, v in message.headers.items()
        ):
            raise TypeError("headers maps str to str")
        body["headers"] = dict(message.headers)
    if message.attachments:
        body["attachments"] = [_attachment(a, i) for i, a in enumerate(message.attachments)]
    if message.unsubscribe:
        body["unsubscribe"] = True
    return body


def _check_key(key: Any) -> str | None:
    if key is None:
        return None
    if not isinstance(key, str) or not 1 <= len(key) <= MAX_IDEMPOTENCY_KEY:
        raise TypeError("an idempotency key has 1–255 characters")
    return key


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
    }


class EmailBinding:
    """An email binding, Cloudflare's ``send_email``. Safe for concurrent use."""

    def __init__(self, env: Env, name: str, config: BindingConfig) -> None:
        self._env = env
        self.name = name
        self._config = config

    def _url(self, rest: str) -> str:
        base = self._env.base_url(self.name, self._config.url)
        return f"{base}/v1/email/{quote(self.name, safe='')}/{rest}"

    def _post(self, call_name: str, body: dict[str, Any], key: str | None) -> EmailSendResult:
        call = Call("POST", self._url(call_name), self.name)
        call.headers = {"Content-Type": "application/json"}
        if key is not None:
            call.headers[IDEMPOTENCY_HEADER] = key
        call.body = json.dumps(body, separators=(",", ":"), ensure_ascii=False).encode()
        response = self._env.http.send(call)
        if response.status >= 300:
            error = response_error(response, call)
            if isinstance(error, TooLargeError):
                # The proxy's own size limit, before the email service saw the message.
                raise EmailSendError(
                    error.message,
                    code="E_CONTENT_TOO_LARGE",
                    status=error.status,
                    binding=self.name,
                ) from error
            raise error
        answer = decode_json(response, self.name)
        message_id = answer.get("message_id") if isinstance(answer, dict) else None
        if not isinstance(message_id, str) or not message_id:
            raise UnavailableError(
                "the answer has no message_id", code="unavailable", binding=self.name
            )
        return EmailSendResult(message_id)

    def send(
        self,
        message: EmailMessageBuilder | RawEmail | OutgoingEmail,
        *,
        idempotency_key: str | None = None,
    ) -> EmailSendResult:
        """Sends Cloudflare's message builder or a raw message and answers once opngw has
        queued it.

        Raises :class:`EmailSendError` with Cloudflare's ``E_*`` code (``retry_after`` on
        ``E_RATE_LIMIT_EXCEEDED``), ``TypeError`` for a message that does not match the
        interface (before any request).
        """
        if isinstance(message, RawEmail):
            return self.send_raw(
                message.from_,
                message.to,
                message.raw,
                idempotency_key=idempotency_key or message.idempotency_key,
            )
        if isinstance(message, OutgoingEmail):
            message = _from_outgoing(message)
        if not isinstance(message, EmailMessageBuilder):
            raise TypeError("send takes an EmailMessageBuilder or a RawEmail")
        key = _check_key(idempotency_key or message.idempotency_key)
        return self._post("send", _builder_body(message), key)

    def send_raw(
        self,
        from_: str,
        to: str | Sequence[str],
        raw: bytes | str,
        *,
        idempotency_key: str | None = None,
    ) -> EmailSendResult:
        """Sends a raw MIME message (bytes, or text); ``from_`` must be the address of its
        ``From`` header."""
        if not isinstance(from_, str) or not from_.strip():
            raise TypeError("a message needs a from address")
        recipients = [to] if isinstance(to, str) else list(to)
        if not recipients or not all(isinstance(r, str) and r.strip() for r in recipients):
            raise TypeError("a message needs at least one recipient")
        key = _check_key(idempotency_key)
        if not isinstance(raw, bytes | bytearray | memoryview | str):
            raise TypeError("raw is bytes or str")
        if not raw:
            raise TypeError("a raw message is empty")
        text = raw if isinstance(raw, str) else bytes(raw).decode("utf-8", "replace")
        body = {"from": from_, "recipients": recipients, "mime_message": text}
        return self._post("send_raw", body, key)

    def status(self, id: str) -> EmailStatus:  # noqa: A002
        """opngw's: the message (by its ``message_id`` or opngw's id) with its delivery events;
        raises :class:`MessageNotFoundError` for an unknown one."""
        if not id:
            raise invalid(self.name, "a message id must not be empty")
        match = _OPNGW_MESSAGE_ID.fullmatch(id)
        wanted = match.group(1).lower() if match else id
        call = Call("GET", self._url("messages/" + quote(wanted, safe="")), self.name)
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
        rest = {k: v for k, v in view.items() if k != "events"}
        return EmailStatus(**_view_fields(view), events=events, view=rest)

    def __repr__(self) -> str:
        return f"EmailBinding({self.name!r})"
