package robaho.net.httpserver.api;

import java.time.Duration;
import java.util.Objects;

/**
 * Immutable, per-server options that can be applied without mutating global
 * process state.
 * <p>Transport tuning knobs that were historically system properties remain
 * unchanged and process-wide; these options cover the lifecycle of a single
 * server instance.</p>
 */
public final class ServerOptions {

  private final Duration gracefulStopDelay;

  private final ServerConfig config;

  private ServerOptions(Duration gracefulStopDelay, ServerConfig config) {
    this.gracefulStopDelay = gracefulStopDelay;
    this.config = config;
  }

  /** Returns the default options with a zero graceful stop delay. */
  public static ServerOptions defaults() {
    return new ServerOptions(Duration.ZERO, ServerConfig.defaults());
  }

  /** Returns the delay used by {@link ServerRuntime#stop()} and {@link ServerRuntime#close()}. */
  public Duration gracefulStopDelay() {
    return gracefulStopDelay;
  }

  /** Returns a copy with a different graceful stop delay. */
  public ServerOptions withGracefulStopDelay(Duration delay) {
    Objects.requireNonNull(delay, "null delay");
    if (delay.isNegative()) {
      throw new IllegalArgumentException("negative delay");
    }
    return new ServerOptions(delay, config);
  }

  /** Returns the immutable tuning settings for this server. */
  public ServerConfig config() {
    return config;
  }

  /** Returns a copy bound to a different immutable config. */
  public ServerOptions withConfig(ServerConfig config) {
    return new ServerOptions(gracefulStopDelay, Objects.requireNonNull(config, "null config"));
  }

}
