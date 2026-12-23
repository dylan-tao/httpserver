package com.beeico.bixi.api.internal;

import com.beeico.bixi.api.HttpServer;
import com.beeico.bixi.api.HttpsServer;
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

  private static final Method CREATE_HTTP;

  private static final Method CREATE_HTTPS;

  static {
    try {
      Class<?> factory = Class.forName("com.beeico.bixi.ServerFactory");
      CREATE_HTTP = factory.getMethod("createHttpServer", InetSocketAddress.class, int.class, ServerOptions.class,
          ServerConfig.class, ServerListener.class);
      CREATE_HTTPS = factory.getMethod("createHttpsServer", InetSocketAddress.class, int.class, ServerOptions.class,
          ServerConfig.class, ServerListener.class);
    } catch (ReflectiveOperationException e) {
      throw new ExceptionInInitializerError(e);
    }
  }

  private ServerFactoryBootstrap() {}

  public static HttpServer createHttpServer(InetSocketAddress address, int backlog, ServerOptions options, ServerConfig config,
      ServerListener listener) throws IOException {
    return (HttpServer) invoke(CREATE_HTTP, address, backlog, options, config, listener);
  }

  public static HttpsServer createHttpsServer(InetSocketAddress address, int backlog, ServerOptions options,
      ServerConfig config, ServerListener listener) throws IOException {
    return (HttpsServer) invoke(CREATE_HTTPS, address, backlog, options, config, listener);
  }

  @SuppressWarnings("PMD.PreserveStackTrace")
  private static Object invoke(Method method, Object... args) throws IOException {
    try {
      return method.invoke(null, args);
    } catch (IllegalAccessException e) {
      throw new IllegalStateException("server factory not accessible", e);
    } catch (InvocationTargetException e) {
      Throwable cause = e.getCause();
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
