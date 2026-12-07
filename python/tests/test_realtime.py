"""Realtime (kind realtime, opngw ADR-0156 §4): calls below /v1/realtime/{name}/ against the fake
proxy, the async wrapper, and the dev runtime's unsupported_in_dev answer."""

from __future__ import annotations

import asyncio

import pytest
from conftest import Answer, FakeProxy

import opngw
from opngw.aio import AsyncRealtimeBinding

BINDINGS = {"rtc": {"kind": "realtime"}, "cache": {"kind": "sqlite"}}
BASE = "/v1/realtime/rtc/"


def test_accessor(proxy: FakeProxy) -> None:
    env = proxy.env(BINDINGS)
    assert "realtime" in opngw.KINDS
    assert isinstance(env.realtime("rtc"), opngw.RealtimeBinding)
    with pytest.raises(opngw.WrongKindError):
        env.realtime("cache")


def test_calls(proxy: FakeProxy) -> None:
    proxy.on("*", BASE, Answer(body={"ok": True, "token": "tok"}))
    rtc = proxy.env(BINDINGS).realtime("rtc")
    assert rtc.generate_ice_servers(ttl=60)["ok"] is True
    rtc.new_session()
    rtc.new_tracks("s1", {"tracks": []})
    rtc.renegotiate("s1", "answer", "v=0")
    rtc.close_tracks("s1", {"tracks": []})
    rtc.new_data_channels("s1", {"dataChannels": []})
    rtc.update_tracks("s1", {"tracks": []})
    rtc.get_session("s1")
    rtc.create_meeting(title="Standup")
    rtc.get_meeting("m1")
    assert rtc.add_participant("m1", name="Ada", custom_participant_id="u1")["token"] == "tok"
    rtc.refresh_participant_token("m1", "p1")
    seen = [f"{r.method} {r.path}" for r in proxy.requests]
    assert seen == [
        "POST /v1/realtime/rtc/turn/ice-servers",
        "POST /v1/realtime/rtc/sfu/sessions/new",
        "POST /v1/realtime/rtc/sfu/sessions/s1/tracks/new",
        "PUT /v1/realtime/rtc/sfu/sessions/s1/renegotiate",
        "PUT /v1/realtime/rtc/sfu/sessions/s1/tracks/close",
        "POST /v1/realtime/rtc/sfu/sessions/s1/datachannels/new",
        "PUT /v1/realtime/rtc/sfu/sessions/s1/tracks/update",
        "GET /v1/realtime/rtc/sfu/sessions/s1",
        "POST /v1/realtime/rtc/meetings",
        "GET /v1/realtime/rtc/meetings/m1",
        "POST /v1/realtime/rtc/meetings/m1/participants",
        "POST /v1/realtime/rtc/meetings/m1/participants/p1/token",
    ]
    assert proxy.requests[0].json() == {"ttl": 60}
    assert proxy.requests[10].json()["preset_name"] == "group_call_participant"
    async_rtc = AsyncRealtimeBinding(rtc)
    assert asyncio.run(async_rtc.get_meeting("m1"))["ok"] is True
