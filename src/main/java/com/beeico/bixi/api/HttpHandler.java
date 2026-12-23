package com.beeico.bixi.api;

import java.io.IOException;

/**
 * Handles a single HTTP exchange.
 */
@FunctionalInterface
public interface HttpHandler {

  /**
   * Processes the exchange and writes the response.
   * @param exchange the exchange to handle
   * @throws java.io.IOException if writing the response fails
   */
  void handle(HttpExchange exchange) throws IOException;

}
