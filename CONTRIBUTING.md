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
same on every pull request, plus actionlint and shellcheck.

## Rules the code keeps

The plugin runs inside the broker, so a fault in it must not become the broker's:

- nothing escapes a constructor, the start, the stop or `report`, and no class does work when it loads;
- `report` runs on the broker's own thread: it only adds to counters, and never waits;
- every attribute comes from a set the broker or the cardinality limit bounds, never from text a
  client chose.

[docs/design/tracer-interfaces.md](docs/design/tracer-interfaces.md) says what each class promises and
which test holds it. A library added to the jar also goes into [NOTICE](NOTICE).

## Commits and releases

Releases are automatic: every merge to `main` runs
[semantic-release](https://semantic-release.gitbook.io/), which reads the
[Conventional Commits](https://www.conventionalcommits.org/) since the last release, tags the
version, writes the GitHub Release with its assets and notes (the release notes are the
changelog), and publishes the image. Nobody tags or edits a version by hand; the version
lives only in the tag.

| Commit type | Release |
|---|---|
| `fix:` | patch |
| `feat:` | minor |
| `feat!:`, `fix!:` or a `BREAKING CHANGE:` footer | major |
| `build(deps):` (a dependency the jar bundles) | patch |
| `docs:`, `test:`, `ci:`, `chore:`, `refactor:` | none |

A squash merge keeps only the pull request's title as the commit message, so write the title as
a Conventional Commit too. Renaming a metric or an attribute breaks the dashboards that read it: it is
a breaking change.
