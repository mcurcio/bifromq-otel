package io.github.mcurcio.bifromq.otel;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/** The SDK adapter, through OpenTelemetry's real autoconfiguration and the real exporters. */
class OtelSdkTest {

  private static OtelSdk open(Map<String, String> overrides) {
    return OtelSdk.open(OtelSdkTest.class.getClassLoader(), "1.2.3", overrides);
  }

  @Test
  void theDefaultExporterServesTheCounterOnThePrometheusPage() throws Exception {
    // Only the port is set: the exporter and the address are the plugin's own defaults.
    int port = Ports.free();
    try (OtelSdk sdk = open(Map.of("otel.exporter.prometheus.port", Integer.toString(port)))) {
      MeterInstruments.create(sdk.meter()).published("tenant-a", "alice", 3);
      String page = Ports.scrape(Ports.outsideAddress(), port);
      assertNotNull(page, "the page answers from outside loopback by default");
      assertTrue(
          page.lines().anyMatch(l -> l.startsWith("bifromq_published_messages_total{")
              && l.contains("otel_scope_name=\"bifromq-otel\"")
              && l.contains("otel_scope_version=\"1.2.3\"")
              && l.contains("tenant=\"tenant-a\"")
              && l.contains("user=\"alice\"")
              && l.endsWith(" 3.0")),
          page);
      assertTrue(
          page.lines().anyMatch(l -> l.startsWith("target_info{") && l.contains("service_name=\"bifromq\"")),
          "the default service name: " + page);
    }
  }

  @Test
  void settingsForTracesAndLogsNeverFailOpen() throws Exception {
    // Each would: no gRPC sender, b3 propagator or such sampler is bundled. The plugin uses none of them.
    Map<String, String> set = Map.of(
        "otel.traces.exporter", "otlp",
        "otel.logs.exporter", "otlp",
        "otel.propagators", "b3",
        "otel.traces.sampler", "nope",
        "otel.exporter.otlp.protocol", "grpc");
    withSystemProperties(set, () -> {
      int port = Ports.free();
      assertDoesNotThrow(() -> open(Ports.page(port)).close());
    });
  }

  @Test
  void aHostTheOperatorSetsWinsOverTheDefault() throws Exception {
    withSystemProperties(Map.of("otel.exporter.prometheus.host", Ports.HOST), () -> {
      int port = Ports.free();
      try (OtelSdk sdk = open(Map.of("otel.exporter.prometheus.port", Integer.toString(port)))) {
        assertNotNull(sdk.meter());
        assertNotNull(Ports.scrape(port), "the page answers on the address set");
        assertNull(Ports.scrape(Ports.outsideAddress(), port), "and on no other");
      }
    });
  }

  static Stream<String> settingsWithADefault() {
    return OtelSdk.defaults().keySet().stream();
  }

  @ParameterizedTest
  @MethodSource("settingsWithADefault")
  void anEmptySettingMeansThePluginsDefault(String name) throws Exception {
    // The default port itself: these tests run in the image build, where nothing else has it.
    int port = Integer.parseInt(OtelSdk.defaults().get("otel.exporter.prometheus.port"));
    withSystemProperties(Map.of(name, ""), () -> {
      try (OtelSdk sdk = open(Map.of())) {
        MeterInstruments.create(sdk.meter()).published("tenant-a", "alice", 3);
        String page = Ports.scrape(Ports.outsideAddress(), port);
        assertNotNull(page, "the page answers on the default address and port");
        assertTrue(page.contains("service_name=\"bifromq\""), page);
      }
      // OTLP reads the protocol: grpc, OpenTelemetry's own default, would fail, as it is not bundled.
      open(Map.of("otel.metrics.exporter", "otlp")).close();
    });
  }

  /**
   * What the loggers under {@code name} log (through java.util.logging, to the broker's output) during
   * {@code body}. Only those: an OTLP export another test abandoned may still report its failure.
   */
  private static List<String> loggedDuring(String name, Executable body) {
    List<String> logged = new CopyOnWriteArrayList<>();
    Handler handler = new Handler() {
      @Override
      public void publish(LogRecord line) {
        logged.add(line.getLoggerName() + ": " + line.getMessage());
      }

      @Override
      public void flush() {}

      @Override
      public void close() {}
    };
    Logger under = Logger.getLogger(name);
    under.addHandler(handler);
    try {
      assertDoesNotThrow(body);
    } finally {
      under.removeHandler(handler);
    }
    return logged;
  }

  @Test
  void pastTheSeriesLimitTheTotalStaysExactAndNothingIsLogged() throws Exception {
    int port = Ports.free();
    try (OtelSdk sdk = open(Ports.page(port, "otel.java.metrics.cardinality.limit", "5"))) {
      MeterInstruments instruments = MeterInstruments.create(sdk.meter());
      assertEquals(List.of(), loggedDuring("io.opentelemetry.sdk.metrics.internal", () -> {
        for (int i = 0; i < 100; i++) {
          instruments.published("tenant-a", "user-" + i, 2);
        }
      }));
      List<String> series = Ports.scrape(port).lines()
          .filter(l -> l.startsWith("bifromq_published_messages_total{")).toList();
      assertEquals(5, series.size(), series.toString());
      List<String> overflow = series.stream().filter(l -> l.contains("otel_metric_overflow=\"true\"")).toList();
      assertEquals(1, overflow.size(), series.toString());
      assertTrue(!overflow.get(0).contains("tenant=") && !overflow.get(0).contains("user="), overflow.get(0));
      double total = series.stream().mapToDouble(l -> Double.parseDouble(l.substring(l.lastIndexOf(' ')))).sum();
      assertEquals(200, total, "no message is lost");
    }
  }

  private static void withSystemProperties(Map<String, String> set, Executable body) throws Exception {
    Map<String, String> before = new HashMap<>();
    set.keySet().forEach(k -> before.put(k, System.getProperty(k)));
    set.forEach(System::setProperty);
    try {
      assertDoesNotThrow(body);
    } finally {
      before.forEach((k, v) -> {
        if (v == null) {
          System.clearProperty(k);
        } else {
          System.setProperty(k, v);
        }
      });
    }
  }

  @Test
  void sdkDisabledBindsNoPort() throws Exception {
    int port = Ports.free();
    try (OtelSdk sdk = open(Ports.page(port, "otel.sdk.disabled", "true"))) {
      MeterInstruments.create(sdk.meter()).published("tenant-a", "alice", 3);
      assertNull(Ports.scrape(port), "nothing serves a page");
      assertTrue(Ports.isFree(port));
    }
  }

  @Test
  void otlpOverHttpOpensWithoutWaitingOnItsPeer() throws Exception {
    // Port 1 on loopback: nothing listens there. Nothing is recorded, so close has nothing to flush.
    Instant start = Instant.now();
    OtelSdk sdk = open(Map.of(
        "otel.metrics.exporter", "otlp",
        "otel.exporter.otlp.endpoint", "http://" + Ports.HOST + ":1"));
    try {
      assertTrue(Duration.between(start, Instant.now()).toSeconds() < 2, "open waited on the network");
    } finally {
      sdk.close();
    }
  }

  @Test
  void closeKeepsItsTimeLimitWhenOtlpsPeerNeverAnswers() throws Exception {
    // The kernel accepts the connection; nobody ever reads or answers it.
    try (ServerSocket hung = new ServerSocket(0, 50, InetAddress.getByName(Ports.HOST))) {
      OtelSdk sdk = open(Map.of(
          "otel.metrics.exporter", "otlp",
          "otel.exporter.otlp.endpoint", "http://" + Ports.HOST + ":" + hung.getLocalPort()));
      MeterInstruments.create(sdk.meter()).published("tenant-a", "alice", 3);
      Instant start = Instant.now();
      sdk.close();
      Duration took = Duration.between(start, Instant.now());
      assertTrue(took.toMillis() < OtelSdk.CLOSE_TIMEOUT_SECONDS * 1000 + 1000, "close took " + took);
    }
  }

  /** Settings the SDK rejects at start; each must throw and leave nothing listening. */
  static Stream<Arguments> badSettings() {
    return Stream.of(
        Arguments.of("an unknown exporter", Map.of("otel.metrics.exporter", "nope")),
        Arguments.of("a port that is not a number", Map.of("otel.exporter.prometheus.port", "not-a-port")),
        Arguments.of("grpc, which is not bundled", Map.of("otel.metrics.exporter", "otlp", "otel.exporter.otlp.protocol", "grpc")));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("badSettings")
  void aRejectedSettingThrowsAndLeavesThePortFree(String what, Map<String, String> bad) throws Exception {
    int port = Ports.free();
    Map<String, String> settings = Ports.page(port);
    settings.putAll(bad);
    assertThrows(RuntimeException.class, () -> open(settings));
    assertTrue(Ports.isFree(port));
  }

  @Test
  void aBoundPortThrows() throws Exception {
    try (ServerSocket taken = new ServerSocket()) {
      taken.bind(new InetSocketAddress(Ports.HOST, 0));
      Map<String, String> settings = Ports.page(taken.getLocalPort());
      assertThrows(RuntimeException.class, () -> open(settings));
    }
  }

  @Test
  void closeFreesThePortAndRunsTwice() throws Exception {
    int port = Ports.free();
    OtelSdk sdk = open(Ports.page(port));
    assertNotNull(Ports.scrape(port));
    sdk.close();
    assertTrue(Ports.isFree(port));
    assertDoesNotThrow(sdk::close);
  }
}
