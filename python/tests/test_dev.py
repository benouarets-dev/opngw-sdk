"""The dev runtime (opngw.dev): every binding kind through the SDK, queues, workflows, cron."""

from __future__ import annotations

import datetime as dt
import http.server
import threading
from collections.abc import Iterator
from pathlib import Path
from typing import Any

import pytest

import opngw
from opngw.dev import Binding, Clock, Consumer, Cron, Runtime, WorkflowEngine

START = dt.datetime(2026, 12, 4, 10, 0, tzinfo=dt.timezone.utc)


@pytest.fixture
def clock() -> Clock:
    return Clock(START)


def test_sqlite_has_d1_semantics(tmp_path: Path, clock: Clock) -> None:
    with Runtime(bindings={"db": Binding("sqlite")}, dir=str(tmp_path), clock=clock) as dev:
        db = dev.env().sqlite("db")
        db.exec(
            "CREATE TABLE t (id INTEGER PRIMARY KEY, name TEXT, data BLOB);"
            "INSERT INTO t (id, name) VALUES (9007199254740993, 'big')"
        )
        meta = db.prepare("INSERT INTO t (name, data) VALUES (?, ?)").bind("x", b"\x01\x02").run()
        assert meta.meta.last_row_id == 9007199254740994
        assert meta.meta.changes == 1
        row = db.prepare("SELECT id, name, data FROM t WHERE name = ?").bind("x").first()
        assert row.get_int("id") == 9007199254740994
        assert row["data"] == b"\x01\x02"
        with pytest.raises(opngw.SQLiteError):
            db.batch(
                [
                    db.prepare("INSERT INTO t (name) VALUES ('a')"),
                    db.prepare("INSERT INTO no VALUES (1)"),
                ]
            )
        assert db.prepare("SELECT count(*) AS n FROM t").first("n") == 2
    assert (tmp_path / "db.sqlite").exists()


def test_sqlite_sessions_and_bookmarks(clock: Clock) -> None:
    import urllib.error
    import urllib.request

    with Runtime(bindings={"db": Binding("sqlite")}, clock=clock) as dev:
        db = dev.env().sqlite("db")
        session = db.with_session(opngw.FIRST_PRIMARY)
        session.prepare("CREATE TABLE t (x)").run()
        assert session.bookmark == "0000000000000000-0000000000000001"
        assert session.prepare("INSERT INTO t VALUES (1)").run().meta.served_by_primary is True
        assert session.bookmark == "0000000000000000-0000000000000002"
        mark = session.bookmark
        later = db.with_session(mark)
        assert later.prepare("SELECT count(*) AS n FROM t").first("n") == 1
        assert later.bookmark is not None
        assert later.bookmark >= mark
        url = dev.environ()["OPNGW_BINDINGS_URL"] + "/v1/sqlite/db/query"
        for value in ["first-replica", "00000000000000AA-0000000000000001", "1-2"]:
            request = urllib.request.Request(
                url,
                data=b'{"sql":"SELECT 1","params":[]}',
                headers={"content-type": "application/json", "x-opngw-session": value},
                method="POST",
            )
            with pytest.raises(urllib.error.HTTPError) as raised:
                urllib.request.urlopen(request)
            assert raised.value.code == 400
            assert b'"invalid"' in raised.value.read()


def test_bucket_versions_conditions_ranges(clock: Clock) -> None:
    bindings = {"files": Binding("bucket"), "archive": Binding("bucket", versioning=True)}
    with Runtime(bindings=bindings, clock=clock) as dev:
        env = dev.env()
        files = env.bucket("files")
        put = files.put(
            "a/b.txt",
            "hello world",
            http_metadata=opngw.HTTPMetadata(content_type="text/plain"),
            custom_metadata={"owner": "ada"},
        )
        assert put.version_id is None
        with files.get("a/b.txt", range=opngw.Range(offset=6, length=5)) as got:
            assert got.read() == b"world"
            assert got.size == 11
            assert got.custom_metadata == {"owner": "ada"}
        with pytest.raises(opngw.NotModifiedError):
            files.get("a/b.txt", if_none_match=put.etag)
        with pytest.raises(opngw.PreconditionFailedError):
            files.put("a/b.txt", "x", if_match="nope")
        with pytest.raises(opngw.RangeNotSatisfiableError):
            files.get("a/b.txt", range=opngw.Range(offset=50))
        assert files.list(delimiter="/").delimited_prefixes == ["a/"]

        archive = env.bucket("archive")
        v1 = archive.put("doc", "one")
        v2 = archive.put("doc", "two")
        assert v1.version_id
        assert v2.version_id
        assert v1.version_id != v2.version_id
        with archive.get("doc", version_id=v1.version_id) as old:
            assert old.read() == b"one"
            assert old.version_id == v1.version_id
        assert archive.head("doc").version_id == v2.version_id
        archive.put("other", "x")
        archive.delete("doc")
        with pytest.raises(opngw.ObjectNotFoundError):
            archive.head("doc")
        page = archive.list_versions(limit=1)
        assert page.truncated
        assert page.cursor == "doc"
        assert [v.delete_marker for v in page.versions] == [True, False, False]
        marker = page.versions[0].version_id
        with pytest.raises(opngw.ObjectNotFoundError):
            archive.head("doc", version_id=marker)
        rest = archive.list_versions(cursor=page.cursor)
        assert [v.key for v in rest.versions] == ["other"]
        assert not rest.truncated
        archive.delete_version("doc", marker)
        assert archive.head("doc").version_id == v2.version_id


def test_kv_expires_on_the_runtime_clock(clock: Clock) -> None:
    with Runtime(bindings={"cache": Binding("kv")}, clock=clock) as dev:
        kv = dev.env().kv("cache")
        kv.put("k", "v", expiration_ttl=60, metadata={"n": 1})
        with pytest.raises(opngw.InvalidRequestError):
            kv.put("short", "v", expiration_ttl=1)
        value = kv.get("k")
        assert value.text() == "v"
        assert value.metadata == {"n": 1}
        clock.advance(61)
        with pytest.raises(opngw.KeyNotFoundError):
            kv.get("k")
        assert kv.list().keys == []


def test_queue_consumer_retries_and_dead_letter(clock: Clock) -> None:
    seen: dict[str, int] = {}

    def handle(batch: opngw.MessageBatch) -> None:
        for m in batch.messages:
            seen[m.body] = seen.get(m.body, 0) + 1
            if m.body == "bad":
                m.retry(0)

    bindings = {
        "jobs": Binding(
            "queue", consumer=Consumer(batch_size=5, retries=1, retry_delay=30, dead_letter="dlq")
        ),
        "dlq": Binding("queue"),
    }
    with Runtime(
        bindings=bindings, invocations=opngw.Invocations(queue=handle), clock=clock
    ) as dev:
        env = dev.env()
        env.queue("jobs").send("good", content_type="text")
        env.queue("jobs").send("bad", content_type="text")
        dev.drain()
        assert seen == {"good": 1, "bad": 2}
        dead = env.queue("dlq").pull()
        assert [m.body for m in dead] == ["bad"]


class _Echo(http.server.BaseHTTPRequestHandler):
    def do_POST(self) -> None:
        text = f"{self.command} {self.path} {self.headers.get('x-opngw-caller')}".encode()
        self.send_response(200)
        self.send_header("content-length", str(len(text)))
        self.end_headers()
        self.wfile.write(text)

    def log_message(self, format: str, *args: Any) -> None:  # noqa: A002
        pass


@pytest.fixture
def echo() -> Iterator[str]:
    server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), _Echo)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    yield f"http://127.0.0.1:{server.server_address[1]}"
    server.shutdown()
    server.server_close()


def test_workflows_cron_and_service_bindings(clock: Clock, echo: str) -> None:
    fires: list[str] = []

    def scheduled(controller: opngw.ScheduledController) -> None:
        fires.append(f"{controller.cron}@{controller.scheduled_time:%H:%M}")

    def checkout(event: Any, step: Any) -> Any:
        charged = step.do("charge", lambda: f"charged {event.payload['id']}")
        step.sleep("cool down", "1 hour")
        approved = step.wait_for_event("approval", type="approved", timeout="1 day")
        return {"charged": charged, "approved": approved.payload}

    inv = opngw.Invocations(scheduled=scheduled, workflows={"checkout": checkout})
    bindings = {"checkout": Binding("workflow"), "payments": Binding("service", target=echo)}
    with Runtime(bindings=bindings, invocations=inv, crons=["*/15 * * * *"], clock=clock) as dev:
        env = dev.env()
        instance = env.workflow("checkout").create(id="o-1", params={"id": "o-1"})
        dev.drain()
        assert instance.status().status == "waiting"
        instance.send_event("approved", True)
        dev.drain()
        status = instance.status()
        assert status.status == "complete"
        assert status.output == {"charged": "charged o-1", "approved": True}
        dev.tick()
        dev.scheduled("0 3 * * *")
        assert fires[-1] == "0 3 * * *@11:00"
        with env.service("payments").fetch("/pay?x=1", method="POST") as res:
            assert res.read() == b"POST /pay?x=1 dev/local"


def test_workflow_engine_retries() -> None:
    attempts = 0

    def flaky() -> int:
        nonlocal attempts
        attempts += 1
        if attempts < 3:
            raise RuntimeError("not yet")
        return attempts

    def run(event: Any, step: Any) -> Any:
        return step.do(
            "flaky",
            flaky,
            config={"retries": {"limit": 2, "delay": "1 minute", "backoff": "constant"}},
        )

    engine = WorkflowEngine(run)
    start = engine.clock.now()
    instance = engine.create().run()
    assert instance.status == "complete"
    assert instance.output == 3
    assert engine.clock.now() - start == dt.timedelta(minutes=2)


def test_cron() -> None:
    weekdays = Cron("0 9 * * 1-5")
    assert weekdays.next(START) == dt.datetime(2026, 12, 7, 9, 0, tzinfo=dt.timezone.utc)
    both = Cron("0 0 13 * 5")
    assert both.matches(dt.datetime(2026, 12, 4, tzinfo=dt.timezone.utc))
    assert both.matches(dt.datetime(2026, 12, 13, tzinfo=dt.timezone.utc))
    assert Cron("0 0 * * 7").matches(dt.datetime(2026, 12, 6, tzinfo=dt.timezone.utc))
    for bad in ("* * * *", "60 * * * *", "*/0 * * * *", "MON * * * *"):
        with pytest.raises(ValueError, match="cron"):
            Cron(bad)


def test_local_targets_and_other_processes(tmp_path: Path, clock: Clock) -> None:
    env = opngw.Env(
        environ={},
        bindings={
            "db": {"kind": "sqlite", "file": str(tmp_path / "app.sqlite")},
            "files": {"kind": "bucket", "memory": True},
        },
    )
    env.sqlite("db").exec("CREATE TABLE x (a)")
    env.bucket("files").put("k", "v")
    assert env.bucket("files").head("k").size == 1

    with Runtime(bindings={"cache": Binding("kv")}, clock=clock) as dev:
        variables = dev.environ()
        assert variables["OPNGW_BINDINGS"] == '{"cache":{"kind":"kv"}}'
        other = opngw.Env(environ=variables)
        other.kv("cache").put("shared", "yes")
        assert dev.env().kv("cache").get("shared").text() == "yes"
