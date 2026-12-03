#!/usr/bin/env bash
# Publishes @opngw/sdk (js/sdk) from this machine. Normally a pushed tag v<version> does this in GitHub
# Actions (.github/workflows/release.yml, with npm provenance); this script is the fallback. The same
# tag is the version of the Go module (the repository root): pushing it publishes the Go module.
#
#   scripts/publish.sh                          # version from js/sdk/package.json; tags v<version>
#   OPNGW_PUBLISH_DRY_RUN=1 scripts/publish.sh  # gate and `npm publish --dry-run`, nothing published
#
# A version X.Y.Z goes to the npm dist-tag `latest`, X.Y.Z-beta.N (any prerelease suffix) to `beta`.
# Provenance needs a CI identity, so a local publish has none. Needs npm signed in (`npm login`)
# with publish rights on the @opngw scope.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"
DRY_RUN="${OPNGW_PUBLISH_DRY_RUN:-0}"

step() { printf '\n\033[1;34m==> %s\033[0m\n' "$*"; }
for tool in node pnpm npm git; do
  command -v "$tool" >/dev/null 2>&1 || { echo "missing: $tool" >&2; exit 1; }
done

PKG=js/sdk
name="$(node -p "require('./$PKG/package.json').name")"
version="$(node -p "require('./$PKG/package.json').version")"
tag="v$version"
if [[ "$version" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]]; then
  dist_tag=latest
elif [[ "$version" =~ ^[0-9]+\.[0-9]+\.[0-9]+-[0-9A-Za-z.-]+$ ]]; then
  dist_tag=beta
else
  echo "version $version is neither X.Y.Z nor X.Y.Z-beta.N" >&2
  exit 1
fi

if [[ "$DRY_RUN" != 1 ]]; then
  [[ -z "$(git status --porcelain --untracked-files=no)" ]] || { echo "commit your changes first" >&2; exit 1; }
  npm whoami >/dev/null 2>&1 || { echo "not signed in to npm: npm login" >&2; exit 1; }
  if npm view "$name@$version" version >/dev/null 2>&1; then
    echo "$name@$version is already published; raise the version in $PKG/package.json" >&2
    exit 1
  fi
fi

step "Gate"
scripts/check.sh

if [[ "$DRY_RUN" = 1 ]]; then
  step "Dry run: $name@$version ($dist_tag)"
  (cd "$PKG" && npm publish --dry-run --access public --tag "$dist_tag")
  exit 0
fi

step "Publish $name@$version ($dist_tag)"
(cd "$PKG" && npm publish --access public --tag "$dist_tag")
if ! git rev-parse -q --verify "refs/tags/$tag" >/dev/null; then
  git tag -a "$tag" -m "$name $version"
  echo "tagged $tag (not pushed)"
fi
