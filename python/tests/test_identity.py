"""X-Opngw-Identity verification against the vectors shared by every SDK (testdata/)."""

from __future__ import annotations

import json
from pathlib import Path
from typing import Any

import pytest

import opngw
from opngw import identity

VECTORS = json.loads((Path(__file__).parents[2] / "testdata" / "identity.json").read_text())


@pytest.mark.parametrize("pure", [False, True], ids=["default", "pure-python"])
@pytest.mark.parametrize("case", VECTORS["cases"], ids=[c["name"] for c in VECTORS["cases"]])
def test_vectors(case: dict[str, Any], pure: bool, monkeypatch: pytest.MonkeyPatch) -> None:
    if pure:
        monkeypatch.setattr(identity, "_verify_ed25519", identity._verify_pure)
    options: dict[str, Any] = {"keys": VECTORS["jwks"], "audience": VECTORS["audience"]}
    if case["expect"] != "ok":
        with pytest.raises(opngw.IdentityError) as error:
            opngw.verify_identity(case["token"], now=case["now"], **options)
        assert error.value.reason == case["expect"]
        return
    got = opngw.verify_identity(case["token"], now=case["now"], **options)
    for name, want in (case.get("identity") or {}).items():
        assert getattr(got, name) == want


def test_missing_header() -> None:
    with pytest.raises(opngw.IdentityError, match="missing"):
        opngw.verify_identity(None, keys=[], audience="a")


def test_remote_keys_refetch_rate_limited() -> None:
    fetches: list[str] = []
    served: list[Any] = []

    def fetch(url: str) -> Any:
        fetches.append(url)
        return {"keys": list(served)}

    ok = VECTORS["cases"][0]
    keys = opngw.RemoteIdentityKeys("https://gw.example/jwks", refresh_gap=3600, fetch=fetch)
    options: dict[str, Any] = {"keys": keys, "audience": VECTORS["audience"], "now": ok["now"]}
    with pytest.raises(opngw.IdentityError, match="unknown_key"):
        opngw.verify_identity(ok["token"], **options)
    served.extend(VECTORS["jwks"]["keys"])
    with pytest.raises(opngw.IdentityError, match="unknown_key"):
        opngw.verify_identity(ok["token"], **options)
    assert len(fetches) == 1
    keys.refresh_gap = 0
    assert opngw.verify_identity(ok["token"], **options).subject == "key:k_123"
    assert len(fetches) == 2
