#!/usr/bin/env bash
# Builds the release assets for one version into dist/ (usage: scripts/release-build.sh <version>):
#   dist/bifromq-otel-<version>.jar  the plugin jar (every unit test runs first)
#   dist/plugin.properties           its pf4j descriptor, for the release image (--build-context jar=dist)
#   dist/SHA256SUMS                  sha256 of the jar, the one file a release publishes beside it
# semantic-release runs it as its prepare step; CI runs it on every pull request with a made-up
# version, so a broken release build fails before it reaches main. Needs Docker with buildx.
set -euo pipefail

version=${1:?usage: scripts/release-build.sh <version>}
root=$(cd "$(dirname "$0")/.." && pwd)
dist=$root/dist

rm -rf "$dist"
mkdir -p "$dist"
# BUILDX_CACHE_FROM (optional): a buildx --cache-from value, e.g. CI's shared cache, so the
# dependency layer is not downloaded again.
cache=()
if [ -n "${BUILDX_CACHE_FROM:-}" ]; then cache=(--cache-from "$BUILDX_CACHE_FROM"); fi
docker buildx build ${cache[@]+"${cache[@]}"} --target jar --build-arg "VERSION=$version" --output "type=local,dest=$dist" "$root"

jar="bifromq-otel-$version.jar"
test -f "$dist/$jar" || { echo "release-build: $dist/$jar was not built" >&2; exit 1; }
test -f "$dist/plugin.properties" || { echo "release-build: $dist/plugin.properties was not built" >&2; exit 1; }
grep -qx "plugin.version=$version" "$dist/plugin.properties" ||
  { echo "release-build: plugin.properties does not name version $version" >&2; exit 1; }
cd "$dist"
if command -v sha256sum >/dev/null; then
  sha256sum "$jar" >SHA256SUMS
else
  shasum -a 256 "$jar" >SHA256SUMS
fi
cat SHA256SUMS

# Whoever downloads a release checks it with SHA256SUMS, so every file it names must be published.
python3 - "$root/.releaserc.json" SHA256SUMS <<'PY'
import fnmatch, json, sys

plugins = json.load(open(sys.argv[1]))["plugins"]
options = next(p[1] for p in plugins if isinstance(p, list) and p[0] == "@semantic-release/github")
published = [asset["path"] for asset in options["assets"]]
for line in open(sys.argv[2]):
    name = "dist/" + line.split()[1]
    if not any(fnmatch.fnmatch(name, pattern) for pattern in published):
        sys.exit(f"release-build: SHA256SUMS names {name}, which .releaserc.json does not publish")
PY
