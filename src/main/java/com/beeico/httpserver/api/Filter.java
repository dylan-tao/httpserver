package com.beeico.httpserver.api;

import java.io.IOException;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;

/** Base type for request/response middleware. */
public abstract class Filter {

  public abstract String description();

  public abstract void doFilter(HttpExchange exchange, Chain chain) throws IOException;

  public static Filter beforeHandler(String description, Consumer<HttpExchange> filter) {
    Objects.requireNonNull(description);
    Objects.requireNonNull(filter);
    return new Filter() {

      @Override
      public String description() {
        return description;
      }

      @Override
      public void doFilter(HttpExchange exchange, Chain chain) throws IOException {
        try {
          filter.accept(exchange);
        } catch (RuntimeException e) {
          throw new IOException(e);
        }
        chain.doFilter(exchange);
      }

    };
  }

  public static Filter afterHandler(String description, Consumer<HttpExchange> filter) {
    Objects.requireNonNull(description);
    Objects.requireNonNull(filter);
    return new Filter() {

      @Override
      public String description() {
        return description;
      }

      @Override
      public void doFilter(HttpExchange exchange, Chain chain) throws IOException {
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

  public static Filter adaptRequest(String description, UnaryOperator<HttpExchange> filter) {
    Objects.requireNonNull(description);
    Objects.requireNonNull(filter);
    return new Filter() {

      @Override
      public String description() {
        return description;
      }

      @Override
      public void doFilter(HttpExchange exchange, Chain chain) throws IOException {
        HttpExchange adapted = filter.apply(exchange);
        chain.doFilter(adapted != null ? adapted : exchange);
      }

    };
  }

  /** Middleware chain. A single cursor is allocated per exchange, not per filter. */
  public static class Chain implements HttpHandler {

    protected final Filter[] filters;

    protected final HttpHandler handler;

    public Chain(Filter[] filters, HttpHandler handler) {
      this(filters, handler, true);
    }

    private Chain(Filter[] filters, HttpHandler handler, boolean clone) {
      this.filters = clone ? filters.clone() : filters;
      this.handler = Objects.requireNonNull(handler, "null handler");
    }

    public void doFilter(HttpExchange exchange) throws IOException {
      if (filters.length == 0) {
        handler.handle(exchange);
        return;
      }
      new Cursor(filters, handler).doFilter(exchange);
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
      doFilter(exchange);
    }

    private static final class Cursor extends Chain {

      private int index;

      Cursor(Filter[] filters, HttpHandler handler) {
        super(filters, handler, false);
      }

      @Override
      public void doFilter(HttpExchange exchange) throws IOException {
        if (index >= filters.length) {
          handler.handle(exchange);
          return;
        }
        Filter filter = filters[index++];
        filter.doFilter(exchange, this);
      }

    }

  }

}
