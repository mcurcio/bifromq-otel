package io.github.mcurcio.bifromq.otel;

import java.util.Map;
import org.apache.bifromq.plugin.BifroMQPluginContext;
import org.apache.bifromq.plugin.BifroMQPluginDescriptor;
import org.slf4j.LoggerFactory;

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

  /** What the listener records into; replaced once, by a good {@link #start}. */
  private volatile ActivityInstruments instruments;

  /** The running SDK after a good {@link #start}; null before and after a failed one. */
  private volatile OtelSdk sdk;

  /** Called by BifroMQPlugin's constructor through reflection. Assigns fields only. */
  public OtelContext(BifroMQPluginDescriptor descriptor) {
    super(descriptor);
    this.instruments = new InertInstruments();
  }

  /** Starts recording from the environment; see the class comment. Never throws. */
  @Override
  protected void init() {
    start(Map.of());
  }

  /**
   * {@link #init()}'s body, with {@code overrides} handed to {@link OtelSdk#open} (tests pass
   * settings here; {@code init()} passes {@code Map.of()}). Never throws.
   */
  void start(Map<String, String> overrides) {
    OtelSdk opened = null;
    try {
      opened = OtelSdk.open(
          descriptor.getPluginClassLoader(), descriptor.getDescriptor().getVersion(), overrides);
      ActivityInstruments live = MeterInstruments.create(opened.meter());
      // Published only after both succeeded: the listener sees inert or fully live, never half.
      sdk = opened;
      instruments = live;
    } catch (Throwable t) {
      if (opened != null) {
        opened.close();
      }
      logStartFailure(t);
    }
  }

  /** Stops recording and closes the SDK; see the class comment. Never throws. */
  @Override
  protected void close() {
    OtelSdk open = sdk;
    if (open != null) {
      open.close();
    }
  }

  /**
   * The one ERROR line of a failed start, in the order the operator needs it: what is lost, what
   * is not, why, and where to look. The logging call is guarded too, so a broken logging setup
   * cannot turn a failed start into a thrown one.
   */
  private static void logStartFailure(Throwable cause) {
    try {
      LoggerFactory.getLogger(OtelContext.class).error(
          "bifromq-otel could not start and records nothing; the broker, its logins and message"
              + " delivery are not affected. Cause: {}. Check the OTEL_* settings (see the"
              + " bifromq-otel README).",
          reason(cause),
          cause);
    } catch (Throwable ignored) {
      // Nothing left to tell anyone with; staying inert is the whole failure policy.
    }
  }

  /**
   * {@code failure} and, when it only wraps another, the one at the bottom: autoconfigure reports a
   * port in use as "Unexpected configuration error" and keeps the reason in its cause.
   */
  private static String reason(Throwable failure) {
    Throwable root = failure;
    // Bounded: a chain of causes may loop.
    for (int depth = 0; root.getCause() != null && depth < 20; depth++) {
      root = root.getCause();
    }
    return root == failure ? failure.toString() : failure + " (" + root + ")";
  }

  /**
   * The instruments to record into: {@link InertInstruments} before {@link #init()} and after a
   * failed one, {@link MeterInstruments} after a good one. Never null. A volatile read, O(1).
   */
  ActivityInstruments instruments() {
    return instruments;
  }
}
