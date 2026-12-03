#!/usr/bin/env bash
# All quality gates of the opngw SDKs. Run before every commit; there is no CI.
#
# PostgreSQL integration tests run against a throwaway pgvector/pgvector:pg18 container on port 55433
# when Docker is reachable (Colima is picked up automatically). Set STRATA_TEST_PG_URL to use an
# existing server instead, or OPNGW_SDK_SKIP_PG=1 to skip them.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

step() { printf '\n\033[1;34m==> %s\033[0m\n' "$*"; }
require() {
  command -v "$1" >/dev/null 2>&1 || { echo "missing: $1 ($2)" >&2; exit 1; }
}
require node "brew install node"
require pnpm "brew install pnpm"

PG_CONTAINER=opngw-sdk-postgres
PG_PORT=55433
# PostgreSQL 18 with pgvector (Strata's vector columns and indexes).
PG_IMAGE="${OPNGW_SDK_PG_IMAGE:-pgvector/pgvector:pg18}"
started_pg=0
cleanup() {
  if [ "$started_pg" = 1 ]; then docker rm -f "$PG_CONTAINER" >/dev/null 2>&1 || true; fi
}
trap cleanup EXIT

if [ -z "${STRATA_TEST_PG_URL:-}" ] && [ "${OPNGW_SDK_SKIP_PG:-0}" != 1 ] && command -v docker >/dev/null 2>&1; then
  if [ -z "${DOCKER_HOST:-}" ] && docker context inspect colima >/dev/null 2>&1; then
    DOCKER_HOST="$(docker context inspect colima --format '{{.Endpoints.docker.Host}}')"
    export DOCKER_HOST
  fi
  if docker info >/dev/null 2>&1; then
    step "PostgreSQL: start $PG_IMAGE on 127.0.0.1:$PG_PORT"
    docker rm -f "$PG_CONTAINER" >/dev/null 2>&1 || true
    if docker run -d --name "$PG_CONTAINER" -p "127.0.0.1:$PG_PORT:5432" \
      -e POSTGRES_PASSWORD=strata -e POSTGRES_USER=strata -e POSTGRES_DB=strata \
      "$PG_IMAGE" >/dev/null; then
      started_pg=1
      for _ in $(seq 1 60); do
        if docker exec "$PG_CONTAINER" pg_isready -U strata -d strata -h 127.0.0.1 >/dev/null 2>&1; then break; fi
        sleep 0.5
      done
      export STRATA_TEST_PG_URL="postgres://strata:strata@127.0.0.1:$PG_PORT/strata"
    else
      echo "could not start $PG_IMAGE: PostgreSQL integration tests are skipped" >&2
    fi
  else
    echo "Docker not reachable: PostgreSQL integration tests are skipped" >&2
  fi
fi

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
  for d in README.md docs go scripts js/sdk/src js/sdk/test js/strata/src js/strata/test; do
    [ -e "$d" ] && gitleaks dir --no-banner --redact --log-level warn "$d"
  done
else
  echo "gitleaks not installed: secret scan skipped (brew install gitleaks)" >&2
fi

step "All gates passed"
