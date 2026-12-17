package com.beeico.httpserver.api;

import java.net.InetSocketAddress;

/**
 * Observability hooks for server connections and requests. Callbacks run on
 * the accepting/handler virtual thread; an exception thrown by a listener is
 * swallowed and logged so instrumentation cannot break request handling.
 * Register instances with {@code ServerBuilder.listener(...)}.
 */
public interface ServerListener {

  /** A client connection was accepted. */
  default void connectionOpened(InetSocketAddress remote) {}

  /** A client connection was closed. */
  default void connectionClosed(InetSocketAddress remote) {}

  /** A request entered the filter chain. */
  default void requestStarted(String method, String path, String protocol) {}

  /** A request finished, with its final status and elapsed time. */
  default void requestCompleted(String method, String path, int status, long elapsedNanos) {}

  /** A request failed before producing a final response. */
  default void requestFailed(String method, String path, Throwable error) {}

}
