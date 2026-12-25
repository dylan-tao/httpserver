package com.beeico.bixi.api;

import java.nio.charset.StandardCharsets;

/** Minimal built-in handlers for fixed responses. */
public final class FixedResponseHandler {

  private FixedResponseHandler() {}

  /**
   * Creates a handler that sends a fixed status, headers and body.
   * @param status response status code
   * @param headers response headers copied when the handler is created
   * @param body body text, encoded as UTF-8
   * @return a reusable handler
   */
  public static HttpHandler of(final int status, final HeaderMap headers, final String body) {
    final byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
    // snapshot: the handler may be invoked concurrently and a live reference
    // would let copyInto observe (or materialize) the caller's map mid-mutation
    final HeaderMap snapshot = headers.snapshot();
    return exchange -> {
      snapshot.copyInto(exchange.getResponseHeaders());
      exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
      if (bytes.length != 0) {
        exchange.getResponseBody().write(bytes);
      }
      exchange.close();
    };
  }

}
