"""Media transformations (kind ``media``) like Cloudflare's Workers media binding (opngw
ADR-0131 §7).

``input(video).transform(width=…, height=…, fit=…).output(mode=…, …)`` with the output's bytes
and content type. opngw's control plane runs the job in its transcoder; the runner's bindings
proxy forwards ``POST /v1/media/{name}/transform``::

    media = env.media("MEDIA")
    frame = media.input(data).transform(width=640).output(mode="frame", time="5s", format="jpg")
    frame.content_type(), frame.media()

Refusals raise :class:`MediaError` with Cloudflare's numeric ``code``.
"""

from __future__ import annotations

import json
import re
import uuid
from typing import IO, TYPE_CHECKING, Any
from urllib.parse import quote

from ._errors import invalid
from ._http import Call, response_error

if TYPE_CHECKING:
    from ._env import BindingConfig, Env

__all__ = ["MediaBinding", "MediaError", "MediaResult", "MediaTransformer"]

#: A video (or audio) input: its bytes or a binary file to read.
MediaInput = bytes | bytearray | memoryview | IO[bytes]

#: Cloudflare's limit of an input, 100 MB.
MAX_INPUT = 100_000_000
_MEDIA_CODE = re.compile(r"^media_(\d+)$")


class MediaError(Exception):
    """Cloudflare's ``MediaError``: ``code`` is Cloudflare's number (9401 bad options, 9402 an
    input over 100 MB, 9523 a failed or unavailable transformation, …)."""

    def __init__(self, code: int, message: str, *, status: int = 0) -> None:
        super().__init__(message)
        self.code = code
        self.message = message
        self.status = status


class MediaResult:
    """The output ``output`` returns."""

    def __init__(self, data: bytes, content_type: str) -> None:
        self._data = data
        self._type = content_type

    def content_type(self) -> str:
        return self._type

    def media(self) -> bytes:
        return self._data


def check_media_options(transform: dict[str, Any], output: dict[str, Any]) -> None:
    """Cloudflare's checks of the options (9401), made before any call."""

    def bad(message: str) -> MediaError:
        return MediaError(9401, message)

    for side in ("width", "height"):
        v = transform.get(side)
        if v is not None and (not isinstance(v, int) or isinstance(v, bool) or not 10 <= v <= 2000):
            raise bad(f"{side} must be 10–2000")
    if transform.get("fit") not in (None, "contain", "cover", "scale-down"):
        raise bad("fit must be contain, cover or scale-down")
    mode = output.get("mode") or "video"
    if mode not in ("video", "frame", "spritesheet", "audio"):
        raise bad("mode must be video, frame, spritesheet or audio")
    fmt = output.get("format")
    if fmt is not None and not (
        (mode == "frame" and fmt in ("jpg", "png")) or (mode == "audio" and fmt == "m4a")
    ):
        raise bad("format is jpg or png for frames and m4a for audio")
    if output.get("audio") is False and mode == "audio":
        raise bad("audio cannot be false in audio mode")
    count = output.get("imageCount")
    if count is not None and (not isinstance(count, int) or not 1 <= count <= 100):
        raise bad("imageCount must be 1–100")


class MediaTransformer:
    """One input (Cloudflare's ``MediaTransformer``); used once, like Cloudflare's."""

    def __init__(self, binding: MediaBinding, media: MediaInput) -> None:
        self._binding = binding
        self._input: MediaInput | None = media
        self._transform: dict[str, Any] = {}

    def transform(
        self, *, width: int | None = None, height: int | None = None, fit: str | None = None
    ) -> MediaTransformer:
        """The output's size: width and height 10–2000, fit contain, cover or scale-down."""
        self._transform = {
            k: v for k, v in (("width", width), ("height", height), ("fit", fit)) if v is not None
        }
        return self

    def output(
        self,
        *,
        mode: str | None = None,
        audio: bool | None = None,
        time: str | None = None,
        duration: str | None = None,
        image_count: int | None = None,
        format: str | None = None,  # noqa: A002
    ) -> MediaResult:
        """Checks the options, sends the input and returns the output (``mode`` video by
        default, frame, spritesheet or audio; ``time``/``duration`` like ``5s``)."""
        if self._input is None:
            raise MediaError(9401, "the input was already used; call input() again")
        source, self._input = self._input, None
        output = {
            k: v
            for k, v in (
                ("mode", mode),
                ("audio", audio),
                ("time", time),
                ("duration", duration),
                ("imageCount", image_count),
                ("format", format),
            )
            if v is not None
        }
        check_media_options(self._transform, output)
        data = _read(self._binding.name, source)
        return self._binding._transform({"transform": self._transform, "output": output}, data)


def _read(binding: str, media: Any) -> bytes:
    if isinstance(media, (bytes, bytearray, memoryview)):
        data = bytes(media)
    else:
        read = getattr(media, "read", None)
        if read is None:
            raise invalid(binding, "an input is bytes or a binary file")
        out = read(MAX_INPUT + 1)
        if not isinstance(out, (bytes, bytearray)):
            raise invalid(binding, "an input is bytes or a binary file")
        data = bytes(out)
    if len(data) > MAX_INPUT:
        raise MediaError(9402, "the input is larger than 100 MB")
    return data


class MediaBinding:
    """A media binding (kind ``media``), Cloudflare's ``env.MEDIA``; safe for concurrent use."""

    def __init__(self, env: Env, name: str, config: BindingConfig) -> None:
        self._env = env
        self.name = name
        self._config = config

    def input(self, media: MediaInput) -> MediaTransformer:
        """Starts a transformation of a video (or audio) input."""
        return MediaTransformer(self, media)

    def _transform(self, options: dict[str, Any], data: bytes) -> MediaResult:
        boundary = f"opngw-{uuid.uuid4().hex}"
        out = bytearray()
        out.extend(
            f'--{boundary}\r\nContent-Disposition: form-data; name="options"\r\n'
            "Content-Type: application/json\r\n\r\n".encode()
        )
        out.extend(json.dumps(options).encode())
        out.extend(
            f'\r\n--{boundary}\r\nContent-Disposition: form-data; name="input"; filename="input"'
            "\r\nContent-Type: application/octet-stream\r\n\r\n".encode()
        )
        out.extend(data)
        out.extend(f"\r\n--{boundary}--\r\n".encode())
        base = self._env.base_url(self.name, self._config.url)
        call = Call("POST", f"{base}/v1/media/{quote(self.name, safe='')}/transform", self.name)
        call.headers = {"Content-Type": f"multipart/form-data; boundary={boundary}"}
        call.body = bytes(out)
        response = self._env.http.send(call)
        if response.status >= 300:
            error = response_error(response, call)
            match = _MEDIA_CODE.match(error.code)
            if match:
                raise MediaError(int(match.group(1)), error.message, status=error.status)
            raise error
        result = response.read()
        return MediaResult(
            result, response.headers.get("content-type") or "application/octet-stream"
        )
