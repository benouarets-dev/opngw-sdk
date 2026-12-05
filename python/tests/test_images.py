"""Images (kind images, opngw ADR-0131 §2): the wire form against the fake proxy, Cloudflare's
errors, and the dev runtime's low-fidelity binding."""

from __future__ import annotations

import asyncio
import io
import json
import struct

import pytest
from conftest import Answer, FakeProxy, error

import opngw
from opngw.dev import Binding, Runtime, _multipart, _sniff_image

BINDINGS = {"media": {"kind": "images"}, "cache": {"kind": "sqlite"}}


def png(width: int, height: int) -> bytes:
    """A PNG's signature and IHDR (enough for the header readers)."""
    head = b"\x89PNG\r\n\x1a\n\x00\x00\x00\x0dIHDR" + struct.pack(">II", width, height)
    return head + bytes(33 - 24)


def jpeg(width: int, height: int) -> bytes:
    app0 = b"\xff\xd8\xff\xe0\x00\x10JFIF\x00\x01\x01\x00\x00\x01\x00\x01\x00\x00"
    return app0 + b"\xff\xc0\x00\x11\x08" + struct.pack(">HH", height, width) + b"\x03\x00\x00\x00"


def test_accessor(proxy: FakeProxy) -> None:
    env = proxy.env(BINDINGS)
    assert env.kind("media") == "images"
    assert "images" in opngw.KINDS
    with pytest.raises(opngw.WrongKindError):
        env.images("cache")
    assert isinstance(env.images("media"), opngw.ImagesBinding)


def test_info_and_transform_wire(proxy: FakeProxy) -> None:
    proxy.on(
        "POST",
        "/v1/images/media/info",
        Answer(body={"format": "image/png", "fileSize": 33, "width": 4, "height": 2}),
    )
    proxy.on(
        "POST",
        "/v1/images/media/transform",
        Answer(body=b"webp!", headers={"content-type": "image/webp"}),
    )
    images = proxy.env(BINDINGS).images("media")
    assert images.info(png(4, 2)) == opngw.ImageInfo("image/png", 33, 4, 2)
    assert proxy.last.body == png(4, 2)

    overlay = images.input(png(1, 1)).transform({"width": 1, "rotate": 90})
    result = (
        images.input(io.BytesIO(png(4, 2)))
        .transform({"width": 2, "fit": "cover"})
        .draw(overlay, opacity=0.5, bottom=1)
        .draw(b"jpeg")
        .output("webp", quality=80)
    )
    assert result.content_type() == "image/webp"
    assert result.image() == b"webp!"
    request = proxy.last
    parts = _multipart(request.headers.get("content-type", ""), request.body)
    assert json.loads(parts["options"]) == {
        "transforms": [{"width": 2, "fit": "cover"}],
        "draws": [
            {
                "image": "draw-0",
                "transforms": [{"width": 1, "rotate": 90}],
                "opacity": 0.5,
                "bottom": 1,
            },
            {"image": "draw-1", "transforms": []},
        ],
        "output": {"format": "image/webp", "quality": 80},
    }
    assert parts["image"] == png(4, 2)
    assert parts["draw-0"] == png(1, 1)
    assert parts["draw-1"] == b"jpeg"


def test_errors(proxy: FakeProxy) -> None:
    proxy.on("POST", "/v1/images/media/info", error(413, "images_9413", "the image is too large"))
    images = proxy.env(BINDINGS).images("media")
    with pytest.raises(opngw.ImagesError) as caught:
        images.info(png(1, 1))
    assert caught.value.code == 9413
    assert caught.value.status == 413
    assert str(caught.value) == "IMAGES_TRANSFORM_ERROR 9413: the image is too large"
    proxy.on("POST", "/v1/images/media/info", error(409, "wrong_kind", "not images"))
    with pytest.raises(opngw.WrongKindError):
        images.info(png(1, 1))

    seen = len(proxy.requests)
    with pytest.raises(opngw.ImagesError, match="9432: text overlays are not supported"):
        images.text("hi")
    for chain, code in (
        (images.input(png(1, 1)), "rgba"),
        (images.input(png(1, 1)), "tiff"),
    ):
        with pytest.raises(opngw.ImagesError) as caught:
            chain.output(code)
        assert caught.value.code == (9432 if code == "rgba" else 9401)
    with pytest.raises(opngw.ImagesError) as caught:
        images.input(png(1, 1)).draw(png(1, 1), composite="xor").output("png")
    assert caught.value.code == 9432
    nested = images.input(png(1, 1)).draw(png(1, 1))
    with pytest.raises(opngw.ImagesError) as caught:
        images.input(png(1, 1)).draw(nested).output("png")
    assert caught.value.code == 9432
    assert len(proxy.requests) == seen


def test_async(proxy: FakeProxy) -> None:
    proxy.on("POST", "/v1/images/media/info", Answer(body={"format": "image/svg+xml"}))
    proxy.on(
        "POST",
        "/v1/images/media/transform",
        Answer(body=b"x", headers={"content-type": "image/png"}),
    )
    images = proxy.env(BINDINGS).aio.images("media")

    async def run() -> None:
        assert await images.info(b"<svg/>") == opngw.ImageInfo("image/svg+xml")
        overlay = images.input(png(1, 1)).transform({"blur": 2})
        result = await images.input(png(2, 2)).draw(overlay, top=0).output("image/png")
        assert result.image() == b"x"

    asyncio.run(run())


def test_dev_sniffs_headers() -> None:
    assert _sniff_image(png(640, 480)) == ("image/png", 640, 480)
    assert _sniff_image(jpeg(300, 200)) == ("image/jpeg", 300, 200)
    assert _sniff_image(b"GIF89a\x0a\x00\x05\x00\x00\x00\x00") == ("image/gif", 10, 5)
    webp = bytearray(30)
    webp[:16] = b"RIFF\x00\x00\x00\x00WEBPVP8X"
    webp[24:30] = bytes([99, 0, 0, 49, 0, 0])
    assert _sniff_image(bytes(webp)) == ("image/webp", 100, 50)
    svg = b'<?xml version="1.0"?><svg xmlns="http://www.w3.org/2000/svg"/>'
    assert _sniff_image(svg) == ("image/svg+xml", 0, 0)
    assert _sniff_image(b"hello") is None


def test_dev_runtime() -> None:
    with Runtime(bindings={"media": Binding(kind="images")}) as dev:
        images = dev.env().images("media")
        assert images.info(png(8, 4)) == opngw.ImageInfo("image/png", 33, 8, 4)
        result = images.input(png(8, 4)).transform({"width": 2}).output("image/png")
        assert result.content_type() == "image/png"
        assert result.image() == png(8, 4)
        with pytest.raises(opngw.ImagesError, match="needs opngw") as caught:
            images.input(png(8, 4)).output("avif")
        assert caught.value.code == 9432
        with pytest.raises(opngw.ImagesError) as caught:
            images.info(b"nope")
        assert caught.value.code == 9412
