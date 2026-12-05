"""Vector indexes (kind ``vectorize``) like Cloudflare Vectorize (opngw ADR-0126 §5–§8).

Insert, upsert, query by vector or by id with namespaces and metadata filters, get and delete by
ids, describe. The bindings proxy keeps the vectors in pgvector in the environment's own
PostgreSQL instance; the SDK checks Vectorize's limits before it sends a call::

    index = env.vectorize("docs")
    index.upsert([Vector("a", embedding, metadata={"genre": "doc"})])
    found = index.query(embedding, top_k=3, filter={"genre": "doc"}, return_metadata="all")
    [(m.id, m.score) for m in found.matches]
"""

from __future__ import annotations

import json
import math
import struct
from collections.abc import Iterable, Mapping, Sequence
from dataclasses import dataclass
from typing import TYPE_CHECKING, Any, Literal
from urllib.parse import quote

from ._errors import UnavailableError, invalid, too_large
from ._http import Call, decode_json, response_error

if TYPE_CHECKING:
    from ._env import BindingConfig, Env

__all__ = [
    "Vector",
    "VectorIndexInfo",
    "VectorMatch",
    "VectorMatches",
    "VectorMutation",
    "VectorizeIndex",
]

#: Most vectors per insert or upsert, ids per get_by_ids or delete_by_ids.
MAX_BATCH = 1000
MAX_IDS = 1000
#: Longest id and namespace, in bytes.
MAX_ID = 64
#: Most values of a vector.
MAX_DIMENSIONS = 1536
#: Largest metadata of a vector, as compact JSON.
MAX_METADATA = 10 << 10
#: Most matches of a query; with values or all metadata; the default.
MAX_TOP_K = 100
MAX_TOP_K_WITH_DATA = 50
DEFAULT_TOP_K = 5

ReturnMetadata = Literal["none", "indexed", "all"]


@dataclass(frozen=True)
class Vector:
    """A vector of an index: :meth:`VectorizeIndex.insert` and ``upsert`` take it,
    :meth:`VectorizeIndex.get_by_ids` returns it."""

    #: 1–64 bytes.
    id: str
    #: 1–1536 finite numbers, as many as the index's dimensions (32-bit floats in the index).
    values: Sequence[float]
    #: At most 64 bytes; partitions the index.
    namespace: str | None = None
    #: A JSON object of at most 10 KiB; queries filter on it.
    metadata: Mapping[str, Any] | None = None


@dataclass(frozen=True)
class VectorMatch:
    """One match of a query."""

    id: str
    #: Vectorize's score: cosine similarity (higher is closer), Euclidean distance or the
    #: negative dot product (lower is closer); NaN where it is no number.
    score: float
    #: With ``return_values``.
    values: list[float] | None = None
    namespace: str | None = None
    #: With ``return_metadata`` ``"indexed"`` or ``"all"``, when the vector has metadata.
    metadata: dict[str, Any] | None = None


@dataclass(frozen=True)
class VectorMatches:
    """What a query found, best first."""

    count: int
    matches: list[VectorMatch]


@dataclass(frozen=True)
class VectorMutation:
    """What insert, upsert and delete_by_ids did."""

    #: The index's mutation counter after the call, as a decimal string.
    mutation_id: str
    #: The vectors written or deleted (insert leaves existing ids out).
    count: int
    ids: list[str]


@dataclass(frozen=True)
class VectorIndexInfo:
    """What :meth:`VectorizeIndex.describe` returns."""

    #: 0 while neither the manifest nor a first write fixed them.
    dimensions: int
    #: ``cosine``, ``euclidean`` or ``dot-product``.
    metric: str
    vector_count: int
    #: The time of the last mutation in Unix milliseconds (0 before any).
    processed_up_to_datetime: int
    processed_up_to_mutation: int


def _dumps(value: Any) -> str:
    return json.dumps(value, separators=(",", ":"), ensure_ascii=False, allow_nan=False)


def _int(value: Any) -> int:
    return value if isinstance(value, int) and not isinstance(value, bool) else 0


def _floats(value: Any) -> list[float] | None:
    if not isinstance(value, list):
        return None
    return [float(v) for v in value if isinstance(v, (int, float)) and not isinstance(v, bool)]


def _metadata(value: Any) -> dict[str, Any] | None:
    return value if isinstance(value, dict) else None


def _vector_of(value: Any) -> Vector:
    v = value if isinstance(value, dict) else {}
    namespace = v.get("namespace")
    return Vector(
        id=str(v.get("id", "")),
        values=_floats(v.get("values")) or [],
        namespace=namespace if isinstance(namespace, str) else None,
        metadata=_metadata(v.get("metadata")),
    )


def _mutation_of(value: Any) -> VectorMutation:
    v = value if isinstance(value, dict) else {}
    ids = v.get("ids")
    return VectorMutation(
        mutation_id=str(v.get("mutationId", "")),
        count=_int(v.get("count")),
        ids=[str(i) for i in ids] if isinstance(ids, list) else [],
    )


class VectorizeIndex:
    """A vector index binding (like a Cloudflare Vectorize binding). Its dimensions, metric and
    metadata indexes are the manifest's; mutations are visible to the next query. Safe for
    concurrent use."""

    def __init__(self, env: Env, name: str, config: BindingConfig) -> None:
        self._env = env
        self.name = name
        self._config = config

    def _url(self, rest: str = "") -> str:
        base = self._env.base_url(self.name, self._config.url)
        return f"{base}/v1/vectorize/{quote(self.name, safe='')}{rest}"

    def _call(self, rest: str, body: dict[str, Any] | None) -> Any:
        if body is None:
            call = Call("GET", self._url(rest), self.name)
        else:
            call = Call("POST", self._url(rest), self.name)
            call.headers = {"Content-Type": "application/json"}
            call.body = _dumps(body).encode()
        response = self._env.http.send(call)
        if response.status >= 300:
            raise response_error(response, call)
        answer = decode_json(response, self.name)
        if not isinstance(answer, dict):
            raise UnavailableError(
                "the answer is not the expected JSON object", code="unavailable", binding=self.name
            )
        return answer

    # --- checks --------------------------------------------------------------------------------

    def _check_id(self, value: Any, what: str) -> str:
        if not isinstance(value, str) or not 1 <= len(value.encode()) <= MAX_ID:
            raise invalid(self.name, f"{what} is 1–64 bytes of text")
        return value

    def _check_namespace(self, value: Any, what: str = "namespace") -> str | None:
        if value is None:
            return None
        if not isinstance(value, str) or len(value.encode()) > MAX_ID:
            raise invalid(self.name, f"{what} is text of at most 64 bytes")
        return value

    def _values(self, values: Iterable[float], what: str) -> list[float]:
        if isinstance(values, (str, bytes)) or not isinstance(values, Iterable):
            raise invalid(self.name, f"{what}: values are a list of numbers")
        out: list[float] = []
        for v in values:
            if isinstance(v, bool):
                raise invalid(self.name, f"{what}: values are finite numbers")
            try:
                f = float(v)
                struct.pack("<f", f)  # a 32-bit float, as the index keeps it
            except (TypeError, ValueError, OverflowError):
                raise invalid(self.name, f"{what}: values are finite numbers") from None
            if not math.isfinite(f):
                raise invalid(self.name, f"{what}: values are finite numbers")
            out.append(f)
        if not 1 <= len(out) <= MAX_DIMENSIONS:
            raise invalid(self.name, f"{what}: 1–{MAX_DIMENSIONS} values")
        return out

    def _ids(self, ids: Sequence[str]) -> list[str]:
        if isinstance(ids, str):
            raise invalid(self.name, "ids is a list of ids")
        if len(ids) > MAX_IDS:
            raise too_large(self.name, f"at most {MAX_IDS} ids per call")
        return [self._check_id(i, "an id") for i in ids]

    def _wire(self, i: int, vector: Vector | Mapping[str, Any]) -> dict[str, Any]:
        what = f"vectors[{i}]"
        id_: Any
        values: Any
        namespace: Any
        metadata: Any
        if isinstance(vector, Vector):
            id_, values, namespace, metadata = (
                vector.id,
                vector.values,
                vector.namespace,
                vector.metadata,
            )
        elif isinstance(vector, Mapping):
            id_, values = vector.get("id"), vector.get("values")
            namespace, metadata = vector.get("namespace"), vector.get("metadata")
        else:
            raise invalid(self.name, f"{what}: a vector is a Vector or a mapping")
        out: dict[str, Any] = {
            "id": self._check_id(id_, f"{what}: id"),
            "values": self._values(values if values is not None else [], what),
        }
        if namespace is not None:
            out["namespace"] = self._check_namespace(namespace, f"{what}: namespace")
        if metadata is not None:
            if not isinstance(metadata, Mapping):
                raise invalid(self.name, f"{what}: metadata is an object")
            try:
                text = _dumps(dict(metadata))
            except (TypeError, ValueError) as error:
                raise invalid(self.name, f"{what}: metadata is not JSON: {error}") from None
            if len(text.encode()) > MAX_METADATA:
                raise invalid(self.name, f"{what}: metadata is at most 10 KiB")
            out["metadata"] = json.loads(text)
        return out

    def _write(self, call: str, vectors: Sequence[Vector | Mapping[str, Any]]) -> VectorMutation:
        if len(vectors) > MAX_BATCH:
            raise too_large(self.name, f"at most {MAX_BATCH} vectors per call")
        wire = [self._wire(i, v) for i, v in enumerate(vectors)]
        return _mutation_of(self._call("/" + call, {"vectors": wire}))

    def _query_body(
        self,
        top_k: int,
        namespace: str | None,
        return_values: bool,
        return_metadata: ReturnMetadata | bool,
        filter: Mapping[str, Any] | None,  # noqa: A002
    ) -> dict[str, Any]:
        if return_metadata is True:
            return_metadata = "all"
        elif return_metadata is False:
            return_metadata = "none"
        if return_metadata not in ("none", "indexed", "all"):
            raise invalid(self.name, "return_metadata is none, indexed or all")
        most = MAX_TOP_K_WITH_DATA if return_values or return_metadata == "all" else MAX_TOP_K
        if isinstance(top_k, bool) or not isinstance(top_k, int) or not 1 <= top_k <= most:
            suffix = " with return_values or return_metadata all" if most < MAX_TOP_K else ""
            raise invalid(self.name, f"top_k is 1–{most}{suffix}")
        body: dict[str, Any] = {"topK": top_k}
        if namespace is not None:
            body["namespace"] = self._check_namespace(namespace)
        if return_values:
            body["returnValues"] = True
        if return_metadata != "none":
            body["returnMetadata"] = return_metadata
        if filter is not None:
            if not isinstance(filter, Mapping):
                raise invalid(self.name, "filter is an object")
            body["filter"] = dict(filter)
        return body

    def _query(self, body: dict[str, Any]) -> VectorMatches:
        answer = self._call("/query", body)
        matches = []
        for m in answer.get("matches") or []:
            if not isinstance(m, dict):
                continue
            score = m.get("score")
            namespace = m.get("namespace")
            matches.append(
                VectorMatch(
                    id=str(m.get("id", "")),
                    score=float(score)
                    if isinstance(score, (int, float)) and not isinstance(score, bool)
                    else math.nan,
                    values=_floats(m.get("values")),
                    namespace=namespace if isinstance(namespace, str) else None,
                    metadata=_metadata(m.get("metadata")),
                )
            )
        return VectorMatches(count=_int(answer.get("count")), matches=matches)

    # --- calls ---------------------------------------------------------------------------------

    def insert(self, vectors: Sequence[Vector | Mapping[str, Any]]) -> VectorMutation:
        """Adds vectors (:class:`Vector`, or mappings with Cloudflare's keys); an id the index
        has already stays unchanged and is not in the answer's ``ids``. Raises
        :class:`InvalidRequestError` (limits, dimensions other than the index's) or
        :class:`TooLargeError` (more than 1000 vectors)."""
        return self._write("insert", vectors)

    def upsert(self, vectors: Sequence[Vector | Mapping[str, Any]]) -> VectorMutation:
        """Adds vectors and replaces those with the same id in full (values, namespace and
        metadata)."""
        return self._write("upsert", vectors)

    def query(
        self,
        vector: Iterable[float],
        *,
        top_k: int = DEFAULT_TOP_K,
        namespace: str | None = None,
        return_values: bool = False,
        return_metadata: ReturnMetadata | bool = "none",
        filter: Mapping[str, Any] | None = None,  # noqa: A002
    ) -> VectorMatches:
        """The vectors closest to ``vector``, best first: in ``namespace`` if given, among those
        whose metadata matches ``filter`` (Vectorize's: ``{"genre": "doc"}``, ``{"year":
        {"$gte": 2000}}``, ``$eq``, ``$ne``, ``$in``, ``$nin``, ``$lt``, ``$lte``, ``$gt``,
        ``$gte``; keys are dot paths). Raises :class:`InvalidRequestError` for a vector of other
        dimensions than the index's or an invalid filter."""
        values = self._values(vector, "vector")
        body = self._query_body(top_k, namespace, return_values, return_metadata, filter)
        body["vector"] = values
        return self._query(body)

    def query_by_id(
        self,
        id: str,  # noqa: A002
        *,
        top_k: int = DEFAULT_TOP_K,
        namespace: str | None = None,
        return_values: bool = False,
        return_metadata: ReturnMetadata | bool = "none",
        filter: Mapping[str, Any] | None = None,  # noqa: A002
    ) -> VectorMatches:
        """Queries with the values of the vector with that id (Vectorize's ``queryById``); an
        unknown id finds nothing."""
        body = self._query_body(top_k, namespace, return_values, return_metadata, filter)
        body["id"] = self._check_id(id, "id")
        return self._query(body)

    def get_by_ids(self, ids: Sequence[str]) -> list[Vector]:
        """The vectors with those ids (values, namespace and all metadata) in the order asked
        for; unknown ids are left out."""
        answer = self._call("/get_by_ids", {"ids": self._ids(ids)})
        return [_vector_of(v) for v in answer.get("vectors") or []]

    def delete_by_ids(self, ids: Sequence[str]) -> VectorMutation:
        """Deletes the vectors with those ids; the answer names those that were there."""
        return _mutation_of(self._call("/delete_by_ids", {"ids": self._ids(ids)}))

    def describe(self) -> VectorIndexInfo:
        """The index's dimensions, metric, vector count and last mutation."""
        answer = self._call("", None)
        return VectorIndexInfo(
            dimensions=_int(answer.get("dimensions")),
            metric=str(answer.get("metric", "")),
            vector_count=_int(answer.get("vectorCount")),
            processed_up_to_datetime=_int(answer.get("processedUpToDatetime")),
            processed_up_to_mutation=_int(answer.get("processedUpToMutation")),
        )

    def __repr__(self) -> str:
        return f"VectorizeIndex({self.name!r})"
