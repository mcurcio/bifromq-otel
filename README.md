# bifromq-otel

A plugin for [Apache BifroMQ](https://bifromq.apache.org/) that counts what happens in the broker
with the [OpenTelemetry](https://opentelemetry.io/) Java SDK and serves the numbers as a
Prometheus metrics page (the default) or sends them over OTLP.

BifroMQ ships no metrics exporter of its own. bifromq-otel listens to the broker's event stream
(the `IEventCollector` extension point, the only edge it has into the broker) and keeps counters
in memory; the standard OpenTelemetry exporter publishes them on its own thread.

> **Status: in development, no release yet.** This first version counts one thing: messages
> published per login. More instruments follow.

## What it records

| Metric (Prometheus name) | Kind | Attributes | Meaning |
|---|---|---|---|
| `bifromq_published_messages_total` | counter | `tenant`, `user` | messages each login published that the broker accepted for distribution |

`user` is the user id the broker's auth provider authenticated, never text the client sent. No
message body, topic name or client address is ever recorded.

## Install

Releases publish a files-only image laid out as one pf4j plugin directory:

```
/plugin.properties
/lib/bifromq-otel.jar
```

Mount it as a subfolder of the broker's plugins folder (for example
`/home/bifromq/plugins/bifromq-otel`) with a Kubernetes image volume or
`docker run --mount type=image,...`, beside any other plugins. The jar on its own (a release
asset) also works dropped straight into the plugins folder.

## Configuration

Standard OpenTelemetry SDK environment variables (or `otel.*` system properties), read once when
the broker starts the plugin:

| Variable | Default here | Meaning |
|---|---|---|
| `OTEL_SDK_DISABLED` | `false` | `true` turns the plugin off: it records nothing and opens no port |
| `OTEL_METRICS_EXPORTER` | `prometheus` (OpenTelemetry's own default is `otlp`) | `prometheus` serves a page; `otlp` pushes |
| `OTEL_EXPORTER_PROMETHEUS_HOST` | `0.0.0.0` | address the page binds |
| `OTEL_EXPORTER_PROMETHEUS_PORT` | `9464` | port the page binds |
| `OTEL_EXPORTER_OTLP_ENDPOINT`, `OTEL_EXPORTER_OTLP_METRICS_*` | OpenTelemetry's | where OTLP goes |
| `OTEL_EXPORTER_OTLP_PROTOCOL` | `http/protobuf` | the only OTLP protocol bundled; `grpc` is not |
| `OTEL_JAVA_METRICS_CARDINALITY_LIMIT` | `2000` | most series per metric; past it, new label sets go to one overflow series |
| `OTEL_SERVICE_NAME` | `bifromq` | the `service.name` resource attribute |

Traces and logs exporters are always off: the plugin makes neither.

## Safety

- A setting the SDK rejects, or a port already in use, leaves the plugin inert: it logs one error
  line and records nothing. The broker, its logins and message delivery carry on unaffected.
- Nothing the plugin does on the broker's thread waits: each event only adds to an in-memory
  counter.
- Memory is bounded by the cardinality limit.

## Building

Needs only Docker: `docker buildx build -t bifromq-otel .` (runs every test). See
[docs/design/tracer-interfaces.md](docs/design/tracer-interfaces.md) for the interfaces.

## License

Apache-2.0. See [LICENSE](LICENSE).
