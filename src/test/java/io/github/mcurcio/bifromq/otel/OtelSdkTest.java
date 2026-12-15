package io.github.mcurcio.bifromq.otel;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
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
import java.util.Map;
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
  void tracesAndLogsExportersSetInSystemPropertiesNeverFailOpen() throws Exception {
    // Built, either would fail: no gRPC sender is bundled. The plugin makes neither, so it forces both off.
    Map<String, String> set = Map.of(
        "otel.traces.exporter", "otlp",
        "otel.logs.exporter", "otlp",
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
