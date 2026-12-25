package com.beeico.bixi;

import com.beeico.bixi.api.HeaderMap;
import com.beeico.bixi.api.PreRenderedResponse;
import com.beeico.bixi.api.RequestTarget;
import com.beeico.bixi.api.ServerConfig;
import com.beeico.bixi.http2.Http2ErrorCode;
import com.beeico.bixi.http2.Http2Exception;
import com.beeico.bixi.http2.internal.Http2Connection;
import com.beeico.bixi.http2.internal.Http2Stream;
import com.beeico.bixi.internal.ExchangeBundle;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.System.Logger.Level;
import java.util.Objects;
import java.util.concurrent.Executor;

/**
 * Serves one HTTP/2 connection: the h2c preface (ServerImpl's h1 reader) and
 * ALPN both hand the socket to this handler, which drives the frame loop and
 * turns every stream into an exchange on the server's filter chain. Extracted
 * from ServerImpl (the God-class diet); it owns no state beyond its own
 * connection, and every policy - executor, contexts, config, logging, close -
 * routes back through the {@link ServerImpl} seam.
 */
class Http2ConnectionRunner implements Runnable, Http2Connection.StreamHandler {

  /** server. */
  private final ServerImpl server;

  /** connection. */
  final HttpConnection connection;

  /** http2. */
  final Http2Connection http2;

  /** protocol. */
  final String protocol;

  /**
   * one-entry request-target memo. h2 workloads overwhelmingly repeat the
   * same :path; caching the immutable RequestTarget avoids one allocation
   * per stream while keeping URI construction lazy. concurrent handlers may
   * race a miss, but each published target matches its components.
   */
  private volatile TargetMemo targetMemo;

  private record TargetMemo(String scheme, String authority, String rawPath, String rawQueryHeader, RequestTarget target) {}

  Http2ConnectionRunner(final ServerImpl server, final String protocol, final HttpConnection conn) {
    this.server = server;
    this.connection = conn;
    this.protocol = protocol;

    conn.prepareHttp2InputBuffer();
    http2 = new Http2Connection(conn, connection.getInputStream(), connection.getOutputStream(), this);
    // let the idle cleaner reach the h2 stream buffer pool for shrinking
    conn.attachHttp2(http2);
  }

  /**
   * The memo keys on the raw :path (before query split) and raw :query
   * header. Splitting is done only on a miss, so a memo hit allocates
   * nothing - splitting on every stream would allocate two substrings
   * per query-bearing :path even when the target is reused.
   */
  private RequestTarget internTarget(final String scheme, final String authority, final String rawPath,
      final String queryHeader) {
    final TargetMemo m = targetMemo;
    if (m != null && scheme.equals(m.scheme()) && authority.equals(m.authority()) && rawPath.equals(m.rawPath())
        && Objects.equals(queryHeader, m.rawQueryHeader())) {
      return m.target();
    }
    // :path always carries the query inline per RFC 7540; strip it even
    // if a (non-standard) :query header is also present, otherwise the
    // '?' would leak into target.path() and break context routing.
    String path = rawPath;
    String query = null;
    final int q = path.indexOf('?');
    if (q >= 0) {
      query = path.substring(q + 1);
      path = path.substring(0, q);
    }
    if (queryHeader != null) {
      query = queryHeader;
    }
    final RequestTarget target = RequestTarget.ofComponents(scheme, authority, path, query);
    targetMemo = new TargetMemo(scheme, authority, rawPath, queryHeader, target);
    return target;
  }

  @Override
  public void run() {
    if (server.config().getHttp2PlatformReaderEnabled() && server.h2ReaderExecutor() != null) {
      // hand the connection-reader lifetime to a dedicated platform thread;
      // return WITHOUT joining so the current VT is not parked (joining
      // would reintroduce the FJP park/unpark churn this removes).
      server.h2ReaderExecutor().execute(this::runCore);
      return;
    }
    runCore();
  }

  private void runCore() {
    server.allHttp2Connections().add(this);
    server.h2ConnectionRegistered();

    final var logger = server.logger();
    try {
      if (!http2.hasProperPreface()) {
        http2.sendGoAway(Http2ErrorCode.PROTOCOL_ERROR);
        logger.log(Level.WARNING, "ServerImpl HTTP2 preface failed");
        return;
      }
      http2.sendMySettings();
      http2.handle();
    } catch (Http2Exception ex) {
      logger.log(Level.WARNING, "ServerImpl http2 protocol exception " + http2, ex);
    } catch (IOException ex) {
      logger.log(Level.DEBUG, "end of stream " + http2);
    } catch (Exception ex) {
      logger.log(Level.WARNING, "ServerImpl unexpected exception handling http2 connection " + http2, ex);
    } finally {
      try {
        logger.log(Level.DEBUG, "closing HTTP2 connection and streams " + http2);
        server.closeConnection(connection);
      } catch (Throwable t) {
        logger.log(Level.WARNING, "error closing http2 connection " + http2, t);
      }
      try {
        http2.close();
      } catch (Throwable t) {
        logger.log(Level.WARNING, "error closing http2 streams " + http2, t);
      }
      server.allHttp2Connections().remove(this);
      server.h2ConnectionClosed();
    }
  }

  @Override
  public Executor getExecutor() { return server.getExecutor(); }

  @Override
  public PreRenderedResponse preRenderedFor(final String path) {
    return server.preRenderedFor(path);
  }

  @Override
  public void handleStream(final Http2Stream stream, final InputStream in, final OutputStream out) throws IOException {
    // the connection's requestCount was already counted once at HEADERS
    final var request = stream.getRequestHeaders();
    final var response = stream.getResponseHeaders();
    final var logger = server.logger();

    final String scheme = server.isHttps() ? "https" : "http";
    final String authority = request.getFirstNormalized(":authority");
    final String path = request.getFirstNormalized(":path");
    final String query = request.getFirstNormalized(":query");
    final String method = request.getFirstNormalized(":method");

    if (logger.isLoggable(Level.TRACE)) {
      // gate: the TRACE supplier captures the per-request `stream`
      // local, so the lambda instance allocates even with TRACE off
      // (R1 JFR: the top remaining per-request allocation)
      logger.log(Level.TRACE, "http2 stream started " + stream);
    }

    if (method == null) {
      throw new IOException("Invalid HTTP/2 headers: missing :method");
    }
    // RFC 9113 8.5: classic h2 CONNECT carries :method and :authority only.
    // this server implements neither classic h2 CONNECT nor RFC 8441
    // extended CONNECT, so a valid CONNECT stream is refused with 501 rather
    // than misread as a malformed request (missing :path) or routed as an
    // ordinary request to a handler
    if ("CONNECT".equals(method)) {
      logger.log(Level.DEBUG, "http2 CONNECT is not supported, rejecting stream with 501");
      server.rejectStream(stream, out, "501");
      return;
    }

    // RFC 9113 8.3.1: a request lacking a required pseudo-header is
    // malformed - reject the stream cleanly with 400. Letting it raise an
    // IOException instead surfaces as an INTERNAL_ERROR stream reset,
    // hiding the client's actual mistake.
    if (authority == null || path == null) {
      logger.log(Level.DEBUG, "http2 stream missing :authority or :path, rejecting as bad request");
      server.rejectStream(stream, out, "400");
      return;
    }
    // RFC 9113 8.3.1: :authority is the only authority. a Host header
    // that disagrees with it is a malformed request - a CL/TE-style
    // differential for proxies that trust Host over :authority
    final String hostHeader = request.getFirstNormalized("Host");
    if (hostHeader != null && !hostHeader.equals(authority)) {
      logger.log(Level.DEBUG, "http2 stream Host header disagrees with :authority, rejecting as bad request");
      server.rejectStream(stream, out, "400");
      return;
    }

    // :path carries the query inline (RFC 7540 8.1.2.3); the split into
    // path/query now happens inside internTarget's memo-miss branch so a
    // memo hit does not allocate two substrings per stream
    request.setNormalized("Host", authority);

    final RequestTarget target = internTarget(scheme, authority, path, query);

    // Validate Transfer-Encoding headers for HTTP/2: it is a
    // connection-specific header in h2 (RFC 9113 8.1.2.1 - the framing
    // is the transport's own, a hop-by-hop TE is a CL/TE parsing
    // differential against strict front proxies). a lone 'TE: chunked'
    // must not reach the handler
    if (request.containsNormalized("Transfer-encoding")) {
      throw new IOException("Transfer-Encoding is prohibited in HTTP/2");
    }

    // opt-in request body cap: reject a declared Content-Length up
    // front (bodies without a declared length are bounded
    // incrementally in the stream's DATA path)
    if (checkBodySizeLimit(stream, out, request)) {
      return;
    }

    // null-check, not Optional.ofNullable: a fresh Optional per request is
    // pure allocation on the dispatch hot path
    String uriPath = target.path();
    if (uriPath == null) {
      uriPath = "/";
    }
    final HttpContextImpl ctx = resolveContext(stream, out, uriPath);
    if (ctx == null) {
      return;
    }

    if (logger.isLoggable(Level.TRACE)) {
      logger.log(Level.TRACE, "http2 request on " + connection + " " + method + " for " + target.rawTarget());
    }

    final ExchangeBundle state = new ExchangeBundle(target, request, response);
    final Http2ExchangeImpl exchange = new Http2ExchangeImpl(stream, state, method, ctx, in, out);
    try {
      // doFilterTracked is the SINGLE counting site for the
      // in-flight exchange counter (h1 counts there too) - an outer
      // increment/finally here would double-count every h2 request
      server.doFilterTracked(server.buildChain(ctx), exchange);
    } catch (IOException e) {
      // common with clients breaking connections; the stream is
      // closed by the performRequest finally block. when the failure is
      // the handler's and nothing has been committed yet, answer 500 like h1
      failExchange(stream, exchange, out, e, Level.DEBUG);
    } catch (Exception e) {
      logger.log(Level.WARNING, "Dispatcher Exception on " + stream, e);
      failExchange(stream, exchange, out, e, Level.WARNING);
    }
  }

  private boolean checkBodySizeLimit(final Http2Stream stream, final OutputStream out, final HeaderMap request)
      throws IOException {
    final long bodySizeLimit = server.config().getRequestMaxBodySize();
    if (bodySizeLimit == ServerConfig.UNLIMITED) {
      return false;
    }
    // normalized-form literal: a lowercase key would fold (allocate)
    // on every capped-request lookup, unlike the other lookups here
    final String contentLength = request.getFirstNormalized("Content-length");
    if (contentLength != null) {
      final long declared = RequestAdmission.parseDeclaredContentLength(contentLength);
      if (RequestAdmission.exceedsDeclaredBodyLimit(declared, bodySizeLimit)) {
        server.rejectStream(stream, out, "413");
        return true;
      }
    }
    return false;
  }

  private HttpContextImpl resolveContext(final Http2Stream stream, final OutputStream out, final String uriPath)
      throws IOException {
    final HttpContextImpl ctx = server.contexts().findContext(protocol, uriPath);
    if (ctx == null) {
      server.logger().log(Level.DEBUG, "No context found for request " + uriPath + ", rejecting as not found");
      server.rejectStream(stream, out, "404");
      return null;
    }
    if (ctx.getHandler() == null) {
      // h1 parity: a context without a handler gets a 500 there
      // (ServerImpl's h1 path checks this); h2 NPE'd inside the
      // filter chain instead, resetting the stream with
      // INTERNAL_ERROR and logging a WARNING
      server.logger().log(Level.WARNING, "no handler configured for context " + uriPath);
      server.rejectStream(stream, out, "500");
      return null;
    }
    return ctx;
  }

  /**
   * handler failure on a stream: answer 500 at stream level when the final
   * response was not committed yet (h1 parity), otherwise leave the committed
   * response untouched and only log. an interim 1xx does not commit the
   * exchange, so a 500 after it is still legal
   */
  private void failExchange(final Http2Stream stream, final Http2ExchangeImpl exchange, final OutputStream out,
      final Exception failure, final Level logLevel) {
    if (exchange.isResponseCommitted() || !stream.isOpen()) {
      return;
    }
    server.logger().log(logLevel, "handler failed before response commit on " + stream + ", answering 500", failure);
    try {
      server.rejectStream(stream, out, "500");
    } catch (IOException e) {
      server.logger().log(Level.DEBUG, "failed to write h2 500 for " + stream, e);
    }
  }

}
