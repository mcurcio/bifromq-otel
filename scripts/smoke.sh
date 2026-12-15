#!/usr/bin/env bash
# Smoke test of a built plugin image (usage: scripts/smoke.sh <image>), run by CI on every build
# and runnable locally:
#   - the image holds exactly two files, /plugin.properties and /lib/bifromq-otel.jar (pf4j's
#     plugin-directory layout);
#   - the descriptor and the jar's manifest name the same plugin (id, class, version);
#   - META-INF/extensions.idx names only the event listener;
#   - every bundled class is relocated under the plugin's own package: no io/opentelemetry/ or
#     io/prometheus/ class is left where another copy in the broker could meet it;
#   - no package the broker supplies (or that must not load twice) and no native library is bundled;
#   - every META-INF/services file is renamed to, and names, relocated classes;
#   - every bundled class the plugin names in a string (the loggers it turns off) is in the jar
#     under that name: neither the relocation nor a library update may leave the string behind;
#   - the jar carries this repository's LICENSE and NOTICE, and NOTICE the BSD text that the bundled
#     protobuf-derived code requires (the bundled libraries' licences ask for it);
#   - no README line pins a concrete plugin version (they go stale: write <version>).
set -euo pipefail

image=${1:?usage: smoke.sh <image>}
want_id=bifromq-otel
want_class=io.github.mcurcio.bifromq.otel.BifromqOtelPlugin
want_extensions=io.github.mcurcio.bifromq.otel.ActivityListener
own=io/github/mcurcio/bifromq/otel/
shaded=io.github.mcurcio.bifromq.otel.shaded.
# The broker's own (or not needed): slf4j, pf4j, the BifroMQ API, protobuf, micrometer, netty; and
# what the OTLP exporter would pull in with okhttp (okhttp, okio, Kotlin).
forbidden='(^|/)(org/slf4j|org/pf4j|org/apache/bifromq|com/google/protobuf|io/micrometer|io/netty|okhttp3|okio|kotlin)/'
# Unrelocated copies of the bundled libraries, at the jar's root or under a versioned entry.
unrelocated='^(META-INF/versions/[0-9]+/)?io/(opentelemetry|prometheus)/'
# Native libraries: one loaded by two class loaders fails.
native='\.(so|jnilib|dll|dylib)$|^META-INF/native/'

root=$(cd "$(dirname "$0")/.." && pwd)
pins=$(grep -nE 'ghcr\.io/[^[:space:]]+/bifromq-otel[:@]' "$root/README.md" |
  grep -vE 'bifromq-otel:<version>([^@]|$)' || true)
if [ -n "$pins" ]; then
  echo "FAIL: write <version>, not a concrete plugin version:" >&2
  echo "$pins" >&2
  exit 1
fi

work=$(mktemp -d)
container=""
cleanup() {
  if [ -n "$container" ]; then docker rm -f "$container" >/dev/null 2>&1 || true; fi
  rm -rf "$work"
}
trap cleanup EXIT

# A scratch image has no shell: list its files from an export of a created container.
container=$(docker create "$image" /none)
docker export "$container" >"$work/fs.tar"
files=$(tar -tf "$work/fs.tar" | grep -v -E '^(\./)?$|/$' |
  grep -v -E '^(\./)?(\.dockerenv|dev/|proc/|sys/|etc/(hostname|hosts|resolv\.conf|mtab))' | sort || true)
echo "image files:"
echo "$files"
if [ "$files" != "$(printf 'lib/bifromq-otel.jar\nplugin.properties')" ]; then
  echo "FAIL: the image must hold exactly plugin.properties and lib/bifromq-otel.jar" >&2
  exit 1
fi
tar -xf "$work/fs.tar" -C "$work" plugin.properties lib/bifromq-otel.jar
jar="$work/lib/bifromq-otel.jar"

manifest=$(unzip -p "$jar" META-INF/MANIFEST.MF | tr -d '\r')
descriptor=$(tr -d '\r' <"$work/plugin.properties")
echo "$manifest"
echo "$descriptor"
manifest_value() { awk -v k="$1: " 'index($0, k) == 1 { print substr($0, length(k) + 1) }' <<<"$manifest"; }
descriptor_value() { awk -v k="$1=" 'index($0, k) == 1 { print substr($0, length(k) + 1) }' <<<"$descriptor"; }
test "$(manifest_value Plugin-Id)" = "$want_id" || { echo "FAIL: Plugin-Id is not $want_id" >&2; exit 1; }
test "$(manifest_value Plugin-Class)" = "$want_class" || { echo "FAIL: Plugin-Class is not $want_class" >&2; exit 1; }
for pair in Plugin-Id:plugin.id Plugin-Class:plugin.class Plugin-Version:plugin.version Plugin-Provider:plugin.provider; do
  m=$(manifest_value "${pair%%:*}")
  d=$(descriptor_value "${pair##*:}")
  if [ -z "$m" ] || [ "$m" != "$d" ]; then
    echo "FAIL: the manifest's ${pair%%:*} ($m) and plugin.properties' ${pair##*:} ($d) differ" >&2
    exit 1
  fi
done

extensions=$(unzip -p "$jar" META-INF/extensions.idx | tr -d '\r' | grep -v '^#' | grep -v '^$' || true)
if [ "$extensions" != "$want_extensions" ]; then
  echo "FAIL: extensions.idx lists:" >&2
  echo "$extensions" >&2
  exit 1
fi

for file in LICENSE NOTICE; do
  if ! unzip -p "$jar" "META-INF/$file" 2>/dev/null | cmp -s - "$root/$file"; then
    echo "FAIL: the jar's META-INF/$file is missing or is not this repository's $file" >&2
    exit 1
  fi
done

entries=$(unzip -Z1 "$jar")
bad=$(grep -E "$forbidden|$unrelocated|$native" <<<"$entries" || true)
if [ -n "$bad" ]; then
  echo "FAIL: unrelocated or forbidden packages, or native libraries:" >&2
  head -20 <<<"$bad" >&2
  exit 1
fi
stray=$(grep -E '\.class$' <<<"$entries" | grep -v -E "^$own" || true)
if [ -n "$stray" ]; then
  echo "FAIL: classes outside $own:" >&2
  head -20 <<<"$stray" >&2
  exit 1
fi

if grep -q '/exporter/internal/marshal/CodedOutputStream\.class$' <<<"$entries" &&
  ! grep -q 'Copyright 2008 Google Inc\.' "$root/NOTICE"; then
  echo "FAIL: the jar holds code from Protocol Buffers, and NOTICE does not carry its licence" >&2
  exit 1
fi

named=$(unzip -p "$jar" "${own}OtelSdk.class" | LC_ALL=C grep -aoE 'io\.([a-z]+\.)+[A-Z][A-Za-z]+' | sort -u)
test "$(grep -c . <<<"$named")" -ge 2 || { echo "FAIL: OtelSdk names no logger to turn off" >&2; exit 1; }
while read -r class; do
  if ! grep -qxF "${class//.//}.class" <<<"$entries"; then
    echo "FAIL: OtelSdk names $class, which the jar does not hold" >&2
    exit 1
  fi
done <<<"$named"

services=$(grep -E '^META-INF/services/.' <<<"$entries" || true)
if [ -z "$services" ]; then
  echo "FAIL: no META-INF/services files: the SDK would find no exporter" >&2
  exit 1
fi
while read -r service; do
  if [ "${service#META-INF/services/"$shaded"}" = "$service" ]; then
    echo "FAIL: $service is not renamed to the relocated interface" >&2
    exit 1
  fi
  wrong=$(unzip -p "$jar" "$service" | tr -d '\r' | grep -v -E '^[[:space:]]*(#|$)' | grep -v -F "$shaded" || true)
  if [ -n "$wrong" ]; then
    echo "FAIL: $service names classes that are not relocated:" >&2
    echo "$wrong" >&2
    exit 1
  fi
done <<<"$services"

echo "OK: $image holds the plugin directory for $want_id, its listener only, every bundled class relocated"
