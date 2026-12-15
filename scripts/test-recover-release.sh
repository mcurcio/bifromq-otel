#!/usr/bin/env bash
# Tests scripts/recover-release.sh (usage: scripts/test-recover-release.sh) in a throwaway git repository,
# with stand-ins for gh and the release build. CI runs it on every pull request, because the real thing
# runs only after a release has failed halfway on main.
set -euo pipefail

here=$(cd "$(dirname "$0")" && pwd)
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
mkdir -p "$work/repo/scripts" "$work/bin"
cp "$here/recover-release.sh" "$work/repo/scripts/"

# The release build: a jar that is not the published one, and the descriptor.
cat >"$work/repo/scripts/release-build.sh" <<'SH'
#!/usr/bin/env bash
rm -rf dist
mkdir dist
echo rebuilt >"dist/bifromq-otel-$1.jar"
echo rebuilt >dist/SHA256SUMS
echo "plugin.version=$1" >dist/plugin.properties
SH
# gh: RELEASE is the release's isDraft, or "missing". Downloads write only with --clobber, as gh does.
cat >"$work/bin/gh" <<'SH'
#!/usr/bin/env bash
set -euo pipefail
[ "$RELEASE" != missing ] || { echo "release not found" >&2; exit 1; }
case "$1 $2 $3" in
  "release view v1.2.3") echo "$RELEASE" ;;
  "release download v1.2.3")
    [[ " $* " == *" --clobber "* && " $* " == *" --dir dist "* ]]
    echo published >dist/bifromq-otel-1.2.3.jar
    echo published >dist/SHA256SUMS ;;
  *) echo "unexpected: gh $*" >&2; exit 1 ;;
esac
SH
chmod +x "$work/repo/scripts/release-build.sh" "$work/bin/gh"

git_() { git -C "$work/repo" -c user.name=test -c user.email=test@example.com -c commit.gpgsign=false -c tag.gpgsign=false "$@"; }
git_ init -q
git_ commit -q --allow-empty -m "released"

# run <RELEASE>: runs the script; its exit status in $status, its step outputs in $outputs.
run() {
  rm -rf "$work/repo/dist"
  : >"$work/output"
  status=0
  PATH="$work/bin:$PATH" RELEASE=$1 GITHUB_REPOSITORY=example/example GITHUB_OUTPUT="$work/output" \
    "$work/repo/scripts/recover-release.sh" >"$work/log" 2>&1 || status=$?
  outputs=$(cat "$work/output")
}
fail() {
  echo "FAIL: $1 (exit $status, outputs: $outputs)" >&2
  cat "$work/log" >&2
  exit 1
}

git_ tag not-a-version
run missing
[ "$status" = 0 ] && [ -z "$outputs" ] && [ ! -e "$work/repo/dist" ] || fail "a commit without a version tag recovers nothing"

git_ tag v1.2.3
run false
[ "$status" = 0 ] && [ "$outputs" = $'version=1.2.3\ntag=v1.2.3' ] || fail "a released commit gives its version and tag"
[ "$(cat "$work/repo/dist/bifromq-otel-1.2.3.jar" "$work/repo/dist/SHA256SUMS")" = $'published\npublished' ] ||
  fail "dist/ holds the published jar and checksum, not the rebuilt ones"
[ "$(cat "$work/repo/dist/plugin.properties")" = plugin.version=1.2.3 ] || fail "dist/ holds the descriptor"

for release in true missing; do
  run "$release"
  [ "$status" != 0 ] && [ -z "$outputs" ] || fail "a tag whose release is $release stops the job"
done

git_ commit -q --allow-empty -m "next"
run false
[ "$status" = 0 ] && [ -z "$outputs" ] || fail "the next commit is not taken for the released one"

echo "OK: a released commit is recovered, and nothing else is"
