# shellcheck shell=bash
# The .NET and Java toolchains of scripts/check.sh and scripts/contract-tests.sh (opngw ADR-0132):
# dotnet and mvn from PATH when present, else these pinned containers (docker), with package
# caches under ${XDG_CACHE_HOME:-~/.cache}/opngw-sdk, the host's network (contract tests reach a
# bindings RPC server on loopback) and the CPUs build-cpus names when it exists. Sourced; needs ROOT.

DOTNET_IMAGE="mcr.microsoft.com/dotnet/sdk:10.0.404-noble"
DOTNET8_IMAGE="mcr.microsoft.com/dotnet/sdk:8.0.428-noble"
MAVEN_IMAGE="maven:3.9.16-eclipse-temurin-21-noble"
tool_cache="${XDG_CACHE_HOME:-$HOME/.cache}/opngw-sdk"

in_container() {
  local image=$1
  shift
  mkdir -p "$tool_cache/home" "$tool_cache/nuget" "$tool_cache/m2"
  local cpus=()
  if command -v build-cpus >/dev/null 2>&1; then cpus=(--cpuset-cpus "$(build-cpus)"); fi
  docker run --rm --network host --user "$(id -u):$(id -g)" "${cpus[@]}" \
    -e HOME=/cache/home -e NUGET_PACKAGES=/cache/nuget -e DOTNET_CLI_TELEMETRY_OPTOUT=1 \
    -e DOTNET_NOLOGO=1 -e DOTNET_SKIP_FIRST_TIME_EXPERIENCE=1 -e OPNGW_SDK_TEST_RPC_URL \
    -v "$tool_cache:/cache" -v "$ROOT:$ROOT" -w "$PWD" "$image" "$@"
}

dotnet_() {
  if command -v dotnet >/dev/null 2>&1; then dotnet "$@"; else in_container "$DOTNET_IMAGE" dotnet "$@"; fi
}

mvn_() {
  if command -v mvn >/dev/null 2>&1; then
    mvn -B -ntp "$@"
  else
    in_container "$MAVEN_IMAGE" mvn -B -ntp -Dmaven.repo.local=/cache/m2 "$@"
  fi
}
