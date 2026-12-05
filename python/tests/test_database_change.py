"""Database change events (opngw ADR-0128 §2) and claims for row-level security (ADR-0129)."""

from __future__ import annotations

import json
from typing import Any

import pytest

import opngw

# ADR-0128 §2's example.
SQLITE: dict[str, Any] = {
    "id": "db:0000000000000042",
    "cursor": "0000000000000042",
    "database": "db",
    "engine": "sqlite",
    "type": "UPDATE",
    "schema": "main",
    "table": "orders",
    "commit_timestamp": "2026-12-05T10:00:00.123Z",
    "primary_key": {"id": 42},
    "record": {"id": 42, "status": "paid", "total": 1200},
    "old_record": {"id": 42},
}

POSTGRES: dict[str, Any] = {
    "id": "shop:00000000016B3748-00000002",
    "cursor": "00000000016B3748-00000002",
    "database": "shop",
    "engine": "postgres",
    "type": "DELETE",
    "schema": "public",
    "table": "orders",
    "commit_timestamp": "2026-12-05T10:00:01.5Z",
    "primary_key": {"id": "9007199254740993"},
    "record": None,
    "old_record": {"id": "9007199254740993"},
    "too_large": True,
    "webhook": "orders-to-queue",
}


@pytest.mark.parametrize("body", [SQLITE, json.dumps(SQLITE), json.dumps(SQLITE).encode()])
def test_parse_sqlite(body: Any) -> None:
    change = opngw.parse_database_change(body)
    assert change == opngw.DatabaseChange(
        id="db:0000000000000042",
        cursor="0000000000000042",
        database="db",
        engine="sqlite",
        type="UPDATE",
        schema="main",
        table="orders",
        commit_timestamp="2026-12-05T10:00:00.123Z",
        primary_key={"id": 42},
        record={"id": 42, "status": "paid", "total": 1200},
        old_record={"id": 42},
    )
    assert not change.too_large
    assert change.webhook is None


def test_parse_postgres() -> None:
    change = opngw.parse_database_change(POSTGRES)
    assert change.engine == "postgres"
    assert change.type == "DELETE"
    assert change.record is None
    assert change.old_record == {"id": "9007199254740993"}
    assert change.too_large
    assert change.webhook == "orders-to-queue"


@pytest.mark.parametrize(
    "body",
    [
        "not json",
        "[1]",
        {**SQLITE, "id": 42},
        {k: v for k, v in SQLITE.items() if k != "table"},
        {**SQLITE, "engine": "mysql"},
        {**SQLITE, "type": "UPSERT"},
        {**SQLITE, "record": [1]},
        {**SQLITE, "too_large": "yes"},
        {**SQLITE, "webhook": True},
    ],
)
def test_parse_rejects(body: Any) -> None:
    with pytest.raises(opngw.InvalidRequestError):
        opngw.parse_database_change(body)


def test_identity_claims() -> None:
    identity = opngw.Identity(
        subject="u-1",
        auth_method="oauth",
        issuer="https://login.example",
        tenant="acme",
        organization="org-1",
        client_id="web",
        scopes=["orders:read"],
        permissions=["admin"],
        token_id="jti-1",
    )
    assert opngw.identity_claims(identity) == {
        "sub": "u-1",
        "role": "authenticated",
        "iss": "https://login.example",
        "auth_method": "oauth",
        "tenant": "acme",
        "organization": "org-1",
        "scopes": ["orders:read"],
        "permissions": ["admin"],
        "client_id": "web",
    }
    key = opngw.Identity(subject="key:k1", auth_method="api_key", key_id="k1")
    assert opngw.identity_claims(key) == {
        "sub": "key:k1",
        "role": "authenticated",
        "auth_method": "api_key",
        "scopes": [],
        "permissions": [],
        "key_id": "k1",
    }


def test_claims_statement() -> None:
    assert opngw.CLAIMS_SETTING == "request.jwt.claims"
    claims = {"sub": "u-1", "role": "authenticated"}
    params = ['{"sub":"u-1","role":"authenticated"}']
    assert opngw.claims_statement(claims) == (
        "SELECT set_config('request.jwt.claims', $1, true)",
        params,
    )
    assert opngw.claims_statement(claims, paramstyle="format") == (
        "SELECT set_config('request.jwt.claims', %s, true)",
        params,
    )
    with pytest.raises(ValueError, match="paramstyle"):
        opngw.claims_statement(claims, paramstyle="qmark")  # type: ignore[arg-type]
    with pytest.raises(opngw.InvalidRequestError):
        opngw.claims_statement(["a"])  # type: ignore[arg-type]
