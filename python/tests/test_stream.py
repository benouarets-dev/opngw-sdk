"""Stream and media (kinds stream and media, opngw ADR-0131 §7): the wire form against the fake
proxy, Cloudflare's errors, and the dev runtime's unsupported_in_dev answers."""

from __future__ import annotations

import asyncio
import datetime as dt
import io
import json
from collections.abc import Callable

import pytest
from conftest import Answer, FakeProxy, error

import opngw
from opngw.dev import Binding, Runtime, _multipart

BINDINGS = {"STREAM": {"kind": "stream"}, "MEDIA": {"kind": "media"}, "cache": {"kind": "sqlite"}}
BASE = "/v1/stream/STREAM/"
VIDEO = {"id": "v1", "status": {"state": "ready"}, "watermark": {"id": "w1"}}


def test_accessors(proxy: FakeProxy) -> None:
    env = proxy.env(BINDINGS)
    assert env.kind("STREAM") == "stream"
    assert env.kind("MEDIA") == "media"
    assert "stream" in opngw.KINDS
    assert "media" in opngw.KINDS
    with pytest.raises(opngw.WrongKindError):
        env.stream("cache")
    with pytest.raises(opngw.WrongKindError):
        env.media("STREAM")
    with pytest.raises(opngw.BindingNotFoundError):
        env.stream("missing")
    assert isinstance(env.stream("STREAM"), opngw.StreamBinding)
    assert isinstance(env.media("MEDIA"), opngw.MediaBinding)


def test_stream_wire(proxy: FakeProxy) -> None:
    proxy.on("*", BASE, Answer(body=VIDEO))
    proxy.on("DELETE", BASE, Answer(body={}))
    proxy.on("GET", BASE + "videos?", Answer(body=[VIDEO]))
    proxy.on(
        "POST",
        BASE + "direct_upload",
        Answer(body={"uploadURL": "https://up", "id": "v2", "watermark": None}),
    )
    s = proxy.env(BINDINGS).stream("STREAM")

    assert s.upload("https://example.com/a.mp4", creator="me", watermark_id="w1") == VIDEO
    assert (proxy.last.method, proxy.last.path) == ("POST", BASE + "upload")
    assert proxy.last.headers.get("content-type") == "application/json"
    assert proxy.last.json() == {
        "creator": "me",
        "watermarkId": "w1",
        "url": "https://example.com/a.mp4",
    }

    assert s.create_direct_upload(max_duration_seconds=60, watermark="w1")["uploadURL"] == (
        "https://up"
    )
    assert proxy.last.json() == {"maxDurationSeconds": 60, "watermark": {"id": "w1"}}
    seen = len(proxy.requests)
    with pytest.raises(opngw.StreamBadRequestError) as caught:
        s.create_direct_upload()
    assert (caught.value.code, caught.value.status_code, caught.value.name) == (
        10006,
        400,
        "BadRequestError",
    )
    assert len(proxy.requests) == seen

    s.clip("v1", start_time_seconds=1, end_time_seconds=5)
    assert proxy.last.path == BASE + "clip"
    assert proxy.last.json() == {"id": "v1", "startTimeSeconds": 1, "endTimeSeconds": 5}

    when = dt.datetime(2026, 1, 1, tzinfo=dt.timezone.utc)
    assert s.videos.list(limit=2, after=when, after_comp="gt") == [VIDEO]
    assert proxy.last.path == BASE + "videos?limit=2&after=2026-01-01T00%3A00%3A00Z&afterComp=gt"

    v = s.video("v 1")
    assert v.id == "v 1"
    assert v.details() == VIDEO
    assert (proxy.last.method, proxy.last.path) == ("GET", BASE + "videos/v%201")
    v.update(require_signed_urls=True)
    assert (proxy.last.method, proxy.last.json()) == ("POST", {"requireSignedURLs": True})
    v.delete()
    assert proxy.last.method == "DELETE"


def test_video_parts(proxy: FakeProxy) -> None:
    video = BASE + "videos/v1"
    proxy.on("POST", video + "/token", Answer(body={"token": "tok"}))
    downloads = {"default": {"status": "ready", "url": "u", "percentComplete": 100}}
    proxy.on("*", video + "/downloads", Answer(body=downloads))
    caption = {"language": "de", "label": "de", "generated": False, "status": "ready"}
    proxy.on("*", video + "/captions", Answer(body=[caption]))
    proxy.on("*", video + "/captions/de", Answer(body=caption))
    proxy.on("GET", video + "/captions/de/vtt", Answer(body=b"WEBVTT\n"))
    s = proxy.env(BINDINGS).stream("STREAM")
    v = s.video("v1")

    at = dt.datetime(2026, 12, 5, 10, tzinfo=dt.timezone.utc)
    assert v.generate_token(expires_at=at, downloadable=True) == "tok"
    assert proxy.last.json() == {"expiresAt": "2026-12-05T10:00:00Z", "downloadable": True}

    assert v.downloads.generate() == downloads
    assert proxy.last.json() == {"type": "default"}
    assert v.downloads.get() == downloads
    v.downloads.delete()
    assert proxy.last.method == "DELETE"
    with pytest.raises(opngw.StreamBadRequestError):
        v.downloads.generate("audio")

    assert v.captions.upload("de", "WEBVTT\n") == caption
    assert (proxy.last.method, proxy.last.path) == ("PUT", video + "/captions/de")
    assert proxy.last.headers.get("content-type") == "text/vtt"
    assert proxy.last.body == b"WEBVTT\n"
    v.captions.upload("de", io.BytesIO(b"WEBVTT\n"))
    assert proxy.last.body == b"WEBVTT\n"
    assert v.captions.list("de") == [caption]
    assert proxy.last.path == video + "/captions?language=de"
    assert v.captions.get("de") == "WEBVTT\n"
    v.captions.delete("de")
    assert proxy.last.method == "DELETE"
    v.captions.generate("de")
    assert proxy.last.path == video + "/captions/de/generate"


def test_watermarks(proxy: FakeProxy) -> None:
    proxy.on("*", BASE + "watermarks", Answer(body={"id": "w1", "name": "logo"}))
    proxy.on("GET", BASE + "watermarks", Answer(body=[{"id": "w1"}]))
    proxy.on("GET", BASE + "watermarks/w1", Answer(body={"id": "w1"}))
    s = proxy.env(BINDINGS).stream("STREAM")
    assert s.watermarks.generate(b"PNG", name="logo", opacity=0.5)["id"] == "w1"
    parts = _multipart(proxy.last.headers.get("content-type", ""), proxy.last.body)
    assert parts == {"file": b"PNG", "name": b"logo", "opacity": b"0.5"}
    seen = len(proxy.requests)
    with pytest.raises(opngw.StreamBadRequestError):
        s.watermarks.generate("https://example.com/logo.png")
    assert len(proxy.requests) == seen
    assert s.watermarks.list() == [{"id": "w1"}]
    assert s.watermarks.get("w1") == {"id": "w1"}
    s.watermarks.delete("w1")
    assert proxy.last.method == "DELETE"


@pytest.mark.parametrize(
    ("status", "code", "number", "cls", "want"),
    [
        (400, "stream_bad_request", 10006, opngw.StreamBadRequestError, 10006),
        (404, "stream_not_found", 10005, opngw.StreamNotFoundError, 10005),
        (404, "binding_not_found", 10005, opngw.StreamNotFoundError, 10005),
        (404, "unknown_call", None, opngw.StreamNotFoundError, 404),
        (403, "stream_forbidden", 10000, opngw.StreamForbiddenError, 10000),
        (403, "denied", None, opngw.StreamForbiddenError, 403),
        (429, "stream_rate_limited", 10011, opngw.StreamRateLimitedError, 10011),
        (413, "stream_max_file_size", 10004, opngw.StreamMaxFileSizeError, 10004),
        (500, "stream_internal", 10002, opngw.StreamInternalError, 10002),
        (502, "", None, opngw.StreamInternalError, 502),
    ],
)
def test_stream_errors(
    proxy: FakeProxy, status: int, code: str, number: int | None, cls: type, want: int
) -> None:
    body: object = (
        {"error": {"code": code, "message": "boom", "status": number}} if code else b"bad gateway"
    )
    proxy.on("*", BASE, Answer(status, body, {"x-opngw-error": code} if code else {}))
    with pytest.raises(opngw.StreamError) as caught:
        proxy.env(BINDINGS).stream("STREAM").video("v").details()
    assert type(caught.value) is cls
    assert (caught.value.code, caught.value.status_code) == (want, status)
    assert opngw.StreamNotFoundError.name == "NotFoundError"


def test_media_wire(proxy: FakeProxy) -> None:
    proxy.on(
        "POST",
        "/v1/media/MEDIA/transform",
        Answer(body=b"JPEG", headers={"content-type": "image/jpeg"}),
    )
    m = proxy.env(BINDINGS).media("MEDIA")
    result = (
        m.input(io.BytesIO(b"MP4"))
        .transform(width=320, height=240, fit="cover")
        .output(mode="frame", time="2s", format="jpg")
    )
    assert (result.content_type(), result.media()) == ("image/jpeg", b"JPEG")
    parts = _multipart(proxy.last.headers.get("content-type", ""), proxy.last.body)
    assert json.loads(parts["options"]) == {
        "transform": {"width": 320, "height": 240, "fit": "cover"},
        "output": {"mode": "frame", "time": "2s", "format": "jpg"},
    }
    assert parts["input"] == b"MP4"
    m.input(b"x").output()
    parts = _multipart(proxy.last.headers.get("content-type", ""), proxy.last.body)
    assert json.loads(parts["options"]) == {"transform": {}, "output": {}}


def test_media_checks_and_errors(proxy: FakeProxy) -> None:
    m = proxy.env(BINDINGS).media("MEDIA")
    seen = len(proxy.requests)
    calls: list[Callable[[], object]] = [
        lambda: m.input(b"x").transform(width=5).output(),
        lambda: m.input(b"x").transform(height=2001).output(),
        lambda: m.input(b"x").transform(fit="pad").output(),
        lambda: m.input(b"x").output(mode="gif"),
        lambda: m.input(b"x").output(mode="video", format="png"),
        lambda: m.input(b"x").output(mode="frame", format="m4a"),
        lambda: m.input(b"x").output(mode="audio", audio=False),
        lambda: m.input(b"x").output(mode="spritesheet", image_count=0),
    ]
    for call in calls:
        with pytest.raises(opngw.MediaError) as caught:
            call()
        assert caught.value.code == 9401
    with pytest.raises(opngw.MediaError) as caught:
        m.input(bytes(100_000_001)).output()
    assert caught.value.code == 9402
    assert len(proxy.requests) == seen

    proxy.on(
        "POST",
        "/v1/media/MEDIA/transform",
        Answer(422, {"error": {"code": "media_9523", "message": "the job failed", "status": 9523}}),
    )
    t = m.input(b"x")
    with pytest.raises(opngw.MediaError) as caught:
        t.output(mode="audio", format="m4a")
    assert (caught.value.code, caught.value.message, caught.value.status) == (
        9523,
        "the job failed",
        422,
    )
    with pytest.raises(opngw.MediaError) as caught:
        t.output()
    assert caught.value.code == 9401
    proxy.on("POST", "/v1/media/MEDIA/transform", error(404, "binding_not_found"))
    with pytest.raises(opngw.BindingNotFoundError):
        m.input(b"x").output()


def test_async(proxy: FakeProxy) -> None:
    proxy.on("*", BASE, Answer(body=VIDEO))
    proxy.on("POST", BASE + "videos/v1/token", Answer(body={"token": "tok"}))
    proxy.on("GET", BASE + "watermarks", Answer(body=[]))
    proxy.on(
        "POST",
        "/v1/media/MEDIA/transform",
        Answer(body=b"m4a", headers={"content-type": "audio/mp4"}),
    )
    env = proxy.env(BINDINGS).aio

    async def run() -> None:
        s = env.stream("STREAM")
        assert await s.upload("https://example.com/a.mp4") == VIDEO
        assert await s.video("v1").details() == VIDEO
        assert await s.video("v1").generate_token() == "tok"
        assert await s.watermarks.list() == []
        result = await env.media("MEDIA").input(b"x").transform(width=100).output(mode="audio")
        assert result.content_type() == "audio/mp4"

    asyncio.run(run())


def test_dev_runtime_is_unsupported() -> None:
    with Runtime(bindings={"STREAM": Binding("stream"), "MEDIA": Binding("media")}) as dev:
        env = dev.env()
        assert env.kind("STREAM") == "stream"
        with pytest.raises(opngw.StreamInternalError) as caught:
            env.stream("STREAM").videos.list()
        assert caught.value.status_code == 501
        assert "control plane" in caught.value.message
        with pytest.raises(opngw.OpngwError) as media:
            env.media("MEDIA").input(b"x").output()
        assert (media.value.code, media.value.status) == ("unsupported_in_dev", 501)
