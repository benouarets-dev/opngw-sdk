"""Headless browsers (kind browser, opngw ADR-0130): session calls, quick actions and errors
against the fake proxy, and the dev runtime's 501."""

from __future__ import annotations

import asyncio

import pytest
from conftest import Answer, FakeProxy, error

import opngw
from opngw.dev import Binding, Runtime

BINDINGS = {"web": {"kind": "browser"}, "busy": {"kind": "browser"}, "cache": {"kind": "sqlite"}}


def web(proxy: FakeProxy) -> opngw.Browser:
    return proxy.env(BINDINGS).browser("web")


def test_accessor(proxy: FakeProxy) -> None:
    env = proxy.env(BINDINGS)
    assert env.kind("web") == "browser"
    assert "browser" in opngw.KINDS
    with pytest.raises(opngw.WrongKindError):
        env.browser("cache")
    with pytest.raises(opngw.BindingNotFoundError):
        env.browser("nope")


def test_sessions(proxy: FakeProxy) -> None:
    proxy.on("POST", "/v1/browser/web/v1/devtools/browser", Answer(body={"sessionId": "s1"}))
    proxy.on(
        "GET",
        "/v1/browser/web/v1/devtools/browser/s1",
        Answer(body={"sessionId": "s1", "startTime": 1000, "connectionId": "c1"}),
    )
    proxy.on("GET", "/v1/browser/web/v1/devtools/browser/gone", error(404, "session_not_found"))
    proxy.on("DELETE", "/v1/browser/web/v1/devtools/browser/s1", Answer(body={"status": "closed"}))
    proxy.on(
        "GET",
        "/v1/browser/web/v1/sessions",
        Answer(body={"sessions": [{"sessionId": "s1", "startTime": 1000}]}),
    )
    proxy.on(
        "GET",
        "/v1/browser/web/v1/history",
        Answer(
            body={
                "history": [
                    {
                        "sessionId": "s0",
                        "startTime": 1,
                        "endTime": 2,
                        "closeReason": 2,
                        "closeReasonText": "BrowserIdle",
                    }
                ]
            }
        ),
    )
    proxy.on(
        "GET",
        "/v1/browser/web/v1/limits",
        Answer(
            body={
                "activeSessions": [{"id": "s1"}],
                "maxConcurrentSessions": 2,
                "allowedBrowserAcquisitions": 1,
                "timeUntilNextAllowedBrowserAcquisition": 1500,
            }
        ),
    )
    proxy.on(
        "POST",
        "/v1/browser/busy/v1/devtools/browser",
        error(429, "too_many_sessions", "maxConcurrentSessions reached"),
    )
    b = web(proxy)
    assert b.acquire(30_000) == "s1"
    assert proxy.last.path == "/v1/browser/web/v1/devtools/browser?keep_alive=30000"
    with pytest.raises(opngw.InvalidRequestError):
        b.acquire(5)
    assert b.get_session("s1") == opngw.BrowserSession("s1", 1000, "c1", None)
    assert b.get_session("gone") is None
    assert b.close_session("s1") == "closed"
    assert b.sessions() == [opngw.BrowserSession("s1", 1000)]
    assert b.history() == [opngw.BrowserHistoryEntry("s0", 1, 2, 2, "BrowserIdle")]
    assert b.limits() == opngw.BrowserLimits(["s1"], 2, 1, 1500)
    proxy.on(
        "GET",
        "/v1/browser/web/v1/devtools/browser/s1/live_view",
        Answer(
            body={
                "liveViewUrl": "https://c/l/t",
                "devtoolsFrontendUrl": "https://c/l/t",
                "expiresAt": 5,
            }
        ),
    )
    assert b.live_view_url("s1", target_id="T1", mode="interactive", expires_in_ms=60_000) == (
        opngw.LiveView("https://c/l/t", "https://c/l/t", 5)
    )
    assert proxy.last.path == (
        "/v1/browser/web/v1/devtools/browser/s1/live_view"
        "?mode=interactive&target_id=T1&expires_in_ms=60000"
    )
    with pytest.raises(opngw.InvalidRequestError):
        b.live_view_url("s1", mode="drive")
    assert b.websocket_url("s 1") == (
        proxy.url.replace("http://", "ws://") + "/v1/browser/web/v1/devtools/browser/s%201"
    )
    with pytest.raises(opngw.RateLimitedError) as caught:
        proxy.env(BINDINGS).browser("busy").acquire()
    assert (caught.value.code, caught.value.status) == ("too_many_sessions", 429)
    assert asyncio.run(proxy.env(BINDINGS).aio.browser("web").close_session("s1")) == "closed"


def test_quick_actions(proxy: FakeProxy) -> None:
    proxy.on(
        "POST",
        "/v1/browser/web/quick/content",
        Answer(body={"success": True, "result": "<p>hi</p>", "errors": []}),
    )
    proxy.on(
        "POST",
        "/v1/browser/web/quick/links",
        Answer(body={"success": True, "result": ["https://a.example/"]}),
    )
    proxy.on(
        "POST",
        "/v1/browser/web/quick/scrape",
        Answer(
            body={
                "success": True,
                "result": [
                    {
                        "selector": "h1",
                        "results": [
                            {
                                "text": "Hi",
                                "html": "Hi",
                                "attributes": [{"name": "id", "value": "t"}],
                                "height": 1,
                                "width": 2,
                                "top": 3,
                                "left": 4,
                            }
                        ],
                    }
                ],
            }
        ),
    )
    proxy.on(
        "POST",
        "/v1/browser/web/quick/screenshot",
        Answer(body=b"\x89PNG", headers={"content-type": "image/png", "x-browser-ms-used": "42"}),
    )
    proxy.on(
        "POST",
        "/v1/browser/web/quick/json",
        Answer(
            429,
            {"success": False, "errors": [{"code": 2001, "message": "Rate limit exceeded"}]},
            {"retry-after": "3"},
        ),
    )
    b = web(proxy)
    assert b.content({"url": "https://example.com"}) == "<p>hi</p>"
    assert proxy.last.json() == {"url": "https://example.com"}
    assert b.links({"url": "x"}) == ["https://a.example/"]
    scraped = b.scrape({"url": "x", "elements": [{"selector": "h1"}]})
    assert scraped[0].selector == "h1"
    assert scraped[0].results[0].attributes == [opngw.ScrapedAttribute("id", "t")]
    assert scraped[0].results[0].left == 4
    assert b.screenshot({"url": "x"}) == b"\x89PNG"
    raw = b.quick_action("screenshot", {"url": "x"})
    assert (raw.status, raw.headers["x-browser-ms-used"]) == (200, "42")
    with pytest.raises(opngw.RateLimitedError) as caught:
        b.json({"url": "x", "prompt": "p"})
    assert (caught.value.code, caught.value.status) == ("2001", 429)
    assert caught.value.retry_after == 3
    assert str(caught.value.message) == "Rate limit exceeded"
    with pytest.raises(opngw.OpngwError) as unknown:
        b.markdown({"url": "x"})
    assert unknown.value.code == "unknown_call"
    assert asyncio.run(proxy.env(BINDINGS).aio.browser("web").links({"url": "x"})) == [
        "https://a.example/"
    ]


def test_dev_runtime_is_unsupported() -> None:
    with Runtime(bindings={"web": Binding("browser")}) as dev:
        env = dev.env()
        assert env.kind("web") == "browser"
        b = env.browser("web")
        with pytest.raises(opngw.OpngwError) as caught:
            b.acquire()
        assert (caught.value.code, caught.value.status) == ("unsupported_in_dev", 501)
        with pytest.raises(opngw.OpngwError) as quick:
            b.content({"url": "https://example.com"})
        assert (quick.value.code, quick.value.status) == ("unsupported_in_dev", 501)
