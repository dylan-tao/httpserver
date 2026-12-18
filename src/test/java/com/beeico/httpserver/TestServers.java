package com.beeico.httpserver;

import java.io.IOException;
import java.net.InetSocketAddress;
import com.beeico.httpserver.api.HttpServer;
import com.beeico.httpserver.api.HttpsServer;

/**
 * Test-only construction helper. The public API now creates servers solely
 * through {@link com.beeico.httpserver.api.ServerBuilder}; tests that need the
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

  /** a server whose lifecycle intervals come from per-server config, not JVM properties */
  public static HttpServer create(InetSocketAddress address, int backlog, java.util.Properties props) throws IOException {
    return new HttpServerImpl(address, backlog, com.beeico.httpserver.api.ServerOptions.defaults(),
        com.beeico.httpserver.api.ServerConfig.from(props));
  }

  /**
   * h2c properties for a per-server {@link com.beeico.httpserver.api.ServerConfig}
   * snapshot. the cleartext-h2 gate is read from the SERVER's config
   * ({@code Http1ConnectionHandler}), so a test that enables it here does not
   * depend on a JVM property surviving an overridden surefire argLine
   */
  public static java.util.Properties h2cProperties() {
    java.util.Properties props = new java.util.Properties();
    props.setProperty("http2.overPlaintextEnabled", "true");
    return props;
  }

  /** an h2c-capable cleartext server, independent of any JVM property */
  public static HttpServer createH2c(InetSocketAddress address, int backlog) throws IOException {
    return new HttpServerImpl(address, backlog, com.beeico.httpserver.api.ServerOptions.defaults(),
        com.beeico.httpserver.api.ServerConfig.from(h2cProperties()));
  }

  public static HttpsServer createHttps(InetSocketAddress address, int backlog) throws IOException {
    return new HttpsServerImpl(address, backlog);
  }

}
