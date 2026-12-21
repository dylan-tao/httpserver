package com.beeico.bixi;

import java.io.IOException;
import java.net.InetSocketAddress;
import com.beeico.bixi.api.HttpServer;
import com.beeico.bixi.api.HttpsServer;
import com.beeico.bixi.api.ServerConfig;
import com.beeico.bixi.api.ServerListener;
import com.beeico.bixi.api.ServerOptions;

/**
 * Internal construction bridge used by {@link com.beeico.bixi.api.ServerBuilder}.
 * Not part of the exported API.
 */
public final class ServerInstances {

  private ServerInstances() {}

  public static HttpServer createHttpServer(InetSocketAddress address, int backlog, ServerOptions options, ServerConfig config,
      ServerListener listener) throws IOException {
    return new HttpServerImpl(address, backlog, options, config, listener);
  }

  public static HttpsServer createHttpsServer(InetSocketAddress address, int backlog, ServerOptions options,
      ServerConfig config, ServerListener listener) throws IOException {
    return new HttpsServerImpl(address, backlog, options, config, listener);
  }

}
