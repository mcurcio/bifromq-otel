package io.github.mcurcio.bifromq.otel;

import io.opentelemetry.api.metrics.Meter;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.autoconfigure.AutoConfiguredOpenTelemetrySdk;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * One running OpenTelemetry SDK and its metrics exporter: the plugin's only adapter to the SDK
 * and the network. Configured by OpenTelemetry's own environment autoconfiguration ({@code
 * AutoConfiguredOpenTelemetrySdk}), so every standard {@code OTEL_*} variable and {@code otel.*}
 * system property means what the OpenTelemetry docs say, with five differences, all written in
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
 *       plugin makes no traces or logs.
 * </ul>
 *
 * Precedence, highest first: {@code overrides}, {@link #forced()}, system properties, environment,
 * {@link #defaults()}. {@code OTEL_SDK_DISABLED=true} is OpenTelemetry's own off switch: {@link
 * #open} then returns an SDK whose meter records nothing and binds no port.
 *
 * <p>The SDK is never made global ({@code GlobalOpenTelemetry} is untouched), registers no JVM
 * shutdown hook, and loads its exporters through ServiceLoader on {@code serviceClassLoader} only.
 * No resource detector that calls the network is bundled.
 */
final class OtelSdk implements AutoCloseable {

  /** The instrumentation scope name every instrument is made under. */
  static final String SCOPE_NAME = "bifromq-otel";

  /** The longest {@link #close()} takes, whatever the exporter is doing, in seconds. */
  static final int CLOSE_TIMEOUT_SECONDS = 5;

  private final OpenTelemetrySdk sdk;
  private final Meter meter;
  private final AtomicBoolean closed = new AtomicBoolean();

  private OtelSdk(OpenTelemetrySdk sdk, Meter meter) {
    this.sdk = sdk;
    this.meter = meter;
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
    // build() closes whatever it had started when it throws (autoconfigure's own contract).
    OpenTelemetrySdk sdk = AutoConfiguredOpenTelemetrySdk.builder()
        .setServiceClassLoader(serviceClassLoader)
        .disableShutdownHook()
        .addPropertiesSupplier(OtelSdk::defaults)
        .addPropertiesCustomizer(config -> applied)
        .build()
        .getOpenTelemetrySdk();
    try {
      Meter meter = sdk.getMeterProvider()
          .meterBuilder(SCOPE_NAME)
          .setInstrumentationVersion(scopeVersion)
          .build();
      return new OtelSdk(sdk, meter);
    } catch (Throwable t) {
      shutdown(sdk);
      throw t;
    }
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
        "otel.logs.exporter", "none");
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
