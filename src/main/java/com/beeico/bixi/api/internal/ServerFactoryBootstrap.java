package com.beeico.bixi.api.internal;

import com.beeico.bixi.api.AbstractHttpServer;
import com.beeico.bixi.api.AbstractHttpsServer;
import com.beeico.bixi.api.ServerConfig;
import com.beeico.bixi.api.ServerListener;
import com.beeico.bixi.api.ServerOptions;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;

/**
 * Breaks the api -> root package cycle for server construction: the API package must not import
 * the root implementation factory, so the bridge is resolved once reflectively (server creation is
 * a control-plane operation, not a hot path).
 */
public final class ServerFactoryBootstrap {

  /** CREATE_HTTP. */
  private static final Method CREATE_HTTP;

  /** CREATE_HTTPS. */
  private static final Method CREATE_HTTPS;

  static {
    try {
      final Class<?> factory = Class.forName("com.beeico.bixi.ServerFactory");
      CREATE_HTTP = factory.getMethod("createHttpServer", InetSocketAddress.class, int.class, ServerOptions.class,
          ServerConfig.class, ServerListener.class);
      CREATE_HTTPS = factory.getMethod("createHttpsServer", InetSocketAddress.class, int.class, ServerOptions.class,
          ServerConfig.class, ServerListener.class);
    } catch (ReflectiveOperationException e) {
      throw new ExceptionInInitializerError(e);
    }
  }

  private ServerFactoryBootstrap() {}

  /** createHttpServer. */
  public static AbstractHttpServer createHttpServer(final InetSocketAddress address, final int backlog,
      final ServerOptions options, final ServerConfig config, final ServerListener listener) throws IOException {
    return (AbstractHttpServer) invoke(CREATE_HTTP, address, backlog, options, config, listener);
  }

  /** createHttpsServer. */
  public static AbstractHttpsServer createHttpsServer(final InetSocketAddress address, final int backlog,
      final ServerOptions options, final ServerConfig config, final ServerListener listener) throws IOException {
    return (AbstractHttpsServer) invoke(CREATE_HTTPS, address, backlog, options, config, listener);
  }

  private static Object invoke(final Method method, final Object... args) throws IOException {
    try {
      return method.invoke(null, args);
    } catch (IllegalAccessException e) {
      throw new IllegalStateException("server factory not accessible", e);
    } catch (InvocationTargetException e) {
      final Throwable cause = e.getCause();
      if (cause instanceof IOException io) {
        throw io;
      }
      if (cause instanceof RuntimeException re) {
        throw re;
      }
      if (cause instanceof Error err) {
        throw err;
      }
      throw new IOException("server creation failed", cause);
    }
  }

}
