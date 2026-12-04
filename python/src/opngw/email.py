"""Received mail for a component's email handler (opngw ADR-0111 §6).

Like Cloudflare Email Workers: a routing rule with ``action: worker`` sends a message to a
component that declares ``triggers.email: true``, and the control plane calls
``POST /.opngw/v1/email`` with it. The handler rejects it, forwards it to verified destinations
or replies to its sender; the calls are collected and carried out by the control plane after the
handler returns. :class:`opngw.Invocations` (``email=``) answers the call::

    def on_mail(message: opngw.EmailMessage) -> None:
        if message.auth.dmarc == "fail":
            message.set_reject("DMARC failed")
            return
        message.forward("support@example.net", {"X-Ticket": "42"})
        message.reply(subject=f"Re: {message.subject}", text="Thanks, got it.")
"""

from __future__ import annotations

import base64
import binascii
import datetime as dt
import threading
from collections.abc import Mapping
from dataclasses import dataclass, field
from typing import Any

__all__ = ["EMAIL_PATH", "EmailAttachment", "EmailAuth", "EmailMessage"]

#: Path of a received message.
EMAIL_PATH = "/.opngw/v1/email"


@dataclass(frozen=True)
class EmailAuth:
    """SPF, DKIM and DMARC of a received message, as the edge checked them."""

    spf: str = "none"
    dkim: str = "none"
    dmarc: str = "none"
    #: The From domain's DMARC policy (``none``, ``quarantine``, ``reject``), when it has one.
    dmarc_policy: str | None = None


@dataclass(frozen=True)
class EmailAttachment:
    """An attachment of a received message (its content is in ``raw``)."""

    content_type: str
    size: int
    filename: str | None = None


def _str(value: Any) -> str | None:
    return value if isinstance(value, str) else None


def _check_header(name: str, value: str) -> None:
    if not name or any(c in name for c in " :\r\n") or any(c in value for c in "\r\n"):
        raise ValueError(f"header {name!r} is not valid")


@dataclass
class EmailMessage:
    """A received message, like ``ForwardableEmailMessage`` on Workers.

    Its methods record what the handler decides; :meth:`answer` is the answer to the control
    plane.
    """

    #: The envelope sender (``""`` for a bounce).
    from_: str
    #: The one recipient this call is for.
    to: str
    #: The header fields in order, as (name, value).
    headers: list[tuple[str, str]]
    #: The whole message as received.
    raw: bytes
    #: The size of ``raw`` in bytes.
    raw_size: int
    #: The message's id in opngw's activity log.
    id: str = ""
    #: The routing domain the message came in for.
    domain: str = ""
    received_at: dt.datetime | None = None
    subject: str | None = None
    #: The ``Message-ID`` header, with its angle brackets.
    message_id: str | None = None
    #: The bodies; ``None`` when the message had none or was ``truncated``.
    text: str | None = None
    html: str | None = None
    attachments: list[EmailAttachment] = field(default_factory=list)
    #: ``text`` and ``html`` were left out to keep the call within 1 MiB; ``raw`` is complete.
    truncated: bool = False
    auth: EmailAuth = field(default_factory=EmailAuth)
    _reject: str | None = field(default=None, repr=False)
    _forward: list[dict[str, Any]] = field(default_factory=list, repr=False)
    _reply: list[dict[str, Any]] = field(default_factory=list, repr=False)
    _lock: threading.Lock = field(default_factory=threading.Lock, repr=False)

    @classmethod
    def from_json(cls, fields: Mapping[str, Any]) -> EmailMessage:
        """The message of a call's JSON body; ``ValueError`` when it is not one."""
        try:
            raw = base64.b64decode(fields.get("raw") or "", validate=True)
        except (binascii.Error, TypeError) as error:
            raise ValueError("raw is not base64") from error
        headers = [
            (str(h[0]), str(h[1]))
            for h in fields.get("headers") or []
            if isinstance(h, list | tuple) and len(h) == 2
        ]
        received = _str(fields.get("received_at"))
        auth = fields.get("auth") if isinstance(fields.get("auth"), dict) else {}
        assert isinstance(auth, dict)
        attachments = [
            EmailAttachment(
                content_type=_str(a.get("content_type")) or "application/octet-stream",
                size=int(a.get("size") or 0),
                filename=_str(a.get("filename")),
            )
            for a in fields.get("attachments") or []
            if isinstance(a, dict)
        ]
        size = fields.get("raw_size")
        return cls(
            from_=_str(fields.get("from")) or "",
            to=_str(fields.get("to")) or "",
            headers=headers,
            raw=raw,
            raw_size=size if isinstance(size, int) and not isinstance(size, bool) else len(raw),
            id=_str(fields.get("id")) or "",
            domain=_str(fields.get("domain")) or "",
            received_at=dt.datetime.fromisoformat(received.replace("Z", "+00:00"))
            if received
            else None,
            subject=_str(fields.get("subject")),
            message_id=_str(fields.get("message_id")),
            text=_str(fields.get("text")),
            html=_str(fields.get("html")),
            attachments=attachments,
            truncated=fields.get("truncated") is True,
            auth=EmailAuth(
                spf=_str(auth.get("spf")) or "none",
                dkim=_str(auth.get("dkim")) or "none",
                dmarc=_str(auth.get("dmarc")) or "none",
                dmarc_policy=_str(auth.get("dmarc_policy")),
            ),
        )

    def header(self, name: str) -> str | None:
        """The first value of the header field ``name`` (case-insensitive)."""
        lower = name.lower()
        for k, v in self.headers:
            if k.lower() == lower:
                return v
        return None

    def set_reject(self, reason: str) -> None:
        """Rejects the message: the sender gets ``550 5.7.1 <reason>``; forwards and the reply
        are dropped."""
        with self._lock:
            self._reject = reason

    def forward(self, rcpt_to: str, headers: Mapping[str, str] | None = None) -> None:
        """Forwards the message to ``rcpt_to``, a verified destination of the tenant, with extra
        ``X-`` headers (not ``X-Opngw-``); carried out after the handler returns."""
        extra = dict(headers or {})
        for name, value in extra.items():
            lower = name.lower()
            if not lower.startswith("x-") or lower.startswith("x-opngw-"):
                raise ValueError(f"forward() takes only X- headers, not {name}")
            _check_header(name, value)
        with self._lock:
            self._forward.append({"to": rcpt_to, "headers": extra})

    def reply(
        self,
        *,
        subject: str | None = None,
        text: str | None = None,
        html: str | None = None,
        headers: Mapping[str, str] | None = None,
        raw: bytes | str | None = None,
    ) -> None:
        """Replies to the envelope sender, at most once (``RuntimeError`` otherwise): ``raw``, a
        whole MIME message whose From is the original recipient, or the structured fields.

        Sent through opngw's send queue after the handler returns (never to a bounce, an
        automatic message or a sender that failed DMARC).
        """
        out: dict[str, Any] = {}
        if raw is not None:
            data = raw.encode() if isinstance(raw, str) else raw
            out["raw"] = base64.b64encode(data).decode("ascii")
        else:
            for key, value in (("subject", subject), ("text", text), ("html", html)):
                if value is not None:
                    out[key] = value
            if headers:
                for name, value in headers.items():
                    _check_header(name, value)
                out["headers"] = dict(headers)
        with self._lock:
            if self._reply:
                raise RuntimeError("reply() can be called once")
            self._reply.append(out)

    def answer(self) -> dict[str, Any]:
        """The answer the calls make (``{}`` for nothing); a reject wins over everything else."""
        with self._lock:
            if self._reject is not None:
                return {"reject": self._reject}
            out: dict[str, Any] = {}
            if self._forward:
                out["forward"] = list(self._forward)
            if self._reply:
                out["reply"] = list(self._reply)
            return out
