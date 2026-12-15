package io.github.mcurcio.bifromq.otel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.sdk.metrics.SdkMeterProvider;
import io.opentelemetry.sdk.metrics.data.LongPointData;
import io.opentelemetry.sdk.metrics.data.MetricData;
import io.opentelemetry.sdk.metrics.data.MetricDataType;
import io.opentelemetry.sdk.testing.exporter.InMemoryMetricReader;
import java.util.Collection;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** The series contract, read back through a real SDK meter provider. */
class MeterInstrumentsTest {

  private final InMemoryMetricReader reader = InMemoryMetricReader.create();
  private final SdkMeterProvider provider = SdkMeterProvider.builder().registerMetricReader(reader).build();

  @AfterEach
  void close() {
    provider.close();
  }

  private MetricData published() {
    Collection<MetricData> all = reader.collectAllMetrics();
    assertEquals(1, all.size(), "exactly one instrument: " + all);
    return all.iterator().next();
  }

  @Test
  void theInstrumentIsAMonotonicCounterWithItsNameUnitAndDescription() {
    MeterInstruments.create(provider.get("test")).published("t", "u", 1);
    MetricData metric = published();
    assertEquals("bifromq.published.messages", metric.getName());
    assertEquals("{message}", metric.getUnit());
    assertEquals(
        "Messages published by each login and accepted by the broker for distribution.",
        metric.getDescription());
    assertEquals(MetricDataType.LONG_SUM, metric.getType());
    assertTrue(metric.getLongSumData().isMonotonic());
  }

  @Test
  void eachPointCarriesExactlyTheTenantAndUserAttributes() {
    MeterInstruments.create(provider.get("test")).published("tenant-a", "alice", 1);
    LongPointData point = published().getLongSumData().getPoints().iterator().next();
    Set<String> keys = point.getAttributes().asMap().keySet().stream().map(AttributeKey::getKey).collect(Collectors.toSet());
    assertEquals(Set.of("tenant", "user"), keys);
    assertEquals("tenant-a", point.getAttributes().get(AttributeKey.stringKey("tenant")));
    assertEquals("alice", point.getAttributes().get(AttributeKey.stringKey("user")));
  }

  @Test
  void aLongTenantOrUserIsShortenedAndStaysDistinct() {
    MeterInstruments instruments = MeterInstruments.create(provider.get("test"));
    String shared = "x".repeat(65_000);
    instruments.published(shared, shared + "a", 1);
    instruments.published(shared, shared + "b", 2);
    instruments.published(shared, shared + "b", 3);
    Map<String, Long> byUser = published().getLongSumData().getPoints().stream().collect(Collectors.toMap(
        p -> p.getAttributes().get(AttributeKey.stringKey("user")), LongPointData::getValue));
    assertEquals(Set.of(1L, 5L), Set.copyOf(byUser.values()), "two users, each its own series");
    byUser.keySet().forEach(user -> {
      assertEquals(256, user.length());
      assertTrue(user.matches("x{239}~[0-9a-f]{16}"), user);
    });
    published().getLongSumData().getPoints().forEach(
        p -> assertEquals(256, p.getAttributes().get(AttributeKey.stringKey("tenant")).length()));
  }

  @Test
  void aValueAtTheLimitIsKeptAndAShortenedOneNeverEndsInHalfACharacter() {
    MeterInstruments instruments = MeterInstruments.create(provider.get("test"));
    String atLimit = "y".repeat(256);
    String pairAcrossTheCut = "z".repeat(238) + "\uD83D\uDE00".repeat(100);
    instruments.published("t", atLimit, 1);
    instruments.published("t", pairAcrossTheCut, 1);
    Set<String> users = published().getLongSumData().getPoints().stream()
        .map(p -> p.getAttributes().get(AttributeKey.stringKey("user"))).collect(Collectors.toSet());
    assertTrue(users.contains(atLimit));
    assertTrue(users.stream().anyMatch(u -> u.matches("z{238}~[0-9a-f]{16}")), users.toString());
  }

  @Test
  void valuesAddUpPerTenantAndUser() {
    MeterInstruments instruments = MeterInstruments.create(provider.get("test"));
    instruments.published("tenant-a", "alice", 3);
    instruments.published("tenant-a", "alice", 2);
    instruments.published("tenant-a", "bob", 1);
    instruments.published("tenant-b", "alice", 7);
    Map<String, Long> byLogin = published().getLongSumData().getPoints().stream().collect(Collectors.toMap(
        p -> p.getAttributes().get(AttributeKey.stringKey("tenant")) + "/" + p.getAttributes().get(AttributeKey.stringKey("user")),
        LongPointData::getValue));
    assertEquals(Map.of("tenant-a/alice", 5L, "tenant-a/bob", 1L, "tenant-b/alice", 7L), byLogin);
  }
}
