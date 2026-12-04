"""Passing a client's WebSocket to a Durable Object through ASGI (opngw ADR-0121 §7)."""

from __future__ import annotations

import asyncio
import base64
import contextlib
import os
import struct
from typing import Any
from urllib.parse import urlsplit

from .durable_object import DurableObjectStub

__all__ = ["forward_websocket"]

_TEXT, _BINARY, _CLOSE, _PING, _PONG = 0x1, 0x2, 0x8, 0x9, 0xA


def _frame(opcode: int, payload: bytes) -> bytes:
    """A masked client frame (RFC 6455 §5.2)."""
    head = bytes([0x80 | opcode])
    n = len(payload)
    if n < 126:
        head += bytes([0x80 | n])
    elif n < 1 << 16:
        head += bytes([0x80 | 126]) + struct.pack("!H", n)
    else:
        head += bytes([0x80 | 127]) + struct.pack("!Q", n)
    mask = os.urandom(4)
    return head + mask + bytes(b ^ mask[i % 4] for i, b in enumerate(payload))


async def _read_frame(reader: asyncio.StreamReader) -> tuple[bool, int, bytes]:
    first, second = await reader.readexactly(2)
    n = second & 0x7F
    if n == 126:
        n = struct.unpack("!H", await reader.readexactly(2))[0]
    elif n == 127:
        n = struct.unpack("!Q", await reader.readexactly(8))[0]
    mask = await reader.readexactly(4) if second & 0x80 else b""
    data = await reader.readexactly(n)
    if mask:
        data = bytes(b ^ mask[i % 4] for i, b in enumerate(data))
    return bool(first & 0x80), first & 0x0F, data


async def forward_websocket(
    stub: DurableObjectStub, scope: dict[str, Any], receive: Any, send: Any
) -> None:
    """Hands an ASGI WebSocket connection to an object: the upgrade goes through the bindings
    proxy to the object's ``fetch``; when it accepts, messages flow both ways until either side
    closes, otherwise the client's socket is closed (1011). Only plain ``http://`` proxies
    (the environment's network) are supported; extensions and subprotocols are not negotiated::

        async def app(scope, receive, send):
            if scope["type"] == "websocket":
                await opngw.forward_websocket(rooms.get_by_name("lobby"), scope, receive, send)
    """
    namespace = stub.namespace
    target = urlsplit(namespace.endpoint(stub.id))
    path = scope.get("path") or "/"
    query = scope.get("query_string", b"").decode("latin-1")
    host = next(
        (v.decode("latin-1") for k, v in scope.get("headers", []) if k.lower() == b"host"),
        namespace.name,
    )
    headers = {
        "Host": target.netloc,
        "Upgrade": "websocket",
        "Connection": "Upgrade",
        "Sec-WebSocket-Version": "13",
        "Sec-WebSocket-Key": base64.b64encode(os.urandom(16)).decode(),
        "x-opngw-object-url": f"http://{host}{path}" + (f"?{query}" if query else ""),
        **namespace.headers(stub.id),
    }
    request_path = f"{target.path}/fetch{path}" + (f"?{query}" if query else "")
    connect = await receive()
    if connect.get("type") != "websocket.connect":
        return
    try:
        reader, writer = await asyncio.open_connection(target.hostname, target.port or 80)
    except OSError:
        await send({"type": "websocket.close", "code": 1011})
        return
    lines = [f"GET {request_path} HTTP/1.1"] + [f"{k}: {v}" for k, v in headers.items()]
    writer.write(("\r\n".join(lines) + "\r\n\r\n").encode("latin-1"))
    await writer.drain()
    status_line = await reader.readline()
    while (await reader.readline()) not in (b"\r\n", b"\n", b""):
        pass
    if b" 101 " not in status_line + b" ":
        writer.close()
        await send({"type": "websocket.close", "code": 1011})
        return
    await send({"type": "websocket.accept"})

    async def upstream() -> None:
        buffer = b""
        kind = _TEXT
        while True:
            fin, opcode, data = await _read_frame(reader)
            if opcode == _PING:
                writer.write(_frame(_PONG, data))
                continue
            if opcode == _CLOSE:
                code = struct.unpack("!H", data[:2])[0] if len(data) >= 2 else 1000
                await send({"type": "websocket.close", "code": code})
                return
            if opcode in (_TEXT, _BINARY):
                kind, buffer = opcode, data
            elif opcode == 0:
                buffer += data
            else:
                continue
            if fin:
                if kind == _TEXT:
                    await send({"type": "websocket.send", "text": buffer.decode()})
                else:
                    await send({"type": "websocket.send", "bytes": buffer})

    async def downstream() -> None:
        while True:
            message = await receive()
            if message["type"] == "websocket.disconnect":
                code = int(message.get("code") or 1000)
                writer.write(_frame(_CLOSE, struct.pack("!H", code)))
                await writer.drain()
                return
            if message.get("text") is not None:
                writer.write(_frame(_TEXT, message["text"].encode()))
            elif message.get("bytes") is not None:
                writer.write(_frame(_BINARY, message["bytes"]))
            await writer.drain()

    tasks = [asyncio.ensure_future(upstream()), asyncio.ensure_future(downstream())]
    try:
        await asyncio.wait(tasks, return_when=asyncio.FIRST_COMPLETED)
    finally:
        for task in tasks:
            task.cancel()
        writer.close()
        with contextlib.suppress(Exception):
            await writer.wait_closed()
