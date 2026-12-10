package com.beeico.httpserver.api;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.Duration;

/**
 * Lifecycle contract exposed to embedding applications.
 * <p>The core artifact is a library: it has no {@code main} method and no
 * executable manifest. An application creates a runtime through
 * {@link ServerBuilder}, registers its handlers, and owns process startup and
 * shutdown. All lifecycle operations are idempotent once the server has been
 * stopped.</p>
 */
public interface ServerRuntime extends AutoCloseable {

  /** Starts accepting connections. */
  void start() throws IOException;

  /** Stops immediately, without a graceful-drain window. */
  void stop();

  /** Stops after waiting up to {@code gracefulDelay} for in-flight work. */
  void stop(Duration gracefulDelay);

  /** Blocks until a previous {@link #stop()} call has fully terminated the server. */
  void awaitTermination() throws InterruptedException;

  /** Returns {@code true} between a successful {@link #start()} and {@link #stop()}. */
  boolean isRunning();

  /** Returns the bound local address, or {@code null} before binding. */
  InetSocketAddress address();

  /** Equivalent to {@link #stop()}; present for try-with-resources. */
  @Override
  void close();

}
