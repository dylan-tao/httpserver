package com.beeico.bixi.api;

import com.beeico.bixi.api.internal.ServerFactoryBootstrap;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Executor;

/**
 * Fluent entry point for embedding the server in an application.
 * <p>The builder only configures and binds a server; it never starts a
 * process or installs a {@code main} method. The returned {@link ServerLifecycle}
 * is owned by the caller, which decides when to start and stop it.</p>
 */
public final class ServerBuilder {

  /** scheme. */
  private final Scheme scheme;

  /** contexts. */
  private final List<ContextSpec> contexts = new ArrayList<>();

  /** String. */
  private final Map<String, List<AbstractFilter>> middleware = new LinkedHashMap<>();

  /** explicitAddress. */
  private InetSocketAddress explicitAddress;

  /** host. */
  private String host;

  /** port. */
  private int port = -1;

  /** backlog. */
  private int backlog;

  /** defaults. */
  private ServerOptions options = ServerOptions.defaults();

  /** defaults. */
  private ServerConfig config = ServerConfig.defaults();

  /** listeners. */
  private final List<ServerListener> listeners = new ArrayList<>();

  /** executor. */
  private Executor executor;

  /** configurator. */
  private HttpsConfigurator configurator;

  /** Scheme. */
  private enum Scheme {
    HTTP,
    HTTPS
  }

  private record ContextSpec(String path, HttpHandler handler) {}

  private ServerBuilder(final Scheme scheme) {
    this.scheme = scheme;
  }

  /**
   * Creates a builder for a plain HTTP server.
   * @return a builder for a plain HTTP server
   */
  public static ServerBuilder http() {
    return new ServerBuilder(Scheme.HTTP);
  }

  /**
   * Creates a builder for a TLS server. A configurator is required at build time.
   * @return a builder for a TLS server
   */
  public static ServerBuilder https() {
    return new ServerBuilder(Scheme.HTTPS);
  }

  /**
   * Sets the bind host when no explicit address is supplied.
   * @param host bind host name or address
   * @return this builder
   */
  public ServerBuilder host(final String host) {
    this.host = Objects.requireNonNull(host, "null host");
    return this;
  }

  /**
   * Sets the bind port when no explicit address is supplied.
   * @param port bind port, or {@code 0} for an ephemeral port
   * @return this builder
   */
  public ServerBuilder port(final int port) {
    if (port < 0 || port > 65_535) {
      throw new IllegalArgumentException("port out of range: " + port);
    }
    this.port = port;
    return this;
  }

  /**
   * Sets an explicit bind address, overriding {@link #host(String)} and {@link #port(int)}.
   * @param address explicit bind address
   * @return this builder
   */
  public ServerBuilder address(final InetSocketAddress address) {
    this.explicitAddress = Objects.requireNonNull(address, "null address");
    return this;
  }

  /**
   * Sets the listen backlog.
   * @param backlog listen backlog size
   * @return this builder
   */
  public ServerBuilder backlog(final int backlog) {
    if (backlog < 0) {
      throw new IllegalArgumentException("negative backlog: " + backlog);
    }
    this.backlog = backlog;
    return this;
  }

  /**
   * Sets the per-server lifecycle options.
   * @param options lifecycle options
   * @return this builder
   */
  public ServerBuilder options(final ServerOptions options) {
    this.options = Objects.requireNonNull(options, "null options");
    return this;
  }

  /**
   * Registers an observability listener; may be called multiple times.
   * @param listener listener to add
   * @return this builder
   */
  public ServerBuilder listener(final ServerListener listener) {
    listeners.add(Objects.requireNonNull(listener, "null listener"));
    return this;
  }

  /**
   * Sets per-server tuning; defaults to the process-wide system properties.
   * @param config per-server configuration
   * @return this builder
   */
  public ServerBuilder config(final ServerConfig config) {
    this.config = Objects.requireNonNull(config, "null config");
    return this;
  }

  /**
   * Sets the executor used for connection handling.
   * @param executor executor for connection handling
   * @return this builder
   */
  public ServerBuilder executor(final Executor executor) {
    this.executor = Objects.requireNonNull(executor, "null executor");
    return this;
  }

  /**
   * Sets the TLS configurator; required for {@link #https()}.
   * @param configurator TLS configurator
   * @return this builder
   */
  public ServerBuilder httpsConfigurator(final HttpsConfigurator configurator) {
    this.configurator = Objects.requireNonNull(configurator, "null configurator");
    return this;
  }

  /**
   * Registers a handler context.
   * @param path context path
   * @param handler handler serving the context
   * @return this builder
   */
  public ServerBuilder context(final String path, final HttpHandler handler) {
    contexts.add(new ContextSpec(Objects.requireNonNull(path, "null path"), Objects.requireNonNull(handler, "null handler")));
    return this;
  }

  /**
   * Registers a middleware for a context path, appended in registration order.
   * @param path context path the middleware applies to
   * @param filter filter to append
   * @return this builder
   */
  public ServerBuilder middleware(final String path, final AbstractFilter filter) {
    Objects.requireNonNull(path, "null path");
    Objects.requireNonNull(filter, "null filter");
    middleware.computeIfAbsent(path, ignored -> new ArrayList<>()).add(filter);
    return this;
  }

  private InetSocketAddress resolveAddress() {
    if (explicitAddress != null) {
      return explicitAddress;
    }
    if (host == null) {
      return new InetSocketAddress(port < 0 ? 0 : port);
    }
    return new InetSocketAddress(host, Math.max(port, 0));
  }

  /**
   * Binds the configured server and returns its lifecycle handle. The server
   * is not started; call {@link ServerLifecycle#start()} on the result.
   * @return a bound but not yet started server lifecycle handle
   * @throws java.io.IOException if binding fails
   */
  public ServerLifecycle build() throws IOException {
    if (host != null && host.isBlank()) {
      throw new IllegalArgumentException("blank bind host");
    }
    validateMiddlewarePaths();
    final InetSocketAddress address = resolveAddress();
    // an empty Multicast still allocates a consumer lambda per event on the
    // request path, and every event site already null-checks the listener
    final ServerListener listener = listeners.isEmpty() ? null : new ServerListener.Multicast(listeners);
    final AbstractHttpServer server = createHttpServer(address, listener);
    if (executor != null) {
      server.setExecutor(executor);
    }
    try {
      for (final ContextSpec spec : contexts) {
        final var context = server.createContext(spec.path(), spec.handler());
        for (final AbstractFilter filter : middleware.getOrDefault(spec.path(), List.of())) {
          context.addFilter(filter);
        }
      }
    } catch (RuntimeException | Error e) {
      // the server is already bound at this point: a context registration
      // failure (bad path, duplicate path) must not leak the listening
      // socket/fd because the caller never receives the server handle
      try {
        server.stop(0);
      } catch (RuntimeException ignored) {
        // preserve the original registration failure
      }
      throw e;
    }
    return server;
  }

  private void validateMiddlewarePaths() {
    for (final String mwPath : middleware.keySet()) {
      boolean matched = false;
      for (final ContextSpec spec : contexts) {
        if (spec.path().equals(mwPath)) {
          matched = true;
          break;
        }
      }
      if (!matched) {
        throw new IllegalArgumentException("middleware registered for unknown context path: " + mwPath);
      }
    }
  }

  private AbstractHttpServer createHttpServer(final InetSocketAddress address, final ServerListener listener)
      throws IOException {
    if (scheme == Scheme.HTTPS) {
      if (configurator == null) {
        throw new IllegalStateException("HttpsConfigurator required for HTTPS server");
      }
      final AbstractHttpsServer https = ServerFactoryBootstrap.createHttpsServer(address, backlog, options, config, listener);
      https.setHttpsConfigurator(configurator);
      return https;
    }
    return ServerFactoryBootstrap.createHttpServer(address, backlog, options, config, listener);
  }

}
