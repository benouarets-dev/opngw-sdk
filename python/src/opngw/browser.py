"""Headless browsers (kind ``browser``) like Cloudflare Browser Rendering (opngw ADR-0130).

Sessions of a Chromium on the environment's runners, reached over the Chrome DevTools Protocol
(pyppeteer's ``connect(browserWSEndpoint=…)``, Playwright's ``connect_over_cdp``), and the quick
actions (content, screenshot, pdf, markdown, snapshot, scrape, json, links, accessibilityTree)
with Cloudflare's bodies and answers::

    b = env.browser("browser")
    session = b.acquire()
    ws = b.websocket_url(session)  # await pyppeteer.connect(browserWSEndpoint=ws)
    html = b.content({"url": "https://example.com"})
    png = b.screenshot({"url": "https://example.com"})
"""

from __future__ import annotations

import contextlib
import json
from collections.abc import Mapping
from dataclasses import dataclass
from typing import TYPE_CHECKING, Any
from urllib.parse import quote, urlencode

from ._errors import (
    InvalidRequestError,
    OpngwError,
    RateLimitedError,
    TimeoutError,  # noqa: A004
    TooLargeError,
    UnavailableError,
    error_class,
    invalid,
)
from ._http import Call, Headers, code_of_status, decode_json, response_error

if TYPE_CHECKING:
    from ._env import BindingConfig, Env

__all__ = [
    "Browser",
    "BrowserHistoryEntry",
    "BrowserLimits",
    "BrowserSession",
    "QuickActionResponse",
    "ScrapeResult",
    "ScrapedAttribute",
    "ScrapedElement",
]

#: The shortest and longest keep-alive of :meth:`Browser.acquire`, in milliseconds.
MIN_KEEP_ALIVE = 10_000
MAX_KEEP_ALIVE = 1_200_000

_QUICK_ERRORS: dict[int, type[OpngwError]] = {
    400: InvalidRequestError,
    413: TooLargeError,
    429: RateLimitedError,
    502: UnavailableError,
    503: UnavailableError,
    408: TimeoutError,
    504: TimeoutError,
}


@dataclass(frozen=True)
class LiveView:
    """A signed Live View URL of a session (opngw ADR-0130 L2, Cloudflare's ``getLiveView``
    shape): the console's page that shows it; treat it as a credential."""

    live_view_url: str
    devtools_frontend_url: str
    #: Milliseconds since the epoch until which it may be used to connect.
    expires_at: int


@dataclass(frozen=True)
class BrowserSession:
    """An open session; times in milliseconds since the epoch."""

    session_id: str
    start_time: int
    #: Set while a client is connected.
    connection_id: str | None = None
    connection_start_time: int | None = None


@dataclass(frozen=True)
class BrowserHistoryEntry:
    """A recent session that has ended."""

    session_id: str
    start_time: int
    end_time: int
    close_reason: int
    close_reason_text: str


@dataclass(frozen=True)
class BrowserLimits:
    """The binding's limits now."""

    #: The ids of the open sessions.
    active_sessions: list[str]
    max_concurrent_sessions: int
    allowed_browser_acquisitions: int
    #: Milliseconds until a session can be acquired; 0 when one can now.
    time_until_next_allowed_browser_acquisition: int


@dataclass(frozen=True)
class QuickActionResponse:
    """A quick action's raw answer: Cloudflare's JSON envelope, or a screenshot's or PDF's
    bytes."""

    status: int
    headers: Headers
    body: bytes


@dataclass(frozen=True)
class ScrapedAttribute:
    name: str
    value: str


@dataclass(frozen=True)
class ScrapedElement:
    """One element a selector of :meth:`Browser.scrape` matched."""

    text: str
    html: str
    attributes: list[ScrapedAttribute]
    height: float
    width: float
    top: float
    left: float


@dataclass(frozen=True)
class ScrapeResult:
    """What one of :meth:`Browser.scrape`'s selectors matched."""

    selector: str
    results: list[ScrapedElement]


def _session_of(value: Any) -> BrowserSession:
    return BrowserSession(
        session_id=str(value.get("sessionId", "")),
        start_time=int(value.get("startTime") or 0),
        connection_id=value.get("connectionId"),
        connection_start_time=value.get("connectionStartTime"),
    )


def _quick_error(name: str, status: int, headers: Headers, body: bytes) -> OpngwError | None:
    """The error of a failure envelope, or ``None`` when the answer is none."""
    try:
        envelope = json.loads(body)
    except ValueError:
        return None
    if not isinstance(envelope, dict) or envelope.get("success") is not False:
        return None
    errors = envelope.get("errors")
    first = errors[0] if isinstance(errors, list) and errors and isinstance(errors[0], dict) else {}
    code = str(first["code"]) if first.get("code") is not None else f"http_{status}"
    message = str(first.get("message") or f"HTTP {status}")
    error = _QUICK_ERRORS.get(status, OpngwError)(message, code=code, status=status, binding=name)
    if isinstance(error, RateLimitedError):
        with contextlib.suppress(ValueError):
            error.retry_after = float(headers.get("retry-after", ""))
    return error


class Browser:
    """A browser binding (like Cloudflare's browser binding). Safe for concurrent use."""

    def __init__(self, env: Env, name: str, config: BindingConfig) -> None:
        self._env = env
        self.name = name
        self._config = config

    def _url(self, rest: str) -> str:
        base = self._env.base_url(self.name, self._config.url)
        return f"{base}/v1/browser/{quote(self.name, safe='')}{rest}"

    def _call(self, method: str, rest: str) -> Any:
        call = Call(method, self._url(rest), self.name)
        response = self._env.http.send(call)
        if response.status >= 300:
            raise response_error(response, call)
        answer = decode_json(response, self.name)
        if not isinstance(answer, dict):
            raise UnavailableError(
                "the answer is not the expected JSON object", code="unavailable", binding=self.name
            )
        return answer

    @staticmethod
    def _session_path(session_id: str) -> str:
        return f"/v1/devtools/browser/{quote(session_id, safe='')}"

    def acquire(self, keep_alive_ms: int | None = None) -> str:
        """Opens a session and returns its id; ``keep_alive_ms`` (10 000–1 200 000) is how long
        it stays open without a client."""
        rest = "/v1/devtools/browser"
        if keep_alive_ms is not None:
            if not MIN_KEEP_ALIVE <= keep_alive_ms <= MAX_KEEP_ALIVE:
                raise invalid(self.name, "keep_alive must be 10000-1200000 ms")
            rest += f"?keep_alive={int(keep_alive_ms)}"
        return str(self._call("POST", rest)["sessionId"])

    def sessions(self) -> list[BrowserSession]:
        """The open sessions."""
        return [_session_of(s) for s in self._call("GET", "/v1/sessions").get("sessions") or []]

    def history(self) -> list[BrowserHistoryEntry]:
        """The recent sessions that have ended."""
        return [
            BrowserHistoryEntry(
                session_id=str(h.get("sessionId", "")),
                start_time=int(h.get("startTime") or 0),
                end_time=int(h.get("endTime") or 0),
                close_reason=int(h.get("closeReason") or 0),
                close_reason_text=str(h.get("closeReasonText") or ""),
            )
            for h in self._call("GET", "/v1/history").get("history") or []
        ]

    def limits(self) -> BrowserLimits:
        """The binding's limits now."""
        out = self._call("GET", "/v1/limits")
        return BrowserLimits(
            active_sessions=[str(s.get("id", "")) for s in out.get("activeSessions") or []],
            max_concurrent_sessions=int(out.get("maxConcurrentSessions") or 0),
            allowed_browser_acquisitions=int(out.get("allowedBrowserAcquisitions") or 0),
            time_until_next_allowed_browser_acquisition=int(
                out.get("timeUntilNextAllowedBrowserAcquisition") or 0
            ),
        )

    def get_session(self, session_id: str) -> BrowserSession | None:
        """The session of that id, or ``None`` when there is none."""
        call = Call("GET", self._url(self._session_path(session_id)), self.name)
        response = self._env.http.send(call)
        if response.status >= 300:
            error = response_error(response, call)
            if response.status == 404 and error.code != "binding_not_found":
                return None
            raise error
        return _session_of(decode_json(response, self.name))

    def close_session(self, session_id: str) -> str:
        """Closes the session of that id: ``"closing"`` or ``"closed"``."""
        return str(self._call("DELETE", self._session_path(session_id)).get("status", ""))

    def websocket_url(self, session_id: str) -> str:
        """The session's Chrome DevTools Protocol WebSocket (``ws://``, or ``wss://`` for an
        https bindings URL), for pyppeteer's ``connect`` and Playwright's ``connect_over_cdp``."""
        url = self._url(self._session_path(session_id))
        if url.startswith("https://"):
            return "wss://" + url[len("https://") :]
        if url.startswith("http://"):
            return "ws://" + url[len("http://") :]
        return url

    def live_view_url(
        self,
        session_id: str,
        *,
        target_id: str | None = None,
        mode: str = "view",
        expires_in_ms: int | None = None,
    ) -> LiveView:
        """A signed Live View URL of the session; ``mode="interactive"`` lets its holder drive
        the page (audited). It may be used to connect for 5 minutes, or ``expires_in_ms`` (at most
        an hour)."""
        if mode not in ("view", "interactive"):
            raise invalid(self.name, "mode is view or interactive")
        if expires_in_ms is not None and not 1 <= expires_in_ms <= 3_600_000:
            raise invalid(self.name, "expires_in_ms must be 1-3600000")
        query: dict[str, str] = {"mode": mode}
        if target_id:
            query["target_id"] = target_id
        if expires_in_ms is not None:
            query["expires_in_ms"] = str(expires_in_ms)
        out = self._call("GET", f"{self._session_path(session_id)}/live_view?{urlencode(query)}")
        return LiveView(
            live_view_url=str(out.get("liveViewUrl", "")),
            devtools_frontend_url=str(out.get("devtoolsFrontendUrl", "")),
            expires_at=int(out.get("expiresAt") or 0),
        )

    def quick_action(self, action: str, body: Mapping[str, Any]) -> QuickActionResponse:
        """Runs a quick action with Cloudflare's body and returns the raw answer; a failure
        envelope raises with the first error's code (``"2001"``, …) and the HTTP status."""
        call = Call("POST", self._url(f"/quick/{quote(action, safe='')}"), self.name)
        call.headers = {"Content-Type": "application/json"}
        call.body = json.dumps(dict(body), separators=(",", ":")).encode()
        response = self._env.http.send(call)
        data = response.body.read()
        if response.status >= 300:
            error = _quick_error(self.name, response.status, response.headers, data)
            if error is not None:
                raise error
            code = message = ""
            with contextlib.suppress(ValueError, AttributeError):
                parsed = json.loads(data)["error"]
                code, message = str(parsed.get("code") or ""), str(parsed.get("message") or "")
            code = code or code_of_status(response.status, call)
            raise error_class(code)(
                message or f"HTTP {response.status}",
                code=code,
                status=response.status,
                binding=self.name,
            )
        return QuickActionResponse(status=response.status, headers=response.headers, body=data)

    def _result(self, action: str, body: Mapping[str, Any]) -> Any:
        res = self.quick_action(action, body)
        error = _quick_error(self.name, res.status, res.headers, res.body)
        if error is not None:
            raise error
        try:
            return json.loads(res.body)["result"]
        except (ValueError, KeyError, TypeError) as cause:
            raise UnavailableError(
                f"the answer is not the expected JSON: {cause}",
                code="unavailable",
                status=res.status,
                binding=self.name,
            ) from cause

    def content(self, body: Mapping[str, Any]) -> str:
        """The page's HTML after it loaded."""
        return str(self._result("content", body))

    def markdown(self, body: Mapping[str, Any]) -> str:
        """The page as Markdown."""
        return str(self._result("markdown", body))

    def links(self, body: Mapping[str, Any]) -> list[str]:
        """The page's links."""
        return [str(link) for link in self._result("links", body) or []]

    def scrape(self, body: Mapping[str, Any]) -> list[ScrapeResult]:
        """The elements each of the body's ``elements[].selector`` matched."""
        return [
            ScrapeResult(
                selector=str(r.get("selector", "")),
                results=[
                    ScrapedElement(
                        text=str(e.get("text", "")),
                        html=str(e.get("html", "")),
                        attributes=[
                            ScrapedAttribute(str(a.get("name", "")), str(a.get("value", "")))
                            for a in e.get("attributes") or []
                        ],
                        height=float(e.get("height") or 0),
                        width=float(e.get("width") or 0),
                        top=float(e.get("top") or 0),
                        left=float(e.get("left") or 0),
                    )
                    for e in r.get("results") or []
                ],
            )
            for r in self._result("scrape", body) or []
        ]

    def snapshot(self, body: Mapping[str, Any]) -> dict[str, Any]:
        """The page's snapshot (its content and a base64 screenshot, or the body's formats)."""
        return dict(self._result("snapshot", body) or {})

    def json(self, body: Mapping[str, Any]) -> dict[str, Any]:
        """The structured data a model extracted from the page."""
        return dict(self._result("json", body) or {})

    def accessibility_tree(self, body: Mapping[str, Any]) -> dict[str, Any]:
        """The page's accessibility tree."""
        return dict(self._result("accessibilityTree", body) or {})

    def screenshot(self, body: Mapping[str, Any]) -> bytes:
        """The screenshot's bytes (``image/png`` or ``image/jpeg``)."""
        return self.quick_action("screenshot", body).body

    def pdf(self, body: Mapping[str, Any]) -> bytes:
        """The page as a PDF."""
        return self.quick_action("pdf", body).body

    def __repr__(self) -> str:
        return f"Browser({self.name!r})"
