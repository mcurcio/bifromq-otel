package io.github.mcurcio.bifromq.otel;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetSocketAddress;
import java.net.ServerSocket;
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
        Arguments.of("an unknown exporter", Map.of("otel.metrics.exporter", "nope")),
        Arguments.of("a port that is not a number", Map.of("otel.exporter.prometheus.port", "not-a-port")),
        Arguments.of("grpc, which is not bundled", Map.of("otel.metrics.exporter", "otlp", "otel.exporter.otlp.protocol", "grpc")));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("badSettings")
  void aRejectedSettingLeavesThePluginInertWithoutThrowing(String what, Map<String, String> bad) throws Exception {
    OtelContext context = context();
    Map<String, String> settings = Ports.page(Ports.free());
    settings.putAll(bad);
    assertDoesNotThrow(() -> context.start(settings));
    assertInstanceOf(InertInstruments.class, context.instruments());
    assertDoesNotThrow(context::close);
    assertDoesNotThrow(context::close);
  }

  @Test
  void aBoundPortLeavesThePluginInertWithoutThrowing() throws Exception {
    try (ServerSocket taken = new ServerSocket()) {
      taken.bind(new InetSocketAddress(Ports.HOST, 0));
      OtelContext context = context();
      assertDoesNotThrow(() -> context.start(Ports.page(taken.getLocalPort())));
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
