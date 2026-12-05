"""Image transformations (kind ``images``) like Cloudflare's images binding (opngw ADR-0131 §2).

``info`` and the chain ``input(image).transform(…).draw(…).output(format=…)``. opngw's control
plane runs the image engine; the runner's bindings proxy forwards the calls::

    images = env.images("media")
    images.info(data)  # ImageInfo(format="image/png", file_size=…, width=…, height=…)
    result = images.input(data).transform({"width": 200, "fit": "cover"}).output(format="webp")
    result.content_type(), result.image()

Refusals of the engine raise :class:`ImagesError` with Cloudflare's numeric ``code``.
"""

from __future__ import annotations

import json
import re
import uuid
from collections.abc import Mapping
from dataclasses import dataclass
from typing import IO, TYPE_CHECKING, Any, NoReturn
from urllib.parse import quote

from ._errors import UnavailableError, invalid
from ._http import Call, decode_json, response_error

if TYPE_CHECKING:
    from ._env import BindingConfig, Env

__all__ = ["ImageInfo", "ImageResult", "ImageTransformer", "ImagesBinding", "ImagesError"]

#: An image: its bytes or a binary file to read.
ImageInput = bytes | bytearray | memoryview | IO[bytes]

_FORMATS = {
    "avif": "image/avif",
    "webp": "image/webp",
    "jpeg": "image/jpeg",
    "jpg": "image/jpeg",
    "png": "image/png",
    "gif": "image/gif",
}
_IMAGES_CODE = re.compile(r"^images_(\d+)$")


class ImagesError(Exception):
    """An error of the image engine, like Cloudflare's ``ImagesError``.

    ``code`` is Cloudflare's number (9401 bad options, 9412 not an image, 9413 too large, 9432
    not supported, 9520 input format, …); ``str()`` reads ``IMAGES_TRANSFORM_ERROR <code>:
    <message>``.
    """

    def __init__(self, code: int, message: str, *, status: int = 0) -> None:
        super().__init__(f"IMAGES_TRANSFORM_ERROR {code}: {message}")
        self.code = code
        self.message = message
        self.status = status


@dataclass(frozen=True)
class ImageInfo:
    """``info``'s answer; an SVG image has its ``format`` only."""

    format: str
    file_size: int | None = None
    width: int | None = None
    height: int | None = None


class ImageResult:
    """The image ``output`` returns."""

    def __init__(self, data: bytes, content_type: str) -> None:
        self._data = data
        self._type = content_type

    def content_type(self) -> str:
        return self._type

    def image(self) -> bytes:
        return self._data


def output_mime_type(format: Any) -> str:  # noqa: A002
    """The MIME type of an output format; ``rgb``, ``rgba`` and unknown formats are refused."""
    if not isinstance(format, str) or not format:
        raise ImagesError(9401, "output format is missing")
    f = format.lower()
    if f in _FORMATS:
        return _FORMATS[f]
    if f in _FORMATS.values():
        return f
    if f in ("rgb", "rgba"):
        raise ImagesError(9432, f"output format {format} is not supported")
    raise ImagesError(9401, f"unknown output format {format}")


def _read(binding: str, image: Any) -> bytes:
    if isinstance(image, (bytes, bytearray, memoryview)):
        return bytes(image)
    read = getattr(image, "read", None)
    if read is None:
        raise invalid(binding, "an image is bytes or a binary file")
    data = read()
    if not isinstance(data, (bytes, bytearray)):
        raise invalid(binding, "an image is bytes or a binary file")
    return bytes(data)


class ImageTransformer:
    """A chain of transformations on one input (Cloudflare's ``ImageTransformer``)."""

    def __init__(self, binding: ImagesBinding, image: ImageInput) -> None:
        self._binding = binding
        self._input: ImageInput | None = image
        self._data: bytes | None = None
        self._transforms: list[dict[str, Any]] = []
        self._draws: list[tuple[ImageInput | ImageTransformer, dict[str, Any], str | None]] = []

    def transform(self, transform: Mapping[str, Any]) -> ImageTransformer:
        """Adds a transformation with Cloudflare's options (``width``, ``fit``, ``rotate``, …)."""
        self._transforms.append(dict(transform))
        return self

    def draw(
        self,
        image: ImageInput | ImageTransformer,
        *,
        opacity: float | None = None,
        repeat: bool | str | None = None,
        top: int | None = None,
        left: int | None = None,
        bottom: int | None = None,
        right: int | None = None,
        composite: str | None = None,
    ) -> ImageTransformer:
        """Draws an overlay: an image, or another chain (its transformations applied)."""
        options = {
            k: v
            for k, v in (
                ("opacity", opacity),
                ("repeat", repeat),
                ("top", top),
                ("left", left),
                ("bottom", bottom),
                ("right", right),
            )
            if v is not None
        }
        self._draws.append((image, options, composite))
        return self

    def _bytes(self) -> bytes:
        if self._data is None:
            self._data = _read(self._binding.name, self._input)
            self._input = None
        return self._data

    def output(
        self,
        format: str,  # noqa: A002
        *,
        quality: int | None = None,
        background: str | None = None,
        anim: bool | None = None,
    ) -> ImageResult:
        """Runs the chain; the image in ``format`` (a MIME type or ``avif``, ``webp``, …)."""
        mime = output_mime_type(format)
        output: dict[str, Any] = {"format": mime}
        for k, v in (("quality", quality), ("background", background), ("anim", anim)):
            if v is not None:
                output[k] = v
        draws: list[dict[str, Any]] = []
        parts: list[bytes] = []
        for i, (source, options, composite) in enumerate(self._draws):
            if composite not in (None, "over"):
                raise ImagesError(9432, f"composite {composite} is not supported")
            transforms: list[dict[str, Any]] = []
            if isinstance(source, ImageTransformer):
                if source._draws:
                    raise ImagesError(9432, "nested draws are not supported")
                transforms = list(source._transforms)
                parts.append(source._bytes())
            else:
                parts.append(_read(self._binding.name, source))
            draws.append({"image": f"draw-{i}", "transforms": transforms, **options})
        wire = {"transforms": self._transforms, "draws": draws, "output": output}
        return self._binding._transform(wire, self._bytes(), parts, mime)


class ImagesBinding:
    """An images binding (kind ``images``), Cloudflare's ``env.IMAGES``; safe for concurrent
    use."""

    def __init__(self, env: Env, name: str, config: BindingConfig) -> None:
        self._env = env
        self.name = name
        self._config = config

    def info(self, image: ImageInput) -> ImageInfo:
        """Format, size and dimensions of an image (SVG: the format only)."""
        answer = decode_json(
            self._post("info", "application/octet-stream", _read(self.name, image)), self.name
        )
        if not isinstance(answer, dict) or not isinstance(answer.get("format"), str):
            raise UnavailableError(
                "the answer is not the expected JSON object", code="unavailable", binding=self.name
            )
        return ImageInfo(
            format=answer["format"],
            file_size=answer.get("fileSize"),
            width=answer.get("width"),
            height=answer.get("height"),
        )

    def input(self, image: ImageInput) -> ImageTransformer:
        """Starts a chain of transformations on an image."""
        return ImageTransformer(self, image)

    def text(self, content: str, options: Any = None) -> NoReturn:
        """Text overlays are not supported on opngw: raises :class:`ImagesError` 9432."""
        raise ImagesError(9432, "text overlays are not supported")

    def _transform(
        self, wire: dict[str, Any], image: bytes, draws: list[bytes], mime: str
    ) -> ImageResult:
        boundary = f"opngw-{uuid.uuid4().hex}"
        out = bytearray()

        def part(name: str, content_type: str, data: bytes, filename: bool) -> None:
            out.extend(f"--{boundary}\r\n".encode())
            disposition = f'form-data; name="{name}"'
            if filename:
                disposition += f'; filename="{name}"'
            out.extend(f"Content-Disposition: {disposition}\r\n".encode())
            out.extend(f"Content-Type: {content_type}\r\n\r\n".encode())
            out.extend(data)
            out.extend(b"\r\n")

        part("options", "application/json", json.dumps(wire).encode(), False)
        part("image", "application/octet-stream", image, True)
        for i, d in enumerate(draws):
            part(f"draw-{i}", "application/octet-stream", d, True)
        out.extend(f"--{boundary}--\r\n".encode())
        response = self._post("transform", f"multipart/form-data; boundary={boundary}", bytes(out))
        data = response.read()
        return ImageResult(data, response.headers.get("content-type") or mime)

    def _post(self, op: str, content_type: str, data: bytes) -> Any:
        base = self._env.base_url(self.name, self._config.url)
        call = Call("POST", f"{base}/v1/images/{quote(self.name, safe='')}/{op}", self.name)
        call.headers = {"Content-Type": content_type}
        call.body = data
        response = self._env.http.send(call)
        if response.status >= 300:
            error = response_error(response, call)
            match = _IMAGES_CODE.match(error.code)
            if match:
                raise ImagesError(int(match.group(1)), error.message, status=error.status)
            raise error
        return response
