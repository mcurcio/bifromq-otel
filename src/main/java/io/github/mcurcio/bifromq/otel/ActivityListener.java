package io.github.mcurcio.bifromq.otel;

import static org.apache.bifromq.type.MQTTClientInfoConstants.MQTT_USER_ID_KEY;

import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.bifromq.plugin.eventcollector.Event;
import org.apache.bifromq.plugin.eventcollector.EventType;
import org.apache.bifromq.plugin.eventcollector.IEventCollector;
import org.apache.bifromq.plugin.eventcollector.distservice.Disted;
import org.apache.bifromq.type.ClientInfo;
import org.apache.bifromq.type.PublisherMessagePack;
import org.pf4j.Extension;
import org.slf4j.LoggerFactory;

/**
 * The plugin's only extension and its only edge into the broker: BifroMQ calls {@link
 * #report(Event)} for every event, on its own thread. Nothing escapes {@code report}: the broker would
 * catch it, but it writes an ERROR line for each one, on the delivery path, for every event.
 * The listener turns broker events into calls on {@link ActivityInstruments}.
 *
 * <p>Tracer slice mapping (every other event type is ignored):
 *
 * <pre>
 *   DISTED (org.apache.bifromq.plugin.eventcollector.distservice.Disted)
 *     for each PublisherMessagePack p in messages():
 *       n = sum over p.getMessagePackList() of topicPack.getMessageCount()
 *       if n &gt; 0: published(p.getPublisher().getTenantId(),
 *                            p.getPublisher().getMetadataOrDefault("userId", ""), n)
 * </pre>
 *
 * <p>Rules: reads no message body, topic name or client address; copies only strings and
 * primitives out of the event and keeps no reference to it (the broker reuses event objects);
 * no I/O, lock or logging per event (one line, once, for the first event that fails). Constructed once by BifroMQ's extension factory after the
 * plugin started; the constructor only stores the context. No static initialiser, no static field.
 */
@Extension
public final class ActivityListener implements IEventCollector {

  private final OtelContext context;

  /** Set by the first event that could not be counted, the only one logged. */
  private final AtomicBoolean failureLogged = new AtomicBoolean();

  /** The only constructor (BifroMQ's extension factory looks it up by the context's type). */
  public ActivityListener(OtelContext context) {
    this.context = context;
  }

  /**
   * Records {@code event} into {@code context.instruments()}: {@code record(event, ...)}. Never
   * throws: an event that cannot be counted (malformed, or an SDK class that fails to load on first
   * use) is dropped, and only the first one is logged.
   */
  @Override
  public void report(Event<?> event) {
    try {
      record(event, context.instruments());
    } catch (Throwable t) {
      logFirstFailure(t);
    }
  }

  /** One ERROR line for the first dropped event, none after it. Never throws. */
  private void logFirstFailure(Throwable cause) {
    try {
      if (failureLogged.compareAndSet(false, true)) {
        LoggerFactory.getLogger(ActivityListener.class).error(
            "bifromq-otel could not count an event, so its numbers may be too low; the broker, its"
                + " logins and message delivery are not affected. Later failures are not logged."
                + " Cause: {}",
            cause.toString(),
            cause);
      }
    } catch (Throwable ignored) {
      // A broken logging setup must not reach the broker's delivery path either.
    }
  }

  /**
   * The whole mapping above, as a function of the event and the instruments it records into, so
   * tests drive it with a recording {@link ActivityInstruments} and no broker. May throw on a
   * malformed event ({@link #report} catches it).
   */
  static void record(Event<?> event, ActivityInstruments into) {
    // An if, not a switch: a switch on an enum compiles to a synthetic class with a static
    // initialiser, which the no-static-work rule forbids.
    if (event.type() != EventType.DISTED) {
      return;
    }
    for (PublisherMessagePack pack : ((Disted) event).messages()) {
      long messages = 0;
      for (PublisherMessagePack.TopicPack topic : pack.getMessagePackList()) {
        messages += topic.getMessageCount();
      }
      if (messages > 0) {
        ClientInfo publisher = pack.getPublisher();
        into.published(
            publisher.getTenantId(), publisher.getMetadataOrDefault(MQTT_USER_ID_KEY, ""), messages);
      }
    }
  }
}
