package com.beeico.bixi.api;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.Executor;

/** HTTP server entry point. */
public abstract class HttpServer implements ServerLifecycle {

  public abstract void bind(InetSocketAddress address, int backlog) throws IOException;

  @Override
  public abstract void start();

  public abstract void setExecutor(Executor executor);

  public abstract Executor getExecutor();

  public abstract void stop(int delay);

  @Override
  public abstract void stop();

  @Override
  public abstract void stop(Duration delay);

  @Override
  public abstract boolean isRunning();

  @Override
  public abstract void awaitTermination() throws InterruptedException;

  public abstract HttpContext createContext(String path, HttpHandler handler);

  public abstract HttpContext createContext(String path);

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
   */
  public HttpContext createPreRendered(String path, PreRenderedResponse response) {
    Objects.requireNonNull(path, "null path parameter");
    Objects.requireNonNull(response, "null response parameter");
    return createContext(path, preRenderedHandler(response));
  }

  /**
   * The ordinary-handler form of a pre-rendered response: copies its headers,
   * sends the fixed status/length and writes the materialized body. Used by
   * the default registration and by implementations that also index the
   * response for an inline fast path.
   */
  protected static HttpHandler preRenderedHandler(PreRenderedResponse response) {
    return exchange -> {
      response.copyHeadersInto(exchange.getResponseHeaders());
      int len = response.bodyLength();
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

  public abstract void removeContext(String path) throws IllegalArgumentException;

  public abstract void removeContext(HttpContext context) throws IllegalArgumentException;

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
