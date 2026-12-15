package io.github.mcurcio.bifromq.otel;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.apache.bifromq.plugin.BifroMQPluginDescriptor;
import org.apache.bifromq.plugin.eventcollector.distservice.DistError;
import org.apache.bifromq.plugin.eventcollector.distservice.Disted;
import org.apache.bifromq.type.ClientInfo;
import org.apache.bifromq.type.Message;
import org.apache.bifromq.type.PublisherMessagePack;
import org.junit.jupiter.api.Test;
import org.pf4j.DefaultPluginDescriptor;

/** The listener's whole mapping, driven with real broker event objects and a recording fake. */
class ActivityListenerTest {

  /** Records each call as "tenant|user|messages". */
  private static final class Recorded implements ActivityInstruments {
    final List<String> calls = new ArrayList<>();

    @Override
    public void published(String tenant, String user, long messages) {
      calls.add(tenant + "|" + user + "|" + messages);
    }
  }

  private static ClientInfo publisher(String tenant, String userId) {
    ClientInfo.Builder b = ClientInfo.newBuilder().setTenantId(tenant).putMetadata("clientId", "c-" + userId);
    if (userId != null) {
      b.putMetadata("userId", userId);
    }
    return b.build();
  }

  /** One publisher pack with one topic pack per count, each holding that many messages. */
  private static PublisherMessagePack pack(ClientInfo publisher, int... counts) {
    PublisherMessagePack.Builder b = PublisherMessagePack.newBuilder().setPublisher(publisher);
    for (int i = 0; i < counts.length; i++) {
      PublisherMessagePack.TopicPack.Builder topic = PublisherMessagePack.TopicPack.newBuilder().setTopic("t/" + i);
      for (int m = 0; m < counts[i]; m++) {
        topic.addMessage(Message.newBuilder().setMessageId(m).build());
      }
      b.addMessagePack(topic);
    }
    return b.build();
  }

  private static List<String> record(PublisherMessagePack... packs) {
    Recorded into = new Recorded();
    ActivityListener.record(new Disted().reqId(1).messages(List.of(packs)).fanout(0), into);
    return into.calls;
  }

  @Test
  void sumsMessagesAcrossTopicPacks() {
    assertEquals(List.of("tenant-a|alice|5"), record(pack(publisher("tenant-a", "alice"), 3, 2)));
  }

  @Test
  void recordsOneCallPerPublisherPack() {
    assertEquals(
        List.of("tenant-a|alice|1", "tenant-b|bob|4"),
        record(pack(publisher("tenant-a", "alice"), 1), pack(publisher("tenant-b", "bob"), 4)));
  }

  @Test
  void readsTheUserFromUserIdNeverFromUsername() {
    ClientInfo info = publisher("tenant-a", "alice").toBuilder().putMetadata("username", "mallory").build();
    assertEquals(List.of("tenant-a|alice|2"), record(pack(info, 2)));
  }

  @Test
  void aMissingUserIdGivesTheEmptyUser() {
    assertEquals(List.of("tenant-a||1"), record(pack(publisher("tenant-a", null), 1)));
  }

  @Test
  void aPackOfZeroMessagesRecordsNothing() {
    assertEquals(
        List.of(),
        record(pack(publisher("tenant-a", "alice"), 0, 0), pack(publisher("tenant-a", "bob"))));
  }

  @Test
  void otherEventTypesRecordNothing() {
    Recorded into = new Recorded();
    List<PublisherMessagePack> packs = List.of(pack(publisher("tenant-a", "alice"), 3));
    ActivityListener.record(new DistError().reqId(1).messages(packs).code(DistError.DistErrorCode.RPC_FAILURE), into);
    assertEquals(List.of(), into.calls);
  }

  /** A context whose instruments fail the way an SDK class that cannot load does: with an Error. */
  private static final class FailingContext extends OtelContext {
    int calls;

    FailingContext() {
      super(new BifroMQPluginDescriptor(
          new DefaultPluginDescriptor(
              "bifromq-otel", "test", BifromqOtelPlugin.class.getName(), "1.2.3", "", "test", "Apache-2.0"),
          Path.of("."), ActivityListenerTest.class.getClassLoader(), false));
    }

    @Override
    ActivityInstruments instruments() {
      return (tenant, user, messages) -> {
        calls++;
        throw new NoClassDefFoundError("a/missing/SdkClass");
      };
    }
  }

  @Test
  void aFailingEventNeverReachesTheBrokerAndOnlyTheFirstIsLogged() {
    FailingContext context = new FailingContext();
    ActivityListener listener = new ActivityListener(context);
    List<PublisherMessagePack> packs = List.of(pack(publisher("tenant-a", "alice"), 1));
    PrintStream stderr = System.err;
    ByteArrayOutputStream logged = new ByteArrayOutputStream();
    System.setErr(new PrintStream(logged, true, StandardCharsets.UTF_8));
    try {
      for (int i = 0; i < 5; i++) {
        assertDoesNotThrow(() -> listener.report(new Disted().reqId(1).messages(packs).fanout(1)));
      }
    } finally {
      System.setErr(stderr);
    }
    assertEquals(5, context.calls, "every event is still tried");
    String text = logged.toString(StandardCharsets.UTF_8);
    assertEquals(1, text.lines().filter(l -> l.contains("bifromq-otel could not count an event")).count(), text);
  }
}
