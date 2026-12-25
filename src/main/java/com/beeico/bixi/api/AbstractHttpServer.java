package com.beeico.bixi.api;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.Objects;
import java.util.concurrent.Executor;

/** HTTP server entry point. */
public abstract class AbstractHttpServer implements ServerLifecycle {

  /** Creates a server for subclassing. */
  protected AbstractHttpServer() { /* no-op */ }

  /**
   * Binds the listening socket to the given address with the given backlog.
   * @param address local address to bind
   * @param backlog listen backlog size
   * @throws java.io.IOException if binding fails
   */
  public abstract void bind(InetSocketAddress address, int backlog) throws IOException;

  @Override
  public abstract void start();

  /**
   * Installs the executor used to dispatch requests.
   * @param executor request executor
   */
  public abstract void setExecutor(Executor executor);

  /**
   * Returns the request executor.
   * @return the installed executor
   */
  public abstract Executor getExecutor();

  /**
   * Stops the server, waiting up to the given number of seconds for in-flight work.
   * @param delay grace period in seconds, or {@code 0} to stop immediately
   */
  public abstract void stop(int delay);

  /**
   * Creates and registers a context under the given path, served by the given handler.
   * @param path context path
   * @param handler handler serving the context
   * @return the registered context
   */
  public abstract AbstractHttpContext createContext(String path, HttpHandler handler);

  /**
   * Creates and registers a context under the given path with a default handler.
   * @param path context path
   * @return the registered context
   */
  public abstract AbstractHttpContext createContext(String path);

  /**
   * Register an immutable, fully materialized response for {@code path}.
   * Unlike {@link #createContext(String, HttpHandler)}, nothing is computed
   * while serving the request: status, headers and body are fixed up front.
   * This lets the server take shortcuts that are unsafe for a general
   * handler (notably serving the response inline on the HTTP/2 reader thread
   * without a per-stream virtual thread). The default implementation serves
   * it through an ordinary {@link HttpHandler}, which is functionally
   * equivalent; implementations capable of the shortcut override this.
   * @throws NullPointerException if {@code path} or {@code response} is null
   * @param path context path
   * @param response immutable pre-rendered response
   * @return the registered context
   */
  public AbstractHttpContext createPreRendered(final String path, final PreRenderedResponse response) {
    Objects.requireNonNull(path, "null path parameter");
    Objects.requireNonNull(response, "null response parameter");
    return createContext(path, preRenderedHandler(response));
  }

  /**
   * The ordinary-handler form of a pre-rendered response: copies its headers,
   * sends the fixed status/length and writes the materialized body. Used by
   * the default registration and by implementations that also index the
   * response for an inline fast path.
   * @param response immutable pre-rendered response
   * @return a handler that serves it
   */
  protected static HttpHandler preRenderedHandler(final PreRenderedResponse response) {
    return exchange -> {
      response.copyHeadersInto(exchange.getResponseHeaders());
      final int len = response.bodyLength();
      exchange.sendResponseHeaders(response.status(), len == 0 ? -1 : len);
      // HEAD keeps the header semantics of the response but never carries
      // the body: writing it would trip the framework's body suppression
      // (h1 "too many bytes" / h2 write-after-END_STREAM) and fail the exchange
      if (len != 0 && !"HEAD".equals(exchange.getRequestMethod())) {
        exchange.getResponseBody().write(response.bodyDirect());
      }
      exchange.close();
    };
  }

  /**
   * Removes the context registered under the given path.
   * @param path context path
   */
  public abstract void removeContext(String path);

  /**
   * Removes the given context.
   * @param context context to remove
   */
  public abstract void removeContext(AbstractHttpContext context);

  /**
   * Returns the bound local address, or {@code null} before binding.
   * @return the local address
   */
  public abstract InetSocketAddress getAddress();

  @Override
  public InetSocketAddress address() {
    return getAddress();
  }

  @Override
  public void close() {
    stop();
  }

}
