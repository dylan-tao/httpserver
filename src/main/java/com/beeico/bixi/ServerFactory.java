package com.beeico.bixi;

import com.beeico.bixi.api.AbstractHttpServer;
import com.beeico.bixi.api.AbstractHttpsServer;
import com.beeico.bixi.api.ServerConfig;
import com.beeico.bixi.api.ServerListener;
import com.beeico.bixi.api.ServerOptions;

import java.io.IOException;
import java.net.InetSocketAddress;

/**
 * Internal construction bridge used by {@link com.beeico.bixi.api.ServerBuilder}.
 * Not part of the exported API.
 */
public final class ServerFactory {

  private ServerFactory() {}

  /** createHttpServer. */
  public static AbstractHttpServer createHttpServer(final InetSocketAddress address, final int backlog,
      final ServerOptions options, final ServerConfig config, final ServerListener listener) throws IOException {
    return new ServerFacadeImpl(address, backlog, options, config, listener);
  }

  /** createHttpsServer. */
  public static AbstractHttpsServer createHttpsServer(final InetSocketAddress address, final int backlog,
      final ServerOptions options, final ServerConfig config, final ServerListener listener) throws IOException {
    return new HttpsServerImpl(address, backlog, options, config, listener);
  }

}
