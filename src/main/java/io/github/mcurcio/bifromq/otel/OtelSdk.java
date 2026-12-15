package io.github.mcurcio.bifromq.otel;

import io.opentelemetry.api.metrics.Meter;
import io.opentelemetry.exporter.prometheus.PrometheusHttpServer;
import io.opentelemetry.exporter.prometheus.PrometheusHttpServerBuilder;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.autoconfigure.AutoConfiguredOpenTelemetrySdk;
import io.opentelemetry.sdk.common.export.MemoryMode;
import io.opentelemetry.sdk.metrics.export.MetricReader;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * One running OpenTelemetry SDK and its metrics exporter: the plugin's only adapter to the SDK
 * and the network. Configured by OpenTelemetry's own environment autoconfiguration ({@code
 * AutoConfiguredOpenTelemetrySdk}), so every standard {@code OTEL_*} variable and {@code otel.*}
 * system property means what the OpenTelemetry docs say, with six differences, all written in
 * {@link #defaults()} and {@link #forced()} and nowhere else:
 *
 * <ul>
 *   <li>{@code otel.metrics.exporter} defaults to {@code prometheus} (OpenTelemetry's default is
 *       {@code otlp});
 *   <li>{@code otel.exporter.prometheus.host} defaults to {@code 0.0.0.0} (OpenTelemetry's default
 *       is {@code localhost}, which nothing outside the broker's container could read);
 *   <li>{@code otel.exporter.otlp.protocol} defaults to {@code http/protobuf}, the only OTLP
 *       protocol bundled ({@code grpc} fails at start, so the plugin stays inert);
 *   <li>{@code otel.service.name} defaults to {@code bifromq};
 *   <li>{@code otel.traces.exporter} and {@code otel.logs.exporter} are always {@code none}: the
 *       plugin makes no traces or logs;
 *   <li>{@code otel.propagators} and {@code otel.traces.sampler} are fixed too: the plugin uses
 *       neither, so a value meant for other programs must not stop it.
 * </ul>
 *
 * Precedence, highest first: {@code overrides}, {@link #forced()}, system properties, environment,
 * {@link #defaults()}. {@code OTEL_SDK_DISABLED=true} is OpenTelemetry's own off switch: {@link
 * #open} then returns an SDK whose meter records nothing and binds no port.
 *
 * <p>The SDK is never made global ({@code GlobalOpenTelemetry} is untouched), registers no JVM
 * shutdown hook, and loads its exporters through ServiceLoader on {@code serviceClassLoader} only.
 * No resource detector that calls the network is bundled.
 *
 * <p>The Prometheus page is OpenTelemetry's own, with the plugin's threads under it ({@link
 * #withDeadline}), so a client that stalls cannot hold it.
 */
final class OtelSdk implements AutoCloseable {

  /** The instrumentation scope name every instrument is made under. */
  static final String SCOPE_NAME = "bifromq-otel";

  /** The longest {@link #close()} takes, whatever the exporter is doing, in seconds. */
  static final int CLOSE_TIMEOUT_SECONDS = 5;

  /** How many requests the Prometheus page serves at once. */
  private static final int PAGE_THREADS = 4;

  /** How long one request to the page may take, waiting included, before its connection is closed. */
  static final int PAGE_DEADLINE_SECONDS = 10;

  private final OpenTelemetrySdk sdk;
  private final Meter meter;

  /** The loggers {@link #quiet()} turned off; held because the JDK forgets a logger nobody holds. */
  private final List<Logger> silenced;
  private final AtomicBoolean closed = new AtomicBoolean();

  private OtelSdk(OpenTelemetrySdk sdk, Meter meter, List<Logger> silenced) {
    this.sdk = sdk;
    this.meter = meter;
    this.silenced = silenced;
  }

  /**
   * Builds the SDK and starts its exporter. With the Prometheus exporter that binds the page's
   * port (the bind does not wait on the network); with OTLP it starts the periodic reader's thread
   * and sends nothing yet. Never waits on a remote peer.
   *
   * @param serviceClassLoader the class loader ServiceLoader searches for SDK providers: the
   *     plugin's own
   * @param scopeVersion the plugin's version, recorded as the instrumentation scope version
   * @param overrides settings that win over every other source, keyed by {@code otel.*} property
   *     name; {@code Map.of()} in production, used by the tests
   * @return the running SDK; the caller owns it and must {@link #close()} it
   * @throws RuntimeException any setting the SDK rejects (an unknown exporter, a port that is not
   *     a number, a port already bound): OpenTelemetry's {@code ConfigurationException} or the
   *     exporter's own error. Nothing is left running when it throws.
   */
  static OtelSdk open(ClassLoader serviceClassLoader, String scopeVersion, Map<String, String> overrides) {
    Map<String, String> applied = new HashMap<>(forced());
    applied.putAll(overrides);
    List<Logger> silenced = quiet();
    // build() closes whatever it had started when it throws (autoconfigure's own contract).
    OpenTelemetrySdk sdk = AutoConfiguredOpenTelemetrySdk.builder()
        .setServiceClassLoader(serviceClassLoader)
        .disableShutdownHook()
        .addPropertiesSupplier(OtelSdk::defaults)
        .addPropertiesCustomizer(config -> applied)
        .addMetricReaderCustomizer((reader, config) -> withDeadline(reader))
        .build()
        .getOpenTelemetrySdk();
    try {
      Meter meter = sdk.getMeterProvider()
          .meterBuilder(SCOPE_NAME)
          .setInstrumentationVersion(scopeVersion)
          .build();
      return new OtelSdk(sdk, meter, silenced);
    } catch (Throwable t) {
      shutdown(sdk);
      throw t;
    }
  }

  /**
   * The Prometheus page, rebuilt with the same settings on {@link PageExecutor}'s threads; any other
   * reader as it is. Autoconfigure has no setting for the page's executor and hands the page over
   * already serving, so that one is stopped first and the new one binds the same port.
   */
  private static MetricReader withDeadline(MetricReader reader) {
    if (!(reader instanceof PrometheusHttpServer)) {
      return reader;
    }
    PrometheusHttpServer page = (PrometheusHttpServer) reader;
    PrometheusHttpServerBuilder sameSettings = page.toBuilder();
    page.shutdown().join(CLOSE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
    PageExecutor threads = new PageExecutor(PAGE_THREADS, Duration.ofSeconds(PAGE_DEADLINE_SECONDS));
    try {
      // The default memory mode reuses one buffer, so it allows no executor but its own single thread.
      return sameSettings.setMemoryMode(MemoryMode.IMMUTABLE_DATA).setExecutor(threads).build();
    } catch (Throwable t) {
      threads.shutdownNow();
      throw t;
    }
  }

  /**
   * Turns off the two library loggers that a client could make write to the broker's output: the
   * page's, which logs a stack trace for every answer its client did not wait for, and the SDK's,
   * which logs on the broker's delivery thread once the series limit is reached. Neither hides a
   * fault: a failed scrape reaches the scraper, and the limit shows as the overflow series. The
   * names are literals because neither class is on the compile path as public API; the shade plugin
   * relocates them with the classes (scripts/smoke.sh checks it).
   */
  private static List<Logger> quiet() {
    List<Logger> loggers = List.of(
        Logger.getLogger("io.prometheus.metrics.exporter.httpserver.HttpExchangeAdapter"),
        Logger.getLogger("io.opentelemetry.sdk.metrics.internal.state.DefaultSynchronousMetricStorage"));
    loggers.forEach(logger -> logger.setLevel(Level.OFF));
    return loggers;
  }

  /** The plugin's defaults, below the environment ({@code otel.*} names). */
  static Map<String, String> defaults() {
    return Map.of(
        "otel.metrics.exporter", "prometheus",
        "otel.exporter.prometheus.host", "0.0.0.0",
        "otel.exporter.otlp.protocol", "http/protobuf",
        "otel.service.name", "bifromq");
  }

  /** The settings the plugin always applies, above the environment ({@code otel.*} names). */
  static Map<String, String> forced() {
    return Map.of(
        "otel.traces.exporter", "none",
        "otel.logs.exporter", "none",
        "otel.propagators", "none",
        "otel.traces.sampler", "always_off");
  }

  /** The meter every instrument is made on (scope {@link #SCOPE_NAME}, the plugin's version). */
  Meter meter() {
    return meter;
  }

  /**
   * Shuts the SDK down: stops the Prometheus page (its port is free afterwards) or flushes OTLP
   * once. Returns within {@link #CLOSE_TIMEOUT_SECONDS}; a flush that needs longer is abandoned.
   * Idempotent. Never throws.
   */
  @Override
  public void close() {
    if (closed.compareAndSet(false, true)) {
      shutdown(sdk);
    }
  }

  /**
   * Shuts {@code sdk} down, waiting at most {@link #CLOSE_TIMEOUT_SECONDS}. The SDK's own {@code
   * shutdown()} blocks while it flushes (several waits of 5 s each, one after another), before it
   * returns the result a caller could wait on with a limit; so it runs on a daemon thread, and the
   * limit is on that thread. Swallows everything: a failed flush is the SDK's to report (it logs
   * through {@code java.util.logging}), and the caller is the broker's stop path, which must not
   * fail.
   */
  private static void shutdown(OpenTelemetrySdk sdk) {
    try {
      Thread closer = new Thread(() -> {
        try {
          sdk.shutdown().join(CLOSE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (Throwable ignored) {
          // The SDK reports its own failures; nobody is left to act on this one.
        }
      }, "bifromq-otel-close");
      closer.setDaemon(true);
      closer.start();
      closer.join(TimeUnit.SECONDS.toMillis(CLOSE_TIMEOUT_SECONDS));
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } catch (Throwable ignored) {
      // Never throws: see the method comment.
    }
  }
}
