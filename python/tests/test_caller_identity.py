"""Caller tokens (opngw ADR-0162, addendum 2026-12-08) against the shared vectors."""

from __future__ import annotations

import json
import os
import shutil
from pathlib import Path
from typing import Any

import pytest

import opngw
from opngw import _caller_identity as ci

IDENTITY = Path(__file__).parents[2] / "testdata" / "identity"
VECTORS: dict[str, Any] = json.loads((IDENTITY / "vectors.json").read_text())
NOW = float(VECTORS["now"])
APP = VECTORS["application"]
PREFIX = "spiffe://opngw/component/"


def _have_cryptography() -> bool:
    return ci._crypto() is not None


@pytest.fixture(params=["pure", "cryptography"])
def backend(request: pytest.FixtureRequest, monkeypatch: pytest.MonkeyPatch) -> str:
    if request.param == "cryptography":
        if not _have_cryptography():
            pytest.skip("cryptography is not installed")
    else:
        monkeypatch.setattr(ci, "_fast", False)
    return str(request.param)


def receiver(case: dict[str, Any] | None = None) -> opngw.CallerIdentity:
    case = case or {}
    environ = {"OPNGW_CALLERS": VECTORS["callers"]}
    if "callers" in case:
        environ["OPNGW_CALLERS"] = case["callers"]
    if case.get("unset_callers"):
        del environ["OPNGW_CALLERS"]
    now = float(case.get("now") or VECTORS["now"])
    return opngw.CallerIdentity(IDENTITY / VECTORS["receiver"], now=lambda: now, environ=environ)


def expect(case: dict[str, Any], identity: opngw.CallerIdentity, token: str, want: str) -> None:
    if want == "ok":
        caller = identity.verify(token)
        if case.get("caller"):
            assert caller.id == case["caller"], case["name"]
        return
    with pytest.raises(opngw.OpngwError) as info:
        identity.verify(token)
    assert info.value.code == want, case["name"]
    if want == "unauthorized":
        assert isinstance(info.value, opngw.RejectedError)
    else:
        assert isinstance(info.value, opngw.ConfigurationError)


@pytest.mark.parametrize("case", VECTORS["cases"], ids=[c["name"] for c in VECTORS["cases"]])
def test_vectors(case: dict[str, Any], backend: str) -> None:
    identity = receiver(case)
    expect(case, identity, case["token"], case["expect"])
    if case.get("repeat"):
        expect({"name": case["name"] + " again"}, identity, case["token"], "unauthorized")


def signer(**environ: str) -> opngw.CallerIdentity:
    return opngw.CallerIdentity(IDENTITY / "api", now=lambda: NOW, environ=environ)


def test_sign_verify(backend: str) -> None:
    token = signer().token("pay")
    pay = receiver()
    caller = pay.verify(token)
    assert caller == opngw.Caller(
        id=f"{PREFIX}{APP}/production/api",
        application=APP,
        environment="production",
        component="api",
    )
    with pytest.raises(opngw.RejectedError):
        pay.verify(token)
    # A full SPIFFE ID as audience, through the header helpers.
    token = signer().token(f"{PREFIX}{APP}/production/pay")
    parsed = opngw.parse_caller_authorization(opngw.caller_authorization(token))
    assert parsed == token
    assert pay.verify(parsed).component == "api"


def test_sign_refusals() -> None:
    late = opngw.CallerIdentity(IDENTITY / "api", now=lambda: NOW + 200 * 365 * 86400, environ={})
    with pytest.raises(opngw.ConfigurationError) as info:
        late.token("pay")
    assert info.value.code == "identity_unavailable"
    for bad in ["", "a/b", "spiffe://opngw/component/x/y"]:
        with pytest.raises(opngw.ConfigurationError) as info:
            signer().token(bad)
        assert info.value.code == "invalid"
    missing = opngw.CallerIdentity(IDENTITY / "nowhere", now=lambda: NOW, environ={})
    with pytest.raises(opngw.ConfigurationError) as info:
        missing.token("pay")
    assert info.value.code == "identity_unavailable"
    # OPNGW_APPLICATION and OPNGW_ENVIRONMENT name the sibling.
    token = signer(OPNGW_APPLICATION="app", OPNGW_ENVIRONMENT="staging").token("pay")
    with pytest.raises(opngw.RejectedError, match="another component"):
        receiver().verify(token)


def test_default_dir_from_environment(monkeypatch: pytest.MonkeyPatch) -> None:
    identity = opngw.CallerIdentity(environ={"OPNGW_IDENTITY_DIR": str(IDENTITY / "api")})
    assert identity.id().endswith("/api")
    monkeypatch.setattr(ci, "_default", None)
    monkeypatch.setenv("OPNGW_IDENTITY_DIR", str(IDENTITY / "pay"))
    monkeypatch.setenv("OPNGW_CALLERS", VECTORS["callers"])
    token = opngw.caller_token("pay")  # signed by pay for itself, at the real clock
    assert opngw.verify_caller(token).component == "pay"


@pytest.mark.parametrize(
    ("value", "want"),
    [
        ("Opngw-Identity abc", "abc"),
        ("opngw-identity   abc", "abc"),
        (" OPNGW-IDENTITY abc ", "abc"),
        ("Bearer abc", None),
        ("Opngw-Identity", None),
        ("Opngw-Identity a b", None),
    ],
)
def test_parse_caller_authorization(value: str, want: str | None) -> None:
    assert opngw.parse_caller_authorization(value) == want


def test_parse_callers() -> None:
    assert opngw.parse_callers(None) is None
    assert opngw.parse_callers(" ") is None
    assert opngw.parse_callers('{"version":1,"callers":["a/","b"]}') == ["a/", "b"]
    for bad in ['{"version":2,"callers":[]}', "[", '{"callers":[1]}', "[]"]:
        with pytest.raises(opngw.ConfigurationError) as info:
            opngw.parse_callers(bad)
        assert info.value.code == "invalid"
    assert ci._allowed([f"{PREFIX}a/p/"], f"{PREFIX}a/p/x")
    assert not ci._allowed([f"{PREFIX}a/p"], f"{PREFIX}a/p/x")
    assert opngw.CALLER_METADATA_KEY == "opngw-identity"


def test_rotation(tmp_path: Path) -> None:
    files = ("tls.crt", "tls.key", "ca.pem")
    for name in files:
        shutil.copy(IDENTITY / "api" / name, tmp_path / name)
    identity = opngw.CallerIdentity(tmp_path, now=lambda: NOW, environ={})
    assert identity.id().endswith("/api")
    for name in files:
        shutil.copy(IDENTITY / "pay" / name, tmp_path / name)
        st = os.stat(tmp_path / name)
        os.utime(tmp_path / name, ns=(st.st_atime_ns, st.st_mtime_ns + 60_000_000_000))
    assert identity.id().endswith("/pay")
