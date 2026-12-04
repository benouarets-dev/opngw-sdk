from __future__ import annotations

import asyncio
import io
import json
from typing import Any
from wsgiref.util import setup_testing_defaults

import pytest

import opngw
from opngw.workflows import AsyncStep, Step, WorkflowEvent

AUTH = {"authorization": "Bearer s3cret"}
WORKFLOW_CALL = {
    "version": 1,
    "workflow": "checkout",
    "instance": {"id": "i1", "params": 2, "created_at": "2026-12-04T09:00:00Z"},
    "steps": {},
}


def body(value: Any) -> bytes:
    return json.dumps(value).encode()


def test_token_and_request_checks(monkeypatch: pytest.MonkeyPatch) -> None:
    inv = opngw.Invocations(scheduled=lambda c: None)
    assert inv.handle("GET", opngw.SCHEDULED_PATH, AUTH, b"{}") is None
    assert inv.handle("POST", "/other", AUTH, b"{}") is None
    monkeypatch.delenv(opngw.TOKEN_VARIABLE, raising=False)
    # No token configured: every invocation is refused.
    answer = inv.handle("POST", opngw.SCHEDULED_PATH, AUTH, b"{}")
    assert answer is not None
    assert answer.status == 401
    monkeypatch.setenv(opngw.TOKEN_VARIABLE, "s3cret")
    for headers in ({}, {"authorization": "Bearer nope"}, {"authorization": "s3cret"}):
        answer = inv.handle("POST", opngw.SCHEDULED_PATH, headers, b"{}")
        assert answer is not None
        assert answer.status == 401
        assert answer.json()["error"]["code"] == "unauthorized"
    answer = inv.handle("POST", opngw.SCHEDULED_PATH, [("Authorization", "Bearer s3cret")], b"[]")
    assert answer is not None
    assert answer.status == 400
    answer = inv.handle("POST", opngw.SCHEDULED_PATH, AUTH, b" " * ((1 << 20) + 1))
    assert answer is not None
    assert answer.status == 413
    answer = opngw.Invocations(token="t").handle(
        "POST", opngw.QUEUE_PATH, {"authorization": "Bearer t"}, b"{}"
    )
    assert answer is not None
    assert (answer.status, answer.json()["error"]["code"]) == (501, "no_handler")


@pytest.mark.parametrize("use_async", [False, True])
def test_scheduled(use_async: bool) -> None:
    fired: list[opngw.ScheduledController] = []

    def sync_handler(c: opngw.ScheduledController) -> None:
        fired.append(c)
        if c.cron == "fail":
            raise RuntimeError("cleanup failed")

    async def async_handler(c: opngw.ScheduledController) -> None:
        sync_handler(c)

    inv = opngw.Invocations(scheduled=async_handler if use_async else sync_handler, token="s3cret")
    answer = inv.handle(
        "POST",
        opngw.SCHEDULED_PATH,
        AUTH,
        body({"cron": "*/5 * * * *", "scheduled_time": 1_800_000_000_000}),
    )
    assert answer is not None
    assert (answer.status, answer.json()) == (200, {"ok": True})
    assert fired[0].cron == "*/5 * * * *"
    assert fired[0].scheduled_time.timestamp() == 1_800_000_000
    answer = asyncio.run(
        inv.handle_async("POST", opngw.SCHEDULED_PATH, AUTH, body({"cron": "fail"}))
    )
    assert answer is not None
    assert answer.status == 500
    assert answer.json() == {"error": {"code": "failed", "message": "cleanup failed"}}


@pytest.mark.parametrize("use_async", [False, True])
def test_queue(use_async: bool) -> None:
    def sync_handler(batch: opngw.MessageBatch) -> None:
        batch.messages[0].retry(10)
        if batch.messages[1].body == "boom":
            raise ValueError("boom")

    async def async_handler(batch: opngw.MessageBatch) -> None:
        sync_handler(batch)

    inv = opngw.Invocations(queue=async_handler if use_async else sync_handler, token="s3cret")
    messages = [
        {"id": "a", "timestamp": 0, "attempts": 1, "content_type": "json", "body": 1},
        {"id": "b", "timestamp": 0, "attempts": 1, "content_type": "text", "body": "ok"},
    ]
    call = {"version": 1, "queue": "jobs", "messages": messages}
    answer = inv.handle("POST", opngw.QUEUE_PATH, AUTH, body(call))
    assert answer is not None
    assert answer.json() == {"ack": ["b"], "retry": [{"id": "a", "delay_seconds": 10}]}
    messages[1]["body"] = "boom"
    answer = asyncio.run(inv.handle_async("POST", opngw.QUEUE_PATH, AUTH, body(call)))
    assert answer is not None
    assert answer.status == 200
    assert answer.json() == {
        "ack": [],
        "retry": [{"id": "a", "delay_seconds": 10}, {"id": "b"}],
        "error": "boom",
    }
    answer = inv.handle("POST", opngw.QUEUE_PATH, AUTH, body({"messages": "x"}))
    assert answer is not None
    assert answer.status == 400


def double(event: WorkflowEvent, step: Step) -> Any:
    return step.do("double", lambda: event.payload * 2)


async def triple(event: WorkflowEvent, step: AsyncStep) -> Any:
    return await step.do("triple", lambda: event.payload * 3)


def test_workflows() -> None:
    one = opngw.Invocations(workflow=double, token="s3cret")
    answer = one.handle("POST", opngw.WORKFLOW_PATH, AUTH, body(WORKFLOW_CALL))
    assert answer is not None
    assert answer.json() == {
        "steps": [{"name": "double", "output": 4}],
        "next": {"kind": "complete", "output": 4},
    }
    named = opngw.Invocations(workflows={"checkout": triple, "other": double}, token="s3cret")
    for answer in (
        named.handle("POST", opngw.WORKFLOW_PATH, AUTH, body(WORKFLOW_CALL)),
        asyncio.run(named.handle_async("POST", opngw.WORKFLOW_PATH, AUTH, body(WORKFLOW_CALL))),
        asyncio.run(one.handle_async("POST", opngw.WORKFLOW_PATH, AUTH, body(WORKFLOW_CALL))),
    ):
        assert answer is not None
        assert answer.status == 200
        assert answer.json()["next"]["kind"] == "complete"
    answer = named.handle(
        "POST", opngw.WORKFLOW_PATH, AUTH, body({**WORKFLOW_CALL, "workflow": "nope"})
    )
    assert answer is not None
    assert (answer.status, answer.json()["error"]["message"]) == (
        500,
        "no workflow named nope in this component",
    )
    answer = one.handle("POST", opngw.WORKFLOW_PATH, AUTH, body({**WORKFLOW_CALL, "version": 9}))
    assert answer is not None
    assert answer.status == 500
    answer = opngw.Invocations(token="s3cret").handle(
        "POST", opngw.WORKFLOW_PATH, AUTH, body(WORKFLOW_CALL)
    )
    assert answer is not None
    assert answer.status == 501


def test_asgi() -> None:
    async def app(scope: dict[str, Any], receive: Any, send: Any) -> None:
        await send({"type": "http.response.start", "status": 200, "headers": []})
        await send({"type": "http.response.body", "body": b"app"})

    async def call(asgi: Any, method: str, path: str, data: bytes) -> tuple[int, bytes]:
        chunks = [
            {"type": "http.request", "body": data[:3], "more_body": True},
            {"type": "http.request", "body": data[3:], "more_body": False},
        ]
        sent: list[dict[str, Any]] = []

        async def receive() -> dict[str, Any]:
            return chunks.pop(0)

        async def send(message: dict[str, Any]) -> None:
            sent.append(message)

        scope = {
            "type": "http",
            "method": method,
            "path": path,
            "headers": [(b"authorization", b"Bearer s3cret")],
        }
        await asgi(scope, receive, send)
        return sent[0]["status"], sent[1]["body"]

    inv = opngw.Invocations(workflow=triple, token="s3cret")
    wrapped = inv.asgi(app)
    status, data = asyncio.run(call(wrapped, "POST", opngw.WORKFLOW_PATH, body(WORKFLOW_CALL)))
    assert status == 200
    assert json.loads(data)["next"] == {"kind": "complete", "output": 6}
    assert asyncio.run(call(wrapped, "GET", "/", b"")) == (200, b"app")
    assert asyncio.run(call(inv.asgi(), "GET", "/", b"")) == (404, b"not found")


def test_wsgi() -> None:
    def app(environ: dict[str, Any], start_response: Any) -> list[bytes]:
        start_response("200 OK", [])
        return [b"app"]

    def call(wsgi: Any, method: str, path: str, data: bytes) -> tuple[str, bytes]:
        environ: dict[str, Any] = {}
        setup_testing_defaults(environ)
        environ.update(
            REQUEST_METHOD=method,
            PATH_INFO=path,
            CONTENT_LENGTH=str(len(data)),
            HTTP_AUTHORIZATION="Bearer s3cret",
        )
        environ["wsgi.input"] = io.BytesIO(data)
        status: list[str] = []
        out = b"".join(wsgi(environ, lambda s, h: status.append(s)))
        return status[0], out

    inv = opngw.Invocations(workflow=double, token="s3cret")
    status, data = call(inv.wsgi(app), "POST", opngw.WORKFLOW_PATH, body(WORKFLOW_CALL))
    assert status == "200 OK"
    assert json.loads(data)["next"] == {"kind": "complete", "output": 4}
    assert call(inv.wsgi(app), "GET", "/", b"") == ("200 OK", b"app")
    assert call(inv.wsgi(), "GET", "/", b"")[0] == "404 Not Found"
    status, _ = call(opngw.Invocations(token="s3cret").wsgi(), "POST", opngw.SCHEDULED_PATH, b"{}")
    assert status == "501 Not Implemented"


def mail(subject: str) -> bytes:
    return body(
        {
            "version": 1,
            "id": "m1",
            "from": "alice@example.org",
            "to": "orders+42@example.com",
            "domain": "example.com",
            "received_at": "2026-12-04T10:00:00Z",
            "headers": [["Subject", subject]],
            "subject": "Order 42",
            "message_id": "<abc@example.org>",
            "text": "hello",
            "attachments": [{"filename": "a.pdf", "content_type": "application/pdf", "size": 3}],
            "raw": "U3ViamVjdDogT3JkZXIgNDINCg0KaGVsbG8=",
            "raw_size": 26,
            "truncated": False,
            "auth": {"spf": "pass", "dkim": "pass", "dmarc": "pass", "dmarc_policy": "none"},
        }
    )


def on_mail(message: opngw.EmailMessage) -> None:
    subject = message.header("subject")
    if subject == "spam":
        message.set_reject("no spam")
        message.forward("me@example.net")
        return
    if subject == "boom":
        raise RuntimeError("mail boom")
    if subject == "raw":
        message.reply(raw="Subject: x\r\n\r\nhi")
        return
    message.forward("me@example.net", {"X-Ticket": str(len(message.raw))})
    with pytest.raises(ValueError, match="X- headers"):
        message.forward("x@example.net", {"Subject": "no"})
    message.reply(
        subject=f"Re: {message.subject}",
        text=f"{message.from_}>{message.to}:{message.raw_size}:{message.auth.dmarc}",
        headers={"X-Ref": message.message_id or ""},
    )
    with pytest.raises(RuntimeError, match="once"):
        message.reply(text="twice")
    assert message.attachments == [opngw.EmailAttachment("application/pdf", 3, "a.pdf")]
    assert message.received_at is not None
    assert message.received_at.year == 2026


@pytest.mark.parametrize("use_async", [False, True])
def test_email(use_async: bool) -> None:
    async def async_on_mail(message: opngw.EmailMessage) -> None:
        on_mail(message)

    inv = opngw.Invocations(email=async_on_mail if use_async else on_mail, token="s3cret")

    def call(subject: str) -> opngw.InvocationResponse:
        if use_async:
            answer = asyncio.run(inv.handle_async("POST", opngw.EMAIL_PATH, AUTH, mail(subject)))
        else:
            answer = inv.handle("POST", opngw.EMAIL_PATH, AUTH, mail(subject))
        assert answer is not None
        return answer

    answer = call("Order 42")
    assert (answer.status, answer.json()) == (
        200,
        {
            "forward": [{"to": "me@example.net", "headers": {"X-Ticket": "26"}}],
            "reply": [
                {
                    "subject": "Re: Order 42",
                    "text": "alice@example.org>orders+42@example.com:26:pass",
                    "headers": {"X-Ref": "<abc@example.org>"},
                }
            ],
        },
    )
    assert call("raw").json() == {"reply": [{"raw": "U3ViamVjdDogeA0KDQpoaQ=="}]}
    assert call("spam").json() == {"reject": "no spam"}
    failed = call("boom")
    assert failed.status == 500
    assert "mail boom" in failed.json()["error"]["message"]
    quiet = opngw.Invocations(email=lambda m: None, token="s3cret")
    nothing = quiet.handle("POST", opngw.EMAIL_PATH, AUTH, mail("x"))
    assert nothing is not None
    assert (nothing.status, nothing.json()) == (200, {})
    none = opngw.Invocations(token="s3cret").handle("POST", opngw.EMAIL_PATH, AUTH, mail("x"))
    assert none is not None
    assert none.status == 501
    broken = quiet.handle("POST", opngw.EMAIL_PATH, AUTH, body({"raw": "not base64!"}))
    assert broken is not None
    assert broken.status == 400
