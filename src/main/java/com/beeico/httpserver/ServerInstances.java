package com.beeico.httpserver;

import java.io.IOException;
import java.net.InetSocketAddress;
import com.beeico.httpserver.api.HttpServer;
import com.beeico.httpserver.api.HttpsServer;
import com.beeico.httpserver.api.ServerOptions;

/**
 * Internal construction bridge used by {@link com.beeico.httpserver.api.ServerBuilder}.
 * Not part of the exported API.
 */
public final class ServerInstances {

  private ServerInstances() {}

  public static HttpServer createHttpServer(InetSocketAddress address, int backlog) throws IOException {
    return new HttpServerImpl(address, backlog);
  }

  public static HttpServer createHttpServer(InetSocketAddress address, int backlog, ServerOptions options) throws IOException {
    return new HttpServerImpl(address, backlog, options);
  }

  public static HttpsServer createHttpsServer(InetSocketAddress address, int backlog) throws IOException {
    return new HttpsServerImpl(address, backlog);
  }

  public static HttpsServer createHttpsServer(InetSocketAddress address, int backlog, ServerOptions options)
      throws IOException {
    return new HttpsServerImpl(address, backlog, options);
  }

}
