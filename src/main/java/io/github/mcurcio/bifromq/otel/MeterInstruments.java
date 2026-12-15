package io.github.mcurcio.bifromq.otel;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.metrics.LongCounter;
import io.opentelemetry.api.metrics.Meter;

/**
 * The live instruments, made on one OpenTelemetry {@link Meter}. This class is the one home of
 * the series contract: every instrument name, unit, description and attribute key is written
 * here and nowhere else.
 *
 * <p>Tracer slice instrument:
 *
 * <pre>
 *   name        bifromq.published.messages      (Prometheus: bifromq_published_messages_total)
 *   kind        LongCounter (monotonic)
 *   unit        {message}                       (annotation unit: no Prometheus suffix)
 *   description Messages published by each login and accepted by the broker for distribution.
 *   attributes  tenant, user                    (exactly these two, both strings)
 * </pre>
 *
 * <p>The attribute keys are instance fields made in {@link #create(Meter)}, never static: a
 * static OpenTelemetry constant would load SDK classes when this class initialises, outside the
 * context's guard. Bounded memory: the SDK's cardinality limit ({@code
 * OTEL_JAVA_METRICS_CARDINALITY_LIMIT}, default 2000 series per instrument) caps the series this
 * class can create; past it the SDK folds new attribute sets into one overflow series.
 */
final class MeterInstruments implements ActivityInstruments {

  /** The instrument name; a compile-time constant, so the tests and the docs can quote it. */
  static final String PUBLISHED_MESSAGES = "bifromq.published.messages";

  /** The attribute key carrying the tenant id. */
  static final String TENANT = "tenant";

  /** The attribute key carrying the authenticated user id. */
  static final String USER = "user";

  private static final String PUBLISHED_MESSAGES_UNIT = "{message}";

  private static final String PUBLISHED_MESSAGES_DESCRIPTION =
      "Messages published by each login and accepted by the broker for distribution.";

  private final LongCounter publishedMessages;
  private final AttributeKey<String> tenantKey;
  private final AttributeKey<String> userKey;

  private MeterInstruments(
      LongCounter publishedMessages, AttributeKey<String> tenantKey, AttributeKey<String> userKey) {
    this.publishedMessages = publishedMessages;
    this.tenantKey = tenantKey;
    this.userKey = userKey;
  }

  /**
   * Builds every instrument on {@code meter}. Called once, by {@link OtelContext#init()}, inside
   * its guard; may throw whatever the SDK throws (the context then stays inert).
   */
  static MeterInstruments create(Meter meter) {
    LongCounter publishedMessages = meter.counterBuilder(PUBLISHED_MESSAGES)
        .setUnit(PUBLISHED_MESSAGES_UNIT)
        .setDescription(PUBLISHED_MESSAGES_DESCRIPTION)
        .build();
    return new MeterInstruments(
        publishedMessages, AttributeKey.stringKey(TENANT), AttributeKey.stringKey(USER));
  }

  @Override
  public void published(String tenant, String user, long messages) {
    publishedMessages.add(messages, Attributes.of(tenantKey, tenant, userKey, user));
  }
}
