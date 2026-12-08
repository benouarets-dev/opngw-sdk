"""Realtime bindings (opngw ADR-0154–0156).

TURN credentials like Cloudflare's TURN service, calls of Cloudflare's Realtime SFU API and
meetings like RealtimeKit, for the environment's own TURN key and SFU app, which opngw creates on
first use. The runner's bindings proxy forwards the calls below ``/v1/realtime/{name}/`` with the
environment's realtime token::

    rtc = env.realtime("rtc")
    ice = rtc.generate_ice_servers(ttl=3600)["iceServers"]
    meeting = rtc.create_meeting(title="Standup")
    token = rtc.add_participant(meeting["id"], name="Ada", custom_participant_id="u1")["token"]
    changes = rtc.create_changes_token({"sub": "u1"})  # for a RealtimeClient (ADR-0170)
"""

from __future__ import annotations

import json
from dataclasses import dataclass
from typing import TYPE_CHECKING, Any
from urllib.parse import quote

from ._http import Call, decode_json, response_error

if TYPE_CHECKING:
    from ._env import BindingConfig, Env


@dataclass(frozen=True)
class ChangesToken:
    """A changes token for a subscriber of realtime database changes (opngw ADR-0170)."""

    #: HS256 JWT (``aud: realtime-changes``) the subscriber passes as its access token.
    token: str
    #: RFC 3339 time it expires.
    expires_at: str
    #: The environment's realtime public key (``rtpk_…``), the ``api_key`` of a RealtimeClient.
    public_key: str


def _seg(value: str) -> str:
    return quote(value, safe="")


class RealtimeBinding:
    """A realtime binding. Safe for concurrent use."""

    def __init__(self, env: Env, name: str, config: BindingConfig) -> None:
        self._env = env
        self.name = name
        self._config = config

    def call(self, method: str, path: str, body: Any = None) -> dict[str, Any]:
        """One call below the binding; the answer's JSON object."""
        base = self._env.base_url(self.name, self._config.url)
        call = Call(method, f"{base}/v1/realtime/{_seg(self.name)}/{path}", self.name)
        if body is not None:
            call.headers = {"Content-Type": "application/json"}
            call.body = json.dumps(body, separators=(",", ":"), ensure_ascii=False).encode()
        response = self._env.http.send(call)
        if response.status >= 300:
            raise response_error(response, call)
        answer = decode_json(response, self.name)
        return answer if isinstance(answer, dict) else {}

    def generate_ice_servers(self, ttl: int | None = None) -> dict[str, Any]:
        """Short-lived TURN credentials ``{"iceServers": [...]}``; ``ttl`` 1–172800 seconds."""
        return self.call("POST", "turn/ice-servers", {} if ttl is None else {"ttl": ttl})

    def new_session(self, body: dict[str, Any] | None = None) -> dict[str, Any]:
        """Cloudflare's ``sessions/new``."""
        return self.call("POST", "sfu/sessions/new", body or {})

    def new_tracks(self, session_id: str, body: dict[str, Any]) -> dict[str, Any]:
        """Cloudflare's ``tracks/new``."""
        return self.call("POST", f"sfu/sessions/{_seg(session_id)}/tracks/new", body)

    def renegotiate(self, session_id: str, kind: str, sdp: str) -> dict[str, Any]:
        """Cloudflare's ``renegotiate`` with the client's answer (or offer)."""
        return self.call(
            "PUT",
            f"sfu/sessions/{_seg(session_id)}/renegotiate",
            {"sessionDescription": {"type": kind, "sdp": sdp}},
        )

    def close_tracks(self, session_id: str, body: dict[str, Any]) -> dict[str, Any]:
        """Cloudflare's ``tracks/close``."""
        return self.call("PUT", f"sfu/sessions/{_seg(session_id)}/tracks/close", body)

    def new_data_channels(self, session_id: str, body: dict[str, Any]) -> dict[str, Any]:
        """Cloudflare's ``datachannels/new``: publish (``location: "local"``) or subscribe
        (``location: "remote"``, ``sessionId``); open each with ``negotiated`` and the ``id``."""
        return self.call("POST", f"sfu/sessions/{_seg(session_id)}/datachannels/new", body)

    def update_tracks(self, session_id: str, body: dict[str, Any]) -> dict[str, Any]:
        """The preferred simulcast layer of pulled tracks."""
        return self.call("PUT", f"sfu/sessions/{_seg(session_id)}/tracks/update", body)

    def get_session(self, session_id: str) -> dict[str, Any]:
        """Cloudflare's ``GET sessions/{id}``."""
        return self.call("GET", f"sfu/sessions/{_seg(session_id)}")

    def create_meeting(self, title: str = "", record_on_start: bool = False) -> dict[str, Any]:
        """A new meeting."""
        return self.call("POST", "meetings", {"title": title, "record_on_start": record_on_start})

    def get_meeting(self, meeting_id: str) -> dict[str, Any]:
        """A meeting by id."""
        return self.call("GET", f"meetings/{_seg(meeting_id)}")

    def add_participant(
        self,
        meeting_id: str,
        *,
        name: str,
        custom_participant_id: str,
        preset_name: str = "group_call_participant",
        picture: str | None = None,
    ) -> dict[str, Any]:
        """Adds a participant; its ``token`` joins the meeting from a client kit."""
        body: dict[str, Any] = {
            "name": name,
            "preset_name": preset_name,
            "custom_participant_id": custom_participant_id,
        }
        if picture is not None:
            body["picture"] = picture
        return self.call("POST", f"meetings/{_seg(meeting_id)}/participants", body)

    def refresh_participant_token(self, meeting_id: str, participant_id: str) -> dict[str, Any]:
        """A new token for a participant; older ones stop working."""
        return self.call(
            "POST", f"meetings/{_seg(meeting_id)}/participants/{_seg(participant_id)}/token"
        )

    def create_changes_token(self, claims: dict[str, Any], ttl: int | None = None) -> ChangesToken:
        """A changes token (opngw ADR-0170 §1) for ``claims`` (what the subscriber's row-level
        security checks run with: ``sub``, ``role``, ``scopes``, …), valid ``ttl`` seconds
        (10–3600, default 600), and the public key a :class:`opngw.RealtimeClient` connects with.
        Every holder's token stops working with ``POST …/realtime/changes/tokens/revoke``."""
        body: dict[str, Any] = {"claims": claims}
        if ttl is not None:
            body["ttl"] = ttl
        answer = self.call("POST", "changes/tokens", body)

        def text(key: str) -> str:
            value = answer.get(key)
            return value if isinstance(value, str) else ""

        return ChangesToken(text("token"), text("expires_at"), text("public_key"))
