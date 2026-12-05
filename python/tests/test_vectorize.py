"""Vector indexes (kind vectorize, opngw ADR-0126): calls, limits and errors against the fake
proxy, and the dev runtime's index (scores, filters, limits, persistence)."""

from __future__ import annotations

import asyncio
import datetime as dt
import json
import math
import struct
import urllib.error
import urllib.request
from collections.abc import Iterator
from pathlib import Path
from typing import Any, cast

import pytest
from conftest import Answer, FakeProxy, error

import opngw
from opngw import Vector
from opngw.dev import Binding, Clock, Runtime

BINDINGS = {
    "docs": {"kind": "vectorize", "dimensions": 3, "metric": "cosine"},
    "cache": {"kind": "sqlite"},
}


def docs(proxy: FakeProxy) -> opngw.VectorizeIndex:
    return proxy.env(BINDINGS).vectorize("docs")


def test_accessor(proxy: FakeProxy) -> None:
    env = proxy.env(BINDINGS)
    assert env.kind("docs") == "vectorize"
    assert "vectorize" in opngw.KINDS
    with pytest.raises(opngw.WrongKindError):
        env.vectorize("cache")
    with pytest.raises(opngw.BindingNotFoundError):
        env.vectorize("nope")
    assert env.vectorize("docs") is env.vectorize("docs")


def test_writes(proxy: FakeProxy) -> None:
    proxy.on(
        "POST", "/v1/vectorize/docs/", Answer(body={"mutationId": "7", "count": 1, "ids": ["a"]})
    )
    index = docs(proxy)
    m = index.upsert(
        [
            Vector("a", [1, 0.1, 0], namespace="n", metadata={"genre": "doc", "html": "<b>ä"}),
            {"id": "b", "values": (0.0, 1.0, 0.0)},
        ]
    )
    assert m == opngw.VectorMutation("7", 1, ["a"])
    request = proxy.last
    assert (request.method, request.path) == ("POST", "/v1/vectorize/docs/upsert")
    assert request.headers["content-type"] == "application/json"
    assert request.json() == {
        "vectors": [
            {
                "id": "a",
                "values": [1.0, 0.1, 0.0],
                "namespace": "n",
                "metadata": {"genre": "doc", "html": "<b>ä"},
            },
            {"id": "b", "values": [0.0, 1.0, 0.0]},
        ]
    }
    index.insert([Vector("a", [1, 2, 3])])
    assert proxy.last.path == "/v1/vectorize/docs/insert"
    proxy.on(
        "POST",
        "/v1/vectorize/docs/delete_by_ids",
        Answer(body={"mutationId": "8", "count": 0, "ids": []}),
    )
    assert index.delete_by_ids([]) == opngw.VectorMutation("8", 0, [])
    assert proxy.last.json() == {"ids": []}


@pytest.mark.parametrize(
    ("call", "kind"),
    [
        (lambda i: i.insert([Vector("", [1])]), opngw.InvalidRequestError),
        (lambda i: i.insert([Vector("x" * 65, [1])]), opngw.InvalidRequestError),
        (lambda i: i.insert([Vector("ä" * 33, [1])]), opngw.InvalidRequestError),
        (lambda i: i.insert([Vector("a", [])]), opngw.InvalidRequestError),
        (lambda i: i.insert([Vector("a", [0.0] * 1537)]), opngw.InvalidRequestError),
        (lambda i: i.upsert([Vector("a", [math.nan])]), opngw.InvalidRequestError),
        (lambda i: i.upsert([Vector("a", [1e39])]), opngw.InvalidRequestError),
        (lambda i: i.upsert([Vector("a", [True])]), opngw.InvalidRequestError),
        (lambda i: i.upsert([Vector("a", cast(Any, "abc"))]), opngw.InvalidRequestError),
        (lambda i: i.query([math.inf]), opngw.InvalidRequestError),
        (lambda i: i.upsert([Vector("a", [1], namespace="x" * 65)]), opngw.InvalidRequestError),
        (
            lambda i: i.upsert([Vector("a", [1], metadata={"t": "x" * (10 << 10)})]),
            opngw.InvalidRequestError,
        ),
        (
            lambda i: i.upsert([Vector("a", [1], metadata={"t": math.nan})]),
            opngw.InvalidRequestError,
        ),
        (lambda i: i.upsert([Vector("a", [1])] * 1001), opngw.TooLargeError),
        (lambda i: i.get_by_ids(["a"] * 1001), opngw.TooLargeError),
        (lambda i: i.delete_by_ids([""]), opngw.InvalidRequestError),
        (lambda i: i.delete_by_ids("abc"), opngw.InvalidRequestError),
        (lambda i: i.query([1], top_k=0), opngw.InvalidRequestError),
        (lambda i: i.query([1], top_k=101), opngw.InvalidRequestError),
        (lambda i: i.query([1], top_k=51, return_values=True), opngw.InvalidRequestError),
        (lambda i: i.query_by_id("a", top_k=51, return_metadata="all"), opngw.InvalidRequestError),
        (lambda i: i.query_by_id("a", top_k=51, return_metadata=True), opngw.InvalidRequestError),
        (lambda i: i.query([1], return_metadata="some"), opngw.InvalidRequestError),
        (lambda i: i.query_by_id(""), opngw.InvalidRequestError),
        (lambda i: i.query([1], namespace="x" * 65), opngw.InvalidRequestError),
    ],
)
def test_limits(proxy: FakeProxy, call: Any, kind: type[Exception]) -> None:
    with pytest.raises(kind):
        call(docs(proxy))
    assert proxy.requests == []


def test_query(proxy: FakeProxy) -> None:
    answer = {
        "count": 2,
        "matches": [
            {
                "id": "a",
                "score": 0.99,
                "values": [1, 0.10000000149011612, 0],
                "namespace": "n",
                "metadata": {"genre": "doc", "year": 2001},
            },
            {"id": "b", "score": None},
        ],
    }
    proxy.on("POST", "/v1/vectorize/docs/query", Answer(body=answer))
    index = docs(proxy)
    found = index.query(
        [1, 0, 0],
        top_k=2,
        namespace="n",
        return_values=True,
        return_metadata="all",
        filter={"genre": "doc", "year": {"$gte": 2000}},
    )
    assert found.count == 2
    a, b = found.matches
    assert (a.id, a.score, a.namespace) == ("a", 0.99, "n")
    assert a.values == [1.0, 0.10000000149011612, 0.0]
    assert a.metadata == {"genre": "doc", "year": 2001}
    assert b.id == "b"
    assert math.isnan(b.score)
    assert (b.values, b.namespace, b.metadata) == (None, None, None)
    assert proxy.last.json() == {
        "vector": [1.0, 0.0, 0.0],
        "topK": 2,
        "namespace": "n",
        "returnValues": True,
        "returnMetadata": "all",
        "filter": {"genre": "doc", "year": {"$gte": 2000}},
    }
    index.query_by_id("a")
    assert proxy.last.json() == {"id": "a", "topK": 5}
    index.query([1, 0, 0], top_k=51, return_metadata="indexed")
    assert proxy.last.json()["returnMetadata"] == "indexed"


def test_get_and_describe(proxy: FakeProxy) -> None:
    proxy.on(
        "POST",
        "/v1/vectorize/docs/get_by_ids",
        Answer(
            body={
                "vectors": [
                    {"id": "b", "values": [0, 1, 0]},
                    {"id": "a", "values": [1, 0, 0], "namespace": "n", "metadata": {"g": 1}},
                ]
            }
        ),
    )
    proxy.on(
        "GET",
        "/v1/vectorize/docs",
        Answer(
            body={
                "dimensions": 3,
                "metric": "cosine",
                "vectorCount": 2,
                "processedUpToDatetime": 1764928800000,
                "processedUpToMutation": 8,
            }
        ),
    )
    index = docs(proxy)
    assert index.get_by_ids(["b", "a", "c"]) == [
        Vector("b", [0.0, 1.0, 0.0]),
        Vector("a", [1.0, 0.0, 0.0], namespace="n", metadata={"g": 1}),
    ]
    assert proxy.last.json() == {"ids": ["b", "a", "c"]}
    assert index.describe() == opngw.VectorIndexInfo(3, "cosine", 2, 1764928800000, 8)
    assert (proxy.last.method, proxy.last.path) == ("GET", "/v1/vectorize/docs")


def test_errors(proxy: FakeProxy) -> None:
    proxy.on(
        "POST", "/v1/vectorize/docs/query", error(400, "invalid", "the index has 3 dimensions")
    )
    proxy.on("POST", "/v1/vectorize/docs/insert", error(413, "too_large"))
    proxy.on("GET", "/v1/vectorize/docs", error(502, "unavailable"))
    index = docs(proxy)
    with pytest.raises(opngw.InvalidRequestError) as raised:
        index.query([1, 2])
    assert (raised.value.status, raised.value.binding) == (400, "docs")
    with pytest.raises(opngw.TooLargeError):
        index.insert([Vector("a", [1])])
    with pytest.raises(opngw.UnavailableError):
        index.describe()


def test_async(proxy: FakeProxy) -> None:
    proxy.on(
        "POST", "/v1/vectorize/docs/", Answer(body={"mutationId": "1", "count": 1, "ids": ["a"]})
    )
    proxy.on("POST", "/v1/vectorize/docs/query", Answer(body={"count": 0, "matches": []}))
    proxy.on("POST", "/v1/vectorize/docs/get_by_ids", Answer(body={"vectors": []}))
    proxy.on("GET", "/v1/vectorize/docs", Answer(body={"dimensions": 3, "metric": "cosine"}))
    aenv = proxy.env(BINDINGS).aio

    async def main() -> None:
        index = aenv.vectorize("docs")
        assert (await index.upsert([Vector("a", [1, 2, 3])])).ids == ["a"]
        assert (await index.insert([Vector("a", [1, 2, 3])])).count == 1
        assert (await index.query([1, 2, 3], top_k=3, filter={"g": 1})).matches == []
        assert proxy.last.json()["topK"] == 3
        assert (await index.query_by_id("a", namespace="n")).count == 0
        assert await index.get_by_ids(["a"]) == []
        assert (await index.delete_by_ids(["a"])).mutation_id == "1"
        assert (await index.describe()).dimensions == 3

    asyncio.run(main())


# --- the dev runtime --------------------------------------------------------------------------

FIXTURE = [
    Vector(
        "a",
        [1, 0, 0],
        namespace="x",
        metadata={
            "genre": "doc",
            "year": 1999,
            "tags": ["t1", "t2"],
            "nested": {"k": "v"},
            "flag": True,
        },
    ),
    Vector("b", [0.9, 0.1, 0], metadata={"genre": "news", "year": 2005, "score": None}),
    Vector("c", [0, 1, 0], namespace="y", metadata={"genre": "Doc", "year": "2001"}),
    Vector("d", [0, 0, 1]),
    Vector("e", [-1, 0, 0], metadata={"genre": "doc", "year": 2010.5}),
]


def f32(x: float) -> float:
    return float(struct.unpack("<f", struct.pack("<f", x))[0])


@pytest.fixture
def clock() -> Clock:
    return Clock(dt.datetime(2026, 12, 5, 10, 0, tzinfo=dt.timezone.utc))


def index_of(binding: Binding, clock: Clock | None = None) -> Iterator[opngw.VectorizeIndex]:
    with Runtime(bindings={"vectors": binding}, clock=clock) as dev:
        index = dev.env().vectorize("vectors")
        index.upsert(FIXTURE)
        yield index


def ids(found: opngw.VectorMatches) -> str:
    return ",".join(m.id for m in found.matches)


@pytest.mark.parametrize(
    ("metric", "scores"),
    [
        ("cosine", [1, f32(0.9) / math.hypot(f32(0.9), f32(0.1)), 0, 0, -1]),
        ("euclidean", [0, math.hypot(f32(0.1), f32(0.1)), math.sqrt(2), math.sqrt(2), 2]),
        ("dot-product", [-1, -f32(0.9), 0, 0, 1]),
    ],
)
def test_dev_scores(metric: str, scores: list[float]) -> None:
    for index in index_of(Binding("vectorize", metric=metric)):
        found = index.query([1, 0, 0], top_k=10)
        assert ids(found) == "a,b,c,d,e"
        assert found.count == 5
        for match, score in zip(found.matches, scores, strict=True):
            assert match.score == pytest.approx(score, abs=1e-6)
            assert match.values is None
            assert match.metadata is None
        info = index.describe()
        assert (info.metric, info.dimensions, info.vector_count) == (metric, 3, 5)
        assert info.processed_up_to_mutation == 1


@pytest.mark.parametrize(
    ("spec", "want"),
    [
        ({"genre": "doc"}, "a,e"),
        ({"genre": {"$eq": "doc"}}, "a,e"),
        ({"genre": {"$ne": "doc"}}, "b,c,d"),
        ({"genre": {"$in": ["doc", "news"]}}, "a,b,e"),
        ({"genre": {"$nin": ["doc", "news"]}}, "c,d"),
        ({"genre": {"$in": []}}, ""),
        ({"genre": {"$nin": []}}, "a,b,c,d,e"),
        ({"genre": {"$in": ["news", None]}}, "b,d"),
        ({"genre": {"$nin": ["news", None]}}, "a,c,e"),
        ({"genre": None}, "d"),
        ({"genre": {"$ne": None}}, "a,b,c,e"),
        ({"score": None}, "a,b,c,d,e"),
        ({"score": {"$ne": None}}, ""),
        ({"year": {"$gte": 2000}}, "b,e"),
        ({"year": {"$gte": "2000"}}, "c"),
        ({"year": {"$gt": 1999, "$lt": 2010}}, "b"),
        ({"year": {"$lte": 1999}}, "a"),
        ({"year": 1999.0}, "a"),
        ({"year": 1999, "genre": "doc"}, "a"),
        ({"nested.k": "v"}, "a"),
        ({"nested.k": {"$ne": "v"}}, "b,c,d,e"),
        ({"tags.0": "t1"}, "a"),
        ({"tags.-1": "t2"}, "a"),
        ({"flag": True}, "a"),
        ({"flag": 1}, ""),
        ({"genre": {"$lt": "doc"}}, "c"),
    ],
)
def test_dev_filters(spec: dict[str, Any], want: str) -> None:
    for index in index_of(Binding("vectorize", dimensions=3)):
        found = index.query([1, 0, 0], top_k=10, filter=spec)
        assert ",".join(sorted(m.id for m in found.matches)) == want


@pytest.mark.parametrize(
    "spec",
    [
        {},
        {"genre": {}},
        {"genre": {"$eq": "a", "$ne": "b"}},
        {"genre": {"$in": ["a"], "$gt": "b"}},
        {"year": {"$gt": 1, "$gte": 2}},
        {"year": {"$lt": 1, "$lte": 2}},
        {"genre": {"$foo": 1}},
        {"genre": {"plain": 1}},
        {"$genre": 1},
        {"a..b": 1},
        {"a|b": 1},
        {"genre": {"$in": "doc"}},
        {"genre": {"$in": [["doc"]]}},
        {"genre": {"$lt": True}},
        {"genre": ["doc"]},
        {"genre": {"$eq": {"a": 1}}},
        {"genre": "x" * 2048},
    ],
)
def test_dev_invalid_filters(spec: dict[str, Any]) -> None:
    for index in index_of(Binding("vectorize")):
        with pytest.raises(opngw.InvalidRequestError):
            index.query([1, 0, 0], filter=spec)


def test_dev_query_options() -> None:
    long = "a" * 63 + "é"
    binding = Binding(
        "vectorize",
        metadata_indexes={
            "genre": "string",
            "nested.k": "string",
            "long": "string",
            "missing": "number",
        },
    )
    for index in index_of(binding):
        index.upsert([Vector("f", [0, 1, 1], metadata={"genre": "x", "long": long, "other": 1})])
        found = index.query(
            [1, 0, 0], top_k=2, namespace="y", return_values=True, return_metadata="all"
        )
        assert ids(found) == "c"
        assert found.matches[0].namespace == "y"
        assert found.matches[0].values == [0, 1, 0]
        assert found.matches[0].metadata == {"genre": "Doc", "year": "2001"}
        found = index.query([0, 1, 1], top_k=1, return_metadata="indexed")
        assert found.matches[0].metadata == {"genre": "x", "long": "a" * 63}
        found = index.query([1, 0, 0], top_k=1, return_metadata="indexed")
        assert found.matches[0].metadata == {"genre": "doc", "nested": {"k": "v"}}
        found = index.query([0, 0, 1], top_k=1, return_metadata=True)
        assert ids(found) == "d"
        assert found.matches[0].metadata is None
        found = index.query_by_id("c", top_k=2)
        assert ids(found) == "c,f"
        assert found.matches[0].score == pytest.approx(1)
        assert index.query_by_id("zz").count == 0
        assert index.query([1, 0, 0]).count == 5
        with pytest.raises(opngw.InvalidRequestError):
            index.query([1, 0])


def test_dev_writes_and_reads(clock: Clock) -> None:
    for index in index_of(Binding("vectorize"), clock):
        m = index.insert([Vector("a", [0, 0, 1]), Vector("g", [1, 1, 0]), Vector("g", [0, 1, 1])])
        assert m == opngw.VectorMutation("2", 1, ["g"])
        m = index.upsert([Vector("a", [0, 0, 2]), Vector("h", [1, 1, 0]), Vector("h", [0, 1, 2])])
        assert m == opngw.VectorMutation("3", 2, ["a", "h"])
        assert index.get_by_ids(["h", "zz", "a", "g", "h"]) == [
            Vector("h", [0, 1, 2]),
            Vector("a", [0, 0, 2]),
            Vector("g", [1, 1, 0]),
        ]
        (c,) = index.get_by_ids(["c"])
        assert (c.namespace, c.metadata) == ("y", {"genre": "Doc", "year": "2001"})
        assert index.delete_by_ids(["zz", "h", "g", "h"]) == opngw.VectorMutation(
            "4", 2, ["h", "g"]
        )
        info = index.describe()
        assert (info.vector_count, info.processed_up_to_mutation) == (5, 4)
        assert info.processed_up_to_datetime == clock.ms()
        with pytest.raises(opngw.InvalidRequestError):
            index.upsert([Vector("x", [1, 2])])
        with pytest.raises(opngw.InvalidRequestError):
            index.upsert([Vector("x", [1, 2, 3]), Vector("y", [1, 2, 3, 4])])


def test_dev_dimensions() -> None:
    bindings = {
        "open": Binding("vectorize"),
        "fixed": Binding("vectorize", dimensions=4, metric="euclidean"),
    }
    with Runtime(bindings=bindings) as dev:
        env = dev.env()
        open_ = env.vectorize("open")
        assert open_.query([1, 2]).count == 0
        assert open_.get_by_ids(["a"]) == []
        assert open_.describe() == opngw.VectorIndexInfo(0, "cosine", 0, 0, 0)
        assert open_.delete_by_ids(["a"]) == opngw.VectorMutation("1", 0, [])
        assert open_.upsert([]).mutation_id == "2"
        open_.upsert([Vector("a", [1, 2])])
        assert open_.describe().dimensions == 2
        fixed = env.vectorize("fixed")
        assert (fixed.describe().dimensions, fixed.describe().metric) == (4, "euclidean")
        with pytest.raises(opngw.InvalidRequestError):
            fixed.query([1, 2, 3])
        with pytest.raises(opngw.InvalidRequestError):
            fixed.insert([Vector("a", [1, 2, 3])])
    for bad in (
        Binding("vectorize", metric="manhattan"),
        Binding("vectorize", dimensions=1537),
        Binding("vectorize", metadata_indexes={"genre": "date"}),
    ):
        with pytest.raises(ValueError, match="binding v"):
            Runtime(bindings={"v": bad})


def test_dev_persists(tmp_path: Path) -> None:
    bindings = {"vectors": Binding("vectorize", metric="dot-product")}
    with Runtime(bindings=bindings, dir=str(tmp_path)) as dev:
        dev.env().vectorize("vectors").upsert(FIXTURE)
        assert json.loads(dev.bindings_json())["vectors"] == {
            "kind": "vectorize",
            "dimensions": None,
            "metric": "dot-product",
        }
    with Runtime(bindings=bindings, dir=str(tmp_path)) as dev:
        index = dev.env().vectorize("vectors")
        info = index.describe()
        assert (info.vector_count, info.dimensions, info.processed_up_to_mutation) == (5, 3, 1)
        found = index.query([1, 0, 0], top_k=1, return_metadata="all")
        assert ids(found) == "a"
        assert (found.matches[0].metadata or {})["year"] == 1999
    changed = {"vectors": Binding("vectorize", dimensions=5)}
    with (
        Runtime(bindings=changed, dir=str(tmp_path)) as dev,
        pytest.raises(opngw.InvalidRequestError),
    ):
        dev.env().vectorize("vectors").describe()


def post(url: str, body: bytes) -> tuple[int, str, Any]:
    request = urllib.request.Request(url, data=body, method="POST")
    request.add_header("content-type", "application/json")
    try:
        with urllib.request.urlopen(request) as response:
            return response.status, "", json.loads(response.read())
    except urllib.error.HTTPError as e:
        return e.code, e.headers.get("x-opngw-error") or "", None


def test_dev_rpc() -> None:
    with Runtime(bindings={"vectors": Binding("vectorize")}) as dev:
        dev.env().vectorize("vectors").upsert(FIXTURE)
        base = dev.url + "/v1/vectorize/vectors/"
        many = [{"id": f"v{i}", "values": [1, 2, 3]} for i in range(1001)]
        many_ids = json.dumps({"ids": ["a"] * 1001}).encode()
        for call, body, status, code in [
            ("upsert", json.dumps({"vectors": many}).encode(), 413, "too_large"),
            ("get_by_ids", many_ids, 413, "too_large"),
            ("delete_by_ids", many_ids, 413, "too_large"),
            ("upsert", b'{"vectors":[{"id":"a","values":[1,2,3],"extra":1}]}', 400, "invalid"),
            ("upsert", b'{"vectors":[{"id":"a","values":[1,2,3],"metadata":[1]}]}', 400, "invalid"),
            ("upsert", b'{"vectors":[{"id":"a","values":[1,"2",3]}]}', 400, "invalid"),
            ("upsert", b'{"vectors":[{"id":"a","values":[1,2,1e39]}]}', 400, "invalid"),
            ("upsert", b'{"vectors":[{"id":"a","values":[1,2,NaN]}]}', 400, "invalid"),
            ("upsert", b'{"vectors":{}}', 400, "invalid"),
            ("upsert", b"nope", 400, "invalid"),
            ("query", b'{"vector":[1,0,0],"topK":51,"returnValues":true}', 400, "invalid"),
            ("query", b'{"vector":[1,0,0],"topK":51,"returnMetadata":true}', 400, "invalid"),
            ("query", b'{"vector":[1,0,0],"topK":101}', 400, "invalid"),
            ("query", b'{"vector":[1,0,0],"topK":0}', 400, "invalid"),
            ("query", b'{"vector":[1,0,0],"topK":2.0}', 400, "invalid"),
            ("query", b'{"vector":[1,0,0],"id":"a"}', 400, "invalid"),
            ("query", b"{}", 400, "invalid"),
            ("query", b'{"vector":[1,0,0],"other":1}', 400, "invalid"),
            ("nope", b"{}", 404, "unknown_call"),
        ]:
            got = post(base + call, body)
            assert got[:2] == (status, code), (call, body[:60])
        status, _, out = post(
            base + "query", b'{"vector":[1,0,0],"topK":51,"returnMetadata":"indexed"}'
        )
        assert (status, out["count"]) == (200, 5)
        _, _, out = post(
            base + "query", b'{"vector":[1,0,0],"topK":1,"returnMetadata":true,"returnValues":true}'
        )
        match = out["matches"][0]
        assert (match["metadata"]["genre"], len(match["values"]), match["namespace"]) == (
            "doc",
            3,
            "x",
        )
        with pytest.raises(urllib.error.HTTPError) as raised:
            urllib.request.urlopen(base + "query")
        assert (raised.value.code, raised.value.headers["allow"]) == (405, "POST")
        assert post(dev.url + "/v1/vectorize/vectors", b"{}")[:2] == (405, "method_not_allowed")
