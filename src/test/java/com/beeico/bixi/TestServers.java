package com.beeico.bixi;

import com.beeico.bixi.api.AbstractHttpServer;
import com.beeico.bixi.api.AbstractHttpsServer;

import java.io.IOException;
import java.net.InetSocketAddress;

/**
 * Test-only construction helper. The public API now creates servers solely
 * through {@link com.beeico.bixi.api.ServerBuilder}; tests that need the
 * legacy mutable shape use this same-package bridge to the implementations.
 */
public final class TestServers {

  private TestServers() {}

  public static AbstractHttpServer create() throws IOException {
    return new ServerFacadeImpl(new InetSocketAddress(0), 0);
  }

  public static AbstractHttpServer create(InetSocketAddress address, int backlog) throws IOException {
    return new ServerFacadeImpl(address, backlog);
  }

  /** a server whose lifecycle intervals come from per-server config, not JVM properties */
  public static AbstractHttpServer create(InetSocketAddress address, int backlog, java.util.Properties props)
      throws IOException {
    return new ServerFacadeImpl(address, backlog, com.beeico.bixi.api.ServerOptions.defaults(),
        com.beeico.bixi.api.ServerConfig.from(props));
  }

  /**
   * h2c properties for a per-server {@link com.beeico.bixi.api.ServerConfig}
   * snapshot. the cleartext-h2 gate is read from the SERVER's config
   * ({@code Http1ConnectionRunner}), so a test that enables it here does not
   * depend on a JVM property surviving an overridden surefire argLine
   */
  public static java.util.Properties h2cProperties() {
    java.util.Properties props = new java.util.Properties();
    props.setProperty("http2.overPlaintextEnabled", "true");
    return props;
  }

  /** an h2c-capable cleartext server, independent of any JVM property */
  public static AbstractHttpServer createH2c(InetSocketAddress address, int backlog) throws IOException {
    return new ServerFacadeImpl(address, backlog, com.beeico.bixi.api.ServerOptions.defaults(),
        com.beeico.bixi.api.ServerConfig.from(h2cProperties()));
  }

  public static AbstractHttpsServer createHttps(InetSocketAddress address, int backlog) throws IOException {
    return new HttpsServerImpl(address, backlog);
  }

}
