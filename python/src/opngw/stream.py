"""Video streaming (kind ``stream``) like Cloudflare's Workers stream binding (opngw ADR-0131 §7).

``upload(url)``, ``create_direct_upload(…)``, ``clip(id, …)``, ``videos.list()``, ``video(id)``
with details, update, delete, generate_token, downloads and captions, and ``watermarks``.
opngw's control plane hosts the videos; the runner's bindings proxy forwards the calls below
``/v1/stream/{name}/`` with the environment's stream token::

    stream = env.stream("STREAM")
    video = stream.upload("https://example.com/talk.mp4", meta={"name": "Talk"})
    token = stream.video(video["id"]).generate_token()

Failures raise Cloudflare's classes (:class:`StreamNotFoundError`, …), all a
:class:`StreamError` with Cloudflare's numeric ``code`` and the HTTP ``status_code``.
"""

from __future__ import annotations

import datetime as dt
import json
import uuid
from typing import IO, TYPE_CHECKING, Any, TypedDict
from urllib.parse import quote, urlencode

from ._errors import UnavailableError, invalid
from ._http import Call, Response

if TYPE_CHECKING:
    from ._env import BindingConfig, Env

__all__ = [
    "StreamAlreadyUploadedError",
    "StreamBadRequestError",
    "StreamBinding",
    "StreamCaption",
    "StreamCaptions",
    "StreamDirectUpload",
    "StreamDownload",
    "StreamDownloads",
    "StreamError",
    "StreamForbiddenError",
    "StreamInternalError",
    "StreamInvalidURLError",
    "StreamMaxFileSizeError",
    "StreamNotFoundError",
    "StreamQuotaReachedError",
    "StreamRateLimitedError",
    "StreamTooManyWatermarksError",
    "StreamVideo",
    "StreamVideoDownloads",
    "StreamVideoHandle",
    "StreamVideos",
    "StreamWatermark",
    "StreamWatermarks",
]

#: Cloudflare's number of a request refused before a call.
_BAD_REQUEST = 10006
#: The largest answer read (the proxy passes up to 16 MiB).
_MAX_ANSWER = 16 << 20

#: Bytes or a binary file to read.
StreamInput = bytes | bytearray | memoryview | IO[bytes]


class StreamError(Exception):
    """Cloudflare's ``StreamError``: ``code`` is Cloudflare's number, ``status_code`` the HTTP
    status, ``name`` Cloudflare's class name."""

    name = "StreamError"

    def __init__(self, code: int, status_code: int, message: str) -> None:
        super().__init__(message)
        self.code = code
        self.status_code = status_code
        self.message = message


class StreamInternalError(StreamError):
    """Cloudflare's ``InternalError`` (any failure without a class of its own)."""

    name = "InternalError"


class StreamBadRequestError(StreamError):
    """Cloudflare's ``BadRequestError`` (``stream_bad_request``, or refused before a call)."""

    name = "BadRequestError"


class StreamNotFoundError(StreamError):
    """Cloudflare's ``NotFoundError`` (a missing video, watermark, caption or binding)."""

    name = "NotFoundError"


class StreamForbiddenError(StreamError):
    """Cloudflare's ``ForbiddenError``."""

    name = "ForbiddenError"


class StreamRateLimitedError(StreamError):
    """Cloudflare's ``RateLimitedError``."""

    name = "RateLimitedError"


class StreamQuotaReachedError(StreamError):
    """Cloudflare's ``QuotaReachedError``."""

    name = "QuotaReachedError"


class StreamMaxFileSizeError(StreamError):
    """Cloudflare's ``MaxFileSizeError``."""

    name = "MaxFileSizeError"


class StreamInvalidURLError(StreamError):
    """Cloudflare's ``InvalidURLError``."""

    name = "InvalidURLError"


class StreamAlreadyUploadedError(StreamError):
    """Cloudflare's ``AlreadyUploadedError``."""

    name = "AlreadyUploadedError"


class StreamTooManyWatermarksError(StreamError):
    """Cloudflare's ``TooManyWatermarksError``."""

    name = "TooManyWatermarksError"


_CLASSES: dict[str, type[StreamError]] = {
    "stream_bad_request": StreamBadRequestError,
    "stream_not_found": StreamNotFoundError,
    "binding_not_found": StreamNotFoundError,
    "unknown_call": StreamNotFoundError,
    "stream_forbidden": StreamForbiddenError,
    "denied": StreamForbiddenError,
    "stream_rate_limited": StreamRateLimitedError,
    "stream_max_file_size": StreamMaxFileSizeError,
}


def stream_error(status_code: int, code: str, message: str, number: int | None) -> StreamError:
    """The error of a failed stream call: the RPC's ``code`` picks Cloudflare's class."""
    cls = _CLASSES.get(code, StreamInternalError)
    return cls(number or status_code, status_code, message)


def _refused(message: str) -> StreamBadRequestError:
    return StreamBadRequestError(_BAD_REQUEST, 400, message)


class StreamVideo(TypedDict, total=False):
    """A video as the binding returns it (Cloudflare's field names)."""

    id: str
    creator: str | None
    thumbnail: str
    thumbnailTimestampPct: float
    readyToStream: bool
    readyToStreamAt: str | None
    status: dict[str, Any]
    meta: dict[str, Any]
    created: str
    modified: str
    scheduledDeletion: str | None
    size: int
    preview: str
    allowedOrigins: list[str]
    requireSignedURLs: bool | None
    uploaded: str | None
    uploadExpiry: str | None
    maxSizeBytes: int | None
    maxDurationSeconds: float | None
    duration: float
    input: dict[str, int]
    hlsPlaybackUrl: str
    dashPlaybackUrl: str
    watermark: dict[str, Any] | None
    clippedFromId: str | None


class StreamWatermark(TypedDict, total=False):
    """A watermark profile."""

    id: str
    size: int
    height: int
    width: int
    created: str
    downloadedFrom: str | None
    name: str
    opacity: float
    padding: float
    scale: float
    position: str


class StreamDirectUpload(TypedDict, total=False):
    """``create_direct_upload``'s answer: the one-time URL for a client."""

    uploadURL: str
    id: str
    watermark: StreamWatermark | None
    scheduledDeletion: str | None


class StreamDownload(TypedDict, total=False):
    """One download of a video."""

    percentComplete: float
    status: str
    url: str


class StreamDownloads(TypedDict, total=False):
    """The downloads of a video: ``default`` is the MP4."""

    default: StreamDownload
    audio: StreamDownload


class StreamCaption(TypedDict, total=False):
    """A caption track."""

    generated: bool
    label: str
    language: str
    status: str


#: snake_case keyword → Cloudflare's parameter.
_NAMES = {
    "allowed_origins": "allowedOrigins",
    "creator": "creator",
    "meta": "meta",
    "require_signed_urls": "requireSignedURLs",
    "scheduled_deletion": "scheduledDeletion",
    "thumbnail_timestamp_pct": "thumbnailTimestampPct",
    "max_duration_seconds": "maxDurationSeconds",
    "watermark_id": "watermarkId",
    "expiry": "expiry",
}


def _time(value: dt.datetime | str | int | float) -> str | int | float:
    if isinstance(value, dt.datetime):
        if value.tzinfo is None:
            value = value.replace(tzinfo=dt.timezone.utc)
        return value.isoformat().replace("+00:00", "Z")
    return value


def _params(**kw: Any) -> dict[str, Any]:
    return {
        _NAMES[k]: _time(v) if k == "scheduled_deletion" else v
        for k, v in kw.items()
        if v is not None
    }


def _read(binding: str, data: Any, what: str) -> bytes:
    if isinstance(data, (bytes, bytearray, memoryview)):
        return bytes(data)
    read = getattr(data, "read", None)
    if read is None:
        raise invalid(binding, f"{what} is bytes or a binary file")
    out = read()
    if isinstance(out, str):
        return out.encode()
    if not isinstance(out, (bytes, bytearray)):
        raise invalid(binding, f"{what} is bytes or a binary file")
    return bytes(out)


class StreamVideos:
    """``videos``: the binding's video listing."""

    def __init__(self, binding: StreamBinding) -> None:
        self._binding = binding

    def list(
        self,
        *,
        limit: int | None = None,
        before: dt.datetime | str | None = None,
        before_comp: str | None = None,
        after: dt.datetime | str | None = None,
        after_comp: str | None = None,
    ) -> list[StreamVideo]:
        """The videos; ``before``/``after`` with comparisons ``eq``, ``gt``, ``gte``, ``lt``,
        ``lte``."""
        q = {
            k: str(_time(v)) if isinstance(v, dt.datetime) else str(v)
            for k, v in (
                ("limit", limit),
                ("before", before),
                ("beforeComp", before_comp),
                ("after", after),
                ("afterComp", after_comp),
            )
            if v is not None
        }
        path = f"videos?{urlencode(q)}" if q else "videos"
        answer: list[StreamVideo] = self._binding._json("GET", path)
        return answer


class StreamVideoDownloads:
    """``video(id).downloads``; only ``default`` (the MP4) exists on opngw."""

    def __init__(self, video: StreamVideoHandle) -> None:
        self._video = video

    @staticmethod
    def _check(download_type: str) -> None:
        if download_type != "default":
            raise _refused("only the default (MP4) download exists")

    def generate(self, download_type: str = "default") -> StreamDownloads:
        self._check(download_type)
        answer: StreamDownloads = self._video._binding._json(
            "POST", f"{self._video._path}/downloads", {"type": "default"}
        )
        return answer

    def get(self) -> StreamDownloads:
        answer: StreamDownloads = self._video._binding._json(
            "GET", f"{self._video._path}/downloads"
        )
        return answer

    def delete(self, download_type: str = "default") -> None:
        self._check(download_type)
        self._video._binding._json("DELETE", f"{self._video._path}/downloads")


class StreamCaptions:
    """``video(id).captions``."""

    def __init__(self, video: StreamVideoHandle) -> None:
        self._video = video

    def _path(self, language: str) -> str:
        return f"{self._video._path}/captions/{quote(language, safe='')}"

    def upload(self, language: str, vtt: str | StreamInput) -> StreamCaption:
        """Stores a WebVTT caption for a language."""
        b = self._video._binding
        data = vtt.encode() if isinstance(vtt, str) else _read(b.name, vtt, "a caption")
        answer: StreamCaption = json.loads(b._call("PUT", self._path(language), "text/vtt", data))
        return answer

    def generate(self, language: str) -> StreamCaption:
        """Generated captions need AI models opngw does not run: raises
        :class:`StreamBadRequestError`."""
        answer: StreamCaption = self._video._binding._json(
            "POST", f"{self._path(language)}/generate", {}
        )
        return answer

    def list(self, language: str | None = None) -> list[StreamCaption]:
        path = f"{self._video._path}/captions"
        if language is not None:
            path += "?" + urlencode({"language": language})
        answer: list[StreamCaption] = self._video._binding._json("GET", path)
        return answer

    def get(self, language: str) -> str:
        """The caption's WebVTT text."""
        return self._video._binding._call("GET", f"{self._path(language)}/vtt").decode()

    def delete(self, language: str) -> None:
        self._video._binding._json("DELETE", self._path(language))


class StreamVideoHandle:
    """``video(id)``: one video."""

    def __init__(self, binding: StreamBinding, id: str) -> None:  # noqa: A002
        self._binding = binding
        self.id = id
        self._path = f"videos/{quote(id, safe='')}"
        self.downloads = StreamVideoDownloads(self)
        self.captions = StreamCaptions(self)

    def details(self) -> StreamVideo:
        answer: StreamVideo = self._binding._json("GET", self._path)
        return answer

    def update(
        self,
        *,
        allowed_origins: list[str] | None = None,
        creator: str | None = None,
        max_duration_seconds: int | None = None,
        meta: dict[str, str] | None = None,
        require_signed_urls: bool | None = None,
        scheduled_deletion: dt.datetime | str | None = None,
        thumbnail_timestamp_pct: float | None = None,
    ) -> StreamVideo:
        body = _params(
            allowed_origins=allowed_origins,
            creator=creator,
            max_duration_seconds=max_duration_seconds,
            meta=meta,
            require_signed_urls=require_signed_urls,
            scheduled_deletion=scheduled_deletion,
            thumbnail_timestamp_pct=thumbnail_timestamp_pct,
        )
        answer: StreamVideo = self._binding._json("POST", self._path, body)
        return answer

    def delete(self) -> None:
        self._binding._json("DELETE", self._path)

    def generate_token(
        self,
        *,
        signing_key: dict[str, str] | None = None,
        expires_at: dt.datetime | str | int | None = None,
        not_before: dt.datetime | str | int | None = None,
        downloadable: bool | None = None,
        access_rules: list[Any] | None = None,
        flags: Any = None,
    ) -> str:
        """A signed playback token (``signing_key`` ``{"id", "pem"}``; times as datetimes,
        epoch seconds or RFC 3339)."""
        body: dict[str, Any] = {
            k: v
            for k, v in (
                ("signingKey", signing_key),
                ("downloadable", downloadable),
                ("accessRules", access_rules),
                ("flags", flags),
            )
            if v is not None
        }
        if expires_at is not None:
            body["expiresAt"] = _time(expires_at)
        if not_before is not None:
            body["notBefore"] = _time(not_before)
        answer = self._binding._json("POST", f"{self._path}/token", body)
        if not isinstance(answer, dict) or not isinstance(answer.get("token"), str):
            raise UnavailableError(
                "the answer has no token", code="unavailable", binding=self._binding.name
            )
        return str(answer["token"])


class StreamWatermarks:
    """``watermarks``: the watermark profiles."""

    def __init__(self, binding: StreamBinding) -> None:
        self._binding = binding

    def generate(
        self,
        image: StreamInput | str,
        *,
        name: str | None = None,
        opacity: float | None = None,
        padding: float | None = None,
        scale: float | None = None,
        position: str | None = None,
    ) -> StreamWatermark:
        """A watermark profile from an image; a URL (a string) is refused: upload the image."""
        if isinstance(image, str):
            raise _refused("watermarks from a URL are not supported on opngw; upload the image")
        data = _read(self._binding.name, image, "an image")
        boundary = f"opngw-{uuid.uuid4().hex}"
        out = bytearray()
        out.extend(
            f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="watermark"'
            "\r\nContent-Type: application/octet-stream\r\n\r\n".encode()
        )
        out.extend(data)
        out.extend(b"\r\n")
        for k, v in (
            ("name", name),
            ("opacity", opacity),
            ("padding", padding),
            ("scale", scale),
            ("position", position),
        ):
            if v is not None:
                out.extend(
                    f'--{boundary}\r\nContent-Disposition: form-data; name="{k}"\r\n\r\n'
                    f"{v}\r\n".encode()
                )
        out.extend(f"--{boundary}--\r\n".encode())
        answer: StreamWatermark = json.loads(
            self._binding._call(
                "POST", "watermarks", f"multipart/form-data; boundary={boundary}", bytes(out)
            )
        )
        return answer

    def list(self) -> list[StreamWatermark]:
        answer: list[StreamWatermark] = self._binding._json("GET", "watermarks")
        return answer

    def get(self, watermark_id: str) -> StreamWatermark:
        answer: StreamWatermark = self._binding._json(
            "GET", f"watermarks/{quote(watermark_id, safe='')}"
        )
        return answer

    def delete(self, watermark_id: str) -> None:
        self._binding._json("DELETE", f"watermarks/{quote(watermark_id, safe='')}")


class StreamBinding:
    """A stream binding (kind ``stream``), Cloudflare's ``env.STREAM``; safe for concurrent
    use."""

    def __init__(self, env: Env, name: str, config: BindingConfig) -> None:
        self._env = env
        self.name = name
        self._config = config
        self.videos = StreamVideos(self)
        self.watermarks = StreamWatermarks(self)

    def video(self, id: str) -> StreamVideoHandle:  # noqa: A002
        return StreamVideoHandle(self, id)

    def upload(
        self,
        url: str,
        *,
        allowed_origins: list[str] | None = None,
        creator: str | None = None,
        meta: dict[str, str] | None = None,
        require_signed_urls: bool | None = None,
        scheduled_deletion: dt.datetime | str | None = None,
        thumbnail_timestamp_pct: float | None = None,
        max_duration_seconds: int | None = None,
        watermark_id: str | None = None,
    ) -> StreamVideo:
        """Copies a video from a URL."""
        body = _params(
            allowed_origins=allowed_origins,
            creator=creator,
            meta=meta,
            require_signed_urls=require_signed_urls,
            scheduled_deletion=scheduled_deletion,
            thumbnail_timestamp_pct=thumbnail_timestamp_pct,
            max_duration_seconds=max_duration_seconds,
            watermark_id=watermark_id,
        )
        body["url"] = url
        answer: StreamVideo = self._json("POST", "upload", body)
        return answer

    def create_direct_upload(
        self,
        *,
        max_duration_seconds: int | None = None,
        expiry: dt.datetime | str | None = None,
        creator: str | None = None,
        meta: dict[str, str] | None = None,
        allowed_origins: list[str] | None = None,
        require_signed_urls: bool | None = None,
        thumbnail_timestamp_pct: float | None = None,
        scheduled_deletion: dt.datetime | str | None = None,
        watermark: str | None = None,
    ) -> StreamDirectUpload:
        """A one-time upload URL for a client; ``max_duration_seconds`` is required
        (:class:`StreamBadRequestError` before any call otherwise). ``watermark`` is an id."""
        if max_duration_seconds is None:
            raise _refused("maxDurationSeconds is required")
        body = _params(
            max_duration_seconds=max_duration_seconds,
            creator=creator,
            meta=meta,
            allowed_origins=allowed_origins,
            require_signed_urls=require_signed_urls,
            thumbnail_timestamp_pct=thumbnail_timestamp_pct,
            scheduled_deletion=scheduled_deletion,
        )
        if expiry is not None:
            body["expiry"] = _time(expiry)
        if watermark is not None:
            body["watermark"] = {"id": watermark}
        answer: StreamDirectUpload = self._json("POST", "direct_upload", body)
        return answer

    def clip(
        self,
        id: str,  # noqa: A002
        *,
        start_time_seconds: float,
        end_time_seconds: float,
        allowed_origins: list[str] | None = None,
        creator: str | None = None,
        meta: dict[str, str] | None = None,
        require_signed_urls: bool | None = None,
        scheduled_deletion: dt.datetime | str | None = None,
        thumbnail_timestamp_pct: float | None = None,
        max_duration_seconds: int | None = None,
        watermark_id: str | None = None,
    ) -> StreamVideo:
        """A new video from part of another."""
        body = _params(
            allowed_origins=allowed_origins,
            creator=creator,
            meta=meta,
            require_signed_urls=require_signed_urls,
            scheduled_deletion=scheduled_deletion,
            thumbnail_timestamp_pct=thumbnail_timestamp_pct,
            max_duration_seconds=max_duration_seconds,
            watermark_id=watermark_id,
        )
        body.update(id=id, startTimeSeconds=start_time_seconds, endTimeSeconds=end_time_seconds)
        answer: StreamVideo = self._json("POST", "clip", body)
        return answer

    def _json(self, method: str, path: str, body: Any = None) -> Any:
        data = None if body is None else json.dumps(body).encode()
        raw = self._call(method, path, "application/json" if data is not None else None, data)
        try:
            return json.loads(raw)
        except ValueError as error:
            raise UnavailableError(
                f"the answer is not the expected JSON: {error}",
                code="unavailable",
                binding=self.name,
            ) from error

    def _call(
        self, method: str, path: str, content_type: str | None = None, data: bytes | None = None
    ) -> bytes:
        """``method`` on ``/v1/stream/{name}/{path}``: the answer's bytes, or a StreamError."""
        base = self._env.base_url(self.name, self._config.url)
        call = Call(method, f"{base}/v1/stream/{quote(self.name, safe='')}/{path}", self.name)
        if data is not None:
            call.headers = {"Content-Type": content_type or "application/octet-stream"}
            call.body = data
        response: Response = self._env.http.send(call)
        try:
            raw = response.body.read(_MAX_ANSWER)
        finally:
            response.body.close()
        if response.status < 300:
            return raw
        code = message = ""
        number: int | None = None
        try:
            parsed = json.loads(raw)
        except ValueError:
            parsed = None
        if isinstance(parsed, dict) and isinstance(parsed.get("error"), dict):
            e = parsed["error"]
            code = str(e.get("code") or "")
            message = str(e.get("message") or "")
            if isinstance(e.get("status"), int):
                number = e["status"]
        code = code or response.headers.get("x-opngw-error", "")
        message = message or f"HTTP {response.status}"
        raise stream_error(response.status, code, message, number)
