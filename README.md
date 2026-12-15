# bifromq-otel

A plugin for [Apache BifroMQ](https://bifromq.apache.org/) that counts what happens in the broker
with the [OpenTelemetry](https://opentelemetry.io/) Java SDK and serves the numbers as a
Prometheus metrics page (the default) or sends them over OTLP.

BifroMQ ships no metrics exporter of its own. bifromq-otel listens to the broker's event stream
(the `IEventCollector` extension point, the only edge it has into the broker) and keeps counters
in memory. Publishing them happens on other threads: the plugin serves the Prometheus page itself, from
what OpenTelemetry collects, and OpenTelemetry's own exporter sends OTLP.

It counts one thing so far: messages published per login.

## What it records

| Metric (Prometheus name) | Kind | Attributes | Meaning |
|---|---|---|---|
| `bifromq_published_messages_total` | counter | `tenant`, `user` | messages each login published that the broker accepted for distribution |

`tenant` and `user` are whatever the broker's auth provider returned for the login. Some providers copy
them from the client: BifroMQ's built-in one, which the broker uses when you configure none, accepts
every client and takes its username as the user id (and, for a username like `a/b`, `a` as the tenant).
With such a provider anyone who can connect chooses these values. `user` is empty when the provider
returned none.

A value longer than 256 characters is shortened to its beginning, `~` and a hash of the whole. No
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

- **Kubernetes** (1.35 or later, or 1.33 and 1.34 with the `ImageVolume` feature gate on; the node's
  container runtime must support it too): an
  [image volume](https://kubernetes.io/docs/concepts/storage/volumes/#image) mounted at the same path.
  The broker's pod then needs this image to start: on a node that neither holds it nor can pull it, the
  broker does not start at all. So name the image by digest, set `pullPolicy: IfNotPresent`, and have the
  nodes pull it before you roll the broker.
- **Anything else**: put the release's jar straight into the plugins folder.

The official broker image ships a demo plugin in that folder, and the broker loads every plugin it
finds there. To run only the plugins you chose, mount a folder of your own over
`/home/bifromq/plugins` with an empty `bifromq-otel` folder in it, then the image over that.

The broker needs no setting: it finds the listener by itself. Its log then says
`Loaded plugin: bifromq-otel@<version>` and
`Event collector loaded: io.github.mcurcio.bifromq.otel.ActivityListener`.

## Configuration

Standard OpenTelemetry SDK environment variables (or `otel.*` system properties), read once when
the broker starts the plugin. Where the table gives a default of the plugin's own (exporter, page host and
port, OTLP protocol, service name), an empty variable gets that default. Leave any other variable out rather
than empty: with the `otlp` exporter, for one, an empty `OTEL_EXPORTER_OTLP_ENDPOINT` keeps the plugin from
starting.

| Variable | Default here | Meaning |
|---|---|---|
| `OTEL_SDK_DISABLED` | `false` | `true` turns the plugin off: it records nothing and opens no port |
| `OTEL_METRICS_EXPORTER` | `prometheus` (OpenTelemetry's own default is `otlp`) | `prometheus` serves a page; `otlp` pushes |
| `OTEL_EXPORTER_PROMETHEUS_HOST` | `0.0.0.0` (OpenTelemetry's own default is `localhost`) | address the page binds; `0.0.0.0` is every interface, which a Prometheus outside the broker's container needs. See [Security](#security) |
| `OTEL_EXPORTER_PROMETHEUS_PORT` | `9464` | port the page binds |
| `OTEL_EXPORTER_OTLP_ENDPOINT`, `OTEL_EXPORTER_OTLP_METRICS_*` | OpenTelemetry's | where OTLP goes |
| `OTEL_EXPORTER_OTLP_PROTOCOL` | `http/protobuf` | the only OTLP protocol bundled; `grpc` is not |
| `OTEL_JAVA_METRICS_CARDINALITY_LIMIT` | `2000` | most series per metric, the overflow series included. See [the series limit](#the-series-limit) |
| `OTEL_SERVICE_NAME` | `bifromq` | the `service.name` resource attribute |

Traces and logs exporters are always off: the plugin makes neither. `OTEL_PROPAGATORS` and
`OTEL_TRACES_SAMPLER` are ignored for the same reason.

**`OTEL_CONFIG_FILE` is not supported**: the library that reads OpenTelemetry's configuration files is not
bundled. If the variable is set, for example for every program on a host, the plugin does not start, even
with `OTEL_SDK_DISABLED=true`: there is no page and nothing is recorded, while the broker runs as usual.
The broker's log then has one error line, `bifromq-otel could not start and records nothing`, with the cause
`Cannot autoconfigure from config file without opentelemetry-sdk-extension-declarative-config on the classpath`.
Unset the variable for the broker, or set it empty, and use the variables above.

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

The page has `/metrics` only. OpenTelemetry's own page also has `/-/healthy`; here a probe on it gets a
404 and fails, so point a probe at `/metrics`.

The page answers in the text, OpenMetrics and protobuf formats, with gzip on request, always with every
metric. An answer is at most a second old: requests that come faster share one. A request gets 10 s, then
the page closes its connection.

### The series limit

Once a metric holds its limit of series, every login not seen before is counted in one extra series,
labelled `otel_metric_overflow="true"`, without `tenant` or `user`. Totals stay right, but those logins
are not counted by name until the broker restarts: a series is never dropped to make room. Nothing is
logged when it happens, so watch for it on the page:

```promql
bifromq_published_messages_total{otel_metric_overflow="true"}
```

In `sum by (user)` the overflow shows as an empty user, as does a login without a user id; add
`otel_metric_overflow=""` to the selector to leave it out.

## Safety

- A setting the SDK rejects, or a port already in use, leaves the plugin inert: it logs one error
  line with the reason and records nothing. The broker, its logins and message delivery carry on
  unaffected.
- An event the plugin cannot count is dropped. Only the first is logged, so a lasting fault never
  fills the broker's log.
- Nothing the plugin does on the broker's thread waits: each event only adds to an in-memory
  counter.
- When the broker stops, the plugin takes at most 5 s to close. An OTLP collector that does not
  answer in that time costs the last numbers, not a longer stop.
- Memory is bounded by [the series limit](#the-series-limit) and the 256-character limit on each label
  value. The plugin shares the broker's memory, and the official start script ends the broker when the
  heap runs out, so leave room, above all if you raise the series limit. What the page's clients do adds
  little: requests share their answers, and a connection that ends gives back its memory at once. With a
  handful of series, the live test measured its classes at 2 MB of metaspace, and 2 to 8 MB more heap
  after a full garbage collection.
- The page's connections count against the broker's open-file limit. With a low one (1024, say), someone
  who opens hundreds of connections to the page can keep MQTT clients from connecting. The official image
  in Docker normally runs with a far higher limit; elsewhere, check `ulimit -n`.
- `OTEL_SDK_DISABLED=true` turns the plugin off.

## Security

The page has no login and no encryption. Anyone who can reach its port can read the tenant and user id
of every login that published, and how much. They can also keep the page busy: a stalled request is cut
off after 10 s, but someone who keeps sending them can still keep Prometheus from reading the page.
Logins carry on: in the live test none is refused while 16 clients read a full page in a loop. Reading in
a loop still costs processor time and network.

`0.0.0.0` makes the page answer on every interface of the broker's host or pod, so let only your
Prometheus reach the port (a firewall, a Kubernetes NetworkPolicy, or a port you do not publish), or set
`OTEL_EXPORTER_PROMETHEUS_HOST` to a narrower address. To report a vulnerability, see
[SECURITY.md](SECURITY.md).

## Building and testing

Everything builds in Docker; no Java or Maven is needed on the host.

```bash
docker buildx build -t bifromq-otel .   # compiles and runs every unit test
scripts/smoke.sh bifromq-otel           # checks what the image and the jar hold
livetest/run.sh                         # the official broker with real MQTT clients
```

[livetest/README.md](livetest/README.md) says what the live test checks, and
[docs/architecture.md](docs/architecture.md) what each class promises.

## Extending

A new metric is one method on `ActivityInstruments`, its instrument in `MeterInstruments` (the one
home of names, units and attributes), and the broker event that feeds it in `ActivityListener`. See
[CONTRIBUTING.md](CONTRIBUTING.md).

## License

Apache-2.0. See [LICENSE](LICENSE), and [NOTICE](NOTICE) for the libraries the jar bundles.
