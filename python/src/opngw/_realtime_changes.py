"""Realtime database changes (opngw ADR-0170): a client of the control plane's realtime listener.

It speaks Phoenix channels as ``@supabase/realtime-js`` does (``vsn`` 1.0.0 JSON objects or 2.0.0
JSON arrays), subscribes to ``postgres_changes`` of tables, receives each change as ADR-0128's
:class:`opngw.DatabaseChange` after the server checked it against the subscriber's row-level
security, and resumes from the last cursor after a reconnect. It runs on asyncio; create and
subscribe from a coroutine::

    token = env.realtime("rtc").create_changes_token({"sub": user_id})
    client = opngw.RealtimeClient(
        "wss://api.example.com/realtime/v1", token.public_key, access_token=token.token
    )
    (
        client.channel("todos", database="app")
        .on("postgres_changes", {"event": "*", "table": "todos"}, lambda c: print(c.record))
        .on("system", lambda notice: reload() if notice["code"] == "refetch" else None)
        .subscribe(lambda status, error: print(status, error))
    )

The default socket is a small WebSocket client (RFC 6455) of the standard library. The shared
vectors in ``testdata/realtime-changes`` (see its README) pin the client's behaviour in every SDK.
"""

from __future__ import annotations

import asyncio
import base64
import binascii
import contextlib
import hashlib
import inspect
import json
import os
import ssl
import struct
import time
from collections.abc import Awaitable, Callable, Mapping
from typing import Any, Literal, Protocol, cast, overload
from urllib.parse import quote, urlsplit

from ._errors import OpngwError
from ._websocket import _BINARY, _CLOSE, _PING, _PONG, _TEXT, _frame, _read_frame
from .database_change import DatabaseChange

__all__ = [
    "PostgresChangesFilter",
    "RealtimeChangesError",
    "RealtimeChannel",
    "RealtimeClient",
    "RealtimeSocket",
]

#: A ``postgres_changes`` binding with Supabase's names: ``event`` (``INSERT``, ``UPDATE``,
#: ``DELETE`` or ``*``, the default), ``schema`` (default ``public``), ``table`` (every realtime
#: table when left out) and ``filter`` (``column=op.value``).
PostgresChangesFilter = Mapping[str, str]

#: The state of a subscription, as realtime-js names it.
RealtimeChannelStatus = Literal["SUBSCRIBED", "CHANNEL_ERROR", "CLOSED"]

_DELAYS_MS = (1000, 2000, 5000, 10000)
_REFRESH_MARGIN_MS = 60_000
_CLOSE_KINDS = {
    4000: "heartbeat_timeout",
    4001: "kicked",
    4003: "key_rotated",
    4008: "slow_consumer",
    4009: "join_timeout",
}
_FATAL = frozenset({"kicked", "key_rotated"})
_TRANSIENT_JOIN = frozenset({"rate_limited", "unavailable"})
_REJOIN_AFTER_CLOSE = frozenset({"identity_changed", "checks_behind", "unavailable"})
_MAX_MESSAGE = 4 << 20
_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"


def _backoff(tries: int) -> int:
    return _DELAYS_MS[min(tries, len(_DELAYS_MS) - 1)]


class RealtimeChangesError(OpngwError):
    """An error of a realtime connection or channel; ``code`` and ``kind`` are its kind
    (``kicked``, ``unknown_table``, ``connection_lost``, …)."""

    kind: str
    #: The client does not reconnect (``kicked``, ``key_rotated``).
    fatal: bool
    #: The WebSocket close code, if a close caused it.
    close_code: int | None

    def __init__(
        self, kind: str, message: str, *, fatal: bool = False, close_code: int | None = None
    ) -> None:
        super().__init__(message, code=kind)
        self.kind = kind
        self.fatal = fatal
        self.close_code = close_code


class RealtimeSocket(Protocol):
    """The WebSocket a :class:`RealtimeClient` talks over, open once ``connect`` returned it.

    ``recv`` returns the next text frame; when the socket closes it raises an exception whose
    ``code`` and ``reason`` attributes carry the close (others count as 1006).
    """

    async def send(self, text: str) -> None: ...

    async def recv(self) -> str: ...

    async def close(self, code: int, reason: str) -> None: ...


class _Timers(Protocol):
    def set(self, kind: str, delay_ms: int, fn: Callable[[], None]) -> Callable[[], None]: ...

    def now(self) -> float: ...


class _LoopTimers:
    def set(self, kind: str, delay_ms: int, fn: Callable[[], None]) -> Callable[[], None]:
        handle = asyncio.get_running_loop().call_later(delay_ms / 1000, fn)
        return handle.cancel

    def now(self) -> float:
        return time.time() * 1000


class _Closed(Exception):
    """The end of a socket: the close code and reason (1005: none; 1006: no close frame)."""

    def __init__(self, code: int, reason: str) -> None:
        super().__init__(f"websocket closed ({code} {reason})")
        self.code = code
        self.reason = reason


class _StdlibSocket:
    def __init__(self, reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
        self._reader = reader
        self._writer = writer
        self._closed = False

    async def send(self, text: str) -> None:
        if self._closed:
            raise _Closed(1006, "closed")
        self._writer.write(_frame(_TEXT, text.encode()))
        await self._writer.drain()

    async def recv(self) -> str:
        message = b""
        kind = _TEXT
        while True:
            try:
                fin, opcode, data = await _read_frame(self._reader)
            except (asyncio.IncompleteReadError, OSError) as e:
                raise _Closed(1006, str(e)) from e
            if opcode == _PING:
                self._writer.write(_frame(_PONG, data))
                continue
            if opcode == _PONG:
                continue
            if opcode == _CLOSE:
                code = struct.unpack("!H", data[:2])[0] if len(data) >= 2 else 1005
                reason = data[2:].decode(errors="replace")
                await self.close(code, "")
                raise _Closed(code, reason)
            if opcode in (_TEXT, _BINARY):
                kind, message = opcode, data
            elif opcode == 0:
                message += data
            else:
                continue
            if len(message) > _MAX_MESSAGE:
                raise _Closed(1009, "message too big")
            if fin:
                if kind == _TEXT:
                    return message.decode()
                message = b""

    async def close(self, code: int, reason: str) -> None:
        if self._closed:
            return
        self._closed = True
        if code in (1005, 1006):
            code = 1000
        with contextlib.suppress(OSError, RuntimeError):
            self._writer.write(_frame(_CLOSE, struct.pack("!H", code) + reason.encode()[:123]))
            await asyncio.wait_for(self._writer.drain(), 1)
        with contextlib.suppress(OSError, RuntimeError):
            self._writer.close()


async def _connect(url: str) -> RealtimeSocket:
    """Opens a WebSocket (``ws://`` or ``wss://``) with the standard library."""
    target = urlsplit(url)
    if target.scheme not in ("ws", "wss"):
        raise ValueError(f"{url} is not a ws:// or wss:// URL")
    secure = target.scheme == "wss"
    host = target.hostname or ""
    port = target.port or (443 if secure else 80)
    context = ssl.create_default_context() if secure else None
    reader, writer = await asyncio.wait_for(
        asyncio.open_connection(host, port, ssl=context, server_hostname=host if secure else None),
        30,
    )
    try:
        key = base64.b64encode(os.urandom(16)).decode()
        path = (target.path or "/") + (f"?{target.query}" if target.query else "")
        lines = [
            f"GET {path} HTTP/1.1",
            f"Host: {target.netloc}",
            "Upgrade: websocket",
            "Connection: Upgrade",
            f"Sec-WebSocket-Key: {key}",
            "Sec-WebSocket-Version: 13",
            "User-Agent: opngw-sdk-python",
        ]
        writer.write(("\r\n".join(lines) + "\r\n\r\n").encode("latin-1"))
        await writer.drain()
        head = await asyncio.wait_for(reader.readuntil(b"\r\n\r\n"), 30)
        status, *fields = head.decode("latin-1").split("\r\n")
        headers = {}
        for field in fields:
            name, _, value = field.partition(":")
            headers[name.strip().lower()] = value.strip()
        parts = status.split(" ", 2)
        if len(parts) < 2 or parts[1] != "101":
            raise ConnectionError(f"the upgrade was refused: {status}")
        accept = base64.b64encode(hashlib.sha1((key + _GUID).encode()).digest()).decode()  # noqa: S324 -- RFC 6455 §4.2.2
        if (
            headers.get("upgrade", "").lower() != "websocket"
            or headers.get("sec-websocket-accept") != accept
        ):
            raise ConnectionError("not a WebSocket upgrade")
    except BaseException:
        writer.close()
        raise
    return _StdlibSocket(reader, writer)


def _expiry(token: str) -> float | None:
    """The ``exp`` (Unix seconds) of a JWT, if it has one."""
    parts = token.split(".")
    if len(parts) < 2:
        return None
    try:
        body = json.loads(base64.urlsafe_b64decode(parts[1] + "=" * (-len(parts[1]) % 4)))
    except (ValueError, binascii.Error):
        return None
    exp = body.get("exp") if isinstance(body, dict) else None
    return float(exp) if isinstance(exp, (int, float)) and not isinstance(exp, bool) else None


def _change_of(data: Mapping[str, Any], database: str) -> DatabaseChange:
    """The DatabaseChange of a ``postgres_changes`` frame's ``data`` (see the vectors' README)."""

    def text(key: str) -> str:
        value = data.get(key)
        return value if isinstance(value, str) else ""

    def row(key: str) -> dict[str, Any] | None:
        value = data.get(key)
        return value if isinstance(value, dict) else None

    cursor = text("cursor")
    return DatabaseChange(
        id=f"{database}:{cursor}" if database else cursor,
        cursor=cursor,
        database=database,
        engine="postgres" if "-" in cursor else "sqlite",
        type=cast(Any, text("type")),
        schema=text("schema"),
        table=text("table"),
        commit_timestamp=text("commit_timestamp"),
        primary_key=None,
        record=row("record"),
        old_record=row("old_record"),
        too_large=data.get("too_large") is True,
    )


_BACKGROUND: set[asyncio.Future[Any]] = set()


def _keep(future: asyncio.Future[Any]) -> None:
    """Holds a background task until it ends (the loop keeps only weak references)."""
    _BACKGROUND.add(future)
    future.add_done_callback(_BACKGROUND.discard)


def _call(callback: Callable[..., object], *args: Any) -> None:
    result = callback(*args)
    if inspect.isawaitable(result):
        _keep(asyncio.ensure_future(result))


class _Binding:
    def __init__(self, spec: PostgresChangesFilter, callback: Callable[[DatabaseChange], object]):
        self.spec = dict(spec)
        self.callback = callback
        self.id: int | None = None


StatusCallback = Callable[[RealtimeChannelStatus, "RealtimeChangesError | None"], object]


class RealtimeChannel:
    """A channel ``realtime:<name>`` of a :class:`RealtimeClient`: add bindings with :meth:`on`,
    then :meth:`subscribe`."""

    name: str
    #: ``realtime:<name>``.
    topic: str
    database: str | None
    #: The last cursor received (or ``after``); a rejoin resumes after it.
    cursor: str | None

    def __init__(
        self, client: RealtimeClient, name: str, database: str | None, after: str | None
    ) -> None:
        self._client = client
        self.name = name
        self.topic = f"realtime:{name}"
        self.database = database
        self.cursor = after
        self._state = "idle"
        self._join_ref: str | None = None
        self._leave_ref: str | None = None
        self._tries = 0
        self._last_code: str | None = None
        self._cancel_rejoin: Callable[[], None] | None = None
        self._bindings: list[_Binding] = []
        self._systems: list[Callable[[dict[str, Any]], object]] = []
        self._status: StatusCallback | None = None

    @overload
    def on(
        self,
        kind: Literal["postgres_changes"],
        spec: PostgresChangesFilter,
        callback: Callable[[DatabaseChange], object],
    ) -> RealtimeChannel: ...

    @overload
    def on(
        self, kind: Literal["system"], spec: Callable[[dict[str, Any]], object]
    ) -> RealtimeChannel: ...

    def on(self, kind: str, spec: Any, callback: Any = None) -> RealtimeChannel:
        """``on("postgres_changes", {"event", "schema", "table", "filter"}, callback)`` calls
        ``callback`` with every change of the binding's tables the subscriber may read;
        ``on("system", callback)`` with every ``system`` notice (a dict: ``code``, ``status``,
        ``message``, ``reason``, …; on ``refetch``, reload the data). Callbacks may be
        coroutine functions."""
        if kind == "system":
            self._systems.append(spec)
        elif kind == "postgres_changes" and callback is not None:
            self._bindings.append(_Binding(spec, callback))
        else:
            raise TypeError('on("postgres_changes", spec, callback) or on("system", callback)')
        return self

    def subscribe(self, callback: StatusCallback | None = None) -> RealtimeChannel:
        """Joins the channel, connecting the client when needed (call it from a coroutine);
        ``callback(status, error)`` gets every status change."""
        if callback is not None:
            self._status = callback
        self._client._join(self)
        return self

    def unsubscribe(self) -> None:
        """Leaves the channel: ``phx_leave``, then ``CLOSED``."""
        self._client._leave(self)

    def _emit(self, status: RealtimeChannelStatus, error: RealtimeChangesError | None) -> None:
        if self._status is not None:
            _call(self._status, status, error)

    def _join_payload(self, token: str | None) -> dict[str, Any]:
        bindings = []
        for b in self._bindings:
            out = {"event": b.spec.get("event", "*"), "schema": b.spec.get("schema", "public")}
            for key in ("table", "filter"):
                if b.spec.get(key) is not None:
                    out[key] = b.spec[key]
            bindings.append(out)
        config: dict[str, Any] = {"postgres_changes": bindings}
        opngw: dict[str, str] = {}
        if self.database is not None:
            opngw["database"] = self.database
        if self.cursor is not None:
            opngw["after"] = self.cursor
        if opngw:
            config["opngw"] = opngw
        payload: dict[str, Any] = {"config": config}
        if token is not None:
            payload["access_token"] = token
        return payload


class RealtimeClient:
    """A connection to the realtime listener of an environment (``wss://<api
    host>/realtime/v1``) with its public key (``rtpk_…``). One socket carries every channel; it
    reconnects with backoff (1, 2, 5, 10 s) and rejoins each channel after its last cursor.

    ``access_token`` is a directory access token or a changes token
    (:meth:`opngw.RealtimeBinding.create_changes_token`); ``get_access_token`` (sync or async) is
    asked before every connect, 60 s before the token's ``exp`` and on ``token_expired``.
    ``on_error`` gets connection errors; fatal ones (``kicked``, ``key_rotated``) end every
    channel. ``connect`` opens a socket (default: the standard library's).
    """

    #: The socket URL with ``apikey`` and ``vsn``.
    endpoint: str
    api_key: str

    def __init__(
        self,
        url: str,
        api_key: str,
        *,
        access_token: str | None = None,
        get_access_token: Callable[[], Awaitable[str | None] | str | None] | None = None,
        vsn: Literal["1.0.0", "2.0.0"] = "2.0.0",
        heartbeat_interval: float = 25.0,
        connect: Callable[[str], Awaitable[RealtimeSocket]] | None = None,
        on_error: Callable[[RealtimeChangesError], object] | None = None,
        timers: _Timers | None = None,
    ) -> None:
        base = url.rstrip("/")
        if not base.endswith("/websocket"):
            base += "/websocket"
        sep = "&" if "?" in base else "?"
        self.endpoint = f"{base}{sep}apikey={quote(api_key, safe='')}&vsn={vsn}"
        self.api_key = api_key
        self._vsn = vsn
        self._heartbeat_ms = round(heartbeat_interval * 1000)
        self._get_token = get_access_token
        self._open = connect or _connect
        self._on_error = on_error
        self._timers: _Timers = timers or _LoopTimers()
        self._token = access_token
        self._channels: list[RealtimeChannel] = []
        self._socket: RealtimeSocket | None = None
        self._outbox: asyncio.Queue[str] | None = None
        self._tasks: list[asyncio.Task[None]] = []
        self._connected = False
        self._connecting = False
        self._generation = 0
        self._ref = 0
        self._tries = 0
        self._beat_ref: str | None = None
        self._cancel_heartbeat: Callable[[], None] | None = None
        self._cancel_reconnect: Callable[[], None] | None = None
        self._cancel_refresh: Callable[[], None] | None = None
        self._refreshing = False

    def channel(
        self, name: str, *, database: str | None = None, after: str | None = None
    ) -> RealtimeChannel:
        """A channel ``realtime:<name>``; ``database`` names the database resource when the
        environment has several, ``after`` a cursor to resume after."""
        return RealtimeChannel(self, name, database, after)

    def set_auth(self, token: str | None) -> None:
        """Replaces the token: sent to every joined channel (``access_token``), used by later
        joins."""
        if token == self._token:
            return
        self._token = token
        if token is None or not self._connected:
            return
        for c in self._channels:
            if c._state == "joined":
                self._push(
                    c._join_ref, self._next_ref(), c.topic, "access_token", {"access_token": token}
                )

    def disconnect(self) -> None:
        """Closes the socket; every channel ends (``CLOSED``) and nothing reconnects."""
        self._cancel_timers()
        self._close_socket(self._drop_socket(), 1000, "client disconnect")
        channels, self._channels = self._channels, []
        for c in channels:
            self._stop_rejoin(c)
            c._state = "closed"
            c._emit("CLOSED", None)

    # --- internals --------------------------------------------------------------------------

    def _next_ref(self) -> str:
        self._ref += 1
        return str(self._ref)

    def _push(self, join_ref: str | None, ref: str, topic: str, event: str, payload: Any) -> None:
        if self._outbox is None:
            return
        frame: Any = (
            {"join_ref": join_ref, "ref": ref, "topic": topic, "event": event, "payload": payload}
            if self._vsn == "1.0.0"
            else [join_ref, ref, topic, event, payload]
        )
        self._outbox.put_nowait(json.dumps(frame, separators=(",", ":"), ensure_ascii=False))

    def _send_join(self, c: RealtimeChannel) -> None:
        c._state = "joining"
        c._join_ref = self._next_ref()
        self._push(c._join_ref, c._join_ref, c.topic, "phx_join", c._join_payload(self._token))

    def _set_timer(self, kind: str, delay_ms: int, fn: Callable[[], None]) -> Callable[[], None]:
        live = [True]

        def fire() -> None:
            if live[0]:
                live[0] = False
                fn()

        cancel = self._timers.set(kind, delay_ms, fire)

        def stop() -> None:
            live[0] = False
            cancel()

        return stop

    def _stop_rejoin(self, c: RealtimeChannel) -> None:
        if c._cancel_rejoin is not None:
            c._cancel_rejoin()
            c._cancel_rejoin = None

    def _cancel_timers(self) -> None:
        for name in ("_cancel_heartbeat", "_cancel_reconnect", "_cancel_refresh"):
            cancel = getattr(self, name)
            if cancel is not None:
                cancel()
                setattr(self, name, None)

    def _spawn(self, coro: Awaitable[None]) -> asyncio.Task[None]:
        task = asyncio.ensure_future(coro)
        self._tasks.append(task)
        task.add_done_callback(lambda t: self._tasks.remove(t) if t in self._tasks else None)
        return task

    def _join(self, c: RealtimeChannel) -> None:
        if c not in self._channels:
            self._channels.append(c)
        self._stop_rejoin(c)
        c._state = "joining"
        if self._connected:
            self._send_join(c)
        else:
            self._connect()

    def _leave(self, c: RealtimeChannel) -> None:
        self._stop_rejoin(c)
        if c._state == "joined" and self._connected:
            c._state = "leaving"
            c._leave_ref = self._next_ref()
            self._push(c._join_ref, c._leave_ref, c.topic, "phx_leave", {})
            return
        self._end(c, None)

    def _end(self, c: RealtimeChannel, error: RealtimeChangesError | None) -> None:
        if c in self._channels:
            self._channels.remove(c)
        c._state = "closed"
        c._emit("CLOSED", error)

    def _drop_socket(self) -> RealtimeSocket | None:
        self._generation += 1
        socket = self._socket
        for task in self._tasks:
            task.cancel()
        self._socket = None
        self._outbox = None
        self._connected = False
        self._connecting = False
        self._beat_ref = None
        if self._cancel_heartbeat is not None:
            self._cancel_heartbeat()
            self._cancel_heartbeat = None
        return socket

    @staticmethod
    def _close_socket(socket: RealtimeSocket | None, code: int, reason: str) -> None:
        if socket is not None:

            async def close() -> None:
                with contextlib.suppress(Exception):
                    await socket.close(code, reason)

            _keep(asyncio.ensure_future(close()))

    async def _fetch_token(self) -> str | None:
        assert self._get_token is not None
        result = self._get_token()
        if inspect.isawaitable(result):
            result = await result
        return result

    def _schedule_refresh(self) -> None:
        if self._cancel_refresh is not None:
            self._cancel_refresh()
            self._cancel_refresh = None
        if self._get_token is None or self._token is None:
            return
        exp = _expiry(self._token)
        if exp is None:
            return
        delay = max(0, round(exp * 1000 - _REFRESH_MARGIN_MS - self._timers.now()))
        self._cancel_refresh = self._set_timer("refresh", delay, self._refresh)

    def _refresh(self) -> None:
        if self._refreshing or self._get_token is None:
            return
        self._refreshing = True

        async def run() -> None:
            try:
                token = await self._fetch_token()
            except Exception:
                self._refreshing = False
                self._schedule_refresh()
                return
            self._refreshing = False
            self.set_auth(token)
            self._schedule_refresh()

        _keep(asyncio.ensure_future(run()))

    def _connect(self) -> None:
        if self._connecting or self._connected:
            return
        self._connecting = True
        if self._cancel_reconnect is not None:
            self._cancel_reconnect()
            self._cancel_reconnect = None
        self._generation += 1
        generation = self._generation

        async def start() -> None:
            if self._get_token is not None:
                try:
                    token = await self._fetch_token()
                except Exception:
                    token = self._token
                if generation != self._generation:
                    return
                self._token = token
                self._schedule_refresh()
            try:
                socket = await self._open(self.endpoint)
            except asyncio.CancelledError:
                raise
            except Exception as e:
                self._closed(generation, 1006, str(e))
                return
            if generation != self._generation:
                self._close_socket(socket, 1000, "client disconnect")
                return
            self._socket = socket
            self._outbox = asyncio.Queue()
            self._spawn(self._read(socket, generation))
            self._spawn(self._write(socket, self._outbox))
            self._opened()

        _keep(asyncio.ensure_future(start()))

    async def _read(self, socket: RealtimeSocket, generation: int) -> None:
        while True:
            try:
                text = await socket.recv()
            except asyncio.CancelledError:
                raise
            except Exception as e:
                code = getattr(e, "code", None)
                reason = getattr(e, "reason", "")
                self._closed(
                    generation,
                    code if isinstance(code, int) else 1006,
                    reason if isinstance(reason, str) else "",
                )
                return
            if generation == self._generation:
                self._message(text)

    @staticmethod
    async def _write(socket: RealtimeSocket, outbox: asyncio.Queue[str]) -> None:
        while True:
            text = await outbox.get()
            with contextlib.suppress(Exception):  # a failed write shows as a close
                await socket.send(text)

    def _opened(self) -> None:
        self._connecting = False
        self._connected = True
        self._tries = 0
        self._arm_heartbeat()
        for c in self._channels:
            if c._state == "joining":
                self._send_join(c)

    def _arm_heartbeat(self) -> None:
        if self._cancel_heartbeat is not None:
            self._cancel_heartbeat()

        def beat() -> None:
            self._cancel_heartbeat = None
            self._beat()

        self._cancel_heartbeat = self._set_timer("heartbeat", self._heartbeat_ms, beat)

    def _beat(self) -> None:
        if not self._connected:
            return
        if self._beat_ref is not None:
            self._error(RealtimeChangesError("heartbeat_timeout", "no reply to the last heartbeat"))
            self._close_socket(self._drop_socket(), 1000, "heartbeat_timeout")
            self._lost()
            return
        self._beat_ref = self._next_ref()
        self._push(None, self._beat_ref, "phoenix", "heartbeat", {})
        self._arm_heartbeat()

    def _error(self, error: RealtimeChangesError) -> None:
        if self._on_error is not None:
            _call(self._on_error, error)

    def _closed(self, generation: int, code: int, reason: str) -> None:
        if generation != self._generation:
            return
        self._drop_socket()
        kind = _CLOSE_KINDS.get(code, "connection_lost")
        error = RealtimeChangesError(
            kind,
            reason or f"the realtime socket closed ({code})",
            fatal=kind in _FATAL,
            close_code=code,
        )
        self._error(error)
        if error.fatal:
            self._cancel_timers()
            channels, self._channels = self._channels, []
            for c in channels:
                self._stop_rejoin(c)
                c._state = "closed"
                c._emit("CLOSED", error)
            return
        self._lost()

    def _lost(self) -> None:
        for c in list(self._channels):
            if c._state == "leaving":
                self._end(c, None)
                continue
            self._stop_rejoin(c)
            c._state = "joining"
        if not self._channels:
            return
        delay = _backoff(self._tries)
        self._tries += 1
        if self._cancel_reconnect is not None:
            self._cancel_reconnect()

        def reconnect() -> None:
            self._cancel_reconnect = None
            self._connect()

        self._cancel_reconnect = self._set_timer("reconnect", delay, reconnect)

    def _decode(self, text: str) -> tuple[str | None, str | None, str, str, dict[str, Any]] | None:
        try:
            value = json.loads(text)
        except ValueError:
            return None
        if self._vsn == "1.0.0":
            if not isinstance(value, dict):
                return None
            parts = [value.get(k) for k in ("join_ref", "ref", "topic", "event", "payload")]
        else:
            if not isinstance(value, list) or len(value) != 5:
                return None
            parts = value
        join_ref, ref, topic, event, payload = parts
        if not isinstance(topic, str) or not isinstance(event, str):
            return None

        def as_ref(v: Any) -> str | None:
            if isinstance(v, str):
                return v
            if isinstance(v, (int, float)) and not isinstance(v, bool):
                return str(v)
            return None

        return (
            as_ref(join_ref),
            as_ref(ref),
            topic,
            event,
            payload if isinstance(payload, dict) else {},
        )

    def _message(self, text: str) -> None:
        frame = self._decode(text)
        if frame is None:
            return
        join_ref, ref, topic, event, payload = frame
        if topic == "phoenix":
            if event == "phx_reply" and ref == self._beat_ref:
                self._beat_ref = None
            return
        c = next((x for x in self._channels if x.topic == topic), None)
        if c is None or (join_ref is not None and join_ref != c._join_ref):
            return
        if event == "phx_reply":
            self._reply(c, ref, payload)
        elif event == "postgres_changes":
            self._change(c, payload)
        elif event == "system":
            self._notice(c, payload)
        elif event == "phx_close":
            self._server_close(c)

    def _reply(self, c: RealtimeChannel, ref: str | None, payload: dict[str, Any]) -> None:
        if c._state == "leaving" and ref == c._leave_ref:
            self._end(c, None)
            return
        if c._state != "joining" or ref != c._join_ref:
            return
        response = payload.get("response")
        response = response if isinstance(response, dict) else {}
        if payload.get("status") == "ok":
            echoed = response.get("postgres_changes")
            echoed = echoed if isinstance(echoed, list) else []
            for i, b in enumerate(c._bindings):
                e = echoed[i] if i < len(echoed) else None
                ident = e.get("id") if isinstance(e, dict) else None
                b.id = ident if isinstance(ident, int) and not isinstance(ident, bool) else None
            c._state = "joined"
            c._tries = 0
            c._last_code = None
            c._emit("SUBSCRIBED", None)
            return
        reason = response.get("reason")
        reason = reason if isinstance(reason, str) and reason else "join refused"
        error = RealtimeChangesError(reason.split(":", 1)[0].strip(), reason)
        if error.kind in _TRANSIENT_JOIN:
            c._state = "errored"
            c._emit("CHANNEL_ERROR", error)
            self._schedule_rejoin(c)
            return
        if c in self._channels:
            self._channels.remove(c)
        c._state = "closed"
        c._emit("CHANNEL_ERROR", error)

    def _schedule_rejoin(self, c: RealtimeChannel) -> None:
        delay = _backoff(c._tries)
        c._tries += 1
        self._stop_rejoin(c)

        def rejoin() -> None:
            c._cancel_rejoin = None
            if c._state != "errored":
                return
            c._state = "joining"
            if self._connected:
                self._send_join(c)
            else:
                self._connect()

        c._cancel_rejoin = self._set_timer(f"rejoin:{c.name}", delay, rejoin)

    def _change(self, c: RealtimeChannel, payload: dict[str, Any]) -> None:
        if c._state != "joined":
            return
        data = payload.get("data")
        data = data if isinstance(data, dict) else {}
        if isinstance(data.get("cursor"), str):
            c.cursor = data["cursor"]
        ids = payload.get("ids")
        ids = ids if isinstance(ids, list) else []
        matched = [b for b in c._bindings if b.id is not None and b.id in ids]
        if not matched:
            return
        change = _change_of(data, c.database or "")
        for b in matched:
            _call(b.callback, change)

    def _notice(self, c: RealtimeChannel, payload: dict[str, Any]) -> None:
        code = payload.get("code")
        code = code if isinstance(code, str) else ""
        c._last_code = code or None
        for callback in list(c._systems):
            _call(callback, payload)
        if code == "refetch" and payload.get("reason") != "truncate":
            c.cursor = None
        if code == "token_expired":
            self._refresh()

    def _server_close(self, c: RealtimeChannel) -> None:
        if c._state == "leaving":
            self._end(c, None)
            return
        kind = c._last_code or "closed"
        error = RealtimeChangesError(kind, f"the server closed {c.topic} ({kind})")
        if not (
            kind in _REJOIN_AFTER_CLOSE or (kind == "token_expired" and self._get_token is not None)
        ):
            self._end(c, error)
            return
        c._state = "errored"
        c._emit("CLOSED", error)
        self._schedule_rejoin(c)
