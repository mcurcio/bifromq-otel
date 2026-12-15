package io.github.mcurcio.bifromq.otel;

import org.apache.bifromq.plugin.BifroMQPlugin;
import org.apache.bifromq.plugin.BifroMQPluginDescriptor;

/**
 * The plugin (Plugin-Id {@code bifromq-otel}). Extending {@link BifroMQPlugin} makes the broker
 * build one {@link OtelContext} for it and hand that context to {@link ActivityListener} through
 * the listener's only constructor (BifroMQ's extension factory turns any {@code Throwable} there
 * into an exception pf4j skips).
 *
 * <p>Contract: this class has no body beyond the required constructor. It overrides neither
 * {@code doStart} nor {@code doStop}: the context's {@code init()} and {@code close()} hold the
 * whole lifecycle. No static initialiser, no static field.
 */
public final class BifromqOtelPlugin extends BifroMQPlugin<OtelContext> {

  /** Called by the broker's plugin factory; only passes the descriptor on. Never throws. */
  public BifromqOtelPlugin(BifroMQPluginDescriptor descriptor) {
    super(descriptor);
  }
}
