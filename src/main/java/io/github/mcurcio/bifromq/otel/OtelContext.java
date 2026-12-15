package io.github.mcurcio.bifromq.otel;

import java.util.Map;
import org.apache.bifromq.plugin.BifroMQPluginContext;
import org.apache.bifromq.plugin.BifroMQPluginDescriptor;

/**
 * The plugin's state: the running {@link OtelSdk}, if any, and the {@link ActivityInstruments}
 * the listener records into. The one place that decides whether the plugin records.
 *
 * <p>Lifecycle, as the broker drives it (BifroMQPlugin.start/stop, with the plugin's class loader
 * as the thread's context class loader):
 *
 * <ol>
 *   <li>constructor: assigns fields; the instruments start as {@link InertInstruments}. Touches no
 *       OpenTelemetry class, starts nothing, never throws;
 *   <li>{@link #init()}: opens the SDK and builds {@link MeterInstruments}. Never throws and never
 *       waits on the network. On any {@code Throwable} it closes whatever it opened, logs one ERROR
 *       line (cause, and which settings to check) and stays inert for the life of the JVM: no
 *       retry, no page;
 *   <li>{@link #close()}: closes the SDK. Never throws; safe to call twice or after a failed init.
 * </ol>
 *
 * <p>No static initialiser and no static field: the logger is looked up only when there is
 * something to log, inside the guard.
 */
public class OtelContext extends BifroMQPluginContext {

  /** Called by BifroMQPlugin's constructor through reflection. Assigns fields only. */
  public OtelContext(BifroMQPluginDescriptor descriptor) {
    super(descriptor);
  }

  /** Starts recording from the environment; see the class comment. Never throws. */
  @Override
  protected void init() {}

  /**
   * {@link #init()}'s body, with {@code overrides} handed to {@link OtelSdk#open} (tests pass
   * settings here; {@code init()} passes {@code Map.of()}). Never throws.
   */
  void start(Map<String, String> overrides) {}

  /** Stops recording and closes the SDK; see the class comment. Never throws. */
  @Override
  protected void close() {}

  /**
   * The instruments to record into: {@link InertInstruments} before {@link #init()} and after a
   * failed one, {@link MeterInstruments} after a good one. Never null. A volatile read, O(1).
   */
  ActivityInstruments instruments() {
    throw new UnsupportedOperationException("tracer slice: not implemented");
  }
}
