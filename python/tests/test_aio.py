from __future__ import annotations

import asyncio
from collections.abc import AsyncIterator

import pytest
from conftest import Answer, FakeProxy, Request, error

import opngw


def test_async_bindings(proxy: FakeProxy) -> None:
    def query(r: Request) -> Answer:
        count = len(r.json().get("batch", [None]))
        one = {"columns": ["n"], "rows": [[1]], "meta": {"changes": 0, "duration_ms": 1}}
        return Answer(body={"results": [one] * count})

    proxy.on("POST", "/v1/sqlite/cache/query", query)
    proxy.on(
        "PUT",
        "/v1/buckets/files/objects/",
        lambda r: Answer(body={"key": "k", "size": len(r.body), "etag": "e"}),
    )
    proxy.on("GET", "/v1/buckets/files/objects/", Answer(200, b"0123456789"))
    proxy.on(
        "GET",
        "/v1/buckets/files/objects?",
        Answer(body={"objects": [], "prefixes": [], "truncated": False, "cursor": None}),
    )
    proxy.on("GET", "/v1/kv/config/values/", error(404, "key_not_found"))
    proxy.on("PUT", "/v1/kv/config/values/", Answer(204))
    proxy.on("POST", "/v1/queue/jobs/messages", Answer(body={"ids": ["m1"]}))
    proxy.on(
        "POST", "/v1/workflow/checkout/instances", Answer(201, {"id": "w1", "status": "queued"})
    )
    proxy.on(
        "GET",
        "/v1/workflow/checkout/instances/w1",
        Answer(body={"id": "w1", "status": "complete", "output": 3}),
    )
    proxy.on("*", "/v1/service/payments/", lambda r: Answer(200, r.body))
    env = proxy.env(
        {
            "cache": {"kind": "sqlite"},
            "files": {"kind": "bucket"},
            "config": {"kind": "kv"},
            "jobs": {"kind": "queue"},
            "checkout": {"kind": "workflow"},
            "payments": {"kind": "service"},
            "db": {"kind": "postgres", "host": "h", "database": "d", "user": "u"},
            "rooms": {"kind": "durable_object", "unique_key": "app1-production-C"},
        }
    )
    aenv = env.aio

    async def chunks() -> AsyncIterator[bytes]:
        for part in (b"a", b"b", b"c"):
            await asyncio.sleep(0)
            yield part

    async def main() -> None:
        db = aenv.sqlite("cache")
        assert (await db.prepare("select ?").bind(1).first("n")) == 1
        assert len(await db.batch([db.prepare("a"), db.prepare("b")])) == 2
        files = aenv.bucket("files")
        stored = await files.put("k", chunks())
        assert stored.size == 3
        assert proxy.last.chunked
        async with await files.get("k") as obj:
            assert obj.key == "k"
            assert await obj.body.read(4) == b"0123"
            assert [c async for c in obj.body.iter_chunks(4)] == [b"4567", b"89"]
        assert [o async for o in files.list_all(prefix="x")] == []
        kv = aenv.kv("config")
        with pytest.raises(opngw.KeyNotFoundError):
            await kv.get("nope")
        await kv.put("k", "v", metadata={"a": 1})
        assert proxy.last.headers["x-opngw-kv-metadata"] == "%7B%22a%22%3A1%7D"
        await kv.put("k", "v")
        assert "x-opngw-kv-metadata" not in proxy.last.headers
        assert await aenv.queue("jobs").send({"x": 1}) == "m1"
        instance = await aenv.workflow("checkout").create(params={"n": 1})
        assert (await instance.status()).output == 3
        res = await aenv.service("payments").fetch("/echo", method="POST", body=chunks())
        assert await res.read() == b"abc"
        with pytest.raises(opngw.UnknownCallError):  # no password: asks the proxy
            await aenv.postgres("db").info()
        rooms = aenv.durable_object("rooms")
        assert str(rooms.id_from_name("lobby")).startswith("4dd2a4f6")
        # Calls run concurrently on worker threads.
        results = await asyncio.gather(*(db.prepare("select 1").all() for _ in range(8)))
        assert len(results) == 8

    asyncio.run(main())


def test_from_env(monkeypatch: pytest.MonkeyPatch, proxy: FakeProxy) -> None:
    monkeypatch.setenv("OPNGW_BINDINGS_URL", proxy.url)
    monkeypatch.setenv("OPNGW_BINDINGS", '{"cache": {"kind": "sqlite"}}')
    assert opngw.from_env().names() == ["cache"]
    assert opngw.aio.from_env().names() == ["cache"]

    def answer(r: Request) -> Answer:
        return Answer(body={"version": 1, "bindings": {"files": {"kind": "bucket"}}})

    proxy.on("GET", "/v1/bindings", answer)
    aenv = opngw.aio.from_env()
    asyncio.run(aenv.discover())
    assert aenv.names() == ["cache", "files"]


def test_async_sessions(proxy: FakeProxy) -> None:
    sessions: list[str | None] = []

    def query(r: Request) -> Answer:
        sessions.append(r.headers.get("x-opngw-session"))
        one = {"columns": ["n"], "rows": [[1]], "meta": {"changes": 0, "duration_ms": 1}}
        return Answer(body={"results": [one], "bookmark": "0000000000000000-0000000000000001"})

    proxy.on("POST", "/v1/sqlite/cache/query", query)

    async def main() -> None:
        aenv = proxy.env({"cache": {"kind": "sqlite"}}).aio
        session = aenv.sqlite("cache").with_session("first-primary")
        assert session.bookmark is None
        assert (await session.prepare("select 1").first("n")) == 1
        await session.batch([session.prepare("select 1")])
        assert session.bookmark == "0000000000000000-0000000000000001"

    asyncio.run(main())
    assert sessions == ["first-primary", "0000000000000000-0000000000000001"]
