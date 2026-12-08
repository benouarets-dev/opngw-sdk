"""The bindings with ``async`` methods, for asyncio applications (FastAPI, Starlette, aiohttp).

::

    env = opngw.aio.from_env()          # or opngw.from_env().aio
    rows = (await env.sqlite("cache").prepare("select 1").all()).results
    async with await env.bucket("files").get("a.txt") as obj:
        data = await obj.read()

Each call runs the synchronous client in a worker thread (``asyncio.to_thread``), so the event
loop never blocks while the standard library's ``http.client`` talks to the bindings proxy on
the environment's network. That keeps the SDK free of dependencies and both APIs identical in
behaviour; concurrency is bounded by the loop's default executor (``min(32, CPUs + 4)``
threads), which you can raise with ``loop.set_default_executor``.
"""

from __future__ import annotations

import asyncio
import datetime as dt
import functools
import json as jsonlib
import logging
from collections.abc import (
    AsyncIterable,
    AsyncIterator,
    Callable,
    Iterable,
    Iterator,
    Mapping,
    Sequence,
)
from typing import Any, NoReturn, ParamSpec, TypeVar

from . import _env
from ._errors import KeyNotFoundError, invalid
from ._http import Body, Headers
from .analytics_engine import (
    MAX_POINTS,
    AnalyticsEngineDataset,
    DataPoint,
    encode_data_point,
)
from .browser import (
    Browser,
    BrowserHistoryEntry,
    BrowserLimits,
    BrowserSession,
    LiveView,
    QuickActionResponse,
    ScrapeResult,
)
from .bucket import (
    Bucket,
    HTTPMetadata,
    Listing,
    Object,
    ObjectBody,
    PutBody,
    Range,
    VersionListing,
)
from .durable_object import DurableObjectId, DurableObjectNamespace, DurableObjectStub
from .email_binding import (
    EmailBinding,
    EmailMessageBuilder,
    EmailSendResult,
    EmailStatus,
    OutgoingEmail,
    RawEmail,
)
from .images import ImageInfo, ImageInput, ImageResult, ImagesBinding, ImageTransformer
from .kv import KV, KVList, KVValue, Seconds
from .media import MediaBinding, MediaInput, MediaResult, MediaTransformer
from .postgres import ConnInfo, Postgres, Role
from .queue import ContentType, Message, Queue, QueueMessage, Retry
from .realtime import ChangesToken, RealtimeBinding
from .service import RequestContent, Service, ServiceResponse
from .sqlite import ExecResult, Result, Session, SQLite, SQLiteValue, Statement
from .stream import (
    StreamBinding,
    StreamCaption,
    StreamCaptions,
    StreamDirectUpload,
    StreamDownloads,
    StreamInput,
    StreamVideo,
    StreamVideoDownloads,
    StreamVideoHandle,
    StreamVideos,
    StreamWatermark,
    StreamWatermarks,
)
from .vectorize import (
    ReturnMetadata,
    Vector,
    VectorIndexInfo,
    VectorizeIndex,
    VectorMatches,
    VectorMutation,
)
from .workflow_binding import _NO_PARAMS, InstanceStatus, WorkflowBinding, WorkflowInstance

__all__ = [
    "AsyncAnalyticsEngineDataset",
    "AsyncBody",
    "AsyncBrowser",
    "AsyncBucket",
    "AsyncDurableObjectNamespace",
    "AsyncDurableObjectStub",
    "AsyncEmailBinding",
    "AsyncEnv",
    "AsyncImageTransformer",
    "AsyncImagesBinding",
    "AsyncKV",
    "AsyncMediaBinding",
    "AsyncMediaTransformer",
    "AsyncObjectBody",
    "AsyncPostgres",
    "AsyncQueue",
    "AsyncRealtimeBinding",
    "AsyncSQLite",
    "AsyncService",
    "AsyncServiceResponse",
    "AsyncSession",
    "AsyncStatement",
    "AsyncStreamBinding",
    "AsyncStreamCaptions",
    "AsyncStreamVideoDownloads",
    "AsyncStreamVideoHandle",
    "AsyncStreamVideos",
    "AsyncStreamWatermarks",
    "AsyncVectorizeIndex",
    "AsyncWorkflowBinding",
    "AsyncWorkflowInstance",
    "from_env",
]

_log = logging.getLogger("opngw")
P = ParamSpec("P")
R = TypeVar("R")


async def _thread(fn: Callable[P, R], *args: P.args, **kwargs: P.kwargs) -> R:
    return await asyncio.to_thread(fn, *args, **kwargs)


class AsyncBody:
    """A streamed body with ``async`` reads; ``async for chunk in body`` iterates over it."""

    def __init__(self, body: Body) -> None:
        self._body = body

    async def read(self, size: int = -1) -> bytes:
        return await _thread(self._body.read, size)

    async def iter_chunks(self, size: int = 64 << 10) -> AsyncIterator[bytes]:
        while True:
            chunk = await self.read(size)
            if not chunk:
                return
            yield chunk

    def __aiter__(self) -> AsyncIterator[bytes]:
        return self.iter_chunks()

    async def close(self) -> None:
        await _thread(self._body.close)

    @property
    def sync(self) -> Body:
        """The synchronous body (e.g. for a WSGI-style streaming response in a thread)."""
        return self._body

    async def __aenter__(self) -> AsyncBody:
        return self

    async def __aexit__(self, *_: object) -> None:
        await self.close()


class AsyncObjectBody:
    """An object with its body (``async with`` closes it); metadata as on :class:`Object`."""

    def __init__(self, obj: ObjectBody) -> None:
        self.object: Object = obj
        self.body = AsyncBody(obj.body)

    def __getattr__(self, name: str) -> Any:
        return getattr(self.object, name)

    @property
    def key(self) -> str:
        return self.object.key

    @property
    def size(self) -> int:
        return self.object.size

    @property
    def etag(self) -> str:
        return self.object.etag

    async def read(self) -> bytes:
        return await self.body.read()

    async def text(self, encoding: str = "utf-8") -> str:
        return (await self.body.read()).decode(encoding)

    async def close(self) -> None:
        await self.body.close()

    async def __aenter__(self) -> AsyncObjectBody:
        return self

    async def __aexit__(self, *_: object) -> None:
        await self.close()


def _sync_iter(source: AsyncIterable[bytes], loop: asyncio.AbstractEventLoop) -> Iterator[bytes]:
    """Reads an async iterable from a worker thread, one chunk at a time on the loop."""
    iterator = source.__aiter__()
    while True:
        try:
            chunk = asyncio.run_coroutine_threadsafe(_next(iterator), loop).result()
        except StopAsyncIteration:
            return
        yield chunk


async def _next(iterator: AsyncIterator[bytes]) -> bytes:
    return await iterator.__anext__()


def _body(body: Any) -> Any:
    if isinstance(body, AsyncIterable):
        return _sync_iter(body, asyncio.get_running_loop())
    return body


class AsyncStatement:
    """A prepared statement with ``async`` methods; see :class:`opngw.sqlite.Statement`."""

    def __init__(self, statement: Statement) -> None:
        self.statement = statement

    @property
    def sql(self) -> str:
        return self.statement.sql

    def bind(self, *values: Any) -> AsyncStatement:
        return AsyncStatement(self.statement.bind(*values))

    async def all(self) -> Result:
        return await _thread(self.statement.all)

    async def first(self, column: str | None = None) -> Any:
        return await _thread(self.statement.first, column)

    async def run(self) -> Result:
        return await _thread(self.statement.run)

    async def raw(self) -> list[tuple[SQLiteValue, ...]]:
        return await _thread(self.statement.raw)


class AsyncSQLite:
    """A SQLite binding with ``async`` methods; see :class:`opngw.SQLite`."""

    def __init__(self, sqlite: SQLite) -> None:
        self.sync = sqlite
        self.name = sqlite.name

    def prepare(self, sql: str) -> AsyncStatement:
        return AsyncStatement(self.sync.prepare(sql))

    async def batch(self, statements: Sequence[AsyncStatement | Statement]) -> list[Result]:
        plain = [s.statement if isinstance(s, AsyncStatement) else s for s in statements]
        return await _thread(self.sync.batch, plain)

    async def exec(self, sql: str) -> ExecResult:
        return await _thread(self.sync.exec, sql)

    def with_session(self, constraint_or_bookmark: str | None = None) -> AsyncSession:
        return AsyncSession(self.sync.with_session(constraint_or_bookmark))


class AsyncSession:
    """A SQLite session with ``async`` methods; see :class:`opngw.sqlite.Session`."""

    def __init__(self, session: Session) -> None:
        self.sync = session

    def prepare(self, sql: str) -> AsyncStatement:
        return AsyncStatement(self.sync.prepare(sql))

    async def batch(self, statements: Sequence[AsyncStatement | Statement]) -> list[Result]:
        plain = [s.statement if isinstance(s, AsyncStatement) else s for s in statements]
        return await _thread(self.sync.batch, plain)

    @property
    def bookmark(self) -> str | None:
        return self.sync.bookmark


class AsyncBucket:
    """A bucket binding with ``async`` methods; see :class:`opngw.Bucket`. ``put`` also takes an
    async iterable of byte chunks."""

    def __init__(self, bucket: Bucket) -> None:
        self.sync = bucket
        self.name = bucket.name

    async def get(
        self,
        key: str,
        *,
        range: Range | None = None,  # noqa: A002
        if_match: str | None = None,
        if_none_match: str | None = None,
        uploaded_before: dt.datetime | None = None,
        uploaded_after: dt.datetime | None = None,
        version_id: str | None = None,
    ) -> AsyncObjectBody:
        obj = await _thread(
            functools.partial(
                self.sync.get,
                key,
                range=range,
                if_match=if_match,
                if_none_match=if_none_match,
                uploaded_before=uploaded_before,
                uploaded_after=uploaded_after,
                version_id=version_id,
            )
        )
        return AsyncObjectBody(obj)

    async def head(self, key: str, *, version_id: str | None = None) -> Object:
        return await _thread(functools.partial(self.sync.head, key, version_id=version_id))

    async def put(
        self,
        key: str,
        body: PutBody | AsyncIterable[bytes],
        *,
        http_metadata: HTTPMetadata | None = None,
        custom_metadata: dict[str, str] | None = None,
        size: int | None = None,
        if_match: str | None = None,
        if_none_match: str | None = None,
        uploaded_before: dt.datetime | None = None,
        uploaded_after: dt.datetime | None = None,
    ) -> Object:
        return await _thread(
            functools.partial(
                self.sync.put,
                key,
                _body(body),
                http_metadata=http_metadata,
                custom_metadata=custom_metadata,
                size=size,
                if_match=if_match,
                if_none_match=if_none_match,
                uploaded_before=uploaded_before,
                uploaded_after=uploaded_after,
            )
        )

    async def delete(self, *keys: str) -> None:
        await _thread(self.sync.delete, *keys)

    async def delete_version(self, key: str, version_id: str) -> None:
        await _thread(self.sync.delete_version, key, version_id)

    async def list_versions(
        self,
        *,
        prefix: str | None = None,
        cursor: str | None = None,
        limit: int | None = None,
    ) -> VersionListing:
        return await _thread(
            functools.partial(self.sync.list_versions, prefix=prefix, cursor=cursor, limit=limit)
        )

    async def list(
        self,
        *,
        prefix: str | None = None,
        delimiter: str | None = None,
        cursor: str | None = None,
        limit: int | None = None,
    ) -> Listing:
        return await _thread(
            functools.partial(
                self.sync.list, prefix=prefix, delimiter=delimiter, cursor=cursor, limit=limit
            )
        )

    async def list_all(
        self,
        *,
        prefix: str | None = None,
        delimiter: str | None = None,
        cursor: str | None = None,
        limit: int | None = None,
    ) -> AsyncIterator[Object]:
        while True:
            page = await self.list(prefix=prefix, delimiter=delimiter, cursor=cursor, limit=limit)
            for o in page.objects:
                yield o
            if not page.truncated or not page.cursor:
                return
            cursor = page.cursor


class AsyncPostgres:
    """A PostgreSQL binding with ``async`` methods; see :class:`opngw.Postgres`."""

    def __init__(self, postgres: Postgres) -> None:
        self.sync = postgres
        self.name = postgres.name

    async def info(self, role: Role = "app") -> ConnInfo:
        return await _thread(self.sync.info, role)

    async def connection_string(self, role: Role = "app") -> str:
        return await _thread(self.sync.connection_string, role)


class AsyncKV:
    """A KV namespace with ``async`` methods; see :class:`opngw.KV`."""

    def __init__(self, kv: KV) -> None:
        self.sync = kv
        self.name = kv.name

    async def get(self, key: str, *, cache_ttl: Seconds | None = None) -> KVValue:
        return await _thread(functools.partial(self.sync.get, key, cache_ttl=cache_ttl))

    async def get_many(
        self, keys: Sequence[str], *, cache_ttl: Seconds | None = None
    ) -> dict[str, KVValue | None]:
        """Reads up to 100 keys concurrently; a missing key maps to ``None``."""
        if len(keys) > 100:
            raise invalid(self.name, "get_many takes at most 100 keys")

        async def one(key: str) -> KVValue | None:
            try:
                return await self.get(key, cache_ttl=cache_ttl)
            except KeyNotFoundError:
                return None

        values = await asyncio.gather(*(one(k) for k in keys))
        return dict(zip(keys, values, strict=True))

    async def put(
        self,
        key: str,
        value: str | bytes | bytearray | memoryview,
        *,
        expiration: dt.datetime | int | None = None,
        expiration_ttl: Seconds | None = None,
        metadata: Any = _NO_PARAMS,
    ) -> None:
        kwargs: dict[str, Any] = {"expiration": expiration, "expiration_ttl": expiration_ttl}
        if metadata is not _NO_PARAMS:
            kwargs["metadata"] = metadata
        await _thread(functools.partial(self.sync.put, key, value, **kwargs))

    async def delete(self, key: str) -> None:
        await _thread(self.sync.delete, key)

    async def list(
        self, *, prefix: str | None = None, cursor: str | None = None, limit: int | None = None
    ) -> KVList:
        return await _thread(
            functools.partial(self.sync.list, prefix=prefix, cursor=cursor, limit=limit)
        )


class AsyncQueue:
    """A queue with ``async`` methods; see :class:`opngw.Queue`."""

    def __init__(self, queue: Queue) -> None:
        self.sync = queue
        self.name = queue.name

    async def send(
        self, body: Any, *, content_type: ContentType | None = None, delay: Seconds | None = None
    ) -> str:
        return await _thread(
            functools.partial(self.sync.send, body, content_type=content_type, delay=delay)
        )

    async def send_batch(
        self, messages: Sequence[QueueMessage], *, delay: Seconds | None = None
    ) -> list[str]:
        return await _thread(functools.partial(self.sync.send_batch, messages, delay=delay))

    async def pull(
        self, *, batch_size: int | None = None, visibility_timeout: Seconds | None = None
    ) -> list[Message]:
        return await _thread(
            functools.partial(
                self.sync.pull, batch_size=batch_size, visibility_timeout=visibility_timeout
            )
        )

    async def ack(self, acks: Sequence[str] = (), retries: Sequence[Retry] = ()) -> tuple[int, int]:
        return await _thread(self.sync.ack, acks, retries)


class AsyncWorkflowInstance:
    """A workflow instance with ``async`` methods; see :class:`opngw.WorkflowInstance`."""

    def __init__(self, instance: WorkflowInstance) -> None:
        self.sync = instance
        self.id = instance.id

    async def status(self) -> InstanceStatus:
        return await _thread(self.sync.status)

    async def pause(self) -> None:
        await _thread(self.sync.pause)

    async def resume(self) -> None:
        await _thread(self.sync.resume)

    async def terminate(self) -> None:
        await _thread(self.sync.terminate)

    async def restart(self) -> None:
        await _thread(self.sync.restart)

    async def send_event(self, type: str, payload: Any = _NO_PARAMS) -> None:  # noqa: A002
        await _thread(self.sync.send_event, type, payload)


class AsyncWorkflowBinding:
    """A workflow binding with ``async`` methods; see :class:`opngw.WorkflowBinding`."""

    def __init__(self, binding: WorkflowBinding) -> None:
        self.sync = binding
        self.name = binding.name

    async def create(
        self,
        *,
        id: str | None = None,  # noqa: A002
        params: Any = _NO_PARAMS,
    ) -> AsyncWorkflowInstance:
        instance = await _thread(functools.partial(self.sync.create, id=id, params=params))
        return AsyncWorkflowInstance(instance)

    async def create_batch(self, batch: Sequence[Mapping[str, Any]]) -> list[AsyncWorkflowInstance]:
        instances = await _thread(self.sync.create_batch, batch)
        return [AsyncWorkflowInstance(i) for i in instances]

    async def get(self, id: str) -> AsyncWorkflowInstance:  # noqa: A002
        return AsyncWorkflowInstance(await _thread(self.sync.get, id))


class AsyncEmailBinding:
    """An email binding with ``async`` methods; see :class:`opngw.EmailBinding`."""

    def __init__(self, binding: EmailBinding) -> None:
        self.sync = binding
        self.name = binding.name

    async def send(
        self,
        message: EmailMessageBuilder | RawEmail | OutgoingEmail,
        *,
        idempotency_key: str | None = None,
    ) -> EmailSendResult:
        return await _thread(
            functools.partial(self.sync.send, message, idempotency_key=idempotency_key)
        )

    async def send_raw(
        self,
        from_: str,
        to: str | Sequence[str],
        raw: bytes | str,
        *,
        idempotency_key: str | None = None,
    ) -> EmailSendResult:
        return await _thread(
            functools.partial(self.sync.send_raw, from_, to, raw, idempotency_key=idempotency_key)
        )

    async def status(self, id: str) -> EmailStatus:  # noqa: A002
        return await _thread(self.sync.status, id)


class AsyncImageTransformer:
    """A chain of image transformations whose ``output`` is ``async``; see
    :class:`opngw.ImageTransformer`."""

    def __init__(self, transformer: ImageTransformer) -> None:
        self.sync = transformer

    def transform(self, transform: Mapping[str, Any]) -> AsyncImageTransformer:
        self.sync.transform(transform)
        return self

    def draw(
        self,
        image: ImageInput | ImageTransformer | AsyncImageTransformer,
        *,
        opacity: float | None = None,
        repeat: bool | str | None = None,
        top: int | None = None,
        left: int | None = None,
        bottom: int | None = None,
        right: int | None = None,
        composite: str | None = None,
    ) -> AsyncImageTransformer:
        self.sync.draw(
            image.sync if isinstance(image, AsyncImageTransformer) else image,
            opacity=opacity,
            repeat=repeat,
            top=top,
            left=left,
            bottom=bottom,
            right=right,
            composite=composite,
        )
        return self

    async def output(
        self,
        format: str,  # noqa: A002
        *,
        quality: int | None = None,
        background: str | None = None,
        anim: bool | None = None,
    ) -> ImageResult:
        return await _thread(
            functools.partial(
                self.sync.output, format, quality=quality, background=background, anim=anim
            )
        )


class AsyncImagesBinding:
    """An images binding with ``async`` calls; see :class:`opngw.ImagesBinding`."""

    def __init__(self, binding: ImagesBinding) -> None:
        self.sync = binding
        self.name = binding.name

    async def info(self, image: ImageInput) -> ImageInfo:
        return await _thread(self.sync.info, image)

    def input(self, image: ImageInput) -> AsyncImageTransformer:
        return AsyncImageTransformer(self.sync.input(image))

    def text(self, content: str, options: Any = None) -> NoReturn:
        self.sync.text(content, options)


class AsyncStreamVideos:
    """``videos`` with ``async`` calls; see :class:`opngw.StreamVideos`."""

    def __init__(self, videos: StreamVideos) -> None:
        self.sync = videos

    async def list(self, **params: Any) -> list[StreamVideo]:
        return await _thread(functools.partial(self.sync.list, **params))


class AsyncStreamVideoDownloads:
    """``video(id).downloads`` with ``async`` calls; see :class:`opngw.StreamVideoDownloads`."""

    def __init__(self, downloads: StreamVideoDownloads) -> None:
        self.sync = downloads

    async def generate(self, download_type: str = "default") -> StreamDownloads:
        return await _thread(self.sync.generate, download_type)

    async def get(self) -> StreamDownloads:
        return await _thread(self.sync.get)

    async def delete(self, download_type: str = "default") -> None:
        await _thread(self.sync.delete, download_type)


class AsyncStreamCaptions:
    """``video(id).captions`` with ``async`` calls; see :class:`opngw.StreamCaptions`."""

    def __init__(self, captions: StreamCaptions) -> None:
        self.sync = captions

    async def upload(self, language: str, vtt: str | StreamInput) -> StreamCaption:
        return await _thread(self.sync.upload, language, vtt)

    async def generate(self, language: str) -> StreamCaption:
        return await _thread(self.sync.generate, language)

    async def list(self, language: str | None = None) -> list[StreamCaption]:
        return await _thread(self.sync.list, language)

    async def get(self, language: str) -> str:
        return await _thread(self.sync.get, language)

    async def delete(self, language: str) -> None:
        await _thread(self.sync.delete, language)


class AsyncStreamVideoHandle:
    """``video(id)`` with ``async`` calls; see :class:`opngw.StreamVideoHandle`."""

    def __init__(self, video: StreamVideoHandle) -> None:
        self.sync = video
        self.id = video.id
        self.downloads = AsyncStreamVideoDownloads(video.downloads)
        self.captions = AsyncStreamCaptions(video.captions)

    async def details(self) -> StreamVideo:
        return await _thread(self.sync.details)

    async def update(self, **params: Any) -> StreamVideo:
        return await _thread(functools.partial(self.sync.update, **params))

    async def delete(self) -> None:
        await _thread(self.sync.delete)

    async def generate_token(self, **options: Any) -> str:
        return await _thread(functools.partial(self.sync.generate_token, **options))


class AsyncStreamWatermarks:
    """``watermarks`` with ``async`` calls; see :class:`opngw.StreamWatermarks`."""

    def __init__(self, watermarks: StreamWatermarks) -> None:
        self.sync = watermarks

    async def generate(self, image: StreamInput | str, **params: Any) -> StreamWatermark:
        return await _thread(functools.partial(self.sync.generate, image, **params))

    async def list(self) -> list[StreamWatermark]:
        return await _thread(self.sync.list)

    async def get(self, watermark_id: str) -> StreamWatermark:
        return await _thread(self.sync.get, watermark_id)

    async def delete(self, watermark_id: str) -> None:
        await _thread(self.sync.delete, watermark_id)


class AsyncStreamBinding:
    """A stream binding with ``async`` calls; see :class:`opngw.StreamBinding`."""

    def __init__(self, binding: StreamBinding) -> None:
        self.sync = binding
        self.name = binding.name
        self.videos = AsyncStreamVideos(binding.videos)
        self.watermarks = AsyncStreamWatermarks(binding.watermarks)

    def video(self, id: str) -> AsyncStreamVideoHandle:  # noqa: A002
        return AsyncStreamVideoHandle(self.sync.video(id))

    async def upload(self, url: str, **params: Any) -> StreamVideo:
        return await _thread(functools.partial(self.sync.upload, url, **params))

    async def create_direct_upload(self, **params: Any) -> StreamDirectUpload:
        return await _thread(functools.partial(self.sync.create_direct_upload, **params))

    async def clip(self, id: str, **params: Any) -> StreamVideo:  # noqa: A002
        return await _thread(functools.partial(self.sync.clip, id, **params))


class AsyncMediaTransformer:
    """A media input whose ``output`` is ``async``; see :class:`opngw.MediaTransformer`."""

    def __init__(self, transformer: MediaTransformer) -> None:
        self.sync = transformer

    def transform(
        self, *, width: int | None = None, height: int | None = None, fit: str | None = None
    ) -> AsyncMediaTransformer:
        self.sync.transform(width=width, height=height, fit=fit)
        return self

    async def output(self, **options: Any) -> MediaResult:
        return await _thread(functools.partial(self.sync.output, **options))


class AsyncMediaBinding:
    """A media binding with ``async`` calls; see :class:`opngw.MediaBinding`."""

    def __init__(self, binding: MediaBinding) -> None:
        self.sync = binding
        self.name = binding.name

    def input(self, media: MediaInput) -> AsyncMediaTransformer:
        return AsyncMediaTransformer(self.sync.input(media))


class AsyncRealtimeBinding:
    """A realtime binding with ``async`` calls; see :class:`opngw.RealtimeBinding`."""

    def __init__(self, binding: RealtimeBinding) -> None:
        self.sync = binding
        self.name = binding.name

    async def generate_ice_servers(self, ttl: int | None = None) -> dict[str, Any]:
        return await _thread(self.sync.generate_ice_servers, ttl)

    async def create_changes_token(
        self, claims: dict[str, Any], ttl: int | None = None
    ) -> ChangesToken:
        return await _thread(self.sync.create_changes_token, claims, ttl)

    async def new_session(self, body: dict[str, Any] | None = None) -> dict[str, Any]:
        return await _thread(self.sync.new_session, body)

    async def new_tracks(self, session_id: str, body: dict[str, Any]) -> dict[str, Any]:
        return await _thread(self.sync.new_tracks, session_id, body)

    async def renegotiate(self, session_id: str, kind: str, sdp: str) -> dict[str, Any]:
        return await _thread(self.sync.renegotiate, session_id, kind, sdp)

    async def close_tracks(self, session_id: str, body: dict[str, Any]) -> dict[str, Any]:
        return await _thread(self.sync.close_tracks, session_id, body)

    async def new_data_channels(self, session_id: str, body: dict[str, Any]) -> dict[str, Any]:
        return await _thread(self.sync.new_data_channels, session_id, body)

    async def update_tracks(self, session_id: str, body: dict[str, Any]) -> dict[str, Any]:
        return await _thread(self.sync.update_tracks, session_id, body)

    async def get_session(self, session_id: str) -> dict[str, Any]:
        return await _thread(self.sync.get_session, session_id)

    async def create_meeting(
        self, title: str = "", record_on_start: bool = False
    ) -> dict[str, Any]:
        return await _thread(self.sync.create_meeting, title, record_on_start)

    async def get_meeting(self, meeting_id: str) -> dict[str, Any]:
        return await _thread(self.sync.get_meeting, meeting_id)

    async def add_participant(self, meeting_id: str, **participant: Any) -> dict[str, Any]:
        return await _thread(lambda: self.sync.add_participant(meeting_id, **participant))

    async def refresh_participant_token(
        self, meeting_id: str, participant_id: str
    ) -> dict[str, Any]:
        return await _thread(self.sync.refresh_participant_token, meeting_id, participant_id)


class AsyncAnalyticsEngineDataset:
    """An Analytics Engine binding with ``async`` sends; see :class:`opngw.AnalyticsEngineDataset`.

    :meth:`write_data_point` is synchronous like Cloudflare's: it checks the point and schedules
    a send on the running loop; points written in the same turn go together (at most 250 per
    request). Failed sends are logged, never raised; ``await flush()`` waits for them.
    """

    def __init__(self, dataset: AnalyticsEngineDataset) -> None:
        self.sync = dataset
        self.name = dataset.name
        self._pending: list[dict[str, Any]] = []
        self._tasks: set[asyncio.Task[None]] = set()
        self._scheduled = False

    @classmethod
    def of(cls, dataset: AnalyticsEngineDataset) -> AsyncAnalyticsEngineDataset:
        """The one async view of a dataset, so every caller shares its batches."""
        if dataset._aio is None:
            dataset._aio = cls(dataset)
        return dataset._aio  # type: ignore[no-any-return]

    def write_data_point(self, point: DataPoint | Mapping[str, Any] | None = None) -> None:
        """Checks the point and sends it in the background, like Cloudflare's writeDataPoint."""
        try:
            loop = asyncio.get_running_loop()
        except RuntimeError:
            self.sync.write_data_point(point)
            return
        self._pending.append(encode_data_point(self.name, point))
        if not self._scheduled:
            self._scheduled = True
            task = loop.create_task(self._drain())
            self._tasks.add(task)
            task.add_done_callback(self._tasks.discard)

    async def _drain(self) -> None:
        self._scheduled = False
        points, self._pending = self._pending, []
        for start in range(0, len(points), MAX_POINTS):
            batch = points[start : start + MAX_POINTS]
            try:
                await _thread(self.sync.send, batch)
            except Exception as error:  # logged, never raised
                _log.warning(
                    "analytics engine %s: %d data points not written: %s",
                    self.name,
                    len(batch),
                    error,
                )

    async def flush(self) -> None:
        """Waits until every point written so far is sent (or its failure logged)."""
        while self._tasks:
            await asyncio.gather(*list(self._tasks))
        await _thread(self.sync.flush)


class AsyncBrowser:
    """A browser binding with ``async`` methods; see :class:`opngw.Browser`."""

    def __init__(self, browser: Browser) -> None:
        self.sync = browser
        self.name = browser.name

    async def acquire(self, keep_alive_ms: int | None = None) -> str:
        return await _thread(self.sync.acquire, keep_alive_ms)

    async def sessions(self) -> list[BrowserSession]:
        return await _thread(self.sync.sessions)

    async def history(self) -> list[BrowserHistoryEntry]:
        return await _thread(self.sync.history)

    async def limits(self) -> BrowserLimits:
        return await _thread(self.sync.limits)

    async def get_session(self, session_id: str) -> BrowserSession | None:
        return await _thread(self.sync.get_session, session_id)

    async def close_session(self, session_id: str) -> str:
        return await _thread(self.sync.close_session, session_id)

    def websocket_url(self, session_id: str) -> str:
        return self.sync.websocket_url(session_id)

    async def live_view_url(
        self,
        session_id: str,
        *,
        target_id: str | None = None,
        mode: str = "view",
        expires_in_ms: int | None = None,
    ) -> LiveView:
        return await _thread(
            lambda: self.sync.live_view_url(
                session_id, target_id=target_id, mode=mode, expires_in_ms=expires_in_ms
            )
        )

    async def quick_action(self, action: str, body: Mapping[str, Any]) -> QuickActionResponse:
        return await _thread(self.sync.quick_action, action, body)

    async def content(self, body: Mapping[str, Any]) -> str:
        return await _thread(self.sync.content, body)

    async def markdown(self, body: Mapping[str, Any]) -> str:
        return await _thread(self.sync.markdown, body)

    async def links(self, body: Mapping[str, Any]) -> list[str]:
        return await _thread(self.sync.links, body)

    async def scrape(self, body: Mapping[str, Any]) -> list[ScrapeResult]:
        return await _thread(self.sync.scrape, body)

    async def snapshot(self, body: Mapping[str, Any]) -> dict[str, Any]:
        return await _thread(self.sync.snapshot, body)

    async def json(self, body: Mapping[str, Any]) -> dict[str, Any]:
        return await _thread(self.sync.json, body)

    async def accessibility_tree(self, body: Mapping[str, Any]) -> dict[str, Any]:
        return await _thread(self.sync.accessibility_tree, body)

    async def screenshot(self, body: Mapping[str, Any]) -> bytes:
        return await _thread(self.sync.screenshot, body)

    async def pdf(self, body: Mapping[str, Any]) -> bytes:
        return await _thread(self.sync.pdf, body)


class AsyncVectorizeIndex:
    """A vector index with ``async`` methods; see :class:`opngw.VectorizeIndex`."""

    def __init__(self, index: VectorizeIndex) -> None:
        self.sync = index
        self.name = index.name

    async def insert(self, vectors: Sequence[Vector | Mapping[str, Any]]) -> VectorMutation:
        return await _thread(self.sync.insert, vectors)

    async def upsert(self, vectors: Sequence[Vector | Mapping[str, Any]]) -> VectorMutation:
        return await _thread(self.sync.upsert, vectors)

    async def query(
        self,
        vector: Iterable[float],
        *,
        top_k: int = 5,
        namespace: str | None = None,
        return_values: bool = False,
        return_metadata: ReturnMetadata | bool = "none",
        filter: Mapping[str, Any] | None = None,  # noqa: A002
    ) -> VectorMatches:
        return await _thread(
            functools.partial(
                self.sync.query,
                list(vector),
                top_k=top_k,
                namespace=namespace,
                return_values=return_values,
                return_metadata=return_metadata,
                filter=filter,
            )
        )

    async def query_by_id(
        self,
        id: str,  # noqa: A002
        *,
        top_k: int = 5,
        namespace: str | None = None,
        return_values: bool = False,
        return_metadata: ReturnMetadata | bool = "none",
        filter: Mapping[str, Any] | None = None,  # noqa: A002
    ) -> VectorMatches:
        return await _thread(
            functools.partial(
                self.sync.query_by_id,
                id,
                top_k=top_k,
                namespace=namespace,
                return_values=return_values,
                return_metadata=return_metadata,
                filter=filter,
            )
        )

    async def get_by_ids(self, ids: Sequence[str]) -> list[Vector]:
        return await _thread(self.sync.get_by_ids, ids)

    async def delete_by_ids(self, ids: Sequence[str]) -> VectorMutation:
        return await _thread(self.sync.delete_by_ids, ids)

    async def describe(self) -> VectorIndexInfo:
        return await _thread(self.sync.describe)


class AsyncServiceResponse:
    """The target's answer with an ``async`` body; ``async with`` closes it."""

    def __init__(self, response: ServiceResponse) -> None:
        self.status: int = response.status
        self.headers: Headers = response.headers
        self.body = AsyncBody(response.body)

    async def read(self) -> bytes:
        return await self.body.read()

    async def text(self, encoding: str = "utf-8") -> str:
        return (await self.body.read()).decode(encoding)

    async def json(self) -> Any:
        return jsonlib.loads(await self.body.read())

    async def close(self) -> None:
        await self.body.close()

    async def __aenter__(self) -> AsyncServiceResponse:
        return self

    async def __aexit__(self, *_: object) -> None:
        await self.close()


class AsyncService:
    """A service binding with ``async`` methods; see :class:`opngw.Service`. ``body`` may also be
    an async iterable of byte chunks."""

    def __init__(self, service: Service) -> None:
        self.sync = service
        self.name = service.name

    async def fetch(
        self,
        url: str,
        *,
        method: str = "GET",
        headers: Mapping[str, str] | None = None,
        body: RequestContent | AsyncIterable[bytes] = None,
        json: Any = None,
        length: int | None = None,
    ) -> AsyncServiceResponse:
        response = await _thread(
            functools.partial(
                self.sync.fetch,
                url,
                method=method,
                headers=headers,
                body=_body(body),
                json=json,
                length=length,
            )
        )
        return AsyncServiceResponse(response)


class AsyncEnv:
    """The bindings of an environment with ``async`` methods. Accessors are synchronous (they
    make no call); the bindings they return are async."""

    def __init__(self, env: _env.Env) -> None:
        self.sync = env

    def names(self) -> list[str]:
        return self.sync.names()

    def kind(self, name: str) -> str | None:
        return self.sync.kind(name)

    async def discover(self) -> None:
        await _thread(self.sync.discover)

    def sqlite(self, name: str) -> AsyncSQLite:
        return AsyncSQLite(self.sync.sqlite(name))

    def bucket(self, name: str) -> AsyncBucket:
        return AsyncBucket(self.sync.bucket(name))

    def postgres(self, name: str) -> AsyncPostgres:
        return AsyncPostgres(self.sync.postgres(name))

    def kv(self, name: str) -> AsyncKV:
        return AsyncKV(self.sync.kv(name))

    def queue(self, name: str) -> AsyncQueue:
        return AsyncQueue(self.sync.queue(name))

    def workflow(self, name: str) -> AsyncWorkflowBinding:
        return AsyncWorkflowBinding(self.sync.workflow(name))

    def email(self, name: str) -> AsyncEmailBinding:
        return AsyncEmailBinding(self.sync.email(name))

    def images(self, name: str) -> AsyncImagesBinding:
        return AsyncImagesBinding(self.sync.images(name))

    def vectorize(self, name: str) -> AsyncVectorizeIndex:
        return AsyncVectorizeIndex(self.sync.vectorize(name))

    def browser(self, name: str) -> AsyncBrowser:
        return AsyncBrowser(self.sync.browser(name))

    def stream(self, name: str) -> AsyncStreamBinding:
        return AsyncStreamBinding(self.sync.stream(name))

    def media(self, name: str) -> AsyncMediaBinding:
        return AsyncMediaBinding(self.sync.media(name))

    def analytics_engine(self, name: str) -> AsyncAnalyticsEngineDataset:
        return AsyncAnalyticsEngineDataset.of(self.sync.analytics_engine(name))

    def realtime(self, name: str) -> AsyncRealtimeBinding:
        return AsyncRealtimeBinding(self.sync.realtime(name))

    def service(self, name: str) -> AsyncService:
        return AsyncService(self.sync.service(name))

    def durable_object(self, name: str) -> AsyncDurableObjectNamespace:
        return AsyncDurableObjectNamespace(self.sync.durable_object(name))

    async def aclose(self) -> None:
        self.sync.close()


class AsyncDurableObjectStub:
    """A Durable Object stub with ``async`` calls; see :class:`opngw.DurableObjectStub`."""

    def __init__(self, stub: DurableObjectStub) -> None:
        self.sync = stub
        self.id = stub.id
        self.name = stub.name

    async def call(self, method: str, *args: Any) -> Any:
        return await asyncio.to_thread(self.sync.call, method, *args)

    async def fetch(self, url: str, **kwargs: Any) -> AsyncServiceResponse:
        response = await asyncio.to_thread(functools.partial(self.sync.fetch, url, **kwargs))
        return AsyncServiceResponse(response)

    def __getattr__(self, method: str) -> Any:
        if method.startswith("__"):
            raise AttributeError(method)

        async def call(*args: Any) -> Any:
            return await self.call(method, *args)

        return call


class AsyncDurableObjectNamespace:
    """A Durable Object namespace whose stubs have ``async`` calls; ids are computed at once."""

    def __init__(self, namespace: DurableObjectNamespace) -> None:
        self.sync = namespace
        self.name = namespace.name

    def id_from_name(self, name: str) -> DurableObjectId:
        return self.sync.id_from_name(name)

    def new_unique_id(self, **options: Any) -> DurableObjectId:
        return self.sync.new_unique_id(**options)

    def id_from_string(self, hex_id: str) -> DurableObjectId:
        return self.sync.id_from_string(hex_id)

    def get(self, object_id: DurableObjectId, **options: Any) -> AsyncDurableObjectStub:
        return AsyncDurableObjectStub(self.sync.get(object_id, **options))

    def get_by_name(self, name: str, **options: Any) -> AsyncDurableObjectStub:
        return AsyncDurableObjectStub(self.sync.get_by_name(name, **options))


def from_env(*, timeout: float | None = None) -> AsyncEnv:
    """The environment's bindings (``OPNGW_BINDINGS_URL``, ``OPNGW_BINDINGS``), async."""
    return AsyncEnv(_env.from_env(timeout=timeout))
