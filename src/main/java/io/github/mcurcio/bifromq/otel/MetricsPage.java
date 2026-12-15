package io.github.mcurcio.bifromq.otel;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.opentelemetry.exporter.prometheus.PrometheusMetricReader;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.common.export.MemoryMode;
import io.opentelemetry.sdk.metrics.Aggregation;
import io.opentelemetry.sdk.metrics.InstrumentType;
import io.opentelemetry.sdk.metrics.data.AggregationTemporality;
import io.opentelemetry.sdk.metrics.export.CollectionRegistration;
import io.opentelemetry.sdk.metrics.export.MetricReader;
import io.prometheus.metrics.expositionformats.ExpositionFormatWriter;
import io.prometheus.metrics.expositionformats.ExpositionFormats;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.zip.GZIPOutputStream;

/**
 * The Prometheus page: {@code /metrics} on the JDK's HTTP server, with {@link PageExecutor}'s
 * threads. OpenTelemetry's own classes collect and convert the metrics, and the Prometheus client's
 * write them, so the content and its formats (text, OpenMetrics, protobuf, gzip) are the standard
 * exporter's. Only the serving is the plugin's, because the standard page lets its clients use up the
 * broker's heap:
 *
 * <ul>
 *   <li>it builds an answer for every request. Here an answer is built at most once a
 *       second for each format, one at a time, and shared; nothing else a client sends makes a
 *       difference to it;
 *   <li>it writes an answer in one piece, for which the JDK's server keeps a buffer of twice the size
 *       with the connection, and hides a failed write from that server, which then keeps the
 *       connection for minutes. Here an answer goes out in pieces no larger than the buffer the
 *       connection already has, and the server sees the failure and drops the connection.
 * </ul>
 */
final class MetricsPage implements MetricReader {

  /** How long an answer is served again before the next request builds a new one: a second. */
  private static final long FRESH_NANOS = 1_000_000_000;

  /** How much is written at once: the size of the buffer the JDK's server gives a connection. */
  private static final int PIECE = 4096;

  private final MetricReader settings;
  private final PrometheusMetricReader metrics = PrometheusMetricReader.create();
  private final ExpositionFormats formats = ExpositionFormats.init();
  private final Map<Format, Answer> answers = new HashMap<>();
  private final HttpServer server;
  private final PageExecutor threads;

  /** What an answer depends on, all of it: a handful of combinations. */
  private record Format(ExpositionFormatWriter writer, boolean gzip) {}

  private record Answer(byte[] body, long builtAt) {
    boolean isFresh() {
      return System.nanoTime() - builtAt < FRESH_NANOS;
    }
  }

  /**
   * Binds {@code address} and serves.
   *
   * @param settings the standard exporter's reader, whose memory mode and aggregations this one keeps
   * @param threads the page's threads; this page shuts them down
   * @throws IOException the address cannot be bound; nothing is left running, {@code threads} included
   */
  MetricsPage(MetricReader settings, InetSocketAddress address, PageExecutor threads) throws IOException {
    this.settings = settings;
    this.threads = threads;
    try {
      server = HttpServer.create(address, 0);
    } catch (Throwable t) {
      threads.shutdownNow();
      throw t;
    }
    server.setExecutor(threads);
    server.createContext("/metrics", this::serve);
    try {
      // From a daemon thread: the server's own thread inherits that, and so cannot keep the broker alive.
      threads.submit(server::start).get();
    } catch (InterruptedException | ExecutionException e) {
      stop();
      throw new IOException("could not start the metrics page", e);
    }
  }

  /** Answers one request. An {@code IOException} must reach the server: that is what drops the connection. */
  private void serve(HttpExchange exchange) throws IOException {
    Format format = new Format(
        formats.findWriter(exchange.getRequestHeaders().getFirst("Accept")),
        acceptsGzip(exchange.getRequestHeaders().get("Accept-Encoding")));
    int status = 200;
    byte[] body;
    try {
      body = answer(format);
      exchange.getResponseHeaders().set("Content-Type", format.writer().getContentType());
      if (format.gzip()) {
        exchange.getResponseHeaders().set("Content-Encoding", "gzip");
      }
    } catch (RuntimeException e) {
      status = 500;
      body = ("The metrics could not be collected: " + e + "\n").getBytes(StandardCharsets.UTF_8);
      exchange.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
    }
    if (exchange.getRequestMethod().equals("HEAD")) {
      exchange.getResponseHeaders().set("Content-Length", Integer.toString(body.length));
      exchange.sendResponseHeaders(status, -1);
      return;
    }
    // A length of 0 would mean "unknown" to the server, -1 means none.
    exchange.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
    OutputStream out = exchange.getResponseBody();
    for (int at = 0; at < body.length; at += PIECE) {
      out.write(body, at, Math.min(PIECE, body.length - at));
    }
    // Only after a whole answer: closing a half-written one hides the failure from the server.
    out.close();
  }

  private static boolean acceptsGzip(List<String> acceptEncoding) {
    return acceptEncoding != null && acceptEncoding.stream()
        .flatMap(header -> List.of(header.split(",")).stream())
        .anyMatch(encoding -> encoding.trim().equalsIgnoreCase("gzip"));
  }

  /** The current answer in {@code format}. One caller at a time builds; the others wait and share it. */
  private synchronized byte[] answer(Format format) throws IOException {
    answers.values().removeIf(answer -> !answer.isFresh());
    Answer answer = answers.get(format);
    if (answer == null) {
      long now = System.nanoTime();
      ByteArrayOutputStream body = new ByteArrayOutputStream();
      try (OutputStream out = format.gzip() ? new GZIPOutputStream(body) : body) {
        format.writer().write(out, metrics.collect());
      }
      answer = new Answer(body.toByteArray(), now);
      answers.put(format, answer);
    }
    return answer.body();
  }

  private void stop() {
    server.stop(0);
    threads.shutdown();
  }

  /** Stops serving: the port is free and every connection closed when it returns. */
  @Override
  public CompletableResultCode shutdown() {
    stop();
    return metrics.shutdown();
  }

  @Override
  public void register(CollectionRegistration registration) {
    metrics.register(registration);
  }

  @Override
  public CompletableResultCode forceFlush() {
    return metrics.forceFlush();
  }

  @Override
  public AggregationTemporality getAggregationTemporality(InstrumentType instrumentType) {
    return metrics.getAggregationTemporality(instrumentType);
  }

  @Override
  public Aggregation getDefaultAggregation(InstrumentType instrumentType) {
    return settings.getDefaultAggregation(instrumentType);
  }

  @Override
  public MemoryMode getMemoryMode() {
    return settings.getMemoryMode();
  }
}
