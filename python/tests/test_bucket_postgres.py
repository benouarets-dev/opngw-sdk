from __future__ import annotations

import datetime as dt
import io
import json

import pytest
from conftest import Answer, FakeProxy, Request, error

import opngw
from opngw.bucket import encode_key


def test_keys_are_encoded_per_segment() -> None:
    assert encode_key("a/b c/ü?#%.txt") == "a/b%20c/%C3%BC%3F%23%25.txt"
    assert encode_key("a/./b/../c~_-") == "a/./b/../c~_-"
    assert encode_key("(1)!*'+&=") == "%281%29%21%2A%27%2B%26%3D"


def test_get_head_and_conditions(proxy: FakeProxy) -> None:
    headers = {
        "content-type": "text/plain",
        "content-language": "de",
        "cache-control": "max-age=60",
        "etag": '"abc"',
        "last-modified": "Fri, 04 Dec 2026 10:00:00 GMT",
        "x-opngw-meta-owner": "ada",
        "content-range": "bytes 6-10/11",
    }
    proxy.on("GET", "/v1/buckets/files/objects/", Answer(206, b"world", headers))
    proxy.on(
        "HEAD", "/v1/buckets/files/objects/", Answer(200, b"", {**headers, "content-length": "11"})
    )
    proxy.on("GET", "/v1/buckets/files/objects/missing", error(404, "object_not_found"))
    proxy.on("GET", "/v1/buckets/files/objects/stale", error(412, "precondition_failed"))
    proxy.on("GET", "/v1/buckets/files/objects/same", Answer(304, b"", {"etag": '"abc"'}))
    env = proxy.env({"files": {"kind": "bucket"}})
    files = env.bucket("files")
    before = dt.datetime(2026, 12, 4, 11, 0, tzinfo=dt.timezone(dt.timedelta(hours=1)))
    with files.get(
        "a b.txt",
        range=opngw.Range(offset=6, length=5),
        if_match="abc",
        if_none_match='W/"old"',
        uploaded_before=before,
        uploaded_after=dt.datetime(2026, 1, 1),
    ) as obj:
        assert obj.read() == b"world"
    sent = proxy.last
    assert sent.path == "/v1/buckets/files/objects/a%20b.txt"
    assert sent.headers["range"] == "bytes=6-10"
    assert sent.headers["if-match"] == '"abc"'
    assert sent.headers["if-none-match"] == 'W/"old"'
    assert sent.headers["if-unmodified-since"] == "Fri, 04 Dec 2026 10:00:00 GMT"
    assert sent.headers["if-modified-since"] == "Thu, 01 Jan 2026 00:00:00 GMT"
    assert sent.headers["accept-encoding"] == "identity"
    assert obj.size == 11
    assert obj.range == opngw.ObjectRange(6, 5)
    assert obj.etag == "abc"
    assert obj.http_etag == '"abc"'
    assert obj.uploaded == dt.datetime(2026, 12, 4, 10, tzinfo=dt.timezone.utc)
    assert obj.http_metadata.content_language == "de"
    assert obj.http_metadata.headers() == {
        "Content-Type": "text/plain",
        "Content-Language": "de",
        "Cache-Control": "max-age=60",
    }
    assert obj.custom_metadata == {"owner": "ada"}
    head = files.head("a b.txt")
    assert head.size == 11
    assert not hasattr(head, "body")
    with pytest.raises(opngw.ObjectNotFoundError):
        files.get("missing")
    with pytest.raises(opngw.PreconditionFailedError):
        files.get("stale", if_match="x")
    with pytest.raises(opngw.NotModifiedError):
        files.get("same", if_none_match="abc")
    for bad in (opngw.Range(offset=-1), opngw.Range(suffix=3, offset=1), opngw.Range(length=0)):
        with pytest.raises(opngw.InvalidRequestError):
            files.get("x", range=bad)
    files.get("x", range=opngw.Range(suffix=3)).close()
    assert proxy.last.headers["range"] == "bytes=-3"
    files.get("x", range=opngw.Range(offset=4)).close()
    assert proxy.last.headers["range"] == "bytes=4-"
    for key in ("", "k" * 1025, "\ud800"):
        with pytest.raises(opngw.InvalidRequestError):
            files.head(key)


def test_put(proxy: FakeProxy) -> None:
    def stored(r: Request) -> Answer:
        return Answer(body={"key": "k", "size": len(r.body), "etag": "e1"})

    proxy.on("PUT", "/v1/buckets/files/objects/", stored)
    env = proxy.env({"files": {"kind": "bucket"}})
    files = env.bucket("files")
    obj = files.put(
        "k",
        "hallo",
        http_metadata=opngw.HTTPMetadata(content_type="text/plain", cache_control="no-store"),
        custom_metadata={"Owner": "ada", "trace-id": "1 2 3"},
        if_none_match="*",
    )
    sent = proxy.last
    assert sent.body == b"hallo"
    assert sent.headers["content-length"] == "5"
    assert sent.headers["content-type"] == "text/plain"
    assert sent.headers["cache-control"] == "no-store"
    assert sent.headers["x-opngw-meta-owner"] == "ada"
    assert sent.headers["if-none-match"] == "*"
    assert obj.size == 5
    assert obj.http_etag == '"e1"'
    assert obj.custom_metadata == {"owner": "ada", "trace-id": "1 2 3"}

    files.put("k", (bytes([i]) * 1000 for i in range(3)))
    assert proxy.last.chunked
    assert proxy.last.body == b"\x00" * 1000 + b"\x01" * 1000 + b"\x02" * 1000
    files.put("k", io.BytesIO(b"file"), size=4)
    assert proxy.last.headers["content-length"] == "4"
    assert proxy.last.body == b"file"
    files.put("k", io.BufferedReader(io.BytesIO(b"stream")))
    assert proxy.last.chunked
    assert proxy.last.body == b"stream"
    files.put("k", None)
    assert proxy.last.body == b""

    for meta in ({"bad name": "x"}, {"a": "ü"}, {"a": " x"}, {"a": "x\n"}):
        with pytest.raises(opngw.InvalidRequestError):
            files.put("k", b"", custom_metadata=meta)
    with pytest.raises(opngw.TooLargeError):
        files.put("k", b"", custom_metadata={"a": "x" * 1024, "b": "y" * 1023})
    files.put("k", b"", custom_metadata={"a": "x" * 1024, "b": "y" * 1022})
    with pytest.raises(opngw.InvalidRequestError):
        files.put("k", b"", size=-1)

    proxy.on("PUT", "/v1/buckets/nope/objects/", error(404, "binding_not_found"))
    proxy.on("DELETE", "/v1/buckets/nope/objects/", Answer(404))
    missing = proxy.env({"nope": {"kind": "bucket"}}).bucket("nope")
    with pytest.raises(opngw.BindingNotFoundError):
        missing.put("x", b"y")
    with pytest.raises(opngw.BindingNotFoundError):
        missing.delete("x")


def test_delete_and_list(proxy: FakeProxy) -> None:
    proxy.on("DELETE", "/v1/buckets/files/objects/", Answer(204))
    pages = {
        None: {
            "objects": [
                {"key": "a", "size": 1, "etag": "e", "uploaded": "2026-12-04T10:00:00.123Z"}
            ],
            "prefixes": ["d/"],
            "truncated": True,
            "cursor": "c1",
        },
        "c1": {
            "objects": [{"key": "b", "size": 2, "etag": '"f"', "uploaded": None}],
            "prefixes": [],
            "truncated": False,
            "cursor": None,
        },
    }

    def listing(r: Request) -> Answer:
        cursor = r.path.split("cursor=")[1].split("&")[0] if "cursor=" in r.path else None
        return Answer(body=pages[cursor])

    proxy.on("GET", "/v1/buckets/files/objects?", listing)
    proxy.on("GET", "/v1/buckets/files/objects", listing)
    files = proxy.env({"files": {"kind": "bucket"}}).bucket("files")
    files.delete("x", "y/z")
    assert [r.path for r in proxy.requests] == [
        "/v1/buckets/files/objects/x",
        "/v1/buckets/files/objects/y/z",
    ]
    page = files.list(prefix="p/", delimiter="/", limit=1)
    assert proxy.last.path == "/v1/buckets/files/objects?prefix=p%2F&delimiter=%2F&limit=1"
    assert page.truncated
    assert page.cursor == "c1"
    assert page.delimited_prefixes == ["d/"]
    assert page.objects[0].uploaded == dt.datetime(
        2026, 12, 4, 10, 0, 0, 123000, tzinfo=dt.timezone.utc
    )
    assert [o.key for o in files.list_all(limit=1)] == ["a", "b"]
    assert files.list(cursor="c1").objects[0].etag == "f"
    with pytest.raises(opngw.InvalidRequestError):
        files.list(limit=1001)


def test_postgres(proxy: FakeProxy) -> None:
    answers = {
        "app": {
            "connection_string": "postgres://u:p%20w@h:6432/d?sslmode=disable&x=1",
            "host": "h",
            "port": 6432,
            "database": "d",
            "user": "u",
            "password": "p w",
        },
        "owner": {
            "connection_string": "postgres://o:a p@h/d",
            "host": "h",
            "port": 5432,
            "database": "d",
            "user": "o",
            "password": "a p@/",
        },
    }
    proxy.on(
        "GET",
        "/v1/postgres/standalone",
        lambda r: Answer(body=answers["app" if r.path.endswith("role=app") else "owner"]),
    )
    env = opngw.Env(
        environ={
            "OPNGW_BINDINGS_URL": proxy.url,
            "OPNGW_BINDINGS": json.dumps(
                {
                    "own": {
                        "kind": "postgres",
                        "host": "db",
                        "port": 5432,
                        "database": "shop",
                        "user": "shop_app",
                    },
                    "standalone": {"kind": "postgres"},
                    "local": {
                        "kind": "postgres",
                        "connectionString": "postgresql://me:pw@localhost:5433/dev",
                    },
                }
            ),
            "OPNGW_BINDING_OWN_PASSWORD": "app p@ss/word",
        }
    )
    own = env.postgres("own").info()
    assert own.connection_string == (
        "postgres://shop_app:app%20p%40ss%2Fword@db:5432/shop?sslmode=disable"
    )
    assert own.password == "app p@ss/word"
    assert proxy.requests == []
    assert own.kwargs()["dbname"] == "shop"
    assert "app p@ss" not in repr(own)

    standalone = env.postgres("standalone")
    assert standalone.connection_string() == answers["app"]["connection_string"]
    assert standalone.connection_string() == answers["app"]["connection_string"]
    assert len(proxy.requests) == 1
    owner = standalone.info("owner")
    # The proxy's string does not read back to its values: an escaped one is built.
    assert owner.connection_string == "postgres://o:a%20p%40%2F@h:5432/d?sslmode=disable"
    assert opngw.parse_connection_string(owner.connection_string).password == "a p@/"
    with pytest.raises(opngw.InvalidRequestError):
        standalone.info("root")  # type: ignore[arg-type]

    local = env.postgres("local").info("owner")
    assert (local.host, local.port, local.user, local.database) == ("localhost", 5433, "me", "dev")
    with pytest.raises(opngw.InvalidRequestError):
        opngw.parse_connection_string("mysql://x")
