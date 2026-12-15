# Tracer slice: frozen interfaces

Kind: interface page for one slice. Status: **frozen** (2026-12-14, second cut). Code that
disagrees with it has a bug; a change is a new cut of this page, landed with the code it changes.

**What the second cut changed**, after the live test ran against the first:

| First cut | Found | Now |
|---|---|---|
| the page's host "is OpenTelemetry's default, `0.0.0.0`" | OpenTelemetry's default is `localhost`, so nothing outside the container could read the page | `0.0.0.0` is the plugin's own default, in `defaults()` (section 3) |
| `report` may throw; the broker catches it | the broker writes an ERROR line for every throw, on the delivery path, with no limit | `report` never throws; the first failure is logged, once |
| `OtelSdk.close` joins `sdk.shutdown()` for 5 s | `shutdown()` itself blocks while it flushes, so close took longer than 5 s with OTLP and a silent peer | shutdown runs on its own daemon thread; close returns within 5 s |

## 0. What the slice delivers

One counter, end to end, through the real broker: a publish raises
`bifromq_published_messages_total{tenant,user}` on the plugin's Prometheus page. The slice also
proves, against the unmodified `apache/bifromq:4.0.1-incubating` image:

1. the broker loads exactly the plugins in its folder (here bifromq-k8s's jar and bifromq-otel);
2. the shaded, relocated SDK and its Prometheus exporter run under pf4j;
3. a plugin that fails at start (bad settings) leaves the broker running, admitting and refusing
   logins exactly as without it, and delivering messages;
4. heap and metaspace used with the plugin loaded, against a baseline (numbers reported).

Not in it: topics, any other instrument, alerts.

## 1. Modules (package `io.github.mcurcio.bifromq.otel`)

| Class | Visibility | One responsibility | Depends on |
|---|---|---|---|
| `BifromqOtelPlugin` | public final | pf4j entry; ties the context type to the plugin | BifroMQ API |
| `OtelContext` | public | lifecycle and the one decision: recording or inert | `OtelSdk`, `MeterInstruments`, `InertInstruments`, slf4j |
| `ActivityListener` | public final, `@Extension` | maps broker events to instrument calls | `OtelContext`, `ActivityInstruments`, BifroMQ event types |
| `ActivityInstruments` | package interface | what the listener records into, one method per instrument | nothing |
| `MeterInstruments` | package final | the series contract on an OTel `Meter` | OTel API |
| `InertInstruments` | package final | records nothing; touches no OTel class | nothing |
| `OtelSdk` | package final | the adapter to the OTel SDK (autoconfigure, exporter, close) | OTel SDK |

Dependencies point one way: entry, then context, then {SDK adapter, instruments}; the listener
sees only the context and the instruments interface. Only `OtelSdk` and `MeterInstruments` import
`io.opentelemetry`.

## 2. Signatures (exact; the committed skeleton compiles against BifroMQ 4.0.1 and OTel 1.69.0)

```java
public final class BifromqOtelPlugin extends BifroMQPlugin<OtelContext> {
  public BifromqOtelPlugin(BifroMQPluginDescriptor descriptor);   // super(descriptor) only
}

public class OtelContext extends BifroMQPluginContext {
  public OtelContext(BifroMQPluginDescriptor descriptor);         // assigns fields only
  @Override protected void init();                                // = start(Map.of())
  void start(Map<String, String> overrides);                      // never throws
  @Override protected void close();                               // never throws, idempotent
  ActivityInstruments instruments();                              // never null, volatile read
}

@Extension
public final class ActivityListener implements IEventCollector {
  public ActivityListener(OtelContext context);                   // the ONLY constructor
  @Override public void report(Event<?> event);                   // = record(event, context.instruments()); never throws
  static void record(Event<?> event, ActivityInstruments into);   // the whole mapping
}

interface ActivityInstruments {
  void published(String tenant, String user, long messages);
}
final class InertInstruments implements ActivityInstruments { InertInstruments(); }
final class MeterInstruments implements ActivityInstruments {
  static final String PUBLISHED_MESSAGES = "bifromq.published.messages";
  static final String TENANT = "tenant";
  static final String USER = "user";
  static MeterInstruments create(Meter meter);
}

final class OtelSdk implements AutoCloseable {
  static final String SCOPE_NAME = "bifromq-otel";
  static final int CLOSE_TIMEOUT_SECONDS = 5;
  static OtelSdk open(ClassLoader serviceClassLoader, String scopeVersion, Map<String, String> overrides);
  static Map<String, String> defaults();
  static Map<String, String> forced();
  Meter meter();
  @Override public void close();                                  // never throws, idempotent, at most 5 s
}
```

## 3. Invariants and error modes

**No static work (all seven classes).** No static initialiser; every static field is a
compile-time constant (`String` or primitive literal). Loggers are looked up where they log. Why:
a failing static initialiser throws `ExceptionInInitializerError` straight out of
`Constructor.newInstance`, past the broker's `catch (Exception)` in its plugin factory.

**Construction never throws.** `BifromqOtelPlugin` and `OtelContext` constructors call `super`
and assign fields; `OtelContext` starts with `new InertInstruments()`, which loads no OTel class.
`ActivityListener`'s constructor stores the context (BifroMQ's extension factory wraps any
`Throwable` there into an exception pf4j skips, because the plugin extends `BifroMQPlugin`).

**`OtelContext.start` never throws and never waits on the network.**

```
try   { sdk = OtelSdk.open(descriptor.getPluginClassLoader(), <Plugin-Version>, overrides)
        instruments = MeterInstruments.create(sdk.meter())    // publish only after both succeed }
catch (Throwable t) { close what was opened; log ONE line at ERROR; stay InertInstruments }
```

The ERROR line, logger `io.github.mcurcio.bifromq.otel.OtelContext`, says in this order: that
bifromq-otel could not start and records nothing; that the broker, its logins and delivery are not
affected; the cause (`t.toString()`, stack attached); which settings to check (`OTEL_*`, see the
README). The logging call itself is inside its own `catch (Throwable)`. No retry; a second
`start` is not supported (the broker calls `init` once).

**`OtelContext.close`**: `sdk.close()` if open; never throws; safe after a failed start and twice.
It does not reset `instruments` (late events after shutdown record into a closed SDK, which
drops them).

**`ActivityListener.record`** handles `EventType.DISTED` only; every other type returns at once.

```
for each PublisherMessagePack p in ((Disted) event).messages():
  n = sum of topicPack.getMessageCount() over p.getMessagePackList()
  if n > 0: into.published(p.getPublisher().getTenantId(),
                           p.getPublisher().getMetadataOrDefault(MQTTClientInfoConstants.MQTT_USER_ID_KEY, ""),
                           n)
```

It reads no body, topic, client address or other metadata key; keeps no reference to the event
(BifroMQ reuses it); no I/O, lock or logging. It may throw on a malformed event.

**`ActivityListener.report` never throws.** It catches every `Throwable` from `record`, drops that
event, and logs the first one only (one ERROR line for the life of the listener). The broker's own
`EventCollectorManager` would catch it too, but writes an ERROR line each time, synchronously, for
every event. This also covers an SDK class that first loads, and fails to, when the first event is
recorded, after a good start. Later events are still tried, so one malformed event costs only itself.

**`ActivityInstruments.published`**: O(1); never throws; `messages > 0`.

**`MeterInstruments`** (the one home of the series contract):

| Field | Value |
|---|---|
| instrument | `bifromq.published.messages`, `LongCounter` |
| unit | `{message}` (an annotation: no Prometheus unit suffix) |
| description | `Messages published by each login and accepted by the broker for distribution.` |
| attributes | exactly `tenant` and `user`, strings, `AttributeKey`s made in `create`, never static |
| Prometheus page | `bifromq_published_messages_total{tenant="…",user="…",otel_scope_name="bifromq-otel",…}` |

Attributes per call: `Attributes.of(tenantKey, tenant, userKey, user)`. Memory is bounded by the
SDK cardinality limit; past it the SDK writes to its overflow series.

**`OtelSdk.open`** builds `AutoConfiguredOpenTelemetrySdk.builder()` with:
`setServiceClassLoader(serviceClassLoader)`; `disableShutdownHook()`; never `setResultAsGlobal()`;
`addPropertiesSupplier(OtelSdk::defaults)`; `addPropertiesCustomizer` returning `forced()` plus
`overrides` (overrides win). Then `meter = sdk.getOpenTelemetrySdk().getMeterProvider().meterBuilder(SCOPE_NAME)
.setInstrumentationVersion(scopeVersion).build()`. On any throw after the SDK was built it closes
it before rethrowing. Error modes (all surface as a throw, so the context goes inert): unknown
exporter name, a non-numeric or bound port, `grpc` protocol (no gRPC sender bundled).

| `defaults()` (below env) | `forced()` (above env) |
|---|---|
| `otel.metrics.exporter=prometheus` | `otel.traces.exporter=none` |
| `otel.exporter.prometheus.host=0.0.0.0` | `otel.logs.exporter=none` |
| `otel.exporter.otlp.protocol=http/protobuf` | |
| `otel.service.name=bifromq` | |

`OTEL_SDK_DISABLED=true` is OpenTelemetry's own switch: autoconfigure returns a no-op SDK, the
meter records nothing and no port is bound. The context does not branch on it.

**`OtelSdk.close`** returns within `CLOSE_TIMEOUT_SECONDS` (5 s), whatever the exporter is doing;
frees the page's port; never throws; idempotent. `sdk.shutdown()` blocks for its final OTLP flush
(several waits of up to 5 s, one after another) before it returns a result, so it runs on a daemon
thread and close joins that thread; a flush that needs longer is abandoned, and its last numbers are
lost. With the Prometheus page close is immediate.

## 4. Configuration keys

Only the standard OpenTelemetry ones; the plugin adds no key of its own in this slice. The table in
the README is the user-facing copy; `defaults()` and `forced()` are the code's one home.

| Key (env / property) | Here | Note |
|---|---|---|
| `OTEL_SDK_DISABLED` / `otel.sdk.disabled` | `false` | the off switch |
| `OTEL_METRICS_EXPORTER` | `prometheus` | `otlp` also supported |
| `OTEL_EXPORTER_PROMETHEUS_HOST` / `_PORT` | `0.0.0.0` / `9464` | the host is the plugin's default (OTel's is `localhost`); the port is OTel's |
| `OTEL_EXPORTER_OTLP_*` | OTel's | `OTEL_EXPORTER_OTLP_PROTOCOL` defaults to `http/protobuf` |
| `OTEL_JAVA_METRICS_CARDINALITY_LIMIT` | `2000` | OTel's default |
| `OTEL_SERVICE_NAME`, `OTEL_RESOURCE_ATTRIBUTES` | `bifromq` / none | resource attributes on `target_info` |
| `OTEL_TRACES_EXPORTER`, `OTEL_LOGS_EXPORTER` | `none`, forced | the plugin makes neither |

## 5. Jar and image layout

- `target/bifromq-otel.jar`: shaded. Bundles the OTel SDK, autoconfigure, the Prometheus exporter
  (and `io.prometheus` metrics libraries), the OTLP exporter on the JDK HTTP sender. Relocated:
  `io.opentelemetry` and `io.prometheus` under `io.github.mcurcio.bifromq.otel.shaded`. Merged and
  renamed `META-INF/services`. Never bundled: `org.slf4j`, `org.pf4j`, `org.apache.bifromq`,
  `com.google.protobuf`, `io.micrometer`, `io.netty`, okhttp, okio, Kotlin. Manifest:
  `Plugin-Id: bifromq-otel`, `Plugin-Class: io.github.mcurcio.bifromq.otel.BifromqOtelPlugin`,
  `Plugin-Version`, `Plugin-Provider`, `Plugin-Description`. `META-INF/extensions.idx` names
  `ActivityListener` only. `META-INF/LICENSE` and `META-INF/NOTICE` are the repository's own files:
  Apache-2.0 asks for the licence with the bundled classes, and the image holds no other file that
  could carry it.
- `target/plugin/plugin.properties`: pf4j's directory descriptor, filtered from the same pom
  properties (`plugin.id`, `plugin.class`, `plugin.provider`, `project.version`) as the manifest.
- Image (files only, `FROM scratch`): `/plugin.properties` and `/lib/bifromq-otel.jar`. Mounted at
  `<broker>/plugins/bifromq-otel/`, pf4j's `DefaultPluginLoader` (BifroMQ's subclass) reads the
  descriptor and loads `lib/*.jar`. Checked on 2026-12-14 with the skeleton: a read-only plugins
  folder holding bifromq-k8s's jar plus this image mounted as a nested `--mount type=image`
  subfolder; the 4.0.1 broker logged `Loaded plugin: bifromq-k8s@…`, `Loaded plugin:
  bifromq-otel@…` and `Event collector loaded: io.github.mcurcio.bifromq.otel.ActivityListener`.
- Release assets: `dist/bifromq-otel-<version>.jar`, `dist/SHA256SUMS` (which lists only the jar, so
  it checks out against what was published); the release image is built
  from `dist` (`--build-context jar=dist`), so `dist` also holds `plugin.properties`.

## 6. Files the slice owns

Committed skeleton (compiles, bodies empty or `UnsupportedOperationException`): `pom.xml`,
`Dockerfile`, `.releaserc.json`, `renovate.json`, `package.json`, `package-lock.json`, `.nvmrc`,
`.mvn/maven.config`, `.gitignore`, `.dockerignore`, `LICENSE`, `README.md`,
`src/main/plugin/plugin.properties`, the seven classes under `src/main/java/io/github/mcurcio/bifromq/otel/`.

The implementer adds: the bodies; `src/test/java/io/github/mcurcio/bifromq/otel/*Test.java`;
`scripts/release-build.sh` and `scripts/smoke.sh` (shape of bifromq-k8s's);
`.github/workflows/ci.yml` (bifromq-k8s's shape: build with tests, smoke, livetest, release-build
dry run on PRs; release, then image push to `ghcr.io/<owner>/bifromq-otel` on main);
`livetest/run.sh`, `livetest/standalone.yml`, `livetest/README.md`; `CONTRIBUTING.md`,
`SECURITY.md`; `NOTICE`; README sections it proves. Nothing else.

## 7. Test architecture

| Module | Isolation | Tests (each a behaviour) |
|---|---|---|
| `ActivityListener.record` | pure; a recording `ActivityInstruments` fake; real `Disted` and protobuf `PublisherMessagePack` objects (provided jars are on the test classpath) | sums messages across topic packs; one call per publisher pack; userId from metadata `userId`, never `username`; missing userId gives `""`; a pack of zero messages records nothing; non-`DISTED` types record nothing; through `report`, instruments that throw an `Error` on every event reach no caller and leave one log line |
| `MeterInstruments` | real `SdkMeterProvider` with `InMemoryMetricReader` (`opentelemetry-sdk-testing`) | name, unit, description, monotonic sum; exactly the attributes `tenant`, `user`; values add per (tenant, user) |
| `OtelSdk` | real autoconfigure, settings through `overrides` (and system properties, restored after, for the forced-settings test), a free local port | with only the port set, the page serves `bifromq_published_messages_total` on an address other than loopback; a host the operator sets wins over the default; a traces or logs exporter set in system properties never fails `open`; `otel.sdk.disabled=true` binds no port and its meter records nothing; an unknown exporter, a non-numeric port, a bound port and `grpc` each throw and leave the port free; `close()` frees the port and runs twice, and returns within its limit while an OTLP peer accepts and never answers |
| `OtelContext` | real `BifroMQPluginDescriptor` (public constructor) with the test class loader | `start` with each bad setting above does not throw and `instruments()` is `InertInstruments`; good settings give `MeterInstruments`; `close()` after failure and twice does not throw; `instruments()` is never null before `start` |
| static-work rule | reflection over the seven classes | every static field is final and a compile-time constant |
| the jar and image | `scripts/smoke.sh <image>` | image holds exactly the two files; descriptor and manifest agree; no unrelocated `io/opentelemetry/` or `io/prometheus/`; no forbidden package; `extensions.idx` names only `ActivityListener`; services files renamed; the jar's LICENSE and NOTICE are the repository's |
| the broker boundary (conformance) | `livetest/run.sh` | section 8 |

## 8. Live test shape (`livetest/run.sh`, Docker only, CI on every PR)

Pinned in `run.sh` (tag and digest, `name_image=` form, the Renovate regex in `renovate.json`):
`apache/bifromq:4.0.1-incubating`, `rancher/k3s`, `eclipse-mosquitto`, `eclipse-temurin:17-jdk`
(for `jcmd`), and `ghcr.io/mcurcio/bifromq-k8s:<version>`. The bifromq-k8s version also names
its release's `mqttlogin-crd.yaml`, fetched and checked against that release's `SHA256SUMS`.

- **Logins:** k3s holds the MqttLogin type and a few logins (`writer`, `reader`, `canary`); a
  read-only service account as bifromq-k8s's README describes; its token mounted as in a pod.
- **Plugins folder (pod-like):** a host folder holding `bifromq-k8s.jar` (copied out of the pinned
  image) and an empty `bifromq-otel/`, bind-mounted read-only at `/home/bifromq/plugins`, with
  `--mount type=image,source=<plugin image>,target=/home/bifromq/plugins/bifromq-otel`. The
  image's own demo jar never shows.
- **JVM tooling:** broker `/tmp` on a named volume shared with a `jcmd` sidecar
  (`--pid container:<broker> --user 1000:1000`); measured with `jcmd 1 GC.run` then
  `jcmd 1 GC.heap_info` (heap `used`, `Metaspace used`). Attach fails without the shared `/tmp`.

Three broker runs, one at a time, each started and waited on through bifromq-k8s's `/ready`:

| Run | Plugins | bifromq-otel env | Checks |
|---|---|---|---|
| A baseline | bifromq-k8s only | none | login probes (right password admitted; wrong password refused; unknown login refused); a granted publish reaches a subscriber; memory A |
| B healthy | both | default | `Loaded plugin:` lines are exactly bifromq-k8s and bifromq-otel; one `Event collector loaded: …ActivityListener`; nothing names `demo`; probes give A's outcomes; publishing 3 messages as `writer` raises `bifromq_published_messages_total{user="writer"}` by exactly 3 on `:9464`; memory B; report B minus A |
| C failed start | both | `OTEL_EXPORTER_PROMETHEUS_PORT=not-a-port` | broker running after the probes; both plugins loaded; exactly one ERROR line from bifromq-otel naming the port setting; `:9464` refuses the client that run B served (checked only if B did serve it); probes give A's outcomes; the publish reaches the subscriber |

Results: one PASS/FAIL line per check, MEASURE lines for heap and metaspace (A, B, B minus A),
plus the metaspace of the plugins' own class loaders (`VM.classloader_stats`), logs saved; exit 0 only if every check passes.

## 9. Mutation probes (each must turn a test red)

| Probe | Caught by |
|---|---|
| `start` rethrows (or throws `AssertionError`) | `OtelContext` test |
| `record` counts topic packs instead of messages | `ActivityListener` test (2 packs of 3 and 2 messages give 5) |
| `user` read from `username` instead of `userId` | `ActivityListener` test |
| an `AttributeKey` made a static field | static-work test |
| `io.prometheus` relocation removed | `smoke.sh` |
| `defaults()` drops `otel.metrics.exporter=prometheus` | `OtelSdk` test, live run B |
| `defaults()` drops `otel.exporter.prometheus.host=0.0.0.0` | `OtelSdk` test, live run B |
| `report` does not catch | `ActivityListener` test |
| `report` logs every failure | `ActivityListener` test |
| `close` joins `sdk.shutdown()` on the caller's thread | `OtelSdk` close-limit test |
| `forced()` drops `otel.traces.exporter=none` | `OtelSdk` test: with system properties `otel.traces.exporter=otlp` and `otel.exporter.otlp.protocol=grpc`, `open` still succeeds |
| `open` ignores `OTEL_SDK_DISABLED` (bypasses autoconfigure) | `OtelSdk` disabled test |

## 10. Costs and risks

- **The page is open by default**: it answers on every interface, without a login, and names every
  login that published. OpenTelemetry's own default avoids that, at the price of a page no Prometheus
  outside the container can read. The README says who can read it and how to narrow it.
- **OTel SDK internals log through `java.util.logging`**, not slf4j; exporter failures (OTLP) log
  there, throttled by the SDK. Only the plugin's own start failure is "logged once".
- **OTLP over gRPC is not supported** (no gRPC sender bundled, to keep okhttp and Kotlin out).
- **Jar size** about 2.1 MB, 1,345 classes (skeleton build); metaspace cost measured in run B after the page was read:
  2.0 MB for the plugin's own classes, 1.7 to 2.0 MB more in the whole JVM, 0 to 4 MB more heap.
  Baseline of the bare 4.0.1 broker, no plugins, `-Xmx512m`, after a full GC (2026-12-14 spike):
  heap 78 MB used, metaspace 48 MB used.
- **The SDK is alpha in one place**: `opentelemetry-exporter-prometheus` is `-alpha`; the BOMs are
  grouped in Renovate so stable and alpha move together.
- **`report` runs on the broker's thread**: one `Attributes` allocation per publisher pack; the
  per-event cost is measured with the next instruments, not in this slice.
- **bifromq-k8s's image is a single jar at its root**, so the live test copies the jar into the
  folder instead of mounting that image as a plugin directory.
