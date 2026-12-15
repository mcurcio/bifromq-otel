package io.github.mcurcio.bifromq.otel;

/**
 * What {@link ActivityListener} records into: one plain method per instrument. The listener
 * cannot tell whether recording is live ({@link MeterInstruments}) or off ({@link
 * InertInstruments}); {@link OtelContext} is the one place that decides.
 *
 * <p>Every method: called on the broker's own thread, synchronously, for every matching event;
 * O(1) in the number of series already held; no I/O, no lock the caller can wait on, no logging;
 * never throws (a throw would be caught by the listener and cost the event, nothing more). Every
 * argument is a {@code String} or a primitive already copied out of the broker's event, so an
 * implementation may keep it.
 */
interface ActivityInstruments {

  /**
   * Adds {@code messages} to the published-messages counter of one login.
   *
   * @param tenant the publisher's tenant id, as the broker reports it ({@code ClientInfo.tenantId})
   * @param user the publisher's user id as the broker's auth provider returned it ({@code
   *     ClientInfo} metadata {@code userId}), of any length; the empty string when there is none
   * @param messages how many messages; greater than zero
   */
  void published(String tenant, String user, long messages);
}
