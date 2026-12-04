# ruff: noqa: E501  (expected wire texts read best on one line)
"""Durable Objects (opngw ADR-0121): ids, values, the client, and classes in a class host."""

from __future__ import annotations

import asyncio
import contextlib
import datetime as dt
import json
import sqlite3
import threading
import time
from collections.abc import Iterator
from pathlib import Path
from typing import Any

import pytest
from conftest import Answer, FakeProxy, error

import opngw
from opngw.objects import (
    AlarmInfo,
    DurableObject,
    ObjectHost,
    Request,
    Response,
    State,
    WebSocket,
    timings,
)

UK = "app1-production-C"
LOBBY = "4dd2a4f679bb2f3737da497b001bd923f5daf66bd8e387fcb2f1fcd4344644db"
BINDINGS = {
    "counters": {
        "kind": "durable_object",
        "class_name": "Counter",
        "component": "api",
        "runtime": "container",
        "unique_key": UK,
    },
    "slow": {
        "kind": "durable_object",
        "class_name": "Slow",
        "component": "api",
        "runtime": "container",
        "unique_key": "app1-production-S",
    },
}

# --- ids, values, the client -------------------------------------------------------------------


def test_ids_match_workerd() -> None:
    env = opngw.Env(
        environ={
            "OPNGW_BINDINGS_URL": "http://opngw-bindings",
            "OPNGW_BINDINGS": json.dumps(BINDINGS),
        }
    )
    ns = env.durable_object("counters")
    assert (ns.class_name, ns.component, ns.runtime, ns.unique_key) == (
        "Counter",
        "api",
        "container",
        UK,
    )
    lobby = ns.id_from_name("lobby")
    assert str(lobby) == LOBBY
    assert lobby.name == "lobby"
    assert (
        str(ns.id_from_name(""))
        == "aed86df77dd95849edc8b86303119dcb3f9114ab4c2114945a7ad55c25e1184f"
    )
    back = ns.id_from_string(LOBBY.upper())
    assert back == lobby
    assert back.name is None
    unique = ns.new_unique_id()
    assert len(str(unique)) == 64
    assert ns.id_from_string(str(unique)) == unique
    broken = ("11" if str(unique).startswith("00") else "00") + str(unique)[2:]
    for bad in (broken, "xyz", str(unique)[2:]):
        with pytest.raises(opngw.InvalidRequestError):
            ns.id_from_string(bad)


def test_values_round_trip() -> None:
    when = dt.datetime.fromtimestamp(1800000000.123, dt.timezone.utc)
    cases: list[tuple[Any, Any]] = [
        (None, None),
        (True, True),
        (42, 42),
        (1 << 60, {"$opngw": "bigint", "v": str(1 << 60)}),
        ("hé", "hé"),
        (b"\x01\x02\xff", {"$opngw": "bytes", "v": "AQL/"}),
        (when, {"$opngw": "date", "v": 1800000000123}),
        (opngw.UNDEFINED, {"$opngw": "undefined"}),
        ({1: "a"}, {"$opngw": "map", "v": [[1, "a"]]}),
        ({"a"}, {"$opngw": "set", "v": ["a"]}),
        ({"$opngw": "x", "a": [1]}, {"$opngw": "object", "v": {"$opngw": "x", "a": [1]}}),
    ]
    for value, wire in cases:
        assert opngw.encode_value(value) == wire
        assert opngw.decode_value(json.loads(json.dumps(wire))) == value
    err = opngw.encode_value(ValueError("no"))
    assert err == {"$opngw": "error", "name": "ValueError", "message": "no"}
    back = opngw.decode_value(err)
    assert isinstance(back, opngw.ObjectError)
    assert (back.name, back.message) == ("ValueError", "no")
    for bad in (lambda: 1, float("nan"), object()):
        with pytest.raises(opngw.UnsupportedError):
            opngw.encode_value(bad)


def test_client_calls(proxy: FakeProxy) -> None:
    proxy.on(
        "*",
        "/v1/objects/counters/",
        lambda r: (
            Answer(418, b"object says hi", {"x-opngw-error": "teapot"})
            if "/fetch/" in r.path
            else Answer(200, {"result": {"$opngw": "bigint", "v": "9007199254740993"}})
        ),
    )
    proxy.on(
        "POST",
        f"/v1/objects/counters/{LOBBY}/rpc/fail",
        Answer(200, {"exception": {"name": "RangeError", "message": "too far"}}),
    )
    proxy.on("POST", f"/v1/objects/counters/{LOBBY}/rpc/busy", error(503, "overloaded"))
    ns = proxy.env(BINDINGS).durable_object("counters")
    stub = ns.get_by_name("lö bby/1!")
    token = opngw.durable_object.object_chain.set("uk/abc")
    try:
        assert stub.increment(1, b"x") == 9007199254740993
    finally:
        opngw.durable_object.object_chain.reset(token)
    call = proxy.last
    assert call.path == f"/v1/objects/counters/{stub.id}/rpc/increment"
    assert call.body == b'{"args":[1,{"$opngw":"bytes","v":"eA=="}]}'
    assert call.headers["x-opngw-object-name"] == "l%C3%B6%20bby%2F1%21"
    assert call.headers["x-opngw-object-chain"] == "uk/abc"

    lobby = ns.get_by_name("lobby")
    with pytest.raises(opngw.ObjectError) as raised:
        lobby.call("fail")
    assert (raised.value.name, raised.value.message) == ("RangeError", "too far")
    assert "x-opngw-object-chain" not in proxy.last.headers
    with pytest.raises(opngw.UnavailableError):
        lobby.busy()
    with pytest.raises(opngw.UnsupportedError):
        lobby.call("x", object())

    unique = ns.get(ns.new_unique_id())
    with unique.fetch(
        "http://counters/a%2Fb/c?x=1",
        method="PUT",
        body="body",
        headers={"authorization": "Bearer user"},
    ) as res:
        assert res.status == 418
        assert res.read() == b"object says hi"
    f = proxy.last
    assert f.method == "PUT"
    assert f.path == f"/v1/objects/counters/{unique.id}/fetch/a%2Fb/c?x=1"
    assert f.body == b"body"
    assert f.headers["authorization"] == "Bearer user"
    assert f.headers["x-opngw-object-url"] == "http://counters/a%2Fb/c?x=1"
    assert "x-opngw-object-name" not in f.headers


# --- classes -----------------------------------------------------------------------------------

counts = {"constructed": 0, "alarms": 0}


class Counter(DurableObject):
    def __init__(self, ctx: State, env: opngw.Env) -> None:
        super().__init__(ctx, env)
        counts["constructed"] += 1

    def increment(self, by: int) -> int:
        n = (self.ctx.storage.get("count") or 0) + by
        self.ctx.storage.put("count", n)
        return int(n)

    async def echo(self, *args: Any) -> list[Any]:
        await asyncio.sleep(0)
        return list(args)

    def fail(self) -> None:
        raise opngw.ObjectError("RangeError", "nope")

    def name(self) -> str | None:
        return self.ctx.id.name

    def call(self, other: str) -> Any:
        return self.env.durable_object("counters").get_by_name(other).increment(1)

    def set_alarm_at(self, ms: int) -> None:
        self.ctx.storage.set_alarm(ms)

    def fetch(self, request: Request) -> Response:
        if request.headers.get("upgrade") == "websocket":
            ws = self.ctx.accept_web_socket(request, tags=["room", "a"])
            ws.serialize_attachment({"user": "ann"})
            return Response(status=299)
        self.ctx.storage.set_alarm(1800000000000)
        return Response.json(
            {
                "url": request.url,
                "method": request.method,
                "authorization": request.headers.get("authorization"),
                "headers": list(request.headers),
                "body": request.text(),
            },
            status=201,
        )

    def alarm(self, info: AlarmInfo) -> None:
        counts["alarms"] += 1
        if info.retry_count == 9:
            raise RuntimeError("alarm failed")

    def web_socket_message(self, ws: WebSocket, message: str | bytes) -> None:
        att = ws.deserialize_attachment()
        ws.send(f"{message!s} from {att['user']} {','.join(ws.tags)}")

    def web_socket_close(self, ws: WebSocket, code: int, reason: str, was_clean: bool) -> None:
        ws.close(code, reason)


slow = {"fails": False}


class Slow(DurableObject):
    def __init__(self, ctx: State, env: opngw.Env) -> None:
        super().__init__(ctx, env)

        def setup() -> None:
            if slow["fails"]:
                raise RuntimeError("setup failed")

        with contextlib.suppress(RuntimeError):
            ctx.block_concurrency_while(setup)

    def ping(self) -> str:
        return "pong"


class Host:
    def __init__(self, proxy: FakeProxy, directory: Path) -> None:
        self.proxy = proxy
        self.dir = directory
        self.env = proxy.env(BINDINGS)
        self.invocations = opngw.Invocations(objects=[Counter, Slow], env=self.env, token="token")
        self.host: ObjectHost = self.invocations.object_host()
        self.host._dir = directory

    def call(
        self, method: str, path: str, body: str = "", **headers: str
    ) -> opngw.InvocationResponse:
        items = [("authorization", "Bearer token")] + [
            (k.replace("_", "-"), v) for k, v in headers.items()
        ]
        answer = self.invocations.handle(method, path, items, body.encode())
        assert answer is not None
        return answer

    def log(self) -> list[str]:
        return [
            f"{r.method} {r.path} {r.headers.get('content-type', '')} {r.headers.get('x-opngw-object-chain', '')} {r.body.decode(errors='replace')}"
            for r in self.proxy.requests
        ]


@pytest.fixture
def host(proxy: FakeProxy, tmp_path: Path) -> Iterator[Host]:
    h = Host(proxy, tmp_path)

    def route(r: Any) -> Answer:
        parts = r.path.split("/")
        answer = h.call(
            "POST",
            f"/.opngw/v1/objects/Counter/{parts[4]}/rpc/{parts[6]}",
            r.body.decode(),
            x_opngw_object_namespace=UK,
            x_opngw_object_name=r.headers.get("x-opngw-object-name", ""),
        )
        return Answer(answer.status, answer.body, dict(answer.headers))

    proxy.on("*", "/v1/objects/counters/", lambda r: Answer(204))
    proxy.on(
        "POST", "/v1/objects/counters/", lambda r: route(r) if "/rpc/" in r.path else Answer(204)
    )
    proxy.on(
        "GET",
        f"/v1/objects/counters/{LOBBY}/websockets?",
        Answer(
            200,
            {
                "websockets": [
                    {"id": "ws2", "tags": ["room"], "attachment": {"$opngw": "bytes", "v": "AQ=="}}
                ]
            },
        ),
    )
    proxy.on(
        "GET",
        f"/v1/objects/counters/{LOBBY}/websockets/ws2/auto",
        Answer(200, {"time": 1800000000000}),
    )
    yield h
    h.host.close()


NS = {"x_opngw_object_namespace": UK}


def test_registry_and_errors(host: Host) -> None:
    res = host.call("GET", "/.opngw/v1/objects")
    body = res.json()
    assert body["sdk"] == {"language": "python", "version": opngw.__version__}
    assert body["classes"] == ["Counter", "Slow"]
    res = host.call("POST", f"/.opngw/v1/objects/Nope/{LOBBY}/rpc/x", '{"args":[]}')
    assert res.status == 404
    assert res.json()["error"]["code"] == "class_not_found"
    res = host.call("POST", "/.opngw/v1/objects/Counter/ABC/rpc/x", '{"args":[]}')
    assert res.status == 400
    assert res.json()["error"]["code"] == "invalid"
    assert (
        host.invocations.handle("GET", "/.opngw/v1/objects", [("authorization", "Bearer x")], b"")
        is None
    )


def test_rpc_and_storage_file(host: Host) -> None:
    path = f"/.opngw/v1/objects/Counter/{LOBBY}/rpc/"
    for want in (b'{"result":2}', b'{"result":4}'):
        res = host.call(
            "POST", path + "increment", '{"args":[2]}', **NS, x_opngw_object_name="lobby"
        )
        assert (res.status, res.body) == (200, want)
        assert ("x-opngw-alarm", "none") in res.headers
    res = host.call(
        "POST",
        path + "echo",
        '{"args":[{"$opngw":"bytes","v":"AQ=="},{"$opngw":"bigint","v":"18446744073709551616"},null]}',
        **NS,
    )
    assert (
        res.body
        == b'{"result":[{"$opngw":"bytes","v":"AQ=="},{"$opngw":"bigint","v":"18446744073709551616"},null]}'
    )
    res = host.call("POST", path + "name", '{"args":[]}', **NS, x_opngw_object_name="lobby")
    assert res.body == b'{"result":"lobby"}'
    cases: tuple[tuple[str, dict[str, dict[str, str]]], ...] = (
        ("fail", {"exception": {"name": "RangeError", "message": "nope"}}),
        (
            "missing",
            {
                "exception": {
                    "name": "TypeError",
                    "message": 'The RPC receiver does not implement the method "missing".',
                }
            },
        ),
        (
            "fetch",
            {
                "exception": {
                    "name": "TypeError",
                    "message": 'The RPC receiver does not implement the method "fetch".',
                }
            },
        ),
        (
            "_private",
            {
                "exception": {
                    "name": "TypeError",
                    "message": 'The RPC receiver does not implement the method "_private".',
                }
            },
        ),
    )
    for method, expected in cases:
        res = host.call("POST", path + method, '{"args":[]}', **NS)
        assert (res.status, res.json()) == (200, expected)
    db = sqlite3.connect(host.dir / UK / f"{LOBBY}.sqlite")
    assert bytes(db.execute("SELECT value FROM _cf_KV WHERE key = 'count'").fetchone()[0]) == b"4"
    assert db.execute("PRAGMA journal_mode").fetchone()[0] == "wal"
    db.close()


def test_async_path(host: Host) -> None:
    async def main() -> None:
        res = await host.invocations.handle_async(
            "POST",
            f"/.opngw/v1/objects/Counter/{LOBBY}/rpc/echo",
            [("authorization", "Bearer token"), ("x-opngw-object-namespace", UK)],
            b'{"args":[1,"a"]}',
        )
        assert res is not None
        assert res.body == b'{"result":[1,"a"]}'

    asyncio.run(main())


def test_chain_on_calls_from_events(host: Host) -> None:
    res = host.call(
        "POST",
        f"/.opngw/v1/objects/Counter/{LOBBY}/rpc/call",
        '{"args":["other"]}',
        **NS,
        x_opngw_object_chain=f"{UK}/{LOBBY}",
    )
    assert res.body == b'{"result":1}'
    log = host.log()
    assert len(log) == 1
    assert log[0].startswith("POST /v1/objects/counters/")
    assert f" application/json {UK}/{LOBBY} " in log[0]


def test_fetch_event(host: Host) -> None:
    res = host.call(
        "PUT",
        f"/.opngw/v1/objects/Counter/{LOBBY}/fetch",
        "hello",
        **NS,
        x_opngw_object_url="https://counters/x?y=1",
        x_opngw_object_authorization="Bearer user",
        x_opngw_object_chain="a/b",
        x_custom="1",
    )
    assert res.status == 201
    got = json.loads(res.body)
    assert (got["url"], got["method"], got["authorization"], got["body"]) == (
        "https://counters/x?y=1",
        "PUT",
        "Bearer user",
        "hello",
    )
    assert [h for h in got["headers"] if h.startswith("x-opngw-")] == []
    assert "x-custom" in got["headers"]
    assert ("x-opngw-alarm", "1800000000000") in res.headers


def test_storage_api(host: Host) -> None:
    s = host.host.open_storage(UK, LOBBY, "lobby")
    try:
        when = dt.datetime.fromtimestamp(1800000000.123, dt.timezone.utc)
        s.put({"a": 1, "b": "two", "c": b"\x03", "d": when, "pre:1": True, "pre:2": None})
        assert s.get("b") == "two"
        assert s.get("zz") is None
        assert s.get("zz", 7) == 7
        assert s.get(["a", "c", "d", "zz"]) == {"a": 1, "c": b"\x03", "d": when}

        def keys(**options: Any) -> str:
            return ",".join(s.list(**options))

        assert keys() == "a,b,c,d,pre:1,pre:2"
        assert keys(prefix="pre:") == "pre:1,pre:2"
        assert keys(start="b", end="d") == "b,c"
        assert keys(start_after="b", limit=2) == "c,d"
        assert keys(reverse=True, limit=3) == "pre:2,pre:1,d"
        assert s.delete("a") is True
        assert s.delete("a") is False
        assert s.delete(["b", "c", "zz"]) == 2
        with pytest.raises(opngw.TooLargeError):
            s.put("k" * 2049, 1)
        with pytest.raises(opngw.UnsupportedError):
            s.put("f", lambda: 1)

        q = s.sql
        q.exec("CREATE TABLE t (id INTEGER PRIMARY KEY, name TEXT, data BLOB, score REAL)")
        ins = q.exec(
            "INSERT INTO t (name, data, score) VALUES (?, ?, ?), (?, ?, ?)",
            "x",
            b"\x01",
            1.5,
            "y",
            None,
            2,
        )
        assert ins.rows_written == 2
        c = q.exec("SELECT id, name, data, score FROM t ORDER BY id -- comment; with a semicolon")
        assert c.column_names == ["id", "name", "data", "score"]
        assert (c.rows_read, c.rows_written) == (2, 0)
        assert next(c) == {"id": 1, "name": "x", "data": b"\x01", "score": 1.5}
        assert c.raw() == [(2, "y", None, 2.0)]
        assert q.exec("SELECT count(*) AS n FROM t").one() == {"n": 2}
        with pytest.raises(opngw.ObjectError):
            q.exec("SELECT * FROM t").one()
        assert [r["name"] for r in q.exec("SELECT name FROM t ORDER BY id")] == ["x", "y"]
        for bad in (
            "SELECT * FROM _cf_KV",
            'select * from "_CF_kv"',
            "SELECT 1; SELECT 2",
            "DELETE FROM [_cf_KV]",
        ):
            with pytest.raises(opngw.ObjectError):
                q.exec(bad)
        assert q.exec("SELECT '_cf_KV; x' AS a;").one() == {"a": "_cf_KV; x"}
        assert q.database_size > 0

        def roll_back() -> None:
            with s.transaction():
                q.exec("INSERT INTO t (name) VALUES ('z')")
                s.put("tx", 1)
                raise RuntimeError("roll back")

        with pytest.raises(RuntimeError):
            roll_back()
        assert q.exec("SELECT count(*) AS n FROM t").one() == {"n": 2}
        assert s.get("tx") is None
        with s.transaction():
            s.put("tx", 2)
        assert s.get("tx") == 2

        assert s.get_alarm() is None
        s.set_alarm(dt.datetime.fromtimestamp(1800000000, dt.timezone.utc))
        meta = sqlite3.connect(host.dir / UK / "metadata.sqlite")
        row = meta.execute(
            "SELECT scheduled_time, actor_name FROM _cf_ALARM WHERE actor_id = ?", (LOBBY,)
        ).fetchone()
        meta.close()
        assert row == (1800000000000000000, "lobby")
        assert s.get_alarm() == 1800000000000
        s.delete_all()
        assert s.list() == {}
        with pytest.raises(sqlite3.OperationalError):
            q.exec("SELECT * FROM t")
        assert s.get_alarm() is not None
        s.delete_alarm()
        s.sync()
    finally:
        s._close()


def test_alarms(host: Host) -> None:
    res = host.call(
        "POST",
        f"/.opngw/v1/objects/Counter/{LOBBY}/rpc/set_alarm_at",
        '{"args":[1800000000000]}',
        **NS,
        x_opngw_object_name="lobby",
    )
    assert ("x-opngw-alarm", "1800000000000") in res.headers
    assert host.call("GET", "/.opngw/v1/objects/alarms").json() == {
        "alarms": [{"namespace": UK, "id": LOBBY, "name": "lobby", "time": 1800000000000}]
    }
    before = counts["alarms"]
    res = host.call(
        "POST",
        f"/.opngw/v1/objects/Counter/{LOBBY}/alarm",
        '{"retry_count": 9, "is_retry": true}',
        **NS,
    )
    assert res.status == 500
    assert b"alarm failed" in res.body
    assert ("x-opngw-alarm", "1800000000000") in res.headers
    res = host.call(
        "POST",
        f"/.opngw/v1/objects/Counter/{LOBBY}/alarm",
        '{"retry_count": 0, "is_retry": false}',
        **NS,
    )
    assert res.status == 204
    assert ("x-opngw-alarm", "none") in res.headers
    assert counts["alarms"] == before + 2
    assert host.call("GET", "/.opngw/v1/objects/alarms").json() == {"alarms": []}


def test_websockets(host: Host) -> None:
    base = f"/.opngw/v1/objects/Counter/{LOBBY}"
    res = host.call(
        "GET",
        f"{base}/fetch",
        **NS,
        upgrade="websocket",
        sec_websocket_key="k",
        x_opngw_websocket_id="0123456789abcdef0123456789abcdef",
        x_opngw_object_url="http://counters/ws",
    )
    assert res.status == 200
    accept = dict(res.headers)["x-opngw-websocket-accept"]
    assert json.loads(accept) == {"tags": ["room", "a"], "attachment": {"user": "ann"}}
    assert host.log() == []
    res = host.call(
        "POST",
        f"{base}/websocket/message",
        '{"websocket": {"id": "ws1", "tags": ["room"], "attachment": {"user": "bob"}}, "message": "hi"}',
        **NS,
    )
    assert res.status == 204
    res = host.call(
        "POST",
        f"{base}/websocket/close",
        '{"websocket": {"id": "ws1", "tags": [], "attachment": null}, "code": 1000, "reason": "bye", "was_clean": true}',
        **NS,
    )
    assert res.status == 204
    assert host.log() == [
        f"POST /v1/objects/counters/{LOBBY}/websockets/ws1/send text/plain; charset=utf-8  hi from bob room",
        f'POST /v1/objects/counters/{LOBBY}/websockets/ws1/close application/json  {{"code":1000,"reason":"bye"}}',
    ]
    instance = host.host._live[f"{UK}/{LOBBY}"]
    state = instance.state
    assert state is not None
    sockets = state.get_web_sockets("room")
    assert [w.id for w in sockets] == ["ws2"]
    assert sockets[0].deserialize_attachment() == b"\x01"
    sockets[0].serialize_attachment(7)
    sockets[0].send(b"\t")
    state.set_web_socket_auto_response(("ping", "pong"))
    state.set_web_socket_auto_response(None)
    stamp = state.get_web_socket_auto_response_timestamp(sockets[0])
    assert stamp is not None
    assert int(stamp.timestamp() * 1000) == 1800000000000
    assert host.log()[2:] == [
        f"GET /v1/objects/counters/{LOBBY}/websockets?tag=room   ",
        f"PUT /v1/objects/counters/{LOBBY}/websockets/ws2/attachment application/json  7",
        f"POST /v1/objects/counters/{LOBBY}/websockets/ws2/send application/octet-stream  \t",
        f'PUT /v1/objects/counters/{LOBBY}/auto-response application/json  {{"request":"ping","response":"pong"}}',
        f"DELETE /v1/objects/counters/{LOBBY}/auto-response   ",
        f"GET /v1/objects/counters/{LOBBY}/websockets/ws2/auto-response-timestamp   ",
    ]


def test_eviction(host: Host) -> None:
    old = timings["evict_after"]
    timings["evict_after"] = 0.05
    try:
        start = counts["constructed"]

        def call() -> bytes:
            return host.call(
                "POST", f"/.opngw/v1/objects/Counter/{LOBBY}/rpc/increment", '{"args":[1]}', **NS
            ).body

        call()
        call()
        assert counts["constructed"] == start + 1
        time.sleep(0.3)
        assert host.host._live == {}
        assert call() == b'{"result":3}'
        assert counts["constructed"] == start + 2
    finally:
        timings["evict_after"] = old


def test_block_concurrency_while_failure_resets(host: Host) -> None:
    path = f"/.opngw/v1/objects/Slow/{LOBBY}/rpc/ping"
    slow["fails"] = True
    try:
        res = host.call("POST", path, '{"args":[]}', x_opngw_object_namespace="app1-production-S")
        assert res.status == 500
        assert b"setup failed" in res.body
    finally:
        slow["fails"] = False
    res = host.call("POST", path, '{"args":[]}', x_opngw_object_namespace="app1-production-S")
    assert res.body == b'{"result":"pong"}'
    assert (host.dir / "app1-production-S" / f"{LOBBY}.sqlite").exists()


def test_block_concurrency_while_holds_events(host: Host) -> None:
    host.call("POST", f"/.opngw/v1/objects/Counter/{LOBBY}/rpc/increment", '{"args":[0]}', **NS)
    instance = host.host._live[f"{UK}/{LOBBY}"]
    state = instance.state
    assert state is not None
    release = threading.Event()
    started = threading.Event()

    def hold() -> None:
        started.set()
        release.wait()

    blocked = threading.Thread(target=lambda: state.block_concurrency_while(hold))
    blocked.start()
    started.wait()
    answered: list[int] = []
    event = threading.Thread(
        target=lambda: answered.append(
            host.call(
                "POST", f"/.opngw/v1/objects/Counter/{LOBBY}/rpc/increment", '{"args":[1]}', **NS
            ).status
        )
    )
    event.start()
    time.sleep(0.1)
    assert answered == []
    release.set()
    blocked.join()
    event.join()
    assert answered == [200]


def test_forward_websocket() -> None:
    from opngw._websocket import _read_frame

    seen: list[str] = []

    async def main() -> None:
        async def serve(reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
            head = (await reader.readuntil(b"\r\n\r\n")).decode()
            seen.append(head.split("\r\n")[0])
            seen.extend(
                line for line in head.split("\r\n") if line.lower().startswith("x-opngw-object-")
            )
            writer.write(b"HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\n\r\n")
            _, _, data = await _read_frame(reader)
            upper = data.upper()
            writer.write(bytes([0x81, len(upper)]) + upper)
            writer.write(bytes([0x88, 2, 0x03, 0xE8]))
            await writer.drain()
            writer.close()

        server = await asyncio.start_server(serve, "127.0.0.1", 0)
        port = server.sockets[0].getsockname()[1]
        env = opngw.Env(
            environ={
                "OPNGW_BINDINGS_URL": f"http://127.0.0.1:{port}",
                "OPNGW_BINDINGS": json.dumps(BINDINGS),
            }
        )
        stub = env.durable_object("counters").get_by_name("lobby")
        inbox = [{"type": "websocket.connect"}, {"type": "websocket.receive", "text": "hello"}]
        sent: list[dict[str, Any]] = []

        async def receive() -> dict[str, Any]:
            if inbox:
                return inbox.pop(0)
            await asyncio.sleep(10)
            return {"type": "websocket.disconnect", "code": 1000}

        async def send(message: dict[str, Any]) -> None:
            sent.append(message)

        scope = {
            "type": "websocket",
            "path": "/ws",
            "query_string": b"",
            "headers": [(b"host", b"rooms")],
        }
        await asyncio.wait_for(opngw.forward_websocket(stub, scope, receive, send), 5)
        server.close()
        assert sent == [
            {"type": "websocket.accept"},
            {"type": "websocket.send", "text": "HELLO"},
            {"type": "websocket.close", "code": 1000},
        ]

    asyncio.run(main())
    assert seen[0] == f"GET /v1/objects/counters/{LOBBY}/fetch/ws HTTP/1.1"
    assert "x-opngw-object-url: http://rooms/ws" in seen
    assert "x-opngw-object-name: lobby" in seen
