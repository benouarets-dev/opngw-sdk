#!/usr/bin/env bash
# Contract tests of the SDKs (Go, TypeScript, Python, Rust, C#, Java) against a real bindings proxy: opngw-agent's test-only RPC server,
# a real storage node and database node behind it. Start it in the opngw-agent repository:
#
#   scripts/bindings-rpc-test-server.sh 127.0.0.1:7787
#
# then run here:
#
#   scripts/contract-tests.sh [http://127.0.0.1:7787]
#
# The URL defaults to OPNGW_SDK_TEST_RPC_URL. scripts/check.sh runs the same tests (with all
# others) when OPNGW_SDK_TEST_RPC_URL is set, and skips them otherwise.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
export OPNGW_SDK_TEST_RPC_URL="${1:-${OPNGW_SDK_TEST_RPC_URL:-}}"
[ -n "$OPNGW_SDK_TEST_RPC_URL" ] || { echo "usage: $0 <bindings RPC URL> (or set OPNGW_SDK_TEST_RPC_URL)" >&2; exit 2; }
curl -fsS -o /dev/null "$OPNGW_SDK_TEST_RPC_URL/v1/bindings" ||
  { echo "no bindings RPC at $OPNGW_SDK_TEST_RPC_URL" >&2; exit 1; }

printf '\n\033[1;34m==> Go: contract tests\033[0m\n'
(cd "$ROOT/integration" && go test -count=1 -run '^TestContract' -v ./... | grep -E '^(---|ok|FAIL|PASS)|_test.go')

printf '\n\033[1;34m==> TypeScript: contract tests\033[0m\n'
(cd "$ROOT/js/sdk" && pnpm exec vitest run test/contract.test.ts)

printf '\n\033[1;34m==> Python: contract tests\033[0m\n'
(cd "$ROOT/python" && uv run --locked pytest -q tests/test_contract.py)

printf '\n\033[1;34m==> Rust: contract tests\033[0m\n'
(cd "$ROOT/rust" && cargo test --locked --all-features --test contract)

# .NET and Java (opngw ADR-0132): their contract tests are classes of the test projects; the
# toolchains come from PATH or the pinned containers (scripts/toolchains.sh, host network).
. "$ROOT/scripts/toolchains.sh"

printf '\n\033[1;34m==> C#: contract tests\033[0m\n'
(cd "$ROOT/dotnet" && dotnet_ test Opngw.Sdk.sln -f net10.0 --filter 'Category=Contract')

printf '\n\033[1;34m==> Java: contract tests\033[0m\n'
(cd "$ROOT/java" && mvn_ -q test -Dtest='*ContractTest' -Dsurefire.failIfNoSpecifiedTests=false)
