package com.beeico.bixi.api;

import java.time.Duration;
import java.util.Objects;

/**
 * Immutable per-server lifecycle options.
 * <p>Transport and protocol tuning comes from {@link ServerConfig}: unless a
 * server is built with {@code ServerBuilder.config(...)}, it uses the
 * process-wide snapshot of the {@code com.beeico.bixi.*} system
 * properties taken at class initialization.</p>
 */
public final class ServerOptions {

  /** gracefulStopDelay. */
  private final Duration gracefulStopDelay;

  private ServerOptions(final Duration gracefulStopDelay) {
    this.gracefulStopDelay = gracefulStopDelay;
  }

  /**
   * Returns the default options with a zero graceful stop delay.
   * @return the default options
   */
  public static ServerOptions defaults() {
    return new ServerOptions(Duration.ZERO);
  }

  /**
   * Returns the delay used by {@link ServerLifecycle#stop()} and {@link ServerLifecycle#close()}.
   * @return the graceful stop delay
   */
  public Duration gracefulStopDelay() {
    return gracefulStopDelay;
  }

  /**
   * Returns a copy with a different graceful stop delay.
   * @param delay new non-negative delay
   * @return a copy with the given delay
   */
  public ServerOptions withGracefulStopDelay(final Duration delay) {
    Objects.requireNonNull(delay, "null delay");
    if (delay.isNegative()) {
      throw new IllegalArgumentException("negative delay");
    }
    return new ServerOptions(delay);
  }

}
