#!/usr/bin/env bash
# All quality gates of the opngw SDKs. Run before every commit and before tagging a release; the
# release workflow runs it too, there is no other CI.
#
# objects/ is an own module (modernc.org/sqlite): Durable Object classes in Go (opngw ADR-0121),
# kept out of the SDK's main module and its zip. dev/ likewise: the Go dev runtime.
#
# integration/ is an own module (pgx, modernc.org/sqlite): the Strata runtime's tests on a real
# SQLite always run there. The Go SDK's PostgreSQL integration tests run when
# OPNGW_SDK_TEST_PG_URL is set, or when ~/.config/opngw-dev-pg-url holds a connection URL (the
# shared dev server; never commit it). The Strata test creates a schema and a role of its own
# per run and drops them; the others only connect and query. OPNGW_SKIP_PG=1 skips them.
#
# The contract tests of the SDKs against a real bindings proxy (integration/contract_test.go,
# js/sdk/test/contract.test.ts, python/tests/test_contract.py, rust/tests/contract.rs) run when OPNGW_SDK_TEST_RPC_URL
# points at one: opngw-agent's test-only server (scripts/bindings-rpc-test-server.sh there).
# scripts/contract-tests.sh runs only those.
#
# Python (python/, the package opngw-sdk) runs through uv: ruff, mypy --strict, pytest on the
# oldest supported Python (3.10) and on uv's default, and a build of the sdist and wheel.
#
# Parity (parity.toml, scripts/parity.py): every feature of one SDK exists in every language.
# The check fails on a symbol the manifest names but the code lacks, on a feature without an
# entry for a language, and on a public name in no feature; tracked gaps fail too (the release
# workflow's OPNGW_PARITY_STRICT=1 is the default now); a gap with a reason under [known] passes.
#
# Rust (rust/, the crate opngw-sdk): cargo fmt --check, clippy -D warnings and the tests with
# every feature and without any, rustdoc without warnings, the MSRV (rust-version in Cargo.toml)
# when that toolchain is installed (`rustup toolchain install <msrv> --profile minimal`; the
# release workflow always checks it), and the files `cargo package` would upload. Build output
# goes to rust/target (ignored); `cargo clean` there frees it.
#
# .NET (dotnet/, opngw ADR-0132): dotnet format, a Release build with warnings as errors, the
# tests on net10.0 and on the floor net8.0, and the packages' contents (dotnet pack). Java
# (java/): Spotless, javac -Xlint:all -Werror, the tests, the jars with sources and Javadoc (mvn
# verify). Both use dotnet / mvn from PATH when present, else the pinned containers below
# (docker), with their package caches under ${XDG_CACHE_HOME:-~/.cache}/opngw-sdk and on the CPUs
# build-cpus names when it exists. Their contract tests run inside the same test runs when
# OPNGW_SDK_TEST_RPC_URL is set (the containers use the host's network).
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
require uv "brew install uv"
require cargo "brew install rustup && rustup default stable"
command -v dotnet >/dev/null 2>&1 || require docker "the .NET SDK (brew install dotnet) or docker for its container"
command -v mvn >/dev/null 2>&1 || require docker "Maven and JDK 21 (brew install maven openjdk@21) or docker for their container"
. "$ROOT/scripts/toolchains.sh"

step "Parity of the SDKs (parity.toml)"
# Strict: a tracked gap fails the gate (a gap with a reason under [known] in parity.toml passes).
# OPNGW_PARITY_LENIENT=1 lists tracked gaps without failing, for work in progress only.
uv run --no-project --python '>=3.11' scripts/parity.py ${OPNGW_PARITY_LENIENT:+--lenient} --strict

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

step "Go: Durable Object classes (objects module)"
(cd objects && go vet ./... && go test -count=1 -race ./...)
if [ -x "$staticcheck_bin" ]; then (cd objects && "$staticcheck_bin" ./...); fi

step "Go: dev runtime (dev module)"
(cd dev && go vet ./... && go test -count=1 -race ./...)
if [ -x "$staticcheck_bin" ]; then (cd dev && "$staticcheck_bin" ./...); fi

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

cd python
step "Python: install"
uv sync --locked

step "Python: version and license match the other SDKs"
uv run --locked --no-sync python - <<'PY'
import json, re, sys
js = json.load(open("../js/sdk/package.json"))["version"]
py = re.search(r'^version = "([^"]+)"', open("pyproject.toml").read(), re.M).group(1)
# npm X.Y.Z-beta.N is PEP 440 X.Y.ZbN: one tag vX.Y.Z… releases npm, Go and PyPI.
want = re.sub(r"-beta\.(\d+)$", r"b\1", js)
init = re.search(r'__version__ = "([^"]+)"', open("src/opngw/__init__.py").read())
if py != want or not init or init.group(1) != py:
    sys.exit(f"python version {py} (__init__ {init and init.group(1)}) does not match js/sdk {js} (want {want})")
if open("LICENSE", "rb").read() != open("../LICENSE", "rb").read():
    sys.exit("python/LICENSE differs from LICENSE")
PY

step "Python: formatting"
uv run --locked ruff format --check

step "Python: lint"
uv run --locked ruff check

step "Python: typecheck (mypy --strict)"
uv run --locked mypy

step "Python: tests (Python 3.10, the oldest supported)"
uv run --locked --isolated --python 3.10 pytest -q

step "Python: tests (uv's default Python)"
uv run --locked pytest -q

step "Python: build (sdist and wheel)"
pydist="$(mktemp -d)"
trap 'rm -rf "$pydist"' EXIT
uv build --quiet --out-dir "$pydist"
uv run --locked --no-sync python - "$pydist" <<'PY'
import pathlib, sys, zipfile
wheel = next(pathlib.Path(sys.argv[1]).glob("*.whl"))
names = zipfile.ZipFile(wheel).namelist()
assert "opngw/py.typed" in names, names
assert not [n for n in names if n.startswith("tests/") or "/tests/" in n], names
print(f"{wheel.name}: {len(names)} files")
PY
cd "$ROOT"

cd rust
step "Rust: version and license match the other SDKs"
rust_version="$(sed -n 's/^version = "\(.*\)"$/\1/p' Cargo.toml | head -1)"
js_version="$(node -p 'require("../js/sdk/package.json").version')"
# Cargo takes npm's X.Y.Z and X.Y.Z-beta.N as they are: one tag vX.Y.Z… releases every SDK.
[ "$rust_version" = "$js_version" ] || { echo "rust/Cargo.toml version $rust_version does not match js/sdk $js_version" >&2; exit 1; }
cmp -s LICENSE ../LICENSE || { echo "rust/LICENSE differs from LICENSE" >&2; exit 1; }

step "Rust: formatting"
cargo fmt --check

step "Rust: clippy (every feature, and none)"
cargo clippy --locked --all-features --all-targets -- -D warnings
cargo clippy --locked --no-default-features --lib -- -D warnings

step "Rust: tests (every feature, and none)"
cargo test --locked --all-features
cargo test --locked --no-default-features --lib --tests

step "Rust: docs"
RUSTDOCFLAGS="-D warnings" cargo doc --locked --all-features --no-deps --quiet

msrv="$(sed -n 's/^rust-version = "\(.*\)"$/\1/p' Cargo.toml)"
if rustup run "$msrv" cargo --version >/dev/null 2>&1; then
  step "Rust: MSRV $msrv"
  cargo "+$msrv" check --locked --all-features --all-targets --quiet
else
  echo "Rust $msrv not installed: MSRV check skipped (rustup toolchain install $msrv --profile minimal)" >&2
fi

step "Rust: package contents"
files="$(cargo package --locked --allow-dirty --list)"
for f in Cargo.toml src/lib.rs README.md LICENSE; do
  echo "$files" | grep -qx "$f" || { echo "the crate misses $f" >&2; exit 1; }
done
if echo "$files" | grep -E '^(tests/|target/|go\.mod)'; then echo "the crate holds files it should not" >&2; exit 1; fi
echo "crate: $(echo "$files" | wc -l | tr -d ' ') files"
cd "$ROOT"

js_version="$(node -p 'require("./js/sdk/package.json").version')"

cd dotnet
step ".NET: version and license match the other SDKs"
props_version="$(sed -n 's:.*<Version>\(.*\)</Version>.*:\1:p' Directory.Build.props)"
const_version="$(sed -n 's/.*const string Version = "\(.*\)";.*/\1/p' src/Opngw.Sdk/Sdk.cs)"
[ "$props_version" = "$js_version" ] && [ "$const_version" = "$js_version" ] ||
  { echo "dotnet version $props_version (Sdk.Version $const_version) does not match js/sdk $js_version" >&2; exit 1; }
grep -q '<PackageLicenseExpression>AGPL-3.0-only</PackageLicenseExpression>' Directory.Build.props ||
  { echo "dotnet packages must be AGPL-3.0-only" >&2; exit 1; }

step ".NET: restore (locked)"
dotnet_ restore Opngw.Sdk.sln -p:ContinuousIntegrationBuild=true

step ".NET: formatting and analyzers"
dotnet_ format Opngw.Sdk.sln --verify-no-changes --no-restore

step ".NET: build (Release, warnings as errors)"
dotnet_ build Opngw.Sdk.sln -c Release --no-restore -p:ContinuousIntegrationBuild=true

step ".NET: tests (net10.0)"
dotnet_ test Opngw.Sdk.sln -c Release --no-build -f net10.0

step ".NET: packages"
nupkgs="$(mktemp -d "$ROOT/dotnet/.packages.XXXXXX")"
dotnet_ pack Opngw.Sdk.sln -c Release --no-build -o "$nupkgs"
python3 - "$nupkgs" "$js_version" <<'NUPKG'
import pathlib, sys, zipfile
out, version = pathlib.Path(sys.argv[1]), sys.argv[2]
pkgs = sorted(out.glob("*.nupkg"))
assert pkgs, "no packages"
for pkg in pkgs:
    assert pkg.name.endswith(f".{version}.nupkg"), pkg.name
    names = zipfile.ZipFile(pkg).namelist()
    pid = pkg.name[: -len(f".{version}.nupkg")]
    for want in ("README.md", "LICENSE", f"lib/net8.0/{pid}.dll", f"lib/net8.0/{pid}.xml"):
        assert want in names, f"{pkg.name} misses {want}: {names}"
    assert not [n for n in names if "Tests" in n], names
    print(f"{pkg.name}: {len(names)} files")
NUPKG
rm -rf "$nupkgs"

step ".NET: tests (net8.0, the floor)"
# Last .NET step: it restores the projects for net8.0 alone (lock files of their own in obj/), which the
# steps above must not see.
if command -v docker >/dev/null 2>&1; then
  in_container "$DOTNET8_IMAGE" dotnet test Opngw.Sdk.sln -c Release -f net8.0 \
    -p:TargetFrameworks=net8.0 -p:RestoreLockedMode=false -p:NuGetLockFilePath=obj/net8.packages.lock.json
elif dotnet --list-runtimes | grep -q '^Microsoft.NETCore.App 8\.'; then
  dotnet test Opngw.Sdk.sln -c Release --no-build -f net8.0
else
  echo "no .NET 8 runtime and no docker: net8.0 tests skipped" >&2
fi
cd "$ROOT"

cd java
step "Java: version and license match the other SDKs"
pom_version="$(sed -n 's:^  <version>\(.*\)</version>.*:\1:p' pom.xml | head -1)"
const_version="$(sed -n 's/.*String VERSION = "\(.*\)";.*/\1/p' sdk/src/main/java/com/opngw/sdk/Sdk.java)"
[ "$pom_version" = "$js_version" ] && [ "$const_version" = "$js_version" ] ||
  { echo "java version $pom_version (Sdk.VERSION $const_version) does not match js/sdk $js_version" >&2; exit 1; }
for pom in */pom.xml; do
  grep -q "<version>$js_version</version>" "$pom" || { echo "$pom does not name the parent version $js_version" >&2; exit 1; }
done
grep -q '<name>AGPL-3.0-only</name>' pom.xml || { echo "java modules must be AGPL-3.0-only" >&2; exit 1; }

step "Java: formatting, build (-Werror), tests, jars with sources and Javadoc"
mvn_ spotless:check verify

step "Java: jars"
for module in */pom.xml; do
  module="${module%/pom.xml}"
  artifact="$(sed -n 's:^  <artifactId>\(.*\)</artifactId>:\1:p' "$module/pom.xml" | head -1)"
  for suffix in "" -sources -javadoc; do
    [ -f "$module/target/$artifact-$js_version$suffix.jar" ] ||
      { echo "missing $module/target/$artifact-$js_version$suffix.jar" >&2; exit 1; }
  done
  contents="$(python3 -c 'import sys, zipfile; print("\n".join(zipfile.ZipFile(sys.argv[1]).namelist()))' "$module/target/$artifact-$js_version.jar")"
  for f in META-INF/LICENSE module-info.class; do
    echo "$contents" | grep -qx "$f" || { echo "$artifact.jar misses $f" >&2; exit 1; }
  done
  echo "$artifact-$js_version.jar: $(echo "$contents" | wc -l | tr -d ' ') files"
done
cd "$ROOT"

if command -v gitleaks >/dev/null 2>&1; then
  step "Secrets: gitleaks"
  # Committed history plus the working tree's sources (node_modules and builds left out).
  if git rev-parse --verify -q HEAD >/dev/null; then gitleaks git --no-banner --redact --log-level warn .; fi
  for d in README.md docs scripts js/sdk/src js/sdk/test python/src python/tests python/examples python/README.md dotnet/src dotnet/tests java/sdk/src .github $(git ls-files -co --exclude-standard -- '*.go'); do
    [ -e "$d" ] && gitleaks dir --no-banner --redact --log-level warn "$d"
  done
else
  echo "gitleaks not installed: secret scan skipped (brew install gitleaks)" >&2
fi

step "All gates passed"
