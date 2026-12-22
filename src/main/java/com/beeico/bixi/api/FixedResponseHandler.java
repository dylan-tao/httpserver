package com.beeico.bixi.api;

import java.nio.charset.StandardCharsets;

/** Minimal built-in handlers for fixed responses. */
public final class FixedResponseHandler {

  private FixedResponseHandler() {}

  public static HttpHandler of(int status, HeaderMap headers, String body) {
    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
    return exchange -> {
      headers.copyInto(exchange.getResponseHeaders());
      exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
      if (bytes.length != 0) {
        exchange.getResponseBody().write(bytes);
      }
      exchange.close();
    };
  }

}
