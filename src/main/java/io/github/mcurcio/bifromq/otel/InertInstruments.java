package io.github.mcurcio.bifromq.otel;

/**
 * The instruments of a plugin that is not recording: before {@link OtelContext#init()} has run,
 * and for good when it failed. Records nothing.
 *
 * <p>It references no OpenTelemetry class, so making one (in {@link OtelContext}'s constructor)
 * loads no SDK class and cannot fail.
 */
final class InertInstruments implements ActivityInstruments {

  InertInstruments() {}

  @Override
  public void published(String tenant, String user, long messages) {}
}
