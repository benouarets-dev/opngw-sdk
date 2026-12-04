"""A scripted stand-in for the bindings proxy: tests register answers per method and path and
read back the requests the SDK sent."""

from __future__ import annotations

import json
import threading
from collections.abc import Callable, Iterator
from dataclasses import dataclass, field
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Any

import pytest

import opngw


@dataclass
class Request:
    method: str
    path: str
    headers: dict[str, str]
    body: bytes
    chunked: bool

    def json(self) -> Any:
        return json.loads(self.body)


@dataclass
class Answer:
    status: int = 200
    body: bytes | str | Any = b""
    headers: dict[str, str] = field(default_factory=dict)


Responder = Callable[[Request], Answer]


def error(status: int, code: str, message: str = "") -> Answer:
    return Answer(
        status,
        {"error": {"code": code, "message": message or code}},
        {"x-opngw-error": code},
    )


class FakeProxy:
    def __init__(self) -> None:
        self.requests: list[Request] = []
        self.routes: list[tuple[str, str, Responder]] = []
        proxy = self

        class Handler(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def log_message(self, *_: Any) -> None:
                pass

            def handle_one(self) -> None:
                chunked = self.headers.get("transfer-encoding", "").lower() == "chunked"
                if chunked:
                    body = b""
                    while True:
                        size = int(self.rfile.readline().strip(), 16)
                        if size == 0:
                            self.rfile.readline()
                            break
                        body += self.rfile.read(size)
                        self.rfile.readline()
                else:
                    body = self.rfile.read(int(self.headers.get("content-length") or 0))
                request = Request(
                    self.command,
                    self.path,
                    {k.lower(): v for k, v in self.headers.items()},
                    body,
                    chunked,
                )
                proxy.requests.append(request)
                answer = proxy.answer(request)
                data = answer.body
                if not isinstance(data, bytes | str):
                    data = json.dumps(data)
                if isinstance(data, str):
                    data = data.encode()
                self.send_response(answer.status)
                headers = {k.lower(): v for k, v in answer.headers.items()}
                if isinstance(answer.body, dict | list):
                    headers.setdefault("content-type", "application/json")
                for k, v in headers.items():
                    self.send_header(k, v)
                if self.command != "HEAD" and answer.status not in (204, 304):
                    self.send_header("content-length", str(len(data)))
                elif "content-length" not in headers:
                    self.send_header("content-length", "0")
                self.end_headers()
                if self.command != "HEAD" and answer.status not in (204, 304):
                    self.wfile.write(data)

            do_GET = do_POST = do_PUT = do_DELETE = do_HEAD = do_PATCH = handle_one

        self.server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.url = f"http://127.0.0.1:{self.server.server_address[1]}"
        self.thread = threading.Thread(
            target=self.server.serve_forever, kwargs={"poll_interval": 0.02}, daemon=True
        )
        self.thread.start()

    def on(self, method: str, path: str, responder: Responder | Answer) -> None:
        """Answers requests whose path (with query) starts with ``path``; the latest wins."""
        fn = responder if callable(responder) else (lambda _r, a=responder: a)
        self.routes.insert(0, (method, path, fn))

    def answer(self, request: Request) -> Answer:
        for method, path, fn in self.routes:
            if method in (request.method, "*") and request.path.startswith(path):
                return fn(request)
        return error(404, "unknown_call")

    @property
    def last(self) -> Request:
        return self.requests[-1]

    def env(self, bindings: dict[str, Any], **kwargs: Any) -> opngw.Env:
        return opngw.Env(
            environ={"OPNGW_BINDINGS_URL": self.url, "OPNGW_BINDINGS": json.dumps(bindings)},
            **kwargs,
        )

    def close(self) -> None:
        self.server.shutdown()
        self.server.server_close()


@pytest.fixture
def proxy() -> Iterator[FakeProxy]:
    p = FakeProxy()
    try:
        yield p
    finally:
        p.close()
