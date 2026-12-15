package io.github.mcurcio.bifromq.otel;

import org.apache.bifromq.plugin.eventcollector.Event;
import org.apache.bifromq.plugin.eventcollector.IEventCollector;
import org.pf4j.Extension;

/**
 * The plugin's only extension and its only edge into the broker: BifroMQ calls {@link
 * #report(Event)} for every event, on its own thread, and catches any {@code Throwable} it throws.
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
 * no I/O, lock or logging per event. Constructed once by BifroMQ's extension factory after the
 * plugin started; the constructor only stores the context. No static initialiser, no static field.
 */
@Extension
public final class ActivityListener implements IEventCollector {

  private final OtelContext context;

  /** The only constructor (BifroMQ's extension factory looks it up by the context's type). */
  public ActivityListener(OtelContext context) {
    this.context = context;
  }

  /** Records {@code event} into {@code context.instruments()}: {@code record(event, ...)}. */
  @Override
  public void report(Event<?> event) {}

  /**
   * The whole mapping above, as a function of the event and the instruments it records into, so
   * tests drive it with a recording {@link ActivityInstruments} and no broker. May throw on a
   * malformed event (the broker catches it).
   */
  static void record(Event<?> event, ActivityInstruments into) {}
}
