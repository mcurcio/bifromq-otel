# Contributing

Issues and pull requests are welcome.

## Building

Everything builds in Docker (Engine 28 or later for the live test); no Java, Maven or Node is
needed on the host:

```bash
docker buildx build -t bifromq-otel .   # compiles and runs every unit test
scripts/smoke.sh bifromq-otel
scripts/release-build.sh 0.0.0-dev
livetest/run.sh
```

The scripts also use `python3`, `curl`, `unzip` and `awk`. CI (`.github/workflows/ci.yml`) runs the
same on every pull request, plus actionlint, shellcheck and a check of the release rules
(`scripts/check-release-config.mjs`).

## Rules the code keeps

The plugin runs inside the broker, so a fault in it must not become the broker's:

- nothing escapes a constructor, the start, the stop or `report`, and no class does work when it loads;
- `report` runs on the broker's own thread: it only adds to counters, and never waits;
- an attribute value may be text a client chose (some auth providers return the client's username), so
  memory is bounded twice: the series limit bounds how many values are kept, and `MeterInstruments`
  how long each one is.

[docs/architecture.md](docs/architecture.md) says what each class promises and which test holds it. A library added to the jar also goes into [NOTICE](NOTICE).

## Commits and releases

Releases are automatic: every merge to `main` runs
[semantic-release](https://semantic-release.gitbook.io/), which reads the
[Conventional Commits](https://www.conventionalcommits.org/) since the last release, tags the
version, writes the GitHub Release with its assets and notes (the release notes are the
changelog), and publishes the image. Nobody tags or edits a version by hand; the version
lives only in the tag.

| Commit type | Release |
|---|---|
| `fix:`, `perf:` | patch |
| `feat:` | minor |
| any type with `!`, or a `BREAKING CHANGE:` footer | major |
| `build(deps):` (a dependency the jar bundles) | patch |
| `docs:`, `test:`, `ci:`, `chore:`, `refactor:` | none |

A squash merge can take the pull request's title as the first line, so write the title as a Conventional
Commit too. Its body keeps the message of every commit on the branch, so a `BREAKING CHANGE:` footer in
any of them makes the release major. Renaming a metric or an attribute breaks the dashboards that read it: it is
a breaking change.

### The first release

GitHub makes a new container package private. After the first run on `main` has pushed the image, an owner
makes the package public (the package's settings on GitHub) and checks that `docker pull` works without
a login. Until then nobody else can install the plugin from its image.

### When the release job failed

The job tags the version first and writes the GitHub Release after that. If it fails in between, the tag
exists without a release, and running the job again finds nothing to release. If the version's tag exists
but its GitHub Release does not, or is still a draft, delete the draft and the tag
(`git push origin :refs/tags/v<version>`), then use **Re-run failed jobs**. If `main` has moved on since,
the next merge makes the release instead.

### When a release's image was not pushed

The image job runs after the version is tagged. If it fails, use **Re-run failed jobs** on that run,
within 14 days (it needs the jar the run kept). Do not use **Re-run all jobs**: the version is already
tagged, so the release job finds nothing to release and the versioned image is not pushed. If either is
too late, merge another `fix:`; its release carries everything before it.
