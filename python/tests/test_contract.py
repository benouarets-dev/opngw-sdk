"""Contract tests against a real bindings proxy: opngw-agent's test-only RPC server
(scripts/bindings-rpc-test-server.sh there) in front of a real storage node and database node.

Set OPNGW_SDK_TEST_RPC_URL (e.g. http://127.0.0.1:7787); skipped otherwise. The server's
bindings: files (bucket), cache (SQLite), gone (SQLite without a database), db (PostgreSQL),
payments (a service binding to an echo server), down (a service binding without a target),
config (a KV namespace), jobs and jobs-dlq (queues), checkout (a workflow binding to a stand-in
of the control plane, whose status answers carry the params and events as the output); in some
setups also mail (an email binding) and vectors (a vector index: 3 dimensions, cosine, a metadata
index on genre).
"""

from __future__ import annotations

import asyncio
import datetime as dt
import json
import os
import re
import time
import urllib.error
import urllib.request
from collections.abc import Iterator
from typing import Any

import pytest

import opngw

URL = os.environ.get("OPNGW_SDK_TEST_RPC_URL", "")
pytestmark = pytest.mark.skipif(not URL, reason="OPNGW_SDK_TEST_RPC_URL is not set")
RUN = f"py-{time.time_ns()}"


def contract_env(extra: dict[str, Any] | None = None) -> opngw.Env:
    env = opngw.Env(url=URL, environ={}, bindings=extra)
    env.discover()
    return env


def raw(method: str, path: str, body: bytes | None = None) -> tuple[int, str]:
    request = urllib.request.Request(URL + path, data=body, method=method)
    try:
        with urllib.request.urlopen(request) as response:
            return response.status, response.headers.get("x-opngw-error") or ""
    except urllib.error.HTTPError as error:
        return error.code, error.headers.get("x-opngw-error") or ""


def repeat(byte: int, size: int, chunk: int = 1 << 20) -> Iterator[bytes]:
    while size > 0:
        n = min(chunk, size)
        yield bytes([byte]) * n
        size -= n


def test_discovery_and_calls() -> None:
    # mail (an email binding), vectors (a vector index), images, browser, stream and media are
    # there in some setups only.
    optional = ("mail", "vectors", "images", "browser", "stream", "media")
    assert [n for n in contract_env().names() if n not in optional] == [
        "archive", "cache", "checkout", "config", "db", "down", "files", "gone", "jobs",
        "jobs-dlq", "payments",
    ]  # fmt: skip
    for method, path, code, status in [
        ("GET", "/v1/nope", "unknown_call", 404),
        ("POST", "/v1/bindings", "method_not_allowed", 405),
        ("PATCH", "/v1/buckets/files/objects/x", "method_not_allowed", 405),
        ("GET", "/v1/sqlite/cache/query", "method_not_allowed", 405),
        ("HEAD", "/v1/buckets/nope/objects/x", "binding_not_found", 404),
        ("HEAD", f"/v1/buckets/files/objects/{RUN}-missing", "object_not_found", 404),
    ]:
        assert raw(method, path) == (status, code), (method, path)


def test_bucket_versions() -> None:
    """A bucket with versioning (opngw ADR-0107): ids, reads, deletes and markers by version,
    the listing by key with a cursor; an unversioned bucket lists "null"."""
    env = contract_env()
    archive = env.bucket("archive")
    key = f"{RUN}/versions/doc"
    v1 = archive.put(key, "one")
    v2 = archive.put(key, "two")
    assert v1.version_id
    assert v2.version_id
    assert v1.version_id != v2.version_id
    assert archive.head(key).version_id == v2.version_id
    with archive.get(key, version_id=v1.version_id) as old:
        assert old.read() == b"one"
        assert old.version_id == v1.version_id
    with pytest.raises(opngw.ObjectNotFoundError):
        archive.head(key, version_id="no-such-version")
    archive.put(f"{RUN}/versions/other", "x")
    archive.delete(key)
    with pytest.raises(opngw.ObjectNotFoundError):
        archive.head(key)
    page = archive.list_versions(prefix=f"{RUN}/versions/", limit=1)
    assert page.truncated
    assert page.cursor
    assert [(v.delete_marker, v.latest) for v in page.versions] == [
        (True, True),
        (False, False),
        (False, False),
    ]
    assert [v.version_id for v in page.versions[1:]] == [v2.version_id, v1.version_id]
    marker = page.versions[0].version_id
    with pytest.raises(opngw.ObjectNotFoundError):
        archive.head(key, version_id=marker)
    rest = archive.list_versions(prefix=f"{RUN}/versions/", cursor=page.cursor)
    assert [v.key for v in rest.versions] == [f"{RUN}/versions/other"]
    assert not rest.truncated
    archive.delete_version(key, marker)
    assert archive.head(key).version_id == v2.version_id
    archive.delete_version(key, v1.version_id)
    with pytest.raises(opngw.ObjectNotFoundError):
        archive.get(key, version_id=v1.version_id)
    files = env.bucket("files")
    assert files.put(f"{RUN}/plain", "p").version_id is None
    assert [v.version_id for v in files.list_versions(prefix=f"{RUN}/plain").versions] == ["null"]


def test_bucket_versions_async() -> None:
    async def main() -> None:
        env = opngw.Env(url=URL, environ={}).aio
        await env.discover()
        archive = env.bucket("archive")
        key = f"{RUN}/versions/async"
        first = await archive.put(key, "one")
        await archive.put(key, "two")
        old = await archive.get(key, version_id=first.version_id)
        assert await old.read() == b"one"
        await old.close()
        page = await archive.list_versions(prefix=key)
        assert len(page.versions) == 2
        await archive.delete_version(key, first.version_id or "")
        with pytest.raises(opngw.ObjectNotFoundError):
            await archive.head(key, version_id=first.version_id)

    asyncio.run(main())


def test_sqlite() -> None:
    env = contract_env({"nope": {"kind": "sqlite"}})
    db = env.sqlite("cache")
    table = "t_" + RUN.replace("-", "_")
    db.exec(f"CREATE TABLE {table} (id INTEGER PRIMARY KEY, big INTEGER, flag INTEGER, "
            "data BLOB, r REAL, t TEXT)")  # fmt: skip
    try:
        meta = (
            db.prepare(f"INSERT INTO {table} (id, big, flag, data, r, t) VALUES (?, ?, ?, ?, ?, ?)")
            .bind(2**63 - 1, -(2**63), True, b"\x00\xff", 3.0, "zwölf")
            .run()
            .meta
        )
        assert meta.changes == 1
        assert meta.last_row_id == 2**63 - 1
        row = db.prepare(f"SELECT id, big, flag, data, r, typeof(r) AS tr, t FROM {table}").first()
        assert row == {
            "id": "9223372036854775807",
            "big": "-9223372036854775808",
            "flag": 1,
            "data": b"\x00\xff",
            "r": 3.0,
            "tr": "real",
            "t": "zwölf",
        }
        assert row.get_int("id") == 2**63 - 1
        assert row.get_int("big") == -(2**63)
        with pytest.raises(opngw.SQLiteError) as sql:
            db.prepare("SELECT * FROM missing_table").all()
        assert sql.value.code == "sql"
        with pytest.raises(opngw.SQLiteError):
            db.batch([db.prepare(f"INSERT INTO {table} (id) VALUES (1)"),
                      db.prepare("INSERT INTO nowhere VALUES (1)")])  # fmt: skip
        assert db.prepare(f"SELECT count(*) AS n FROM {table}").first("n") == 1
        # Sessions (opngw ADR-0125): servers before read replicas send no bookmark.
        session = db.with_session(opngw.FIRST_PRIMARY)
        assert session.prepare(f"SELECT count(*) AS n FROM {table}").first("n") == 1
        if session.bookmark is not None:
            assert re.fullmatch(r"[0-9a-f]{16}-[0-9a-f]{16}", session.bookmark)
        results = db.batch([db.prepare(f"INSERT INTO {table} (id) VALUES (?)").bind(1),
                            db.prepare(f"SELECT id FROM {table} ORDER BY id")])  # fmt: skip
        assert results[1].rows == [(1,), ("9223372036854775807",)]
    finally:
        db.exec(f"DROP TABLE {table}")
    with pytest.raises(opngw.BindingNotFoundError):
        env.sqlite("nope").prepare("SELECT 1").all()
    with pytest.raises(opngw.UnavailableError):
        env.sqlite("gone").prepare("SELECT 1").all()
    with pytest.raises(opngw.WrongKindError):
        contract_env({"files": {"kind": "sqlite"}}).sqlite("files").prepare("SELECT 1").all()


def test_bucket() -> None:
    env = contract_env({"nobucket": {"kind": "bucket"}})
    files = env.bucket("files")

    def key(k: str) -> str:
        return f"{RUN}/{k}"

    meta = opngw.HTTPMetadata(
        content_type="text/plain; charset=utf-8",
        content_language="de",
        content_disposition='attachment; filename="a.txt"',
        cache_control="max-age=60",
    )
    put = files.put(key("a.txt"), "hello world", http_metadata=meta,
                    custom_metadata={"Owner": "ada", "trace-id": "1 2 3"})  # fmt: skip
    assert (put.size, put.key) == (11, key("a.txt"))
    with files.get(key("a.txt")) as got:
        assert got.read() == b"hello world"
    assert got.etag == put.etag
    assert got.http_metadata == meta
    assert got.custom_metadata == {"owner": "ada", "trace-id": "1 2 3"}
    assert got.uploaded is not None
    assert dt.datetime.now(dt.timezone.utc) - got.uploaded < dt.timedelta(minutes=10)
    head = files.head(key("a.txt"))
    assert (head.size, head.http_metadata) == (11, meta)
    with files.get(key("a.txt"), range=opngw.Range(offset=6)) as part:
        assert part.read() == b"world"
    assert (part.size, part.range) == (11, opngw.ObjectRange(6, 5))
    with pytest.raises(opngw.RangeNotSatisfiableError) as unsatisfiable:
        files.get(key("a.txt"), range=opngw.Range(offset=50, length=2))
    assert (unsatisfiable.value.size, unsatisfiable.value.status) == (11, 416)

    # Conditions.
    with pytest.raises(opngw.PreconditionFailedError):
        files.get(key("a.txt"), if_match="nope")
    with pytest.raises(opngw.NotModifiedError):
        files.get(key("a.txt"), if_none_match=put.etag)
    files.get(key("a.txt"), if_match=put.http_etag, if_none_match="old").close()
    at = head.uploaded
    assert at is not None
    second = dt.timedelta(seconds=1)
    files.get(key("a.txt"), uploaded_before=at).close()
    with pytest.raises(opngw.PreconditionFailedError):
        files.get(key("a.txt"), uploaded_before=at - second)
    files.get(key("a.txt"), uploaded_after=at - second).close()
    with pytest.raises(opngw.NotModifiedError):
        files.get(key("a.txt"), uploaded_after=at)
    for conditions in (
        {"if_none_match": "*"},
        {"if_match": "other"},
        {"if_none_match": put.etag},
        {"uploaded_before": at - second},
        {"uploaded_after": at},
    ):
        with pytest.raises(opngw.PreconditionFailedError):
            files.put(key("a.txt"), b"v2", **conditions)
    with pytest.raises(opngw.PreconditionFailedError):
        files.put(key("none"), b"x", if_match="*")
    cond = files.put(key("cond"), b"v1", if_none_match="*")
    with pytest.raises(opngw.PreconditionFailedError):
        files.put(key("cond"), repeat(1, 9 << 20), if_match="stale")
    big = files.put(key("cond"), repeat(1, 9 << 20), if_match=cond.etag)
    assert big.etag.endswith("-2")

    # Metadata limits.
    files.put(key("m1"), b"x", custom_metadata={"a": "x" * 1024, "b": "y" * 1022})
    with pytest.raises(opngw.TooLargeError):
        files.put(key("m2"), b"x", custom_metadata={"a": "x" * 1024, "b": "y" * 1023})
    with pytest.raises(opngw.InvalidRequestError):
        files.put(key("m3"), b"x", custom_metadata={"a": "ü"})

    # Keys.
    keys = ["ü/ß €.txt", "a b+c%20d?e#f&g=h", "a/./b", "x/../y", "../up", "trail/", "a//b",
            "(1)!*'~", "k" * (1024 - len(RUN) - 1)]  # fmt: skip
    for k in keys:
        files.put(key(k), k)
        with files.get(key(k)) as obj:
            assert obj.text() == k, k
    listed = [o.key for o in files.list_all(prefix=RUN + "/", limit=3)]
    for k in keys:
        assert key(k) in listed
    with pytest.raises(opngw.InvalidRequestError):
        files.put(key("k" * 1024), b"x")

    # Folders, a streamed body in parts, delete.
    for k in ("dir/one", "dir/sub/two"):
        files.put(key(k), k)
    page = files.list(prefix=key("dir/"), delimiter="/")
    assert [o.key for o in page.objects] == [key("dir/one")]
    assert page.delimited_prefixes == [key("dir/sub/")]
    assert (page.truncated, page.cursor) == (False, None)
    stream = files.put(key("big.bin"), repeat(9, 9 << 20))
    assert stream.size == 9 << 20
    assert stream.etag.endswith("-2")
    with files.get(key("big.bin"), range=opngw.Range(suffix=4)) as tail:
        assert tail.read() == b"\x09" * 4
    files.delete(key("dir/one"), key("never"))
    with pytest.raises(opngw.ObjectNotFoundError) as gone:
        files.get(key("dir/one"))
    assert gone.value.code == "object_not_found"
    with pytest.raises(opngw.ObjectNotFoundError):
        files.head(key("dir/one"))

    missing = env.bucket("nobucket")
    with pytest.raises(opngw.BindingNotFoundError):
        missing.get("x")
    with pytest.raises(opngw.BindingNotFoundError):
        missing.head("x")
    with pytest.raises(opngw.BindingNotFoundError):
        missing.put("x", b"y")
    with pytest.raises(opngw.BindingNotFoundError):
        missing.delete("x")
    with pytest.raises(opngw.BindingNotFoundError):
        missing.list()


def test_postgres_accessor() -> None:
    db = contract_env().postgres("db")
    app = db.info()
    assert app == opngw.ConnInfo(
        connection_string="postgres://shop_app:app%20p%40ss%2Fword@db:5432/shop?sslmode=disable",
        host="db",
        port=5432,
        database="shop",
        user="shop_app",
        password="app p@ss/word",
    )
    owner = db.info("owner")
    assert (owner.user, owner.password) == ("shop_owner", "owner-secret")
    parsed = opngw.parse_connection_string(owner.connection_string)
    assert (parsed.user, parsed.password) == ("shop_owner", "owner-secret")
    with urllib.request.urlopen(URL + "/v1/postgres/db?role=app") as response:
        answer = json.load(response)
    proxy = opngw.parse_connection_string(answer["connection_string"])
    assert (proxy.user, proxy.password, proxy.database) == ("shop_app", "app p@ss/word", "shop")


def test_service() -> None:
    env = contract_env()
    payments = env.service("payments")
    with payments.fetch(
        "http://payments/charges/7?currency=EUR",
        method="POST",
        body="7 EUR",
        headers={"content-type": "text/plain", "x-opngw-caller": "forged/production"},
    ) as res:
        echo = res.json()
    assert res.status == 200
    assert res.headers["x-echo"] == "1"
    for k, v in {"method": "POST", "path": "/charges/7", "query": "currency=EUR", "host": "api",
                 "caller": "a/production", "content_type": "text/plain",
                 "body": "7 EUR"}.items():  # fmt: skip
        assert echo[k] == v, k
    assert payments.fetch("http://payments/status/418").status == 418
    upload = payments.fetch("http://payments/upload", method="PUT", body=repeat(97, 3 << 20))
    assert upload.json()["size"] == 3 << 20
    with pytest.raises(opngw.UnavailableError):
        env.service("down").fetch("http://down/")
    with pytest.raises(opngw.WrongKindError):
        env.service("files")


def test_kv() -> None:
    config = contract_env().kv("config")

    def k(name: str) -> str:
        return f"{RUN}/{name}"

    with pytest.raises(opngw.KeyNotFoundError):
        config.get(k("nothing"))
    config.put(k("user/1 ä"), b"\x00\x01\xff", expiration_ttl=3600, metadata={"plan": "proé"})
    value = config.get(k("user/1 ä"))
    assert value.value == b"\x00\x01\xff"
    assert value.metadata == {"plan": "proé"}
    assert value.expiration is not None
    assert value.expiration > dt.datetime.now(dt.timezone.utc)
    for name in ("user/2", "user/3"):
        config.put(k(name), name)
    first = config.list(prefix=k("user/"), limit=2)
    assert not first.list_complete
    assert [key.name for key in first.keys] == [k("user/1 ä"), k("user/2")]
    assert first.keys[0].metadata == {"plan": "proé"}
    rest = config.list(prefix=k("user/"), cursor=first.cursor)
    assert (rest.list_complete, rest.cursor) == (True, None)
    assert [key.name for key in rest.keys] == [k("user/3")]
    config.delete(k("user/3"))
    with pytest.raises(opngw.KeyNotFoundError):
        config.get(k("user/3"), cache_ttl=30)
    with pytest.raises(opngw.InvalidRequestError):
        config.put(k("x"), "v", expiration_ttl=5)
    at = dt.datetime.fromtimestamp(int(time.time()) + 7200, dt.timezone.utc)
    config.put(k("absolute"), "a", expiration=at)
    assert config.get(k("absolute")).expiration == at
    assert config.list(prefix=k("absolute")).keys[0].expiration == at
    with pytest.raises(opngw.InvalidRequestError):
        config.put(k("x"), "v", expiration=int(time.time()) + 10)
    config.delete(k("absolute"))


def test_queue() -> None:
    env = contract_env()
    jobs = env.queue("jobs")
    while left := jobs.pull(batch_size=100):  # leftovers of earlier runs
        jobs.ack([m.lease_id or "" for m in left])
    jobs.send({"run": RUN})
    jobs.send_batch(
        [
            opngw.QueueMessage("zwei", content_type="text"),
            opngw.QueueMessage(b"\x00\x01"),
            opngw.QueueMessage(4, delay=3600),
        ]
    )
    pulled = jobs.pull(batch_size=10, visibility_timeout=0.001)
    assert [m.body for m in pulled] == [{"run": RUN}, "zwei", b"\x00\x01"]
    assert pulled[0].attempts == 1
    time.sleep(0.01)
    again = jobs.pull()
    assert len(again) == 3
    assert again[0].attempts == 2
    acked = jobs.ack([again[0].lease_id or "", again[1].lease_id or ""],
                     [opngw.Retry(again[2].lease_id or "")])  # fmt: skip
    assert acked == (2, 1)
    assert jobs.ack([pulled[0].lease_id or ""])[0] == 0
    last = jobs.pull()
    assert len(last) == 1
    assert last[0].attempts == 3
    jobs.ack([last[0].lease_id or ""])
    with pytest.raises(opngw.TooLargeError):
        jobs.send("x" * 140_000, content_type="text")
    with pytest.raises(opngw.WrongKindError):
        env.queue("config")


def test_workflow() -> None:
    env = contract_env()
    checkout = env.workflow("checkout")
    instance_id = f"{RUN}-order"
    instance = checkout.create(id=instance_id, params={"order": 7, "run": RUN})
    assert instance.id == instance_id
    status = instance.status()
    assert (status.status, status.error) == ("queued", None)
    assert status.output["params"]["run"] == RUN
    assert status.output["events"] == []
    with pytest.raises(opngw.InstanceExistsError) as taken:
        checkout.create(id=instance_id)
    assert taken.value.code == "instance_exists"
    generated = checkout.create()
    assert opngw.valid_instance_id(generated.id)
    assert generated.id != instance_id
    batch = checkout.create_batch([{"id": instance_id}, {"id": f"{RUN}-second"}])
    assert [i.id for i in batch] == [instance_id, f"{RUN}-second"]
    assert checkout.get(instance_id).id == instance_id
    with pytest.raises(opngw.InstanceNotFoundError):
        checkout.get(f"{RUN}-nothing")

    instance.send_event("approved", {"by": "ops"})
    assert instance.status().output["events"] == [{"payload": {"by": "ops"}, "type": "approved"}]
    for action, want in (
        (instance.pause, "paused"),
        (instance.resume, "queued"),
        (instance.pause, "paused"),
        (instance.restart, "queued"),
        (instance.terminate, "terminated"),
    ):
        action()
        assert instance.status().status == want
    with pytest.raises(opngw.InstanceFinishedError):
        instance.pause()
    with pytest.raises(opngw.InstanceFinishedError):
        instance.resume()
    with pytest.raises(opngw.InvalidRequestError):
        checkout.create(id="-" + RUN)
    for method, path, body, code, status_code in [
        ("POST", "/v1/workflow/checkout/instances", f'{{"id":"-{RUN}"}}', "invalid", 400),
        ("GET", f"/v1/workflow/checkout/instances/-{RUN}", None, "instance_not_found", 404),
        ("POST", f"/v1/workflow/checkout/instances/{instance_id}/stop", "{}", "unknown_call",
         404),
        ("GET", "/v1/workflow/checkout/instances", None, "method_not_allowed", 405),
        ("POST", "/v1/workflow/config/instances", "{}", "wrong_kind", 409),
        ("POST", "/v1/workflow/nope/instances", "{}", "binding_not_found", 404),
    ]:  # fmt: skip
        data = body.encode() if body is not None else None
        assert raw(method, path, data) == (status_code, code), (method, path)
    with pytest.raises(opngw.WrongKindError):
        env.workflow("config")


def test_email() -> None:
    env = contract_env()
    with pytest.raises(opngw.WrongKindError):
        env.email("config")
    if env.kind("mail") != "email":
        pytest.skip("the test server has no email binding mail")
    mail = env.email("mail")
    with pytest.raises(opngw.MessageNotFoundError):
        mail.status("00000000-0000-4000-8000-000000000000")
    assert raw("POST", "/v1/email/config/messages", b"{}") == (409, "wrong_kind")
    assert raw("POST", "/v1/email/nope/messages", b"{}") == (404, "binding_not_found")


def test_vectorize() -> None:
    """The vector index calls (ADR-0126) when the test server has a vector index vectors (3
    dimensions, cosine, a metadata index on genre). Every SDK's suite uses the same index, so this
    one touches only ids py-…, filters on lang = py and cleans up."""
    env = contract_env()
    with pytest.raises(opngw.WrongKindError):
        env.vectorize("config")
    if env.kind("vectors") != "vectorize":
        pytest.skip("the test server has no vector index vectors")
    index = env.vectorize("vectors")
    mine = {"lang": "py"}
    every = ["py-1", "py-2", "py-3", "py-4", "py-5"]
    try:
        m = index.upsert(
            [
                opngw.Vector(
                    "py-1", [1, 0, 0], "py-a", {"genre": "doc", "year": 2001, "lang": "py"}
                ),
                opngw.Vector(
                    "py-2", [0.9, 0.1, 0], None, {"genre": "news", "year": 2005, "lang": "py"}
                ),
                opngw.Vector(
                    "py-3", [0, 1, 0], "py-b", {"genre": "doc", "year": 1999, "lang": "py"}
                ),
                opngw.Vector("py-4", [0, 0, 1], None, {"lang": "py"}),
            ]
        )
        assert (m.count, m.ids) == (4, every[:4])
        m2 = index.insert(
            [
                opngw.Vector("py-1", [0, 0, 1]),
                opngw.Vector("py-5", [0.5, 0.5, 0], metadata={"lang": "py"}),
            ]
        )
        assert (m2.count, m2.ids) == (1, ["py-5"])
        assert int(m2.mutation_id) > int(m.mutation_id)

        found = index.query([1, 0, 0], top_k=3, filter=mine)
        assert [x.id for x in found.matches] == ["py-1", "py-2", "py-5"]
        assert found.count == 3
        assert found.matches[0].score == pytest.approx(1, abs=1e-5)
        assert found.matches[0].score >= found.matches[1].score
        assert (found.matches[0].values, found.matches[0].metadata) == (None, None)
        assert found.matches[0].namespace == "py-a"

        def matched(**options: Any) -> list[str]:
            return [x.id for x in index.query([1, 0, 0], top_k=10, **options).matches]

        assert matched(filter={**mine, "genre": "doc"}) == ["py-1", "py-3"]
        assert matched(filter={**mine, "year": {"$gte": 2000}}) == ["py-1", "py-2"]
        # py-4 and py-5 have no genre: a missing key matches $ne.
        assert matched(filter={**mine, "genre": {"$ne": "doc"}}) == ["py-2", "py-5", "py-4"]
        found = index.query([1, 0, 0], namespace="py-b", return_values=True, return_metadata="all")
        assert [x.id for x in found.matches] == ["py-3"]
        assert found.matches[0].values == [0, 1, 0]
        assert found.matches[0].metadata == {"genre": "doc", "year": 1999, "lang": "py"}
        assert found.matches[0].namespace == "py-b"
        found = index.query([1, 0, 0], top_k=1, filter=mine, return_metadata="indexed")
        assert found.matches[0].id == "py-1"
        assert found.matches[0].metadata == {"genre": "doc"}
        found = index.query_by_id("py-3", top_k=1, filter=mine)
        assert [x.id for x in found.matches] == ["py-3"]
        assert found.matches[0].score == pytest.approx(1, abs=1e-5)
        assert index.query_by_id("py-missing").count == 0

        got = index.get_by_ids(["py-3", "py-missing", "py-1"])
        assert [v.id for v in got] == ["py-3", "py-1"]
        assert got[1] == opngw.Vector(
            "py-1", [1, 0, 0], "py-a", {"genre": "doc", "year": 2001, "lang": "py"}
        )
        m3 = index.delete_by_ids(["py-4", "py-missing"])
        assert (m3.count, m3.ids) == (1, ["py-4"])
        info = index.describe()
        assert (info.dimensions, info.metric) == (3, "cosine")
        assert info.vector_count >= 4
        assert info.processed_up_to_mutation >= 3
        assert info.processed_up_to_datetime > 0

        with pytest.raises(opngw.InvalidRequestError):
            index.query([1, 0])
        with pytest.raises(opngw.InvalidRequestError):
            index.upsert([opngw.Vector("py-1", [1, 0])])
        with pytest.raises(opngw.InvalidRequestError):
            index.query([1, 0, 0], filter={"genre": {"$eq": "a", "$ne": "b"}})
        body = b'{"vector":[1,0,0]}'
        assert raw("POST", "/v1/vectorize/config/query", body) == (409, "wrong_kind")
        assert raw("POST", "/v1/vectorize/nope/query", body) == (404, "binding_not_found")

        async def main() -> None:
            aindex = env.aio.vectorize("vectors")
            found = await aindex.query_by_id("py-1", top_k=1, filter=mine)
            assert [x.id for x in found.matches] == ["py-1"]

        asyncio.run(main())
    finally:
        index.delete_by_ids(every)


def test_async_api() -> None:
    async def main() -> None:
        env = opngw.Env(url=URL, environ={}).aio
        await env.discover()
        db = env.sqlite("cache")
        assert await db.prepare("SELECT ? AS n").bind(2**40).first("n") == 2**40
        assert await db.prepare("SELECT ? AS big").bind(2**62).first("big") == str(2**62)
        files = env.bucket("files")

        async def chunks() -> Any:
            for _ in range(9):
                await asyncio.sleep(0)
                yield b"\x07" * (1 << 20)

        stored = await files.put(f"{RUN}/async.bin", chunks())
        assert stored.etag.endswith("-2")
        async with await files.get(f"{RUN}/async.bin", range=opngw.Range(offset=1, length=3)) as o:
            assert await o.read() == b"\x07" * 3
        heads = await asyncio.gather(*(files.head(f"{RUN}/async.bin") for _ in range(8)))
        assert {h.size for h in heads} == {9 << 20}
        res = await env.service("payments").fetch("http://payments/a?b=c")
        assert (await res.json())["query"] == "b=c"
        await files.delete(f"{RUN}/async.bin")

    asyncio.run(main())
