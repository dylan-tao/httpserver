package com.beeico.bixi.api;

import java.io.IOException;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;

/** Base type for request/response middleware. */
public abstract class AbstractFilter {

  /** Creates a filter for subclassing. */
  protected AbstractFilter() { /* no-op */ }

  /**
   * Returns a short human-readable description for diagnostics.
   * @return the filter description
   */
  public abstract String description();

  /**
   * Processes the exchange, optionally invoking the rest of the chain.
   * @param exchange the request exchange
   * @param chain the remaining filters and handler
   * @throws java.io.IOException if handling fails
   */
  public abstract void doFilter(HttpExchange exchange, Chain chain) throws IOException;

  /**
   * Creates a filter that runs the action before the handler.
   * @param description description reported by {@link #description()}
   * @param filter action invoked before the handler
   * @return the filter
   */
  public static AbstractFilter beforeHandler(final String description, final Consumer<HttpExchange> filter) {
    Objects.requireNonNull(description);
    Objects.requireNonNull(filter);
    return new AbstractFilter() {

      @Override
      public String description() {
        return description;
      }

      @Override
      public void doFilter(final HttpExchange exchange, final Chain chain) throws IOException {
        try {
          filter.accept(exchange);
        } catch (RuntimeException e) {
          throw new IOException(e);
        }
        chain.doFilter(exchange);
      }

    };
  }

  /**
   * Creates a filter that runs the action after the handler; failures are ignored because the response is already committed.
   * @param description description reported by {@link #description()}
   * @param filter action invoked after the handler
   * @return the filter
   */
  public static AbstractFilter afterHandler(final String description, final Consumer<HttpExchange> filter) {
    Objects.requireNonNull(description);
    Objects.requireNonNull(filter);
    return new AbstractFilter() {

      @Override
      public String description() {
        return description;
      }

      @Override
      public void doFilter(final HttpExchange exchange, final Chain chain) throws IOException {
        chain.doFilter(exchange);
        try {
          filter.accept(exchange);
        } catch (RuntimeException ignored) {
          // framework policy: an after-handler failure must not break a
          // response that has already been committed by the handler
        }
      }

    };
  }

  /**
   * Creates a filter that wraps the exchange before passing it down the chain.
   * @param description description reported by {@link #description()}
   * @param filter function producing a wrapped exchange, or {@code null} to keep the original
   * @return the filter
   */
  public static AbstractFilter adaptRequest(final String description, final UnaryOperator<HttpExchange> filter) {
    Objects.requireNonNull(description);
    Objects.requireNonNull(filter);
    return new AbstractFilter() {

      @Override
      public String description() {
        return description;
      }

      @Override
      public void doFilter(final HttpExchange exchange, final Chain chain) throws IOException {
        final HttpExchange adapted = filter.apply(exchange);
        chain.doFilter(adapted != null ? adapted : exchange);
      }

    };
  }

  /** Middleware chain. A single cursor is allocated per exchange, not per filter. */
  public static class Chain implements HttpHandler {

    /**
     * The filters in invocation order.
     */
    protected final AbstractFilter[] filters;

    /**
     * The terminal handler.
     */
    protected final HttpHandler handler;

    /**
     * Creates a chain that invokes the filters in order and then the handler.
     * @param filters filters in invocation order; copied defensively
     * @param handler terminal handler
     */
    public Chain(final AbstractFilter[] filters, final HttpHandler handler) {
      this(filters, handler, true);
    }

    private Chain(final AbstractFilter[] filters, final HttpHandler handler, final boolean clone) {
      this.filters = clone ? filters.clone() : filters;
      this.handler = Objects.requireNonNull(handler, "null handler");
    }

    /**
     * Runs the chain for the given exchange.
     * @param exchange the request exchange
     * @throws java.io.IOException if handling fails
     */
    public void doFilter(final HttpExchange exchange) throws IOException {
      if (filters.length == 0) {
        handler.handle(exchange);
        return;
      }
      new Cursor(filters, handler).doFilter(exchange);
    }

    @Override
    public void handle(final HttpExchange exchange) throws IOException {
      doFilter(exchange);
    }

    /** Cursor. */
    private static final class Cursor extends Chain {

      /** index. */
      private int index;

      Cursor(final AbstractFilter[] filters, final HttpHandler handler) {
        super(filters, handler, false);
      }

      @Override
      public void doFilter(final HttpExchange exchange) throws IOException {
        if (index >= filters.length) {
          handler.handle(exchange);
          return;
        }
        final AbstractFilter filter = filters[index++];
        filter.doFilter(exchange, this);
      }

    }

  }

}
