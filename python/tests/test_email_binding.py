"""Email bindings (kind email, opngw ADR-0108 §8): sends, statuses and errors against the fake
proxy, and the dev runtime's local email binding."""

from __future__ import annotations

import asyncio
import base64
import json
from collections.abc import Callable
from pathlib import Path
from typing import Any

import pytest
from conftest import Answer, FakeProxy, Request, error

import opngw
from opngw.dev import Binding, Runtime

VIEW: dict[str, Any] = {
    "id": "m-1",
    "status": "queued",
    "from": "noreply@example.com",
    "recipients": ["ada@example.com"],
    "size": 512,
    "attempts": 0,
    "last_error": None,
    "idempotency_key": None,
    "created_at": "2026-12-05T10:00:00.000Z",
    "sent_at": None,
    "next_attempt_at": "2026-12-05T10:00:00.000Z",
}


def mail_of(proxy: FakeProxy) -> opngw.EmailBinding:
    return proxy.env({"mail": {"kind": "email"}, "jobs": {"kind": "queue"}}).email("mail")


def test_structured_send(proxy: FakeProxy) -> None:
    proxy.on("POST", "/v1/email/mail/messages", Answer(202, VIEW))
    mail = mail_of(proxy)
    sent = mail.send(
        opngw.OutgoingEmail(
            from_="noreply@example.com",
            to="ada@example.com",
            cc=["c@example.com"],
            bcc=["b@example.com"],
            reply_to="help@example.com",
            subject="Receipt",
            text="Thanks",
            html="<p>Thanks</p>",
            headers={"X-Order": "7"},
            attachments=[
                opngw.OutgoingAttachment("a.txt", "hällo"),
                opngw.OutgoingAttachment(
                    "logo.png",
                    b"\x89PNG",
                    content_type="image/png",
                    disposition="inline",
                    content_id="logo",
                ),
            ],
            unsubscribe=True,
        )
    )
    assert (sent.id, sent.status, sent.from_, sent.size) == ("m-1", "queued", VIEW["from"], 512)
    assert sent.recipients == ["ada@example.com"]
    assert not sent.replayed
    assert sent.view["next_attempt_at"] == VIEW["next_attempt_at"]
    request = proxy.last
    assert request.headers["content-type"] == "application/json"
    assert "idempotency-key" not in request.headers
    assert request.json() == {
        "from": "noreply@example.com",
        "to": ["ada@example.com"],
        "cc": ["c@example.com"],
        "bcc": ["b@example.com"],
        "reply_to": "help@example.com",
        "subject": "Receipt",
        "text": "Thanks",
        "html": "<p>Thanks</p>",
        "headers": {"X-Order": "7"},
        "attachments": [
            {"filename": "a.txt", "content": base64.b64encode("hällo".encode()).decode()},
            {
                "filename": "logo.png",
                "content": base64.b64encode(b"\x89PNG").decode(),
                "content_type": "image/png",
                "disposition": "inline",
                "content_id": "logo",
            },
        ],
        "unsubscribe": True,
    }
    mail.send(
        opngw.OutgoingEmail(from_="a@example.com", to=["b@example.com"], subject="s", text="t")
    )
    assert proxy.last.json() == {
        "from": "a@example.com",
        "to": ["b@example.com"],
        "subject": "s",
        "text": "t",
    }


def test_raw_send_and_idempotency(proxy: FakeProxy) -> None:
    def answer(r: Request) -> Answer:
        if r.headers.get("idempotency-key") == "again":
            return Answer(200, VIEW, {"Idempotent-Replayed": "true"})
        return Answer(202, VIEW)

    proxy.on("POST", "/v1/email/mail/messages", answer)
    mail = mail_of(proxy)
    mime = b"From: a@example.com\r\nTo: b@example.com\r\nSubject: s\r\n\r\nhi\r\n"
    sent = mail.send_raw("a@example.com", "b@example.com", mime, idempotency_key="k-1")
    assert not sent.replayed
    assert proxy.last.headers["idempotency-key"] == "k-1"
    assert proxy.last.json() == {
        "from": "a@example.com",
        "to": ["b@example.com"],
        "raw": base64.b64encode(mime).decode(),
    }
    again = mail.send(opngw.RawEmail("a@example.com", ["b@example.com"], mime, "again"))
    assert again.replayed
    assert proxy.last.headers["idempotency-key"] == "again"
    mail.send_raw("a@example.com", ["b@example.com", "c@example.com"], "text message")
    assert proxy.last.json()["raw"] == base64.b64encode(b"text message").decode()
    assert proxy.last.json()["to"] == ["b@example.com", "c@example.com"]
    count = len(proxy.requests)
    bad_calls: list[Callable[[], object]] = [
        lambda: mail.send_raw("", "b@example.com", mime),
        lambda: mail.send_raw("a@example.com", [], mime),
        lambda: mail.send_raw("a@example.com", "b@example.com", b""),
        lambda: mail.send_raw("a@example.com", "b@example.com", mime, idempotency_key=""),
        lambda: mail.send_raw("a@example.com", "b@example.com", mime, idempotency_key="k" * 256),
        lambda: mail.send(opngw.OutgoingEmail(from_="a@x.com", to=[], subject="s", text="t")),
    ]
    for bad in bad_calls:
        with pytest.raises(opngw.InvalidRequestError):
            bad()
    assert len(proxy.requests) == count


def test_errors(proxy: FakeProxy) -> None:
    mail = mail_of(proxy)
    message = opngw.RawEmail("a@example.com", "b@example.com", b"x")
    cases: list[tuple[Answer, type[opngw.OpngwError], str]] = [
        (error(403, "from_not_allowed"), opngw.RejectedError, "from_not_allowed"),
        (error(403, "destination_not_allowed"), opngw.RejectedError, "destination_not_allowed"),
        (error(422, "domain_not_verified"), opngw.RejectedError, "domain_not_verified"),
        (error(422, "recipient_suppressed"), opngw.RejectedError, "recipient_suppressed"),
        (error(409, "idempotency_conflict"), opngw.OpngwError, "idempotency_conflict"),
        (error(413, "too_large"), opngw.TooLargeError, "too_large"),
        (error(400, "invalid"), opngw.InvalidRequestError, "invalid"),
        (error(503, "unavailable"), opngw.UnavailableError, "unavailable"),
        (error(404, "binding_not_found"), opngw.BindingNotFoundError, "binding_not_found"),
        (Answer(503), opngw.UnavailableError, "unavailable"),
    ]
    for answer, cls, code in cases:
        proxy.on("POST", "/v1/email/mail/messages", answer)
        with pytest.raises(cls) as caught:
            mail.send(message)
        assert type(caught.value) is cls or cls is opngw.OpngwError
        assert caught.value.code == code
        assert caught.value.status == answer.status
    limited = error(429, "rate_limited")
    limited.headers["Retry-After"] = "30"
    proxy.on("POST", "/v1/email/mail/messages", limited)
    with pytest.raises(opngw.RateLimitedError) as caught_limit:
        mail.send(message)
    assert caught_limit.value.retry_after == 30
    proxy.on("POST", "/v1/email/mail/messages", error(429, "queue_full"))
    with pytest.raises(opngw.RateLimitedError) as caught_full:
        mail.send(message)
    assert (caught_full.value.code, caught_full.value.retry_after) == ("queue_full", None)
    proxy.on("POST", "/v1/email/mail/messages", Answer(429, headers={"retry-after": "2"}))
    with pytest.raises(opngw.RateLimitedError) as bare:
        mail.send(message)
    assert (bare.value.code, bare.value.retry_after) == ("rate_limited", 2)
    proxy.on("GET", "/v1/email/mail/messages/", error(404, "message_not_found"))
    with pytest.raises(opngw.MessageNotFoundError) as missing:
        mail.status("nope")
    assert isinstance(missing.value, opngw.NotFoundError)
    with pytest.raises(opngw.WrongKindError):
        proxy.env({"jobs": {"kind": "queue"}}).email("jobs")
    with pytest.raises(opngw.BindingNotFoundError):
        proxy.env({}).email("mail")


def test_status(proxy: FakeProxy) -> None:
    events = [
        {"id": "e1", "type": "queued", "created_at": "t1"},
        {"id": "e2", "type": "sent", "recipient": "ada@example.com", "detail": "250 ok",
         "created_at": "t2"},
    ]  # fmt: skip
    proxy.on(
        "GET",
        "/v1/email/mail/messages/m%2F1",
        Answer(body={**VIEW, "status": "sent", "sent_at": "t2", "events": events}),
    )
    status = mail_of(proxy).status("m/1")
    assert proxy.last.path == "/v1/email/mail/messages/m%2F1"
    assert (status.status, status.sent_at, status.last_error) == ("sent", "t2", None)
    assert status.events == [
        opngw.EmailEvent("e1", "queued", "t1"),
        opngw.EmailEvent("e2", "sent", "t2", "ada@example.com", "250 ok"),
    ]


def test_async(proxy: FakeProxy) -> None:
    proxy.on("POST", "/v1/email/mail/messages", Answer(202, VIEW))
    proxy.on("GET", "/v1/email/mail/messages/m-1", Answer(body={**VIEW, "events": []}))
    aenv = proxy.env({"mail": {"kind": "email"}}).aio

    async def main() -> None:
        mail = aenv.email("mail")
        sent = await mail.send(
            opngw.OutgoingEmail(from_="a@example.com", to="b@example.com", subject="s", html="h")
        )
        assert sent.id == "m-1"
        raw = await mail.send_raw("a@example.com", "b@example.com", b"x", idempotency_key="k")
        assert raw.status == "queued"
        assert proxy.last.headers["idempotency-key"] == "k"
        assert (await mail.status("m-1")).events == []

    asyncio.run(main())


# --- the dev runtime --------------------------------------------------------------------------


def test_dev_email(tmp_path: Path, capsys: pytest.CaptureFixture[str]) -> None:
    bindings = {
        "mail": Binding(
            "email",
            allowed_sender_addresses=["noreply@example.com", "example.org"],
            allowed_destination_addresses=["Ada@example.com", "bob@example.com"],
        ),
        "ops": Binding("email", destination_address="ops@example.com"),
    }
    with Runtime(bindings=bindings, dir=str(tmp_path)) as dev:
        assert json.loads(dev.bindings_json())["mail"] == {"kind": "email"}
        env = dev.env()
        mail = env.email("mail")
        sent = mail.send(
            opngw.OutgoingEmail(
                from_="noreply@example.com",
                to="ada@example.com",
                bcc=["bob@example.com"],
                subject="Receipt",
                text="Thanks",
                attachments=[opngw.OutgoingAttachment("a.txt", "hi", content_id="a")],
                idempotency_key="order-7",
            )
        )
        assert sent.status == "sent"
        assert sent.recipients == ["ada@example.com", "bob@example.com"]
        eml = (tmp_path / "email" / "mail" / f"{sent.id}.eml").read_bytes()
        assert len(eml) == sent.size
        assert b"Subject: Receipt\r\n" in eml
        assert b"Bcc" not in eml
        assert b'multipart/mixed; boundary="opngw-' in eml
        assert b'Content-Disposition: attachment; filename="a.txt"' in eml
        assert base64.b64encode(b"hi") in eml
        assert (
            f"opngw dev: email mail: {sent.id} from noreply@example.com" in capsys.readouterr().err
        )
        again = mail.send(
            opngw.OutgoingEmail(
                from_="noreply@example.com",
                to="ada@example.com",
                bcc=["bob@example.com"],
                subject="Receipt",
                text="Thanks",
                attachments=[opngw.OutgoingAttachment("a.txt", "hi", content_id="a")],
                idempotency_key="order-7",
            )
        )
        assert (again.id, again.replayed) == (sent.id, True)
        with pytest.raises(opngw.OpngwError) as conflict:
            mail.send_raw("noreply@example.com", "ada@example.com", b"x", idempotency_key="order-7")
        assert conflict.value.code == "idempotency_conflict"

        single = mail.send(
            opngw.OutgoingEmail(
                from_="any@example.org", to="ada@example.com", subject="s", html="<b>"
            )
        )
        single_eml = (tmp_path / "email" / "mail" / f"{single.id}.eml").read_bytes()
        assert b"Content-Type: text/html; charset=utf-8\r\n" in single_eml
        raw = b"From: noreply@example.com\r\nSubject: raw\r\n\r\nbody\r\n"
        sent_raw = mail.send_raw("noreply@example.com", "ada@example.com", raw)
        assert (tmp_path / "email" / "mail" / f"{sent_raw.id}.eml").read_bytes() == raw

        status = mail.status(sent.id)
        assert status.status == "sent"
        assert [e.type for e in status.events] == ["queued", "sent"]
        with pytest.raises(opngw.MessageNotFoundError):
            mail.status("nope")

        with pytest.raises(opngw.RejectedError) as sender:
            mail.send_raw("eve@example.net", "ada@example.com", raw)
        assert sender.value.code == "from_not_allowed"
        with pytest.raises(opngw.RejectedError) as dest:
            mail.send_raw("noreply@example.com", ["ada@example.com", "eve@example.com"], raw)
        assert (dest.value.code, dest.value.status) == ("destination_not_allowed", 403)
        ops = env.email("ops")
        assert ops.send_raw("x@anywhere.com", "OPS@example.com", raw).status == "sent"
        with pytest.raises(opngw.RejectedError):
            ops.send_raw("x@anywhere.com", "other@example.com", raw)
        with pytest.raises(opngw.InvalidRequestError):
            mail.send(
                opngw.OutgoingEmail(from_="noreply@example.com", to="ada@example.com", subject="s")
            )


def test_dev_email_in_memory_and_config() -> None:
    with pytest.raises(ValueError, match="exclude each other"):
        Runtime(
            bindings={
                "mail": Binding(
                    "email",
                    destination_address="a@example.com",
                    allowed_destination_addresses=["a@example.com"],
                )
            }
        )
    with Runtime(bindings={"mail": Binding("email")}) as dev:
        mail = dev.env().email("mail")
        sent = mail.send_raw("a@example.com", "b@example.com", b"Subject: x\r\n\r\ny")
        assert mail.status(sent.id).size == len(b"Subject: x\r\n\r\ny")
