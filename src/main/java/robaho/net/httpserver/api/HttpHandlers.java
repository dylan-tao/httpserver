package robaho.net.httpserver.api;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/** Minimal project-owned replacement for robaho.net.httpserver.api.HttpHandlers. */
public final class HttpHandlers {

  private HttpHandlers() {}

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
