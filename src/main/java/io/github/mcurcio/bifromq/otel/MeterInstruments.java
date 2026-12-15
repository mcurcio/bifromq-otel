package io.github.mcurcio.bifromq.otel;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.metrics.LongCounter;
import io.opentelemetry.api.metrics.Meter;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * The live instruments, made on one OpenTelemetry {@link Meter}. This class is the one home of
 * the series contract: every instrument name, unit, description and attribute key is written
 * here and nowhere else.
 *
 * <p>The instrument:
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
 * context's guard.
 *
 * <p>Bounded memory takes two limits. The SDK's cardinality limit ({@code
 * OTEL_JAVA_METRICS_CARDINALITY_LIMIT}, default 2000 series per instrument) caps how many series
 * this class can create; past it the SDK folds new attribute sets into one overflow series. {@link
 * #MAX_VALUE_LENGTH} caps how long each attribute value is: a user id can be as long as an MQTT user
 * name (65,535 bytes), and an auth provider may take it from the client.
 */
final class MeterInstruments implements ActivityInstruments {

  /** The instrument name; a compile-time constant, so the tests and the docs can quote it. */
  static final String PUBLISHED_MESSAGES = "bifromq.published.messages";

  /** The attribute key carrying the tenant id. */
  static final String TENANT = "tenant";

  /** The attribute key carrying the user id. */
  static final String USER = "user";

  /** The longest attribute value recorded, in {@code char}s; a longer one is shortened to fit. */
  static final int MAX_VALUE_LENGTH = 256;

  /** How many bytes of a shortened value's SHA-256 stand at its end, in hex. */
  private static final int HASH_BYTES = 8;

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
    publishedMessages.add(messages, Attributes.of(tenantKey, bounded(tenant), userKey, bounded(user)));
  }

  /**
   * {@code value} itself up to {@link #MAX_VALUE_LENGTH}; a longer one as its beginning, {@code ~}
   * and a hash of the whole, so that two long values with the same beginning stay two series.
   */
  private static String bounded(String value) {
    if (value.length() <= MAX_VALUE_LENGTH) {
      return value;
    }
    int kept = MAX_VALUE_LENGTH - 1 - 2 * HASH_BYTES;
    if (Character.isHighSurrogate(value.charAt(kept - 1))) {
      kept--; // never half a character
    }
    try {
      byte[] hash = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
      return value.substring(0, kept) + "~" + HexFormat.of().formatHex(hash, 0, HASH_BYTES);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("every Java platform has SHA-256", e);
    }
  }
}
