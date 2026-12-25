package com.beeico.bixi.api;

import java.net.InetSocketAddress;
import java.util.List;
import java.util.function.Consumer;

/**
 * Observability hooks for server connections and requests. Callbacks run on
 * the accepting/handler virtual thread; an exception thrown by a listener is
 * swallowed and logged so instrumentation cannot break request handling.
 * Register instances with {@code ServerBuilder.listener(...)}.
 */
public interface ServerListener {

  /**
   * A client connection was accepted.
   * @param remote address of the accepted client connection
   */
  default void connectionOpened(InetSocketAddress remote) { /* no-op */ }

  /**
   * A client connection was closed.
   * @param remote address of the closed client connection
   */
  default void connectionClosed(InetSocketAddress remote) { /* no-op */ }

  /**
   * A request entered the filter chain.
   * @param method HTTP request method
   * @param path request path
   * @param protocol request protocol (for example {@code HTTP/1.1} or {@code HTTP/2})
   */
  default void requestStarted(String method, String path, String protocol) { /* no-op */ }

  /**
   * A request finished, with its final status and elapsed time.
   * @param method HTTP request method
   * @param path request path
   * @param status final response status
   * @param elapsedNanos elapsed time in nanoseconds
   */
  default void requestCompleted(String method, String path, int status, long elapsedNanos) { /* no-op */ }

  /**
   * A request failed before producing a final response.
   * @param method HTTP request method
   * @param path request path
   * @param error cause of the failure
   */
  default void requestFailed(String method, String path, Throwable error) { /* no-op */ }

  /**
   * The server went quiet and queued its one-shot idle reclaim pass, due once it has
   * been silent for its whole {@code idleReclaim.quietDuration} window. Traffic that resumes
   * inside the window voids the pass and queues a new one, so the count of these
   * events tracks how often the server stopped, not how many passes ran.
   * @param quietMillis configured quiet window in milliseconds
   */
  default void idleQueued(long quietMillis) { /* no-op */ }

  /**
   * The idle reclaim pass ran at the end of a quiet window, reporting what it released.
   * @param report what the reclaim pass released
   */
  default void idleReclaimed(IdleReclaimReport report) { /* no-op */ }

  /** Fans an event out to every registered listener. */
  final class Multicast implements ServerListener {

    /** getLogger. */
    private static final System.Logger logger = System.getLogger("com.beeico.bixi.ServerListener");

    /** delegates. */
    private final ServerListener[] delegates;

    /**
     * Creates a fan-out over the given listeners.
     * @param listeners listeners to notify; copied into an immutable array
     */
    public Multicast(final List<ServerListener> listeners) {
      delegates = listeners.toArray(ServerListener[]::new);
    }

    /** one throwing listener must not silence the others or escape the caller */
    private void each(final String event, final Consumer<ServerListener> callback) {
      for (final ServerListener l : delegates) {
        try {
          callback.accept(l);
        } catch (Throwable t) {
          logger.log(System.Logger.Level.WARNING, () -> event + " listener failed: " + t);
        }
      }
    }

    @Override
    public void connectionOpened(final InetSocketAddress remote) {
      each("connectionOpened", l -> l.connectionOpened(remote));
    }

    @Override
    public void connectionClosed(final InetSocketAddress remote) {
      each("connectionClosed", l -> l.connectionClosed(remote));
    }

    @Override
    public void requestStarted(final String method, final String path, final String protocol) {
      each("requestStarted", l -> l.requestStarted(method, path, protocol));
    }

    @Override
    public void requestCompleted(final String method, final String path, final int status, final long elapsedNanos) {
      each("requestCompleted", l -> l.requestCompleted(method, path, status, elapsedNanos));
    }

    @Override
    public void requestFailed(final String method, final String path, final Throwable error) {
      each("requestFailed", l -> l.requestFailed(method, path, error));
    }

    @Override
    public void idleQueued(final long quietMillis) {
      each("idleQueued", l -> l.idleQueued(quietMillis));
    }

    @Override
    public void idleReclaimed(final IdleReclaimReport report) {
      each("idleReclaimed", l -> l.idleReclaimed(report));
    }

  }

}
