package io.github.mcurcio.bifromq.otel;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.apache.bifromq.plugin.BifroMQPluginDescriptor;
import org.apache.bifromq.plugin.eventcollector.distservice.Disted;
import org.apache.bifromq.type.ClientInfo;
import org.apache.bifromq.type.Message;
import org.apache.bifromq.type.PublisherMessagePack;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.pf4j.DefaultPluginDescriptor;

/** The one decision (recording or inert) and the start that never throws, with a real descriptor. */
class OtelContextTest {

  private static OtelContext context() {
    DefaultPluginDescriptor pf4j = new DefaultPluginDescriptor(
        "bifromq-otel", "test", BifromqOtelPlugin.class.getName(), "1.2.3", "", "test", "Apache-2.0");
    return new OtelContext(new BifroMQPluginDescriptor(pf4j, Path.of("."), OtelContextTest.class.getClassLoader(), false));
  }

  @Test
  void beforeStartTheInstrumentsAreInert() {
    ActivityInstruments instruments = context().instruments();
    assertNotNull(instruments);
    assertInstanceOf(InertInstruments.class, instruments);
  }

  static Stream<Arguments> badSettings() {
    return Stream.of(
        Arguments.of("an unknown exporter", Map.of("otel.metrics.exporter", "nope"), "nope"),
        Arguments.of(
            "a port that is not a number",
            Map.of("otel.exporter.prometheus.port", "not-a-port"),
            "otel.exporter.prometheus.port"),
        Arguments.of(
            "grpc, which is not bundled",
            Map.of("otel.metrics.exporter", "otlp", "otel.exporter.otlp.protocol", "grpc"),
            "GrpcSenderProvider"));
  }

  /** Starts {@code context} and returns its one ERROR line, the stack trace below it left out. */
  private static String errorLineOfStart(OtelContext context, Map<String, String> settings) {
    PrintStream stderr = System.err;
    ByteArrayOutputStream logged = new ByteArrayOutputStream();
    System.setErr(new PrintStream(logged, true, StandardCharsets.UTF_8));
    try {
      assertDoesNotThrow(() -> context.start(settings));
    } finally {
      System.setErr(stderr);
    }
    String text = logged.toString(StandardCharsets.UTF_8);
    List<String> lines = text.lines().filter(l -> l.contains("bifromq-otel could not start")).toList();
    assertEquals(1, lines.size(), text);
    return lines.get(0);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("badSettings")
  void aRejectedSettingLeavesThePluginInertAndTheErrorLineNamesTheReason(
      String what, Map<String, String> bad, String reason) throws Exception {
    OtelContext context = context();
    Map<String, String> settings = Ports.page(Ports.free());
    settings.putAll(bad);
    String line = errorLineOfStart(context, settings);
    assertTrue(line.contains(reason), line);
    assertInstanceOf(InertInstruments.class, context.instruments());
    assertDoesNotThrow(context::close);
    assertDoesNotThrow(context::close);
  }

  @Test
  void aConfigurationFileLeavesThePluginInertAndTheErrorLineNamesTheReason() {
    // Read before any override applies, so set as a system property.
    System.setProperty("otel.config.file", "/etc/otel.yaml");
    try {
      OtelContext context = context();
      String line = errorLineOfStart(context, Map.of());
      assertTrue(line.contains("Cannot autoconfigure from config file"), line);
      assertInstanceOf(InertInstruments.class, context.instruments());
    } finally {
      System.clearProperty("otel.config.file");
    }
  }

  @Test
  void aBoundPortLeavesThePluginInertAndTheErrorLineNamesTheReason() throws Exception {
    try (ServerSocket taken = new ServerSocket()) {
      taken.bind(new InetSocketAddress(Ports.HOST, 0));
      OtelContext context = context();
      String line = errorLineOfStart(context, Ports.page(taken.getLocalPort()));
      assertTrue(line.contains("Address already in use"), line);
      assertInstanceOf(InertInstruments.class, context.instruments());
      assertDoesNotThrow(context::close);
    }
  }

  @Test
  void goodSettingsRecordAndTheListenerReachesThePage() throws Exception {
    int port = Ports.free();
    OtelContext context = context();
    context.start(Ports.page(port));
    try {
      assertInstanceOf(MeterInstruments.class, context.instruments());
      PublisherMessagePack.TopicPack.Builder topic = PublisherMessagePack.TopicPack.newBuilder().setTopic("a/b");
      for (int i = 0; i < 3; i++) {
        topic.addMessage(Message.newBuilder().setMessageId(i).build());
      }
      PublisherMessagePack pack = PublisherMessagePack.newBuilder()
          .setPublisher(ClientInfo.newBuilder().setTenantId("tenant-a").putMetadata("userId", "alice"))
          .addMessagePack(topic)
          .build();
      new ActivityListener(context).report(new Disted().reqId(1).messages(List.of(pack)).fanout(1));
      String page = Ports.scrape(port);
      assertNotNull(page);
      assertTrue(page.lines().anyMatch(l -> l.startsWith("bifromq_published_messages_total{")
          && l.contains("user=\"alice\"") && l.endsWith(" 3.0")), page);
    } finally {
      context.close();
    }
    assertTrue(Ports.isFree(port), "close frees the page's port");
    assertDoesNotThrow(context::close);
  }
}
