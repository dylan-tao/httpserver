package robaho.net.httpserver;

import java.io.IOException;
import java.net.InetSocketAddress;

import robaho.net.httpserver.api.HttpServer;
import robaho.net.httpserver.api.HttpsServer;

/**
 * Test-only construction helper. The public API now creates servers solely
 * through {@link robaho.net.httpserver.api.ServerBuilder}; tests that need the
 * legacy mutable shape use this same-package bridge to the implementations.
 */
public final class TestServers {

  private TestServers() {}

  public static HttpServer create() throws IOException {
    return new HttpServerImpl(new InetSocketAddress(0), 0);
  }

  public static HttpServer create(InetSocketAddress address, int backlog) throws IOException {
    return new HttpServerImpl(address, backlog);
  }

  public static HttpsServer createHttps() throws IOException {
    return new HttpsServerImpl(new InetSocketAddress(0), 0);
  }

  public static HttpsServer createHttps(InetSocketAddress address, int backlog) throws IOException {
    return new HttpsServerImpl(address, backlog);
  }

}
