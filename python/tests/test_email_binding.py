"""Email bindings (kind email, opngw ADR-0117 §4): Cloudflare's send_email against the fake proxy
(builder mapping, raw messages, E_* errors, argument checks) and the dev runtime's local email
binding with the email service's limits and header rules."""

from __future__ import annotations

import asyncio
import base64
import json
import re
from pathlib import Path
from typing import Any

import pytest
from conftest import Answer, FakeProxy, error

import opngw
from opngw.dev import Binding, Runtime

MESSAGE_ID = "<0193aa00bb11cc22dd33ee44ff550066@example.com>"
SENT: dict[str, Any] = {
    "message_id": MESSAGE_ID,
    "queued": ["ada@example.com"],
    "suppressed_recipients": [],
}
VIEW: dict[str, Any] = {
    "id": "0193aa00-bb11-cc22-dd33-ee44ff550066",
    "status": "sent",
    "from": "noreply@example.com",
    "recipients": ["ada@example.com"],
    "size": 512,
    "attempts": 1,
    "last_error": None,
    "created_at": "2026-12-05T10:00:00.000Z",
    "sent_at": "t2",
}


def mail_of(proxy: FakeProxy) -> opngw.EmailBinding:
    return proxy.env({"mail": {"kind": "email"}, "jobs": {"kind": "queue"}}).email("mail")


def simple(**changes: Any) -> opngw.EmailMessageBuilder:
    fields: dict[str, Any] = {
        "from_": "a@example.com",
        "to": "b@example.com",
        "subject": "s",
        "text": "t",
    }
    fields.update(changes)
    return opngw.EmailMessageBuilder(**fields)


def test_builder_send(proxy: FakeProxy) -> None:
    proxy.on("POST", "/v1/email/mail/send", Answer(200, SENT))
    mail = mail_of(proxy)
    sent = mail.send(
        opngw.EmailMessageBuilder(
            from_=opngw.EmailAddress("noreply@example.com", "Shop"),
            to=["ada@example.com", opngw.EmailAddress("bob@example.com", "Bob")],
            cc="c@example.com",
            bcc=opngw.EmailAddress("d@example.com", ""),
            reply_to=opngw.EmailAddress("help@example.com", "Help"),
            subject="Receipt",
            text="Thanks",
            html="<p>Thanks</p>",
            headers={"X-Order": "7"},
            attachments=[
                opngw.Attachment("aGk=", "a.txt", "text/plain"),
                opngw.Attachment(
                    b"\x89PNG", "logo.png", "image/png", disposition="inline", content_id="logo"
                ),
            ],
            idempotency_key="order-7",
        )
    )
    assert sent == opngw.EmailSendResult(MESSAGE_ID)
    request = proxy.last
    assert (request.method, request.path) == ("POST", "/v1/email/mail/send")
    assert request.headers["idempotency-key"] == "order-7"
    assert json.loads(request.body) == {
        "from": {"address": "noreply@example.com", "name": "Shop"},
        "to": ["ada@example.com", {"address": "bob@example.com", "name": "Bob"}],
        "cc": ["c@example.com"],
        "bcc": [{"address": "d@example.com", "name": ""}],
        "reply_to": {"address": "help@example.com", "name": "Help"},
        "subject": "Receipt",
        "text": "Thanks",
        "html": "<p>Thanks</p>",
        "headers": {"X-Order": "7"},
        "attachments": [
            {"content": "aGk=", "filename": "a.txt", "type": "text/plain",
             "disposition": "attachment"},
            {"content": base64.b64encode(b"\x89PNG").decode(), "filename": "logo.png",
             "type": "image/png", "disposition": "inline", "content_id": "logo"},
        ],
    }  # fmt: skip
    mail.send(simple(unsubscribe=True), idempotency_key="other")
    assert proxy.last.headers["idempotency-key"] == "other"
    assert json.loads(proxy.last.body)["unsubscribe"] is True


def test_deprecated_shape(proxy: FakeProxy) -> None:
    proxy.on("POST", "/v1/email/mail/send", Answer(200, SENT))
    mail_of(proxy).send(
        opngw.OutgoingEmail(
            from_="a@example.com",
            to="b@example.com",
            subject="s",
            text="t",
            attachments=[opngw.OutgoingAttachment("a.txt", "hällo")],
        )
    )
    assert json.loads(proxy.last.body) == {
        "from": "a@example.com",
        "to": ["b@example.com"],
        "subject": "s",
        "text": "t",
        "attachments": [
            {"content": base64.b64encode("hällo".encode()).decode(), "filename": "a.txt",
             "type": "application/octet-stream", "disposition": "attachment"},
        ],
    }  # fmt: skip


def test_raw_send(proxy: FakeProxy) -> None:
    proxy.on("POST", "/v1/email/mail/send_raw", Answer(200, SENT))
    mail = mail_of(proxy)
    mime = "From: a@example.com\r\nTo: b@example.com\r\nSubject: x\r\n\r\nhi\r\n"
    assert mail.send(opngw.RawEmail("a@example.com", "b@example.com", mime.encode())) == (
        opngw.EmailSendResult(MESSAGE_ID)
    )
    first = proxy.last
    mail.send_raw("a@example.com", ["b@example.com", "c@example.com"], mime, idempotency_key="k")
    assert first.path == "/v1/email/mail/send_raw"
    assert json.loads(first.body) == {
        "from": "a@example.com",
        "recipients": ["b@example.com"],
        "mime_message": mime,
    }
    assert "idempotency-key" not in first.headers
    assert json.loads(proxy.last.body)["recipients"] == ["b@example.com", "c@example.com"]
    assert proxy.last.headers["idempotency-key"] == "k"


def test_errors(proxy: FakeProxy) -> None:
    mail = mail_of(proxy)
    cases = [
        (400, "E_VALIDATION_ERROR"),
        (400, "E_TOO_MANY_RECIPIENTS"),
        (400, "E_TOO_MANY_ATTACHMENTS"),
        (400, "E_HEADER_NOT_ALLOWED"),
        (400, "E_CONTENT_TOO_LARGE"),
        (400, "E_RECIPIENT_SUPPRESSED"),
        (403, "E_SENDER_NOT_VERIFIED"),
        (403, "E_RECIPIENT_NOT_ALLOWED"),
        (403, "E_SENDER_DOMAIN_NOT_AVAILABLE"),
        (409, "E_EMAIL_SENDING_NOT_READY"),
        (500, "E_INTERNAL_SERVER_ERROR"),
    ]
    for status, code in cases:
        proxy.on("POST", "/v1/email/mail/send", error(status, code, f"{code} happened"))
        with pytest.raises(opngw.EmailSendError) as caught:
            mail.send(simple())
        assert (caught.value.code, caught.value.status) == (code, status)
        assert caught.value.message == f"{code} happened"
    limited = error(429, "E_RATE_LIMIT_EXCEEDED")
    limited.headers["Retry-After"] = "30"
    proxy.on("POST", "/v1/email/mail/send_raw", limited)
    with pytest.raises(opngw.EmailSendError) as caught_limit:
        mail.send_raw("a@example.com", "b@example.com", b"x")
    assert (caught_limit.value.code, caught_limit.value.retry_after) == (
        "E_RATE_LIMIT_EXCEEDED",
        30,
    )
    proxy.on("POST", "/v1/email/mail/send", error(413, "too_large"))
    with pytest.raises(opngw.EmailSendError) as big:
        mail.send(simple())
    assert (big.value.code, big.value.status) == ("E_CONTENT_TOO_LARGE", 413)
    proxy.on("POST", "/v1/email/mail/send", error(404, "binding_not_found"))
    with pytest.raises(opngw.BindingNotFoundError):
        mail.send(simple())
    proxy.on("POST", "/v1/email/mail/send", Answer(503))
    with pytest.raises(opngw.UnavailableError):
        mail.send(simple())
    with pytest.raises(opngw.WrongKindError):
        proxy.env({"jobs": {"kind": "queue"}}).email("jobs")


def test_type_errors_before_any_request(proxy: FakeProxy) -> None:
    mail = mail_of(proxy)
    count = len(proxy.requests)
    bad: list[Any] = [
        None,
        "text",
        simple(to=None),
        simple(to=[]),
        simple(from_=""),
        simple(from_=opngw.EmailAddress("", "x")),
        simple(to=[opngw.EmailAddress("b@example.com", None)]),  # type: ignore[arg-type]
        simple(reply_to=7),
        simple(subject=7),
        simple(headers={"X-A": 1}),
        simple(attachments=[{"content": "aGk="}]),
        simple(attachments=[opngw.Attachment("aGk=", "", "text/plain")]),
        simple(attachments=[opngw.Attachment("aGk=", "a", "")]),
        simple(attachments=[opngw.Attachment("aGk=", "a", "t", disposition="x")]),  # type: ignore[arg-type]
        simple(attachments=[opngw.Attachment("aGk=", "a", "t", disposition="inline")]),
        simple(attachments=[opngw.Attachment(5, "a", "t")]),  # type: ignore[arg-type]
        simple(idempotency_key="k" * 256),
    ]
    for message in bad:
        with pytest.raises(TypeError) as caught:
            mail.send(message)
        assert not hasattr(caught.value, "code")
    for args in [("", "b@example.com", b"x"), ("a@example.com", [], b"x"),
                 ("a@example.com", "b@example.com", b"")]:  # fmt: skip
        with pytest.raises(TypeError):
            mail.send_raw(*args)
    assert len(proxy.requests) == count


def test_status(proxy: FakeProxy) -> None:
    events = [
        {"id": "e1", "type": "queued", "created_at": "t1"},
        {"id": "e2", "type": "sent", "recipient": "ada@example.com", "detail": "250 ok",
         "created_at": "t2"},
    ]  # fmt: skip
    proxy.on(
        "GET",
        "/v1/email/mail/messages/0193aa00bb11cc22dd33ee44ff550066",
        Answer(body={**VIEW, "events": events}),
    )
    proxy.on("GET", "/v1/email/mail/messages/nope", error(404, "message_not_found"))
    mail = mail_of(proxy)
    status = mail.status(MESSAGE_ID)
    assert (status.status, status.sent_at, status.last_error) == ("sent", "t2", None)
    assert status.events == [
        opngw.EmailEvent("e1", "queued", "t1"),
        opngw.EmailEvent("e2", "sent", "t2", "ada@example.com", "250 ok"),
    ]
    assert "events" not in status.view
    with pytest.raises(opngw.MessageNotFoundError) as missing:
        mail.status("nope")
    assert isinstance(missing.value, opngw.NotFoundError)


def test_async(proxy: FakeProxy) -> None:
    proxy.on("POST", "/v1/email/mail/send", Answer(200, SENT))
    proxy.on("POST", "/v1/email/mail/send_raw", Answer(200, SENT))
    proxy.on("GET", "/v1/email/mail/messages/", Answer(body={**VIEW, "events": []}))
    aenv = proxy.env({"mail": {"kind": "email"}}).aio

    async def main() -> None:
        mail = aenv.email("mail")
        sent = await mail.send(simple(), idempotency_key="j")
        assert sent.message_id == MESSAGE_ID
        assert proxy.last.headers["idempotency-key"] == "j"
        raw = await mail.send_raw("a@example.com", "b@example.com", b"x", idempotency_key="k")
        assert raw.message_id == MESSAGE_ID
        assert proxy.last.headers["idempotency-key"] == "k"
        assert (await mail.status(sent.message_id)).events == []

    asyncio.run(main())


# --- the dev runtime --------------------------------------------------------------------------


def dev_bindings() -> dict[str, Binding]:
    return {
        "mail": Binding(
            "email",
            allowed_sender_addresses=["noreply@example.com", "example.org"],
            allowed_destination_addresses=["Ada@example.com", "bob@example.com"],
        ),
        "ops": Binding("email", destination_address="ops@example.com"),
        "open": Binding("email"),
    }


def test_dev_email(tmp_path: Path, capsys: pytest.CaptureFixture[str]) -> None:
    with Runtime(bindings=dev_bindings(), dir=str(tmp_path)) as dev:
        env = dev.env()
        mail = env.email("mail")
        message = opngw.EmailMessageBuilder(
            from_=opngw.EmailAddress("NoReply@example.com", "Shop"),
            to="ada@example.com",
            bcc=["bob@example.com"],
            subject="Receipt",
            text="Thanks",
            headers={"X-Order": "7", "List-Unsubscribe": "<https://example.com/u>"},
            attachments=[opngw.Attachment(b"hi", "a.txt", "text/plain")],
            idempotency_key="order-7",
        )
        sent = mail.send(message)
        assert re.fullmatch(r"<[0-9a-f]{32}@example\.com>", sent.message_id)
        status = mail.status(sent.message_id)
        assert status.recipients == ["ada@example.com", "bob@example.com"]
        assert [e.type for e in status.events] == ["queued", "sent"]
        eml = (tmp_path / "email" / "mail" / f"{status.id}.eml").read_bytes()
        assert b'From: "Shop" <NoReply@example.com>\r\n' in eml
        assert b"To: ada@example.com\r\n" in eml
        assert f"Message-ID: {sent.message_id}\r\n".encode() in eml
        assert b"X-Order: 7\r\n" in eml
        assert b"bob@example.com" not in eml
        assert b'Content-Disposition: attachment; filename="a.txt"' in eml
        assert base64.b64encode(b"hi") in eml
        assert len(eml) == status.size
        assert f"opngw dev: email mail: {status.id} from" in capsys.readouterr().err

        assert mail.send(message) == sent
        with pytest.raises(opngw.EmailSendError) as conflict:
            mail.send(simple(from_="noreply@example.com", to="ada@example.com"),
                      idempotency_key="order-7")  # fmt: skip
        assert (conflict.value.code, conflict.value.status) == ("E_VALIDATION_ERROR", 409)

        raw = b"From: noreply@example.com\r\nSubject: raw\r\n\r\nbody\r\n"
        sent_raw = mail.send_raw("noreply@example.com", "ada@example.com", raw)
        raw_status = mail.status(sent_raw.message_id)
        assert (tmp_path / "email" / "mail" / f"{raw_status.id}.eml").read_bytes() == (
            f"Message-ID: {sent_raw.message_id}\r\n".encode() + raw
        )
        own = b"Message-ID: <own@example.org>\r\nFrom: x@example.org\r\n\r\nbody\r\n"
        kept = mail.send(opngw.RawEmail("x@example.org", "bob@example.com", own))
        assert kept.message_id == "<own@example.org>"

        with pytest.raises(opngw.EmailSendError) as sender:
            mail.send(simple(from_="eve@example.net", to="ada@example.com"))
        assert (sender.value.code, sender.value.status) == ("E_SENDER_NOT_VERIFIED", 403)
        with pytest.raises(opngw.EmailSendError) as dest:
            mail.send_raw("noreply@example.com", ["ada@example.com", "eve@example.com"], raw)
        assert (dest.value.code, dest.value.status) == ("E_RECIPIENT_NOT_ALLOWED", 403)
        ops = env.email("ops")
        mime = b"From: x@anywhere.com\r\n\r\nx"
        assert ops.send_raw("x@anywhere.com", "OPS@example.com", mime).message_id
        with pytest.raises(opngw.EmailSendError):
            ops.send_raw("x@anywhere.com", "other@example.com", mime)
        with pytest.raises(opngw.MessageNotFoundError):
            mail.status("nope")


def test_dev_email_limits_and_headers() -> None:
    many = [f"r{i}@example.org" for i in range(51)]
    attachment = opngw.Attachment("aGk=", "a.txt", "text/plain")
    names = [
        "List-Id", "List-Archive", "List-Help", "List-Owner", "List-Post", "List-Subscribe",
        "Keywords", "Comments", "Organization", "Expires", "Reply-By", "Archived-At",
        "In-Reply-To", "References", "Thread-Index", "Thread-Topic", "Auto-Submitted",
        "Content-Language", "Require-Recipient-Valid-Since", "OTP-Token",
    ]  # fmt: skip
    listed = dict.fromkeys(names, "v")
    listed["Precedence"] = "bulk"
    cases: list[tuple[opngw.EmailMessageBuilder, str]] = [
        (simple(to=many), "E_TOO_MANY_RECIPIENTS"),
        (simple(to=many[:20], cc=many[20:40], bcc=many[40:]), "E_TOO_MANY_RECIPIENTS"),
        (simple(attachments=[attachment] * 33), "E_TOO_MANY_ATTACHMENTS"),
        (simple(subject=""), "E_VALIDATION_ERROR"),
        (simple(subject="x" * 999), "E_VALIDATION_ERROR"),
        (simple(text=""), "E_VALIDATION_ERROR"),
        (simple(to="not an address"), "E_VALIDATION_ERROR"),
        (simple(attachments=[opngw.Attachment("*no*", "a", "t")]), "E_VALIDATION_ERROR"),
        (simple(headers={"Received": "x"}), "E_HEADER_NOT_ALLOWED"),
        (simple(headers={"Message-ID": "<x@y>"}), "E_HEADER_NOT_ALLOWED"),
        (simple(headers={"X-Opngw-Tenant": "x"}), "E_HEADER_NOT_ALLOWED"),
        (simple(headers={"OTP-Token": "1", "otp-token": "2"}), "E_HEADER_NOT_ALLOWED"),
        (simple(headers={"Subject": "x"}), "E_HEADER_USE_API_FIELD"),
        (simple(headers={"reply-to": "x@y.z"}), "E_HEADER_USE_API_FIELD"),
        (simple(headers={"X-A": "a\r\nBcc: x@y.z"}), "E_HEADER_VALUE_INVALID"),
        (simple(headers={"X-A": " "}), "E_HEADER_VALUE_INVALID"),
        (simple(headers={"Importance": "extreme"}), "E_HEADER_VALUE_INVALID"),
        (simple(headers={"List-Unsubscribe": "<http://x.test/u>"}), "E_HEADER_VALUE_INVALID"),
        (
            simple(headers={"List-Unsubscribe-Post": "List-Unsubscribe=One-Click"}),
            "E_HEADER_VALUE_INVALID",
        ),
        (simple(headers={"X-A": "v" * 2049}), "E_HEADER_VALUE_TOO_LONG"),
        (simple(headers={"X-Ä": "v"}), "E_HEADER_NAME_INVALID"),
        (simple(headers={"X-a.b": "v"}), "E_HEADER_NAME_INVALID"),
        (simple(headers={"X-" + "n" * 99: "v"}), "E_HEADER_NAME_INVALID"),
        (simple(headers={f"X-H{i}": "v" * 2000 for i in range(9)}), "E_HEADERS_TOO_LARGE"),
        (simple(headers=listed), "E_HEADERS_TOO_MANY"),
        (
            simple(attachments=[opngw.Attachment(bytes(26 << 20), "big.bin", "a/b")]),
            "E_CONTENT_TOO_LARGE",
        ),
    ]
    with Runtime(bindings=dev_bindings()) as dev:
        mail = dev.env().email("open")
        for message, code in cases:
            with pytest.raises(opngw.EmailSendError) as caught:
                mail.send(message)
            assert caught.value.code == code, (code, str(message)[:200])
        ok = simple(
            to=many[:50],
            attachments=[attachment] * 32,
            headers={
                "List-Unsubscribe": "<https://example.com/u>, <mailto:u@example.com>",
                "List-Unsubscribe-Post": "List-Unsubscribe=One-Click",
                "Precedence": "Bulk",
                "X-Ok_1": "v",
            },
        )
        assert mail.send(ok).message_id
        for to, mime, code in [
            ("b@example.org", "no headers here", "E_VALIDATION_ERROR"),
            ("b@example.org", "Subject: x\r\n\r\nbody", "E_FIELD_MISSING"),
            (many, "From: a@example.com\r\n\r\nx", "E_TOO_MANY_RECIPIENTS"),
        ]:
            with pytest.raises(opngw.EmailSendError) as raw_error:
                mail.send_raw("a@example.com", to, mime)
            assert raw_error.value.code == code


def test_dev_email_config() -> None:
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
