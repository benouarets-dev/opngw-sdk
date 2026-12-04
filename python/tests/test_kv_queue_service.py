from __future__ import annotations

import asyncio
import datetime as dt

import pytest
from conftest import Answer, FakeProxy, Request, error

import opngw


def kv_env_async(proxy: FakeProxy) -> opngw.aio.AsyncKV:
    return proxy.env({"config": {"kind": "kv"}}).aio.kv("config")


def test_kv(proxy: FakeProxy) -> None:
    proxy.on("PUT", "/v1/kv/config/values/", Answer(204))
    proxy.on("DELETE", "/v1/kv/config/values/", Answer(204))
    proxy.on(
        "GET",
        "/v1/kv/config/values/",
        Answer(
            200,
            b"\x00\x01",
            {
                "x-opngw-kv-metadata": "%7B%22plan%22%3A%22pro%C3%A9%22%7D",
                "x-opngw-kv-expiration": "1800000000",
            },
        ),
    )
    proxy.on("GET", "/v1/kv/config/values/missing", error(404, "key_not_found"))
    proxy.on("GET", "/v1/kv/config/values/bare", Answer(404))
    proxy.on(
        "GET",
        "/v1/kv/config/keys",
        Answer(
            body={
                "keys": [
                    {"name": "a", "expiration": 1800000000, "metadata": {"x": 1}},
                    {"name": "b"},
                ],
                "list_complete": False,
                "cursor": "c",
            }
        ),
    )
    kv = proxy.env({"config": {"kind": "kv"}}).kv("config")
    kv.put("user/1 ä", b"\x00\x01", expiration_ttl=dt.timedelta(hours=1), metadata={"plan": "proé"})
    sent = proxy.last
    assert sent.path == "/v1/kv/config/values/user%2F1%20%C3%A4?expiration_ttl=3600"
    assert sent.headers["x-opngw-kv-metadata"] == "%7B%22plan%22%3A%22pro%C3%A9%22%7D"
    assert sent.body == b"\x00\x01"
    at = dt.datetime(2027, 1, 1, tzinfo=dt.timezone.utc)
    kv.put("k", "text", expiration=at)
    assert proxy.last.path == f"/v1/kv/config/values/k?expiration={int(at.timestamp())}"
    assert proxy.last.body == b"text"
    assert "x-opngw-kv-metadata" not in proxy.last.headers
    kv.put("k", "v", metadata=None)
    assert proxy.last.headers["x-opngw-kv-metadata"] == "null"
    value = kv.get("k", cache_ttl=60)
    assert proxy.last.path == "/v1/kv/config/values/k?cache_ttl=60"
    assert value.value == b"\x00\x01"
    assert value.metadata == {"plan": "proé"}
    assert value.expiration == dt.datetime.fromtimestamp(1800000000, dt.timezone.utc)
    with pytest.raises(opngw.KeyNotFoundError):
        kv.get("missing")
    with pytest.raises(opngw.KeyNotFoundError):
        kv.get("bare")
    many = kv.get_many(["k", "missing"])
    assert many["missing"] is None
    assert many["k"] is not None
    assert many["k"].value == b"\x00\x01"
    with pytest.raises(opngw.InvalidRequestError):
        kv.get_many([str(i) for i in range(101)])
    async_many = asyncio.run(kv_env_async(proxy).get_many(["missing", "k"]))
    assert list(async_many) == ["missing", "k"]
    assert async_many["missing"] is None
    with pytest.raises(opngw.InvalidRequestError):
        kv.get("k", cache_ttl=10)
    with pytest.raises(opngw.InvalidRequestError):
        kv.get("")
    with pytest.raises(opngw.TooLargeError):
        kv.get("k" * 513)
    with pytest.raises(opngw.TooLargeError):
        kv.put("k", b"x" * (2 * 1024 * 1024 + 1))
    with pytest.raises(opngw.TooLargeError):
        kv.put("k", b"", metadata={"x": "y" * 1100})
    with pytest.raises(opngw.InvalidRequestError):
        kv.put("k", b"", metadata=object())
    kv.delete("k")
    assert proxy.last.method == "DELETE"
    page = kv.list(prefix="a", limit=2, cursor="x")
    assert proxy.last.path == "/v1/kv/config/keys?prefix=a&cursor=x&limit=2"
    assert page.keys[0] == opngw.KVKey(
        "a", dt.datetime.fromtimestamp(1800000000, dt.timezone.utc), {"x": 1}
    )
    assert page.keys[1].expiration is None
    assert not page.list_complete
    assert page.cursor == "c"
    with pytest.raises(opngw.InvalidRequestError):
        kv.list(limit=0)


def test_queue(proxy: FakeProxy) -> None:
    proxy.on(
        "POST",
        "/v1/queue/jobs/messages",
        lambda r: Answer(body={"ids": [f"m{i}" for i in range(len(r.json()["messages"]))]}),
    )
    proxy.on(
        "POST",
        "/v1/queue/jobs/pull",
        Answer(
            body={
                "messages": [
                    {
                        "id": "m0",
                        "lease_id": "l0",
                        "timestamp": 1800000000000,
                        "attempts": 1,
                        "content_type": "json",
                        "body": {"a": 1},
                    },
                    {
                        "id": "m1",
                        "lease_id": "l1",
                        "timestamp": 0,
                        "attempts": 2,
                        "content_type": "bytes",
                        "body": "AAE=",
                    },
                    {
                        "id": "m2",
                        "lease_id": "l2",
                        "timestamp": 0,
                        "attempts": 1,
                        "content_type": "text",
                        "body": "zwei",
                    },
                ]
            }
        ),
    )
    proxy.on("POST", "/v1/queue/jobs/ack", Answer(body={"acked": 2, "retried": 1}))
    proxy.on("POST", "/v1/queue/full/messages", error(507, "full"))
    env = proxy.env({"jobs": {"kind": "queue"}, "full": {"kind": "queue"}})
    jobs = env.queue("jobs")
    assert jobs.send({"order": 7}, delay=30) == "m0"
    assert proxy.last.json() == {
        "messages": [{"body": {"order": 7}, "content_type": "json", "delay_seconds": 30}]
    }
    ids = jobs.send_batch(
        [
            opngw.QueueMessage("zwei", content_type="text"),
            opngw.QueueMessage(b"\x00\x01"),
            opngw.QueueMessage(4, delay=dt.timedelta(hours=1)),
            opngw.QueueMessage([1], content_type="v8"),
        ],
        delay=5,
    )
    assert ids == ["m0", "m1", "m2", "m3"]
    assert proxy.last.json()["messages"] == [
        {"body": "zwei", "content_type": "text", "delay_seconds": 5},
        {"body": "AAE=", "content_type": "bytes", "delay_seconds": 5},
        {"body": 4, "content_type": "json", "delay_seconds": 3600},
        {"body": [1], "content_type": "json", "delay_seconds": 5},
    ]
    assert jobs.send_batch([]) == []
    with pytest.raises(opngw.TooLargeError):
        jobs.send("x" * (128 * 1024 + 1), content_type="text")
    with pytest.raises(opngw.TooLargeError):
        jobs.send_batch([opngw.QueueMessage(i) for i in range(101)])
    with pytest.raises(opngw.TooLargeError):
        jobs.send_batch([opngw.QueueMessage(b"x" * 100_000) for _ in range(3)])
    with pytest.raises(opngw.InvalidRequestError):
        jobs.send("x", content_type="bytes")
    with pytest.raises(opngw.InvalidRequestError):
        jobs.send(b"x", content_type="text")
    with pytest.raises(opngw.InvalidRequestError):
        jobs.send(1, delay=13 * 3600)
    with pytest.raises(opngw.InvalidRequestError):
        jobs.send(object())
    with pytest.raises(opngw.FullError):
        env.queue("full").send(1)

    pulled = jobs.pull(batch_size=3, visibility_timeout=0.5)
    assert proxy.last.json() == {"batch_size": 3, "visibility_timeout_ms": 500}
    assert [m.body for m in pulled] == [{"a": 1}, b"\x00\x01", "zwei"]
    assert pulled[0].lease_id == "l0"
    assert pulled[0].timestamp == dt.datetime.fromtimestamp(1800000000, dt.timezone.utc)
    assert jobs.ack(["l0", "l1"], [opngw.Retry("l2", delay=60), opngw.Retry("l3")]) == (2, 1)
    assert proxy.last.json() == {
        "acks": ["l0", "l1"],
        "retries": [{"lease_id": "l2", "delay_seconds": 60}, {"lease_id": "l3"}],
    }


def test_message_batch() -> None:
    body = {
        "version": 1,
        "queue": "jobs",
        "messages": [
            {"id": str(i), "timestamp": 0, "attempts": 1, "content_type": "json", "body": i}
            for i in range(4)
        ],
    }
    batch = opngw.MessageBatch.from_json(body)
    assert batch.queue == "jobs"
    batch.messages[0].retry(30)
    batch.messages[0].ack()  # the first decision wins
    batch.messages[1].ack()
    assert batch.answer() == {"ack": ["1", "2", "3"], "retry": [{"id": "0", "delay_seconds": 30}]}
    assert batch.answer(ValueError("boom")) == {
        "ack": ["1"],
        "retry": [{"id": "0", "delay_seconds": 30}, {"id": "2"}, {"id": "3"}],
        "error": "boom",
    }
    batch.retry_all()
    assert batch.answer()["retry"][1:] == [{"id": "2"}, {"id": "3"}]
    with pytest.raises(ValueError, match="queue batch"):
        opngw.MessageBatch.from_json({"messages": 1})


def test_workflow_binding(proxy: FakeProxy) -> None:
    created: list[dict[str, object]] = []

    def create(r: Request) -> Answer:
        body = r.json()
        if body.get("id") == "taken":
            return error(409, "instance_exists")
        created.append(body)
        return Answer(201, {"id": body.get("id", "generated-uuid"), "status": "queued"})

    proxy.on("POST", "/v1/workflow/checkout/instances", create)
    proxy.on(
        "GET",
        "/v1/workflow/checkout/instances/order-7",
        Answer(
            body={
                "id": "order-7",
                "status": "errored",
                "output": None,
                "error": {"name": "Error", "message": "boom"},
            }
        ),
    )
    proxy.on("GET", "/v1/workflow/checkout/instances/missing", error(404, "instance_not_found"))
    proxy.on(
        "POST",
        "/v1/workflow/checkout/instances/order-7/",
        Answer(body={"id": "order-7", "status": "paused"}),
    )
    proxy.on("POST", "/v1/workflow/checkout/instances/order-7/events", Answer(204))
    proxy.on("POST", "/v1/workflow/checkout/instances/done/", error(409, "instance_finished"))
    checkout = proxy.env({"checkout": {"kind": "workflow", "workflow": "checkout"}}).workflow(
        "checkout"
    )
    instance = checkout.create(id="order-7", params={"order": 7})
    assert instance.id == "order-7"
    assert created[-1] == {"id": "order-7", "params": {"order": 7}}
    assert checkout.create().id == "generated-uuid"
    assert created[-1] == {}
    checkout.create(params=None)
    assert created[-1] == {"params": None}
    with pytest.raises(opngw.InstanceExistsError):
        checkout.create(id="taken")
    batch = checkout.create_batch([{"id": "taken"}, {"id": "b", "params": 1}])
    assert [i.id for i in batch] == ["taken", "b"]
    for bad in ("-x", "", "a" * 101, "a b", "a\n"):
        with pytest.raises(opngw.InvalidRequestError):
            checkout.create(id=bad)
    assert opngw.valid_instance_id("A_b-1")
    with pytest.raises(opngw.InvalidRequestError):
        checkout.create_batch([{}] * 101)
    with pytest.raises(opngw.TooLargeError):
        checkout.create(params="x" * (1 << 20))
    status = checkout.get("order-7").status()
    assert status == opngw.InstanceStatus("errored", None, opngw.InstanceError("Error", "boom"))
    with pytest.raises(opngw.InstanceNotFoundError):
        checkout.get("missing")
    for action in ("pause", "resume", "terminate", "restart"):
        getattr(instance, action)()
        assert proxy.last.path == f"/v1/workflow/checkout/instances/order-7/{action}"
        assert proxy.last.json() == {}
    instance.send_event("approved", {"by": "ops"})
    assert proxy.last.json() == {"type": "approved", "payload": {"by": "ops"}}
    instance.send_event("ping")
    assert proxy.last.json() == {"type": "ping"}
    with pytest.raises(opngw.InvalidRequestError):
        instance.send_event(" ")
    with pytest.raises(opngw.InstanceFinishedError):
        opngw.WorkflowInstance(checkout, "done").pause()


def test_service(proxy: FakeProxy) -> None:
    def echo(r: Request) -> Answer:
        return Answer(
            201,
            {
                "path": r.path,
                "method": r.method,
                "body": r.body.decode(),
                "type": r.headers.get("content-type"),
            },
            {"x-echo": "1"},
        )

    proxy.on("*", "/v1/service/payments/", echo)
    proxy.on(
        "*", "/v1/service/teapot", Answer(418, b"short and stout", {"x-opngw-error": "teapot"})
    )
    proxy.on("GET", "/v1/service/down/", error(503, "unavailable"))
    proxy.on("GET", "/local/", echo)
    env = proxy.env(
        {
            "payments": {"kind": "service"},
            "teapot": {"kind": "service"},
            "down": {"kind": "service"},
            "local": {"kind": "service", "target": proxy.url + "/local/"},
        }
    )
    payments = env.service("payments")
    with payments.fetch(
        "http://payments/charges/7%2F8?currency=EUR", method="post", json={"amount": 7}
    ) as res:
        assert res.status == 201
        assert res.headers["X-Echo"] == "1"
        assert res.json() == {
            "path": "/v1/service/payments/charges/7%2F8?currency=EUR",
            "method": "POST",
            "body": '{"amount":7}',
            "type": "application/json",
        }
    res = payments.fetch("/upload", method="PUT", body=iter([b"a", b"b"]))
    assert res.json()["body"] == "ab"
    assert proxy.last.chunked
    # The target's own error answers are answers, also with an x-opngw-error of its own.
    teapot = env.service("teapot").fetch("http://teapot/")
    assert teapot.status == 418
    assert teapot.text() == "short and stout"
    with pytest.raises(opngw.UnavailableError):
        env.service("down").fetch("http://down/")
    local = env.service("local").fetch("http://whatever/x?y=1")
    assert local.json()["path"] == "/local/x?y=1"
    with pytest.raises(opngw.ConfigurationError):
        opngw.Env(environ={}, bindings={"s": {"kind": "service", "target": "nope"}}).service("s")
