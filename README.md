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

## Contents

- [Install](#install)
- [Configuration](#configuration)
- [Reading the page](#reading-the-page)
- [Safety](#safety)
- [Security](#security)
- [Building and testing](#building-and-testing)
- [Extending](#extending)

## Install

For Apache BifroMQ 4.x (built for, and tested against, 4.0.1). Each
[release](https://github.com/mcurcio/bifromq-otel/releases) publishes:

| What | Where |
|---|---|
| The image (files only; `linux/amd64`, `linux/arm64`) | `ghcr.io/mcurcio/bifromq-otel:<version>`, the version without the `v` |
| The jar, and its checksum | release assets `bifromq-otel-<version>.jar`, `SHA256SUMS` |

The image is laid out as one pf4j plugin directory:

```
/plugin.properties
/lib/bifromq-otel.jar
```

Mount it as a subfolder of the broker's plugins folder, beside any other plugins, so the official
`apache/bifromq` image runs unmodified:

- **Docker** (Engine 28 or later, for image mounts):

  ```bash
  docker run -p 1883:1883 -p 127.0.0.1:9464:9464 \
    --mount type=image,source=ghcr.io/mcurcio/bifromq-otel:<version>,target=/home/bifromq/plugins/bifromq-otel \
    apache/bifromq:4.0.1-incubating
  ```

- **Kubernetes**: an [image volume](https://kubernetes.io/docs/concepts/storage/volumes/#image)
  mounted at the same path.
- **Anything else**: put the release's jar straight into the plugins folder.

The official broker image ships a demo plugin in that folder, and the broker loads every plugin it
finds there. To run only the plugins you chose, mount a folder of your own over
`/home/bifromq/plugins` with an empty `bifromq-otel` folder in it, then the image over that.

The broker needs no setting: it finds the listener by itself. Its log then says
`Loaded plugin: bifromq-otel@<version>` and
`Event collector loaded: io.github.mcurcio.bifromq.otel.ActivityListener`.

## Configuration

Standard OpenTelemetry SDK environment variables (or `otel.*` system properties), read once when
the broker starts the plugin:

| Variable | Default here | Meaning |
|---|---|---|
| `OTEL_SDK_DISABLED` | `false` | `true` turns the plugin off: it records nothing and opens no port |
| `OTEL_METRICS_EXPORTER` | `prometheus` (OpenTelemetry's own default is `otlp`) | `prometheus` serves a page; `otlp` pushes |
| `OTEL_EXPORTER_PROMETHEUS_HOST` | `0.0.0.0` (OpenTelemetry's own default is `localhost`) | address the page binds; `0.0.0.0` is every interface, which a Prometheus outside the broker's container needs. See [Security](#security) |
| `OTEL_EXPORTER_PROMETHEUS_PORT` | `9464` | port the page binds |
| `OTEL_EXPORTER_OTLP_ENDPOINT`, `OTEL_EXPORTER_OTLP_METRICS_*` | OpenTelemetry's | where OTLP goes |
| `OTEL_EXPORTER_OTLP_PROTOCOL` | `http/protobuf` | the only OTLP protocol bundled; `grpc` is not |
| `OTEL_JAVA_METRICS_CARDINALITY_LIMIT` | `2000` | most series per metric; past it, new label sets go to one overflow series |
| `OTEL_SERVICE_NAME` | `bifromq` | the `service.name` resource attribute |

Traces and logs exporters are always off: the plugin makes neither.

## Reading the page

`http://<broker>:9464/metrics`, for example as a Prometheus scrape target:

```yaml
scrape_configs:
  - job_name: bifromq
    static_configs:
      - targets: ["broker.example.com:9464"]
```

Each broker counts only what it handled, and from zero after a restart. In a cluster, scrape every
broker and add them up: `sum by (user) (rate(bifromq_published_messages_total[5m]))`.

## Safety

- A setting the SDK rejects, or a port already in use, leaves the plugin inert: it logs one error
  line and records nothing. The broker, its logins and message delivery carry on unaffected.
- An event the plugin cannot count is dropped. Only the first is logged, so a lasting fault never
  fills the broker's log.
- Nothing the plugin does on the broker's thread waits: each event only adds to an in-memory
  counter.
- When the broker stops, the plugin takes at most 5 s to close. An OTLP collector that does not
  answer in that time costs the last numbers, not a longer stop.
- The number of series is bounded by the cardinality limit. The plugin shares the broker's memory, so
  leave room for it: with a handful of series, the live test measured its classes at 2 MB of
  metaspace, and 0 to 4 MB more heap after a full garbage collection. `OTEL_SDK_DISABLED=true` turns it off.

## Security

The page has no login and no encryption. Anyone who can reach its port can read the tenant and user id
of every login that published, and how much. `0.0.0.0` makes it answer on every interface of the
broker's host or pod, so let only your Prometheus reach the port (a firewall, a Kubernetes
NetworkPolicy, or a port you do not publish), or set `OTEL_EXPORTER_PROMETHEUS_HOST` to a narrower
address. To report a vulnerability, see [SECURITY.md](SECURITY.md).

## Building and testing

Everything builds in Docker; no Java or Maven is needed on the host.

```bash
docker buildx build -t bifromq-otel .   # compiles and runs every unit test
scripts/smoke.sh bifromq-otel           # checks what the image and the jar hold
livetest/run.sh                         # the official broker with real MQTT clients
```

[livetest/README.md](livetest/README.md) says what the live test checks, and
[docs/design/tracer-interfaces.md](docs/design/tracer-interfaces.md) holds the interfaces.

## Extending

A new metric is one method on `ActivityInstruments`, its instrument in `MeterInstruments` (the one
home of names, units and attributes), and the broker event that feeds it in `ActivityListener`. See
[CONTRIBUTING.md](CONTRIBUTING.md).

## License

Apache-2.0. See [LICENSE](LICENSE), and [NOTICE](NOTICE) for the libraries the jar bundles.
