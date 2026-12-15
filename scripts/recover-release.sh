#!/usr/bin/env bash
# Finds the version this commit was already released as, so that a run which failed after the release
# can be run again and still push the version's image (usage: scripts/recover-release.sh, in CI's release
# job when semantic-release found nothing to release). semantic-release releases a commit once: run again,
# it names no version.
#   - No version tag on the commit: nothing was released, and nothing is done.
#   - A version tag and its published GitHub Release: dist/ gets the release's own jar and SHA256SUMS, with
#     the plugin descriptor built again beside them, and GITHUB_OUTPUT the same version and tag that
#     semantic-release writes there.
#   - A version tag without a published GitHub Release: it fails, as only a person can decide to delete it.
# Needs gh (with GH_TOKEN), GITHUB_REPOSITORY, GITHUB_OUTPUT, and Docker with buildx. Tested by
# scripts/test-recover-release.sh.
set -euo pipefail

root=$(cd "$(dirname "$0")/.." && pwd)
cd "$root"

tag=$(git tag --points-at HEAD --sort=-version:refname | grep -E '^v[0-9]+\.[0-9]+\.[0-9]+$' | head -1 || true)
if [ -z "$tag" ]; then
  echo "recover-release: this commit has no version tag, so there is nothing to recover"
  exit 0
fi

draft=$(gh release view "$tag" --repo "$GITHUB_REPOSITORY" --json isDraft --jq .isDraft) || draft=unknown
if [ "$draft" != false ]; then
  echo "::error::No published GitHub Release found for the tag $tag (draft: $draft). If gh failed above for another reason, run the job again; otherwise see 'When the release job failed' in CONTRIBUTING.md"
  exit 1
fi

# The descriptor is not a release asset and depends on the version alone. The jar is the published one, not
# the one built here: the image must hold the jar that SHA256SUMS lists.
version=${tag#v}
scripts/release-build.sh "$version"
gh release download "$tag" --repo "$GITHUB_REPOSITORY" --dir dist --clobber \
  --pattern "bifromq-otel-$version.jar" --pattern SHA256SUMS
echo "recover-release: this commit is already released as $tag"
echo "version=$version" >>"$GITHUB_OUTPUT"
echo "tag=$tag" >>"$GITHUB_OUTPUT"
