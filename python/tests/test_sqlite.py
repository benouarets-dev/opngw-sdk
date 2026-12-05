from __future__ import annotations

import datetime as dt

import pytest
from conftest import Answer, FakeProxy, Request, error

import opngw
from opngw._split import split_statements
from opngw.sqlite import decode_value, encode_param


def result(columns: list[str], rows: list[list[object]], **meta: object) -> dict[str, object]:
    return {"columns": columns, "rows": rows, "meta": {"changes": 0, "duration_ms": 0.5, **meta}}


def test_values_on_the_wire() -> None:
    assert encode_param(True) == 1
    assert encode_param(False) == 0
    assert encode_param(2**63 - 1) == 2**63 - 1
    assert encode_param(-(2**63)) == -(2**63)
    with pytest.raises(ValueError, match="64 bits"):
        encode_param(2**63)
    assert encode_param(3.0) == 3.0
    with pytest.raises(ValueError, match="nan"):
        encode_param(float("nan"))
    assert encode_param(b"\x00\xff") == {"blob": "AP8="}
    assert encode_param(memoryview(b"a")) == {"blob": "YQ=="}
    assert encode_param(None) is None
    tz = dt.timezone(dt.timedelta(hours=2))
    assert encode_param(dt.datetime(2026, 1, 2, 5, 4, 5, tzinfo=tz)) == "2026-01-02T03:04:05Z"
    assert encode_param(dt.datetime(2026, 1, 2, 3, 4, 5, 500)) == "2026-01-02T03:04:05.000500Z"
    assert encode_param(dt.date(2026, 1, 2)) == "2026-01-02"
    with pytest.raises(TypeError):
        encode_param(object())
    assert decode_value(True) == 1
    assert decode_value({"blob": "AP8="}) == b"\x00\xff"
    assert decode_value("9223372036854775807") == "9223372036854775807"
    with pytest.raises(ValueError, match="unexpected"):
        decode_value([1])


def test_statements(proxy: FakeProxy) -> None:
    def answer(r: Request) -> Answer:
        body = r.json()
        if "batch" in body:
            return Answer(body={"results": [result([], []) for _ in body["batch"]]})
        return Answer(
            body={
                "results": [
                    result(
                        ["id", "big", "flag", "data"],
                        [[1, "9223372036854775807", True, {"blob": "AP8="}], [2, None, 0, None]],
                        changes=1,
                        last_row_id="9223372036854775807",
                    )
                ]
            }
        )

    proxy.on("POST", "/v1/sqlite/cache/query", answer)
    env = proxy.env({"cache": {"kind": "sqlite"}})
    db = env.sqlite("cache")
    stmt = db.prepare("select * from t where id = ? and flag = ?")
    bound = stmt.bind(1, True)
    assert stmt.params == ()
    res = bound.all()
    assert proxy.last.json() == {"sql": stmt.sql, "params": [1, 1]}
    assert proxy.last.headers["content-type"] == "application/json"
    assert res.columns == ["id", "big", "flag", "data"]
    assert res.rows[0] == (1, "9223372036854775807", 1, b"\x00\xff")
    assert res.results[1] == {"id": 2, "big": None, "flag": 0, "data": None}
    assert res.results[0].get_int("big") == 2**63 - 1
    assert res.meta == opngw.Meta(changes=1, last_row_id=2**63 - 1, duration_ms=0.5)
    first = bound.first()
    assert isinstance(first, opngw.Row)
    assert first["id"] == 1
    assert bound.first("big") == "9223372036854775807"
    with pytest.raises(opngw.InvalidRequestError):
        bound.first("nope")
    assert bound.raw()[1] == (2, None, 0, None)
    assert bound.run().meta.changes == 1
    results = db.batch([db.prepare("insert 1"), db.prepare("update 2").bind("x")])
    assert len(results) == 2
    assert proxy.last.json() == {
        "batch": [{"sql": "insert 1", "params": []}, {"sql": "update 2", "params": ["x"]}]
    }
    assert db.batch([]) == []
    ex = db.exec("create table a (x); -- comment\n insert into a values (';'); ;")
    assert ex.count == 2
    assert [s["sql"] for s in proxy.last.json()["batch"]] == [
        "create table a (x)",
        "-- comment\n insert into a values (';')",
    ]
    with pytest.raises(opngw.InvalidRequestError, match="parameter 1"):
        db.prepare("select ?").bind(object()).all()
    other = proxy.env({"cache": {"kind": "sqlite"}}).sqlite("cache")
    with pytest.raises(opngw.InvalidRequestError, match="belongs to"):
        db.batch([other.prepare("select 1")])


def test_empty_results_and_errors(proxy: FakeProxy) -> None:
    proxy.on("POST", "/v1/sqlite/cache/query", Answer(body={"results": [result(["n"], [])]}))
    proxy.on("POST", "/v1/sqlite/bad/query", error(400, "sql", "no such table: x"))
    proxy.on("POST", "/v1/sqlite/short/query", Answer(body={"results": []}))
    env = proxy.env(
        {"cache": {"kind": "sqlite"}, "bad": {"kind": "sqlite"}, "short": {"kind": "sqlite"}}
    )
    assert env.sqlite("cache").prepare("select 1").first() is None
    with pytest.raises(opngw.SQLiteError) as raised:
        env.sqlite("bad").prepare("select * from x").all()
    assert raised.value.code == "sql"
    assert raised.value.message == "no such table: x"
    with pytest.raises(opngw.UnavailableError):
        env.sqlite("short").prepare("select 1").all()


def test_query_api_directly(proxy: FakeProxy) -> None:
    proxy.on("POST", "/query", Answer(body={"results": [result(["x"], [[1]])]}))
    env = opngw.Env(
        environ={},
        bindings={"local": {"kind": "sqlite", "queryUrl": proxy.url + "/query", "token": "s3"}},
    )
    assert env.sqlite("local").prepare("select 1 as x").first("x") == 1
    assert proxy.last.headers["authorization"] == "Bearer s3"


def test_split_statements() -> None:
    assert split_statements("") == []
    assert split_statements(" ; -- x\n ; /* y; */") == []
    assert split_statements("a; b") == ["a", "b"]
    assert split_statements("select 'a;b'; select \"c;d\"; select `e;f`; select [g;h]") == [
        "select 'a;b'",
        'select "c;d"',
        "select `e;f`",
        "select [g;h]",
    ]
    assert split_statements("select 'it''s;'; x") == ["select 'it''s;'", "x"]
    assert split_statements("do $fn$ a; b $fn$; select $$c;d$$; e") == [
        "do $fn$ a; b $fn$",
        "select $$c;d$$",
        "e",
    ]


def test_sessions_send_the_largest_bookmark(proxy: FakeProxy) -> None:
    sessions: list[str | None] = []
    bookmarks = ["0000000000000001-0000000000000005", "0000000000000001-0000000000000003", None]
    primary = [True, False, True]

    def answer(r: Request) -> Answer:
        sessions.append(r.headers.get("x-opngw-session"))
        body: dict[str, object] = {"results": [result([], [], served_by_primary=primary.pop(0))]}
        bookmark = bookmarks.pop(0)
        if bookmark:
            body["bookmark"] = bookmark
        return Answer(body=body)

    proxy.on("POST", "/v1/sqlite/cache/query", answer)
    db = proxy.env({"cache": {"kind": "sqlite"}}).sqlite("cache")
    assert db.prepare("select 1").run().meta.served_by_primary is True
    session = db.with_session()
    assert session.bookmark is None
    assert session.prepare("select ?").bind(1).all().meta.served_by_primary is False
    assert session.bookmark == "0000000000000001-0000000000000003"
    session.batch([session.prepare("select 2")])
    assert session.bookmark == "0000000000000001-0000000000000003"
    assert sessions == [None, "first-unconstrained", "0000000000000001-0000000000000003"]


def test_sessions_from_a_bookmark_on_old_servers(proxy: FakeProxy) -> None:
    sessions: list[str | None] = []

    def answer(r: Request) -> Answer:
        sessions.append(r.headers.get("x-opngw-session"))
        return Answer(body={"results": [result([], [])]})

    proxy.on("POST", "/v1/sqlite/cache/query", answer)
    db = proxy.env({"cache": {"kind": "sqlite"}}).sqlite("cache")
    first = db.with_session(opngw.FIRST_PRIMARY).prepare("select 1").run()
    assert first.meta.served_by_primary is None
    later = db.with_session("00000000000000aa-0000000000000001")
    later.prepare("select 1").first()
    later.prepare("select 1").raw()
    assert later.bookmark is None
    assert sessions == ["first-primary"] + ["00000000000000aa-0000000000000001"] * 2


def test_sessions_are_safe_for_concurrent_use(proxy: FakeProxy) -> None:
    import threading

    lock = threading.Lock()
    count = [0]

    def answer(_: Request) -> Answer:
        with lock:
            count[0] += 1
            bookmark = f"{0:016x}-{count[0]:016x}"
        return Answer(body={"results": [result([], [])], "bookmark": bookmark})

    proxy.on("POST", "/v1/sqlite/cache/query", answer)
    session = proxy.env({"cache": {"kind": "sqlite"}}).sqlite("cache").with_session()
    threads = [threading.Thread(target=session.prepare("select 1").run) for _ in range(16)]
    for t in threads:
        t.start()
    for t in threads:
        t.join()
    assert session.bookmark == f"{0:016x}-{16:016x}"
