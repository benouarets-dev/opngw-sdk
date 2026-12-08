"""Runs the shared vectors of testdata/realtime-changes (see its README) against RealtimeClient
with a fake socket, a fake scheduler and a fixed clock."""

from __future__ import annotations

import asyncio
import dataclasses
import json
import pathlib
from collections.abc import Callable
from typing import Any

import pytest
from conftest import Answer, FakeProxy

import opngw
from opngw import RealtimeChangesError, RealtimeClient, RealtimeSocket
from opngw._realtime_changes import _Closed, _connect
from opngw.aio import AsyncRealtimeBinding

DIR = pathlib.Path(__file__).resolve().parents[2] / "testdata" / "realtime-changes"
VECTORS = sorted(p.name for p in DIR.glob("*.json") if p.name != "changes-token.json")


class FakeSocket:
    def __init__(self, harness: Harness, url: str) -> None:
        self.harness = harness
        self.url = url
        self.ready: asyncio.Future[None] = asyncio.get_running_loop().create_future()
        self.incoming: asyncio.Queue[str | tuple[int, str]] = asyncio.Queue()
        self.opened = False

    async def send(self, text: str) -> None:
        self.harness.sent.append(text)

    async def recv(self) -> str:
        item = await self.incoming.get()
        if isinstance(item, tuple):
            raise _Closed(*item)
        return item

    async def close(self, code: int, reason: str) -> None:
        self.harness.closes.append(code)


class Timers:
    def __init__(self, now_ms: float) -> None:
        self.pending: dict[str, tuple[int, Callable[[], None]]] = {}
        self.now_ms = now_ms

    def set(self, kind: str, delay_ms: int, fn: Callable[[], None]) -> Callable[[], None]:
        entry = (delay_ms, fn)
        self.pending[kind] = entry

        def cancel() -> None:
            if self.pending.get(kind) is entry:
                del self.pending[kind]

        return cancel

    def now(self) -> float:
        return self.now_ms


class Harness:
    def __init__(self) -> None:
        self.sent: list[str] = []
        self.closes: list[int] = []
        self.connects: list[FakeSocket] = []
        self.outputs: list[Any] = []

    def output(self, value: dict[str, Any]) -> None:
        self.outputs.append(json.loads(json.dumps(value)))

    async def connect(self, url: str) -> RealtimeSocket:
        socket = FakeSocket(self, url)
        self.connects.append(socket)
        await socket.ready
        return socket


async def until(what: str, ready: Callable[[], bool]) -> None:
    for _ in range(200):
        if ready():
            return
        await asyncio.sleep(0)
    raise AssertionError(f"timed out waiting for {what}")


async def settle() -> None:
    for _ in range(20):
        await asyncio.sleep(0)


def decode(text: str, vsn: str) -> dict[str, Any]:
    value = json.loads(text)
    if vsn == "1.0.0":
        assert isinstance(value, dict), f"vsn 1.0.0 frames are objects: {text}"
        assert len(value) == 5, text
        return value
    assert isinstance(value, list), f"vsn 2.0.0 frames are arrays: {text}"
    assert len(value) == 5, text
    return dict(zip(("join_ref", "ref", "topic", "event", "payload"), value, strict=True))


def encode(frame: dict[str, Any], vsn: str) -> str:
    if vsn == "1.0.0":
        return json.dumps(frame)
    keys = ("join_ref", "ref", "topic", "event", "payload")
    return json.dumps([frame[k] for k in keys])


def matches(actual: Any, expected: Any, path: str) -> None:
    if isinstance(expected, dict):
        assert isinstance(actual, dict), f"{path}: {actual!r} is not an object"
        for key, value in expected.items():
            if key == "change":
                assert actual.get(key) == value, f"{path}.{key}: {actual.get(key)!r} != {value!r}"
            else:
                matches(actual.get(key), value, f"{path}.{key}")
        return
    assert actual == expected, f"{path}: {actual!r} != {expected!r}"


def change_json(change: opngw.DatabaseChange) -> dict[str, Any]:
    out = dataclasses.asdict(change)
    out.pop("webhook", None)
    if not out.get("too_large"):
        out.pop("too_large", None)
    return out


async def run(v: dict[str, Any]) -> None:
    c = v["client"]
    vsn = c["vsn"]
    h = Harness()
    timers = Timers(c.get("now_ms", 0))
    tokens: list[str | None] = list(c.get("token_source") or [])

    async def get_token() -> str | None:
        h.output({"type": "token_request"})
        return tokens.pop(0) if tokens else None

    def on_error(e: RealtimeChangesError) -> None:
        h.output({"type": "error", "kind": e.kind, "code": e.close_code, "fatal": e.fatal})

    client = RealtimeClient(
        c["url"],
        c["api_key"],
        vsn=vsn,
        access_token=c.get("access_token"),
        get_access_token=get_token if "token_source" in c else None,
        connect=h.connect,
        on_error=on_error,
        timers=timers,
    )
    channels: dict[str, opngw.RealtimeChannel] = {}
    for spec in v["channels"]:
        name = spec["name"]
        channel = client.channel(name, database=spec.get("database"), after=spec.get("after"))
        for i, binding in enumerate(spec["bindings"]):

            def on_change(change: opngw.DatabaseChange, name: str = name, i: int = i) -> None:
                h.output(
                    {"type": "change", "channel": name, "binding": i, "change": change_json(change)}
                )

            channel.on("postgres_changes", binding, on_change)

        def on_system(notice: dict[str, Any], name: str = name) -> None:
            h.output({"type": "system", "channel": name, "payload": notice})

        channel.on("system", on_system)
        channels[name] = channel

    socket: FakeSocket | None = None

    def pending(kind: str) -> Callable[[], bool]:
        return lambda: kind in timers.pending

    async def idle(where: str) -> None:
        await settle()
        assert h.sent == [], f"{where}: sent {h.sent}"
        assert h.outputs == [], f"{where}: outputs {h.outputs}"
        assert h.connects == [], f"{where}: connects {[s.url for s in h.connects]}"
        assert h.closes == [], f"{where}: closes {h.closes}"

    for n, step in enumerate(v["steps"]):
        op = step["op"]
        at = f"{v['name']} step {n} ({op})"
        if op == "subscribe":
            name = step["channel"]

            def on_status(
                status: str, error: RealtimeChangesError | None, name: str = name
            ) -> None:
                o: dict[str, Any] = {"type": "status", "channel": name, "status": status}
                if error is not None:
                    o["error"] = {"kind": error.kind, "message": error.message}
                h.output(o)

            channels[name].subscribe(on_status)
        elif op == "unsubscribe":
            channels[step["channel"]].unsubscribe()
        elif op == "set_auth":
            client.set_auth(step["token"])
        elif op == "disconnect":
            client.disconnect()
        elif op == "expect_connect":
            await until(f"{at}: a connect", lambda: bool(h.connects))
            socket = h.connects.pop(0)
            assert socket.url == step["url"], at
        elif op == "open":
            assert socket is not None
            socket.opened = True
            socket.ready.set_result(None)
        elif op == "close":
            assert socket is not None
            if socket.opened:
                socket.incoming.put_nowait((step["code"], step["reason"]))
            else:
                socket.ready.set_exception(ConnectionRefusedError("refused"))
        elif op == "expect_closed":
            await until(f"{at}: a close", lambda: bool(h.closes))
            assert h.closes.pop(0) == step["code"], at
        elif op == "expect_send":
            await until(f"{at}: a frame", lambda: bool(h.sent))
            text = h.sent.pop(0)
            assert decode(text, vsn) == step["frame"], f"{at}: sent {text}"
        elif op == "receive":
            assert socket is not None
            socket.incoming.put_nowait(
                step["text"] if "text" in step else encode(step["frame"], vsn)
            )
        elif op == "expect":
            await until(f"{at}: an output", lambda: bool(h.outputs))
            matches(h.outputs.pop(0), step["output"], at)
        elif op == "expect_cursor":
            await settle()
            assert channels[step["channel"]].cursor == step["cursor"], at
        elif op == "expect_timer":
            kind = step["timer"]
            await until(f"{at}: timer {kind}", pending(kind))
            assert timers.pending[kind][0] == step["delay_ms"], at
        elif op == "expect_no_timer":
            await settle()
            assert step["timer"] not in timers.pending, at
        elif op == "fire":
            kind = step["timer"]
            await until(f"{at}: timer {kind}", pending(kind))
            _, fn = timers.pending.pop(kind)
            fn()
        elif op == "expect_idle":
            await idle(at)
        else:
            raise AssertionError(f"{at}: unknown op")
    await idle(f"{v['name']}: end")
    client.disconnect()
    await settle()


def test_has_vectors() -> None:
    assert len(VECTORS) >= 10


@pytest.mark.parametrize("name", VECTORS)
def test_vector(name: str) -> None:
    asyncio.run(run(json.loads((DIR / name).read_text())))


def test_endpoint() -> None:
    assert (
        RealtimeClient("wss://h/realtime/v1/", "rtpk_1").endpoint
        == "wss://h/realtime/v1/websocket?apikey=rtpk_1&vsn=2.0.0"
    )
    assert (
        RealtimeClient("wss://h/realtime/v1/websocket", "rtpk_1", vsn="1.0.0").endpoint
        == "wss://h/realtime/v1/websocket?apikey=rtpk_1&vsn=1.0.0"
    )


# --- createChangesToken -------------------------------------------------------------------------

TOKEN_CASES = json.loads((DIR / "changes-token.json").read_text())


@pytest.mark.parametrize("case", TOKEN_CASES["cases"])
def test_create_changes_token(proxy: FakeProxy, case: dict[str, Any]) -> None:
    binding = TOKEN_CASES["binding"]
    response = case["response"]
    proxy.on(
        "POST",
        "/v1/realtime/",
        Answer(response["status"], response["body"], response.get("headers") or {}),
    )
    rtc = proxy.env({binding: {"kind": "realtime"}}).realtime(binding)
    args = case["input"]
    if "error" in case:
        with pytest.raises(opngw.OpngwError) as info:
            rtc.create_changes_token(args["claims"], args.get("ttl"))
        assert (info.value.code, info.value.status) == (
            case["error"]["code"],
            case["error"]["status"],
        )
    else:
        token = rtc.create_changes_token(args["claims"], args.get("ttl"))
        assert dataclasses.asdict(token) == case["result"]
    want = case["request"]
    assert (proxy.last.method, proxy.last.path, proxy.last.json()) == (
        want["method"],
        want["path"],
        want["body"],
    )


def test_create_changes_token_async(proxy: FakeProxy) -> None:
    proxy.on(
        "POST",
        "/v1/realtime/",
        Answer(body={"token": "t", "expires_at": "x", "public_key": "rtpk_1"}),
    )
    rtc = AsyncRealtimeBinding(proxy.env({"rtc": {"kind": "realtime"}}).realtime("rtc"))
    token = asyncio.run(rtc.create_changes_token({"sub": "u1"}, 60))
    assert token == opngw.ChangesToken("t", "x", "rtpk_1")
    assert proxy.last.json() == {"claims": {"sub": "u1"}, "ttl": 60}


# --- the standard library socket against a WebSocket server of asyncio streams ------------------


def test_stdlib_socket_round_trip() -> None:
    import base64
    import hashlib
    import struct

    async def main() -> None:
        got: asyncio.Queue[Any] = asyncio.Queue()

        async def handler(reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
            head = (await reader.readuntil(b"\r\n\r\n")).decode()
            key = next(
                line.split(":", 1)[1].strip()
                for line in head.split("\r\n")
                if line.lower().startswith("sec-websocket-key")
            )
            accept = base64.b64encode(
                hashlib.sha1((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").encode()).digest()
            ).decode()
            writer.write(
                (
                    "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\n"
                    f"Connection: Upgrade\r\nSec-WebSocket-Accept: {accept}\r\n\r\n"
                ).encode()
            )
            # A frame from the client (masked).
            _, second = await reader.readexactly(2)
            n = second & 0x7F
            mask = await reader.readexactly(4)
            data = bytes(b ^ mask[i % 4] for i, b in enumerate(await reader.readexactly(n)))
            await got.put(data.decode())
            # A ping, a text frame of 70000 bytes in two fragments, then a close 4008.
            writer.write(bytes([0x89, 0]))
            big = b"x" * 70000
            writer.write(bytes([0x01, 127]) + struct.pack("!Q", 1000) + big[:1000])
            writer.write(bytes([0x80, 127]) + struct.pack("!Q", 69000) + big[1000:])
            writer.write(bytes([0x88, 2 + 13]) + struct.pack("!H", 4008) + b"slow_consumer")
            await writer.drain()
            pong = await reader.readexactly(6)
            await got.put(pong[0])

        server = await asyncio.start_server(handler, "127.0.0.1", 0)
        port = server.sockets[0].getsockname()[1]
        socket = await _connect(f"ws://127.0.0.1:{port}/realtime/v1/websocket?apikey=k&vsn=2.0.0")
        await socket.send("hello")
        assert await got.get() == "hello"
        assert await socket.recv() == "x" * 70000
        with pytest.raises(_Closed) as info:
            await socket.recv()
        assert (info.value.code, info.value.reason) == (4008, "slow_consumer")
        assert await got.get() == 0x8A
        server.close()

    asyncio.run(main())
