# Architecture

How bifromq-otel is built, what each class promises, and which test holds each promise. The README
says how to use the plugin; this page is for changing it.

The plugin counts what BifroMQ reports on its event stream with the OpenTelemetry SDK, then serves the
numbers on its own Prometheus page or hands them to OpenTelemetry's OTLP exporter. It runs inside the broker's JVM, so one idea shapes everything below: **a fault in the plugin
must not become the broker's.**

## Classes

Package `io.github.mcurcio.bifromq.otel`:

| Class | One responsibility | Depends on |
|---|---|---|
| `BifromqOtelPlugin` | the pf4j entry; ties the context type to the plugin | BifroMQ API |
| `OtelContext` | the lifecycle, and the one decision: recording or inert | `OtelSdk`, `MeterInstruments`, `InertInstruments`, slf4j |
| `ActivityListener` | maps broker events to instrument calls (`@Extension`) | `OtelContext`, `ActivityInstruments`, BifroMQ event types |
| `ActivityInstruments` | what the listener records into: an interface, one method per instrument | nothing |
| `MeterInstruments` | the series: every name, unit, description, attribute and value limit | OpenTelemetry API |
| `InertInstruments` | records nothing; loads no OpenTelemetry class | nothing |
| `OtelSdk` | the adapter to the OpenTelemetry SDK: settings, exporter, close | OpenTelemetry SDK, `MetricsPage`, `PageExecutor` |
| `MetricsPage` | serves the Prometheus page: shared answers, written in small pieces | OpenTelemetry's Prometheus reader, the Prometheus client's writers, `PageExecutor`, the JDK's HTTP server |
| `PageExecutor` | the Prometheus page's threads, with a deadline on every request | the JDK |

Dependencies point one way: entry, context, then the SDK adapter and the instruments. The listener
sees only the context and the instruments interface, so it cannot tell whether the plugin records.
Only `OtelSdk`, `MetricsPage` and `MeterInstruments` import `io.opentelemetry`.

## What must stay true

**No class does work when it loads.** No static initialiser; every static field is a compile-time
constant; loggers are looked up where they log. A failing static initialiser throws an `Error` out of
the broker's plugin factory, past its `catch (Exception)`.

**Construction never throws.** The plugin's and the context's constructors only assign fields, and the
context starts with `InertInstruments`.

**A failed start leaves the plugin inert.** `OtelContext.start` opens the SDK, builds the instruments, and
publishes them only after both succeeded. On any `Throwable` it closes what it opened, logs one ERROR
line (what is lost, what is not, the error and its root cause, where to look) and records nothing for
the life of the JVM. It never waits on a remote peer.

**`ActivityListener.report` never throws, waits or logs per event.** The broker calls it on its own
thread for every event. A failed event is dropped, and only the first is logged: the broker would catch
the throw, but writes an ERROR line each time, on the delivery path. `record`, which does the mapping,
may throw on a malformed event. It copies strings and numbers out of the event and keeps no reference to
it, because the broker reuses event objects.

**Memory is bounded.** The SDK's cardinality limit caps the number of series; `MeterInstruments` caps the
length of each attribute value (256 characters; a longer one becomes its beginning, `~` and a hash of
the whole). Both are needed: an auth provider may return the client's own username as the user id, and
that can be 65,535 bytes long. The broker's official start script aborts the JVM when the heap runs out,
which no `catch` can prevent.

**A client of the page cannot hold it for good, or write to the broker's output.** `PageExecutor` closes a
connection whose request is not done 10 s after it arrived, time in the queue included. `OtelSdk` turns
off the SDK's logger that would write on the broker's thread once the series limit is reached.

**A client of the page cannot use up the heap.** The broker refuses new logins when its heap is 90% full,
and aborts when it runs out, so both of these matter. `MetricsPage` builds an answer at most once a second
for each format (three, each with and without gzip) and shares it, so requests in a loop make almost no
garbage. It writes an answer in 4 KB pieces and lets a failed write reach the JDK's server. In one piece,
that server would keep a buffer of twice the answer with the connection; not told of the failure, it
would keep the connection for 10 minutes.

**`OtelSdk.close` returns within 5 s**, whatever the exporter is doing. The SDK's own `shutdown()` blocks
while it flushes, so it runs on a daemon thread and close waits for that thread with a limit.

## Settings

Only OpenTelemetry's standard ones; the plugin adds none. `OtelSdk.defaults()` sits below the environment
and `OtelSdk.forced()` above it, and they are the only places where the plugin changes the value of a
setting. A default also applies when its variable is empty. `OTEL_SDK_DISABLED=true` is OpenTelemetry's own switch: its SDK then records
nothing and opens no port, and the plugin has no branch for it.

Autoconfigure starts OpenTelemetry's own Prometheus page, which checks the settings. While the plugin
starts, `OtelSdk` stops that page and puts a `MetricsPage` on the same address. The content is still
OpenTelemetry's: its reader collects and converts the metrics, and the Prometheus client writes them.

So the plugin departs from OpenTelemetry in four ways: those defaults and forced values, the page it serves
itself (`/metrics` only), the SDK logger it turns off, and the parts it does not bundle (OTLP over gRPC, the
console exporter, and the configuration files of `OTEL_CONFIG_FILE`); a setting that asks for one of those
leaves the plugin inert.

## The jar and the image

- The jar is shaded: the OpenTelemetry SDK, its Prometheus and OTLP exporters and the Prometheus client
  are relocated under `io.github.mcurcio.bifromq.otel.shaded`, so they never meet another copy in the
  broker. What the broker supplies (slf4j, pf4j, the BifroMQ API, protobuf) is never bundled.
- `META-INF/LICENSE` and `META-INF/NOTICE` are this repository's files: the bundled licences must travel
  with the classes, and nothing else in the image could carry them.
- The image holds `/plugin.properties` and `/lib/bifromq-otel.jar`, pf4j's plugin-directory layout.
  The descriptor and the jar's manifest are both written from the `plugin.*` properties in `pom.xml`.
- A release's image is made from the release's own jar, not from a second build.

## Which test holds what

| Promise | Test |
|---|---|
| the event mapping; `report` never throws and logs once | `ActivityListenerTest` |
| name, unit, attributes and length limit of the series | `MeterInstrumentsTest` |
| settings and their precedence; the series limit and its quiet logger; close and its limit | `OtelSdkTest`, with the real autoconfiguration and exporters |
| the page's formats; shared answers; clients that hang up leave nothing on the heap | `MetricsPageTest` |
| no login is refused, and the broker does not run out of heap, under load on the page | `livetest/run.sh` |
| a stalled client loses its connection and the page answers | `PageExecutorTest`; `livetest/run.sh` on the real page |
| a bad setting leaves the plugin inert, with the reason in the log line | `OtelContextTest` |
| no static work | `NoStaticWorkTest` |
| what the jar and image hold | `scripts/smoke.sh` |
| logins and delivery are the same without the plugin, with it, and after a failed start | `livetest/run.sh`, in the official broker ([livetest/README.md](../livetest/README.md)) |
| commit types give the documented releases | `scripts/check-release-config.mjs` |
| a release job that failed after the release, run again, still gives the image its version and jar | `scripts/test-recover-release.sh` |

## Costs

- The page is open by default: no login, every interface. OpenTelemetry's default (`localhost`) avoids
  that, at the price of a page that nothing outside the broker's container can read.
- Someone who can reach the page can still keep it busy by sending stalled requests without pause.
- An attribute value past the limit is hashed on the broker's thread, once per event.
- The plugin serves the page itself, so it has `/metrics` only: not the standard page's landing page,
  `/-/healthy`, or `name[]` and `debug` parameters.
- The latest answer in each format stays in memory until the next request after its second is up.
- OTLP over gRPC is not supported: its sender would bring okhttp and Kotlin into the broker.
- The Prometheus exporter is published as `-alpha`; Renovate moves it together with the stable libraries
  and the Prometheus client.
- Other failures inside the SDK, such as an OTLP export that fails, are logged by the SDK through
  `java.util.logging`, not slf4j.
