#!/usr/bin/env bash
# All quality gates of the opngw SDKs. Run before every commit and before tagging a release; the
# release workflow runs it too, there is no other CI.
#
# integration/ is an own module (pgx, modernc.org/sqlite): the Strata runtime's tests on a real
# SQLite always run there. The Go SDK's PostgreSQL integration tests run when
# OPNGW_SDK_TEST_PG_URL is set, or when ~/.config/opngw-dev-pg-url holds a connection URL (the
# shared dev server; never commit it). The Strata test creates a schema and a role of its own
# per run and drops them; the others only connect and query. OPNGW_SKIP_PG=1 skips them.
#
# The contract tests of both SDKs against a real bindings proxy (integration/contract_test.go,
# js/sdk/test/contract.test.ts) run when OPNGW_SDK_TEST_RPC_URL points at one: opngw-agent's
# test-only server (scripts/bindings-rpc-test-server.sh there). scripts/contract-tests.sh runs
# only those.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

step() { printf '\n\033[1;34m==> %s\033[0m\n' "$*"; }
require() {
  command -v "$1" >/dev/null 2>&1 || { echo "missing: $1 ($2)" >&2; exit 1; }
}
require node "brew install node"
require pnpm "brew install pnpm"
require go "brew install go"

step "Go: formatting"
unformatted="$(git ls-files -co --exclude-standard -- '*.go' | xargs gofmt -l)"
[ -z "$unformatted" ] || { echo "gofmt needed:" >&2; echo "$unformatted" >&2; exit 1; }

step "Go: vet and tests (SDK module)"
go vet ./...
go test -count=1 ./...

staticcheck_bin="$(command -v staticcheck || echo "$(go env GOPATH)/bin/staticcheck")"
if [ -x "$staticcheck_bin" ]; then
  step "Go: staticcheck"
  "$staticcheck_bin" ./...
else
  echo "staticcheck not installed: skipped (go install honnef.co/go/tools/cmd/staticcheck@latest)" >&2
fi

step "Go: vet (tools module)"
(cd scripts && go vet ./...)

if [ "${OPNGW_SKIP_PG:-0}" = 1 ]; then
  unset OPNGW_SDK_TEST_PG_URL
elif [ -z "${OPNGW_SDK_TEST_PG_URL:-}" ] && [ -r "$HOME/.config/opngw-dev-pg-url" ]; then
  OPNGW_SDK_TEST_PG_URL="$(cat "$HOME/.config/opngw-dev-pg-url")"
  export OPNGW_SDK_TEST_PG_URL
fi
[ -n "${OPNGW_SDK_TEST_PG_URL:-}" ] || echo "OPNGW_SDK_TEST_PG_URL not set: PostgreSQL integration tests are skipped" >&2
[ -n "${OPNGW_SDK_TEST_RPC_URL:-}" ] || echo "OPNGW_SDK_TEST_RPC_URL not set: contract tests against a real bindings proxy are skipped" >&2
step "Go: integration tests (integration module)"
(cd integration && go vet ./... && go test -count=1 ./...)

step "Go: module zip as the Go proxy builds it"
(cd scripts && go run ./modzip -repo ..)

cd js
step "JS: install"
pnpm install --frozen-lockfile

step "JS: formatting"
pnpm format:check

step "JS: lint"
pnpm lint

step "JS: typecheck"
pnpm typecheck

step "JS: tests"
pnpm test

step "JS: build"
pnpm build
cd "$ROOT"

if command -v gitleaks >/dev/null 2>&1; then
  step "Secrets: gitleaks"
  # Committed history plus the working tree's sources (node_modules and builds left out).
  if git rev-parse --verify -q HEAD >/dev/null; then gitleaks git --no-banner --redact --log-level warn .; fi
  for d in README.md docs scripts js/sdk/src js/sdk/test .github $(git ls-files -co --exclude-standard -- '*.go'); do
    [ -e "$d" ] && gitleaks dir --no-banner --redact --log-level warn "$d"
  done
else
  echo "gitleaks not installed: secret scan skipped (brew install gitleaks)" >&2
fi

step "All gates passed"
