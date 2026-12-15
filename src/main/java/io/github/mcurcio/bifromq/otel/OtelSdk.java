package io.github.mcurcio.bifromq.otel;

import io.opentelemetry.api.metrics.Meter;
import java.util.Map;

/**
 * One running OpenTelemetry SDK and its metrics exporter: the plugin's only adapter to the SDK
 * and the network. Configured by OpenTelemetry's own environment autoconfiguration ({@code
 * AutoConfiguredOpenTelemetrySdk}), so every standard {@code OTEL_*} variable and {@code otel.*}
 * system property means what the OpenTelemetry docs say, with four differences, all written in
 * {@link #defaults()} and {@link #forced()} and nowhere else:
 *
 * <ul>
 *   <li>{@code otel.metrics.exporter} defaults to {@code prometheus} (OpenTelemetry's default is
 *       {@code otlp});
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

  /** The longest {@link #close()} waits for the exporter's last flush, in seconds. */
  static final int CLOSE_TIMEOUT_SECONDS = 5;

  private OtelSdk() {}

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
    throw new UnsupportedOperationException("tracer slice: not implemented");
  }

  /** The plugin's defaults, below the environment ({@code otel.*} names). */
  static Map<String, String> defaults() {
    throw new UnsupportedOperationException("tracer slice: not implemented");
  }

  /** The settings the plugin always applies, above the environment ({@code otel.*} names). */
  static Map<String, String> forced() {
    throw new UnsupportedOperationException("tracer slice: not implemented");
  }

  /** The meter every instrument is made on (scope {@link #SCOPE_NAME}, the plugin's version). */
  Meter meter() {
    throw new UnsupportedOperationException("tracer slice: not implemented");
  }

  /**
   * Shuts the SDK down: stops the Prometheus page (its port is free afterwards) or flushes OTLP
   * once, waiting at most {@link #CLOSE_TIMEOUT_SECONDS}. Idempotent. Never throws.
   */
  @Override
  public void close() {}
}
