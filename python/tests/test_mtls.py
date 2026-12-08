"""mTLS handshake cases of testdata/identity/mtls.json, over loopback with real TLS."""

from __future__ import annotations

import contextlib
import http.server
import json
import os
import shutil
import socket
import ssl
import threading
import time
import urllib.request
from pathlib import Path
from typing import Any

import pytest

import opngw
from opngw import CallerIdentity, ConfigurationError, RejectedError

ROOT = Path(__file__).resolve().parents[2] / "testdata" / "identity"
VECTORS: dict[str, Any] = json.loads((ROOT / "mtls.json").read_text())


def dir_of(name: str) -> Path:
    return ROOT / "mtls" / name


def leaf_of(directory: Path) -> bytes:
    pem = (directory / "tls.crt").read_text()
    end = "-----END CERTIFICATE-----"
    return ssl.PEM_cert_to_DER_cert(pem[: pem.index(end) + len(end)])


def plain_client(client: str | None) -> ssl.SSLContext:
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    ctx.check_hostname = False
    ctx.verify_mode = ssl.CERT_NONE
    if client is not None:
        ctx.load_cert_chain(dir_of(client) / "tls.crt", dir_of(client) / "tls.key")
    return ctx


def serve_once(ctx: ssl.SSLContext) -> tuple[int, dict[str, Any], threading.Thread]:
    listener = socket.create_server(("127.0.0.1", 0))
    port = listener.getsockname()[1]
    result: dict[str, Any] = {}

    def run() -> None:
        conn, _ = listener.accept()
        listener.close()
        conn.settimeout(10)
        try:
            result["socket"] = ctx.wrap_socket(conn, server_side=True)
        except (ssl.SSLError, OSError) as e:
            result["error"] = e
            conn.close()

    thread = threading.Thread(target=run, daemon=True)
    thread.start()
    return port, result, thread


@pytest.mark.parametrize("case", VECTORS["server"], ids=lambda c: c["name"])
def test_server_vectors(case: dict[str, Any]) -> None:
    identity = CallerIdentity(
        dir_of(case["server"]),
        environ={"OPNGW_CALLERS": VECTORS["callers"], "OPNGW_MTLS": case["mode"]},
    )
    mode = identity.mtls_mode()
    assert mode is not None
    assert mode == case["mode"]
    port, result, thread = serve_once(identity.server_context(mode))
    try:
        with (
            socket.create_connection(("127.0.0.1", port), timeout=10) as raw,
            plain_client(case["client"]).wrap_socket(raw) as conn,
        ):
            conn.settimeout(1)
            with contextlib.suppress(OSError):
                conn.recv(1)
    except (ssl.SSLError, OSError):
        pass
    thread.join(10)
    if case["expect"] == "refused":
        assert "error" in result, "handshake accepted"
        return
    assert "error" not in result, result.get("error")
    server = result["socket"]
    try:
        if case["expect"] == "unauthorized":
            with pytest.raises(RejectedError) as info:
                identity.peer_caller(server)
            assert info.value.code == "unauthorized"
            return
        peer = identity.peer_caller(server)
        if case["peer"]["kind"] == "none":
            assert peer is None
        else:
            assert peer is not None
            assert peer.id == case["peer"]["id"]
            assert peer.is_gateway == (case["peer"]["kind"] == "gateway")
            if case["peer"]["kind"] == "component":
                assert peer.application == VECTORS["application"]
                assert peer.environment == VECTORS["environment"]
    finally:
        server.close()


@pytest.mark.parametrize("case", VECTORS["client"], ids=lambda c: c["name"])
def test_client_vectors(case: dict[str, Any]) -> None:
    server_ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    server_ctx.load_cert_chain(
        dir_of(case["server"]) / "tls.crt", dir_of(case["server"]) / "tls.key"
    )
    port, _, thread = serve_once(server_ctx)
    ctx = CallerIdentity(dir_of(case["client"]), environ={}).client_context(case["component"])
    outcome = "ok"
    try:
        with (
            socket.create_connection(("127.0.0.1", port), timeout=10) as raw,
            ctx.wrap_socket(raw, server_hostname="127.0.0.1"),
        ):
            pass
    except (ssl.SSLError, OSError):
        outcome = "refused"
    thread.join(10)
    assert outcome == case["expect"]


def copy_identity(src: Path, dst: Path, mtime: float) -> None:
    for name in ("tls.crt", "tls.key", "ca.pem"):
        shutil.copyfile(src / name, dst / name)
        os.utime(dst / name, (mtime, mtime))


def test_extended_key_usage_is_checked_by_the_sdk() -> None:
    """OpenSSL refuses these through its purpose check already; the SDK checks on its own too."""
    from opngw import _mtls

    identity = CallerIdentity(dir=str(dir_of("pay")), environ={})
    with pytest.raises(RejectedError, match="clientAuth"):
        _mtls.classify(identity, leaf_of(dir_of("api-serveronly")), client=True)
    with pytest.raises(RejectedError, match="serverAuth"):
        _mtls.classify(identity, leaf_of(dir_of("pay-clientonly")), client=False)
    assert (
        _mtls.classify(identity, leaf_of(dir_of("api-serveronly")), client=False).component == "api"
    )
    assert (
        _mtls.classify(identity, leaf_of(dir_of("pay-clientonly")), client=True).component == "pay"
    )
    gateway = _mtls.classify(identity, leaf_of(dir_of("gateway")), client=True)
    assert gateway.is_gateway
    with pytest.raises(RejectedError, match="serverAuth"):
        _mtls.classify(identity, leaf_of(dir_of("gateway")), client=False)


def test_rotation(tmp_path: Path) -> None:
    r = VECTORS["rotation"]
    copy_identity(dir_of(r["server"]), tmp_path, time.time() - 3600)
    server = CallerIdentity(tmp_path, environ={"OPNGW_CALLERS": VECTORS["callers"]})
    server_ctx = server.server_context("required")
    listener = socket.create_server(("127.0.0.1", 0))
    port = listener.getsockname()[1]

    def echo(conn: ssl.SSLSocket) -> None:
        with conn:
            while data := conn.recv(1024):
                conn.sendall(data)

    def accept() -> None:
        while True:
            try:
                raw, _ = listener.accept()
            except OSError:
                return
            try:
                conn = server_ctx.wrap_socket(raw, server_side=True)
            except (ssl.SSLError, OSError):
                raw.close()
                continue
            threading.Thread(target=echo, args=(conn,), daemon=True).start()

    threading.Thread(target=accept, daemon=True).start()
    client_ctx = CallerIdentity(dir_of(r["client"]), environ={}).client_context(r["component"])

    def connect(want: bytes) -> ssl.SSLSocket:
        conn = client_ctx.wrap_socket(socket.create_connection(("127.0.0.1", port), timeout=10))
        assert conn.getpeercert(binary_form=True) == want
        return conn

    def roundtrip(conn: ssl.SSLSocket, text: bytes) -> None:
        conn.sendall(text)
        assert conn.recv(1024) == text

    try:
        first = connect(leaf_of(dir_of(r["server"])))
        roundtrip(first, b"before")
        copy_identity(dir_of(r["renewed"]), tmp_path, time.time())
        second = connect(leaf_of(dir_of(r["renewed"])))
        roundtrip(second, b"renewed")
        roundtrip(first, b"still open")
        first.close()
        second.close()
    finally:
        listener.close()


def test_mode_and_helpers(monkeypatch: pytest.MonkeyPatch) -> None:
    assert CallerIdentity(environ={}).mtls_mode() is None
    assert CallerIdentity(environ={"OPNGW_MTLS": "optional"}).mtls_mode() == "optional"
    with pytest.raises(ConfigurationError):
        CallerIdentity(environ={"OPNGW_MTLS": "sometimes"}).mtls_mode()
    monkeypatch.delenv("OPNGW_MTLS", raising=False)
    assert opngw.mtls_mode() is None
    with pytest.raises(ConfigurationError):
        opngw.mtls_server_context()
    assert opngw.Caller("spiffe://opngw/edge/n", "", "", "").is_gateway


def test_https_with_urllib() -> None:
    identity = CallerIdentity(dir_of("pay"), environ={"OPNGW_CALLERS": VECTORS["callers"]})
    seen: list[str] = []

    class Handler(http.server.BaseHTTPRequestHandler):
        def do_GET(self) -> None:
            assert isinstance(self.connection, ssl.SSLSocket)
            peer = identity.peer_caller(self.connection)
            seen.append(peer.component if peer else "")
            body = b"hello"
            self.send_response(200)
            self.send_header("content-length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def log_message(self, *args: Any) -> None:
            pass

    httpd = http.server.HTTPServer(("127.0.0.1", 0), Handler)
    httpd.socket = identity.server_context("required").wrap_socket(httpd.socket, server_side=True)
    threading.Thread(target=httpd.serve_forever, daemon=True).start()
    try:
        ctx = CallerIdentity(dir_of("api"), environ={}).client_context("pay")
        url = f"https://127.0.0.1:{httpd.server_address[1]}/"
        with urllib.request.urlopen(url, context=ctx, timeout=10) as res:
            assert res.read() == b"hello"
        assert seen == ["api"]
    finally:
        httpd.shutdown()
        httpd.server_close()
