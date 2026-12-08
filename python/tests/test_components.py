from __future__ import annotations

import json

import pytest

import opngw
from opngw import Component, ConfigurationError, component, components, parse_components

EXAMPLE = json.dumps(
    {
        "version": 1,
        "extra": True,
        "components": {
            "api": {
                "host": "api",
                "port": 8080,
                "protocol": "http",
                "url": "http://api:8080",
                "weight": 3,
            },
            "rpc": {
                "host": "rpc",
                "port": 9090,
                "protocol": "grpc",
                "url": "https://rpc:9090",
                "tls": True,
            },
            "cache": {"host": "cache", "port": 6379, "protocol": "tcp"},
        },
    }
)


def test_parse_full_example() -> None:
    found = parse_components(EXAMPLE)
    assert found == {
        "api": Component("api", 8080, "http", "http://api:8080"),
        "rpc": Component("rpc", 9090, "grpc", "https://rpc:9090", tls=True),
        "cache": Component("cache", 6379, "tcp"),
    }
    assert found["rpc"].address == "rpc:9090"
    assert found["cache"].url is None


def test_missing_or_empty_is_no_components(monkeypatch: pytest.MonkeyPatch) -> None:
    assert parse_components(None) == {}
    assert parse_components("") == {}
    assert parse_components("  ") == {}
    monkeypatch.delenv("OPNGW_COMPONENTS", raising=False)
    assert components() == {}


def test_newer_version_is_an_error() -> None:
    with pytest.raises(ConfigurationError, match="OPNGW_COMPONENTS"):
        parse_components('{"version": 2, "components": {}}')


def test_malformed_json_is_an_error() -> None:
    with pytest.raises(ConfigurationError, match="OPNGW_COMPONENTS"):
        parse_components("{not json")


def test_component_from_the_environment(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setenv("OPNGW_COMPONENTS", EXAMPLE)
    assert component("api").url == "http://api:8080"
    assert opngw.components()["cache"].address == "cache:6379"
    with pytest.raises(ConfigurationError, match="OPNGW_COMPONENTS") as raised:
        component("nope")
    assert raised.value.code == "component_not_found"
