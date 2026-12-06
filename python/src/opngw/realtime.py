"""Realtime bindings (opngw ADR-0154–0156).

TURN credentials like Cloudflare's TURN service, calls of Cloudflare's Realtime SFU API and
meetings like RealtimeKit, for the environment's own TURN key and SFU app, which opngw creates on
first use. The runner's bindings proxy forwards the calls below ``/v1/realtime/{name}/`` with the
environment's realtime token::

    rtc = env.realtime("rtc")
    ice = rtc.generate_ice_servers(ttl=3600)["iceServers"]
    meeting = rtc.create_meeting(title="Standup")
    token = rtc.add_participant(meeting["id"], name="Ada", custom_participant_id="u1")["token"]
"""

from __future__ import annotations

import json
from typing import TYPE_CHECKING, Any
from urllib.parse import quote

from ._http import Call, decode_json, response_error

if TYPE_CHECKING:
    from ._env import BindingConfig, Env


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
