package com.beeico.httpserver.api;

import java.time.Duration;
import java.util.Objects;

/**
 * Immutable per-server lifecycle options.
 * <p>Transport and protocol tuning comes from {@link ServerConfig}: unless a
 * server is built with {@code ServerBuilder.config(...)}, it uses the
 * process-wide snapshot of the {@code com.beeico.httpserver.*} system
 * properties taken at class initialization.</p>
 */
public final class ServerOptions {

  private final Duration gracefulStopDelay;

  private ServerOptions(Duration gracefulStopDelay) {
    this.gracefulStopDelay = gracefulStopDelay;
  }

  /** Returns the default options with a zero graceful stop delay. */
  public static ServerOptions defaults() {
    return new ServerOptions(Duration.ZERO);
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
    return new ServerOptions(delay);
  }

}
