from __future__ import annotations

import json
import socket

import pytest
from conftest import Answer, FakeProxy, error

import opngw
from opngw._http import Call, HTTPClient, response_error


def test_parse_bindings_and_password_variable() -> None:
    parsed = opngw.parse_bindings(
        '{"db": {"kind": "postgres", "host": "db", "port": 5432, "database": "shop",'
        ' "user": "shop_app"}, "local": {"kind": "sqlite", "queryUrl": "http://n/q",'
        ' "token": "t"}, "rooms": {"kind": "durable_object", "class_name": "ChatRoom",'
        ' "component": "chat"}}'
    )
    assert parsed["db"].port == 5432
    assert parsed["db"].user == "shop_app"
    assert parsed["local"].query_url == "http://n/q"
    assert parsed["rooms"].class_name == "ChatRoom"
    assert opngw.password_variable("shop-db.main") == "OPNGW_BINDING_SHOP_DB_MAIN_PASSWORD"
    with pytest.raises(opngw.ConfigurationError):
        opngw.parse_bindings("[]")
    with pytest.raises(opngw.ConfigurationError):
        opngw.parse_bindings('{"x": {"nokind": 1}}')


def test_accessors_check_name_and_kind() -> None:
    env = opngw.Env(
        environ={
            "OPNGW_BINDINGS_URL": "http://opngw-bindings",
            "OPNGW_BINDINGS": json.dumps(
                {
                    "cache": {"kind": "sqlite"},
                    "rooms": {"kind": "durable_object", "component": "chat"},
                    "local": {"kind": "sqlite", "file": ":memory:"},
                }
            ),
        },
        bindings={"files": {"kind": "bucket"}},
    )
    assert env.names() == ["cache", "files", "local", "rooms"]
    assert env.kind("files") == "bucket"
    assert env.kind("nope") is None
    assert env.sqlite("cache") is env.sqlite("cache")
    with pytest.raises(opngw.BindingNotFoundError) as missing:
        env.bucket("nope")
    assert "cache, files, local, rooms" in str(missing.value)
    with pytest.raises(opngw.WrongKindError):
        env.bucket("cache")
    # A local file (here an in-memory database) is served by the dev runtime.
    assert env.sqlite("local").prepare("SELECT 1 AS one").first("one") == 1
    no_local = opngw.Env(environ={}, bindings={"x": {"kind": "postgres", "memory": True}})
    with pytest.raises(opngw.ConfigurationError):
        no_local.postgres("x")
    with pytest.raises(opngw.ConfigurationError) as no_key:
        env.durable_object("rooms")  # no unique_key: a runner before agent 0.1.6
    assert no_key.value.code == "not_configured"
    with pytest.raises(opngw.WrongKindError):
        env.durable_object("cache")
    with pytest.raises(opngw.BindingNotFoundError) as none:
        opngw.Env(environ={}).kv("x")
    assert "OPNGW_BINDINGS is not set" in str(none.value)


def test_missing_url_is_a_configuration_error() -> None:
    env = opngw.Env(environ={"OPNGW_BINDINGS": '{"cache": {"kind": "sqlite"}}'})
    with pytest.raises(opngw.ConfigurationError) as raised:
        env.sqlite("cache").prepare("select 1").all()
    assert raised.value.code == "not_configured"


def test_discover_adds_what_is_not_configured(proxy: FakeProxy) -> None:
    proxy.on(
        "GET",
        "/v1/bindings",
        Answer(
            body={"version": 1, "bindings": {"cache": {"kind": "bucket"}, "q": {"kind": "queue"}}}
        ),
    )
    env = proxy.env({"cache": {"kind": "sqlite"}})
    env.discover()
    assert env.names() == ["cache", "q"]
    assert env.kind("cache") == "sqlite"


@pytest.mark.parametrize(
    ("status", "headers", "body", "call", "cls", "code"),
    [
        (404, {}, {"error": {"code": "binding_not_found"}}, {}, opngw.BindingNotFoundError, None),
        (404, {"x-opngw-error": "object_not_found"}, b"", {}, opngw.ObjectNotFoundError, None),
        (404, {}, b"", {"object": True}, opngw.ObjectNotFoundError, "object_not_found"),
        (404, {}, b"", {"key": True}, opngw.KeyNotFoundError, "key_not_found"),
        (404, {}, b"", {}, opngw.BindingNotFoundError, "binding_not_found"),
        (
            404,
            {},
            {"error": {"code": "not_found", "message": "no object"}},
            {"object": True},
            opngw.ObjectNotFoundError,
            "not_found",
        ),
        (
            404,
            {},
            {"error": {"code": "not_found", "message": "no binding x"}},
            {"object": True},
            opngw.BindingNotFoundError,
            "not_found",
        ),
        (404, {}, {"error": {"code": "unknown_call"}}, {}, opngw.UnknownCallError, None),
        (409, {}, b"", {}, opngw.WrongKindError, "wrong_kind"),
        (400, {}, b"", {"sqlite": True}, opngw.SQLiteError, "sql"),
        (400, {}, b"", {}, opngw.InvalidRequestError, "invalid"),
        (409, {}, {"error": {"code": "busy"}}, {"sqlite": True}, opngw.SQLiteError, "busy"),
        (409, {}, {"error": {"code": "busy"}}, {}, opngw.BusyError, "busy"),
        (507, {}, b"", {}, opngw.FullError, "full"),
        (412, {}, b"", {}, opngw.PreconditionFailedError, "precondition_failed"),
        (304, {}, b"", {}, opngw.NotModifiedError, "not_modified"),
        (413, {}, b"", {}, opngw.TooLargeError, "too_large"),
        (502, {}, b"", {}, opngw.UnavailableError, "unavailable"),
        (504, {}, b"", {}, opngw.TimeoutError, "timeout"),
        (404, {}, {"error": {"code": "instance_not_found"}}, {}, opngw.InstanceNotFoundError, None),
        (404, {}, {"error": {"code": "workflow_not_found"}}, {}, opngw.WorkflowNotFoundError, None),
        (409, {}, {"error": {"code": "instance_exists"}}, {}, opngw.InstanceExistsError, None),
        (409, {}, {"error": {"code": "instance_finished"}}, {}, opngw.InstanceFinishedError, None),
        (418, {}, b"", {}, opngw.OpngwError, "http_418"),
    ],
)
def test_response_errors(
    proxy: FakeProxy,
    status: int,
    headers: dict[str, str],
    body: object,
    call: dict[str, bool],
    cls: type[opngw.OpngwError],
    code: str | None,
) -> None:
    proxy.on("GET", "/x", Answer(status, body, headers))
    c = Call("GET", proxy.url + "/x", "b", **call)  # type: ignore[arg-type]
    response = HTTPClient().send(c)
    err = response_error(response, c)
    assert type(err) is cls
    assert err.status == status
    assert err.binding == "b"
    if code:
        assert err.code == code


def test_error_details(proxy: FakeProxy) -> None:
    proxy.on("GET", "/range", Answer(416, b"", {"content-range": "bytes */11"}))
    proxy.on("GET", "/method", Answer(405, b"", {"allow": "GET, HEAD"}))
    client = HTTPClient()
    c = Call("GET", proxy.url + "/range", "files")
    err = response_error(client.send(c), c)
    assert isinstance(err, opngw.RangeNotSatisfiableError)
    assert err.size == 11
    c = Call("GET", proxy.url + "/method")
    err = response_error(client.send(c), c)
    assert isinstance(err, opngw.MethodNotAllowedError)
    assert err.allow == "GET, HEAD"
    assert isinstance(err, opngw.OpngwError)
    assert "(method_not_allowed)" in str(err)
    assert isinstance(opngw.InvalidRequestError("x"), ValueError)
    assert isinstance(opngw.TimeoutError("x"), TimeoutError)
    proxy.on("HEAD", "/head", error(404, "binding_not_found"))
    c = Call("HEAD", proxy.url + "/head", object=True)
    assert isinstance(response_error(client.send(c), c), opngw.BindingNotFoundError)


def test_network_errors() -> None:
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        port = s.getsockname()[1]
    with pytest.raises(opngw.UnavailableError):
        HTTPClient().send(Call("GET", f"http://127.0.0.1:{port}/"))
    listener = socket.socket()
    listener.bind(("127.0.0.1", 0))
    listener.listen()
    try:
        url = f"http://127.0.0.1:{listener.getsockname()[1]}/"
        with pytest.raises(opngw.TimeoutError):
            HTTPClient(timeout=0.2).send(Call("GET", url))
    finally:
        listener.close()


def test_connections_are_reused(proxy: FakeProxy) -> None:
    proxy.on("GET", "/", Answer(body=b"x" * 10))
    client = HTTPClient()
    for _ in range(5):
        assert client.send(Call("GET", proxy.url + "/a")).read() == b"x" * 10
    pool = next(iter(client._pools.values()))
    assert len(pool._idle) == 1
    # A body closed before its end drops its connection.
    response = client.send(Call("GET", proxy.url + "/a"))
    assert response.body.read(3) == b"xxx"
    response.body.close()
    assert len(pool._idle) == 0
