package com.beeico.bixi;

import com.beeico.bixi.api.AbstractFilter;
import com.beeico.bixi.api.HeaderMap;
import com.beeico.bixi.api.RequestTarget;
import com.beeico.bixi.internal.UnsyncedBufferedInputStream;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.System.Logger.Level;
import java.net.URI;
import java.net.URISyntaxException;

import static java.nio.charset.StandardCharsets.ISO_8859_1;

/** package-private: h1 connection-level request loop, extracted from ServerImpl */
class Http1ConnectionRunner implements Runnable {

  /** CONTENT_LENGTH. */
  private static final String CONTENT_LENGTH = "Content-length";

  /** CONNECTION_HEADER. */
  private static final String CONNECTION_HEADER = "Connection";

  /** HTTP_1_1. */
  private static final String HTTP_1_1 = "HTTP/1.1";

  /** server. */
  final ServerImpl server;

  /** connection. */
  final HttpConnection connection;

  /**
   * bounded per-connection request-target memo. keep-alive clients repeat a
   * small set of targets; URI parsing is done only on a miss, while routing
   * and handler dispatch reuse the immutable RequestTarget. arrays +
   * regionMatches avoid hashing and allocation; 8 slots cover alternating
   * endpoint workloads that a one-entry memo would miss on every request.
   */
  private static final int TARGET_MEMO_SIZE = 8;

  /** targetStrings. */
  private final String[] targetStrings = new String[TARGET_MEMO_SIZE];

  /** targets. */
  private final RequestTarget[] targets = new RequestTarget[TARGET_MEMO_SIZE];

  /** targetStamps. */
  private final long[] targetStamps = new long[TARGET_MEMO_SIZE];

  /** targetClock. */
  private long targetClock;

  /** COMMON_METHODS. */
  private static final String[] COMMON_METHODS = {"GET", "POST", "HEAD", "PUT", "DELETE", "PATCH", "OPTIONS"};

  /** rawin. */
  InputStream rawin;

  /** rawout. */
  OutputStream rawout;

  /** protocol. */
  String protocol;

  /** tx. */
  ExchangeImpl tx;

  /** ctx. */
  HttpContextImpl ctx;

  /**
   * request-boundary output-shrink threshold: a connection whose previous
   * request started more than this long ago is treated as a polling
   * client, and the output-side buffer set (16KB output buffer, head
   * scratch, chunk staging, name table) is released at the request
   * boundary - the cleaner's idle shrink (quiet >= connection.idleDuration/4,
   * 7.5s at that row's default) can never
   * fire for a client polled faster than that (lastActivityTime keeps
   * refreshing), so the whole set stayed resident between polls. below
   * the threshold a steady fast poller keeps its buffers: shrinking
   * per-request would reintroduce exactly the per-request buffer churn
   * the small staging buffer between requests avoids
   */
  private static final long QUIET_OUTPUT_SHRINK_MS = 2000;

  /** release the per-connection request-target memo on a quiet-idle shrink */
  private void clearTargetMemo() {
    for (int i = 0; i < TARGET_MEMO_SIZE; i++) {
      targetStrings[i] = null;
      targets[i] = null;
      targetStamps[i] = 0;
    }
    targetClock = 0;
  }

  /** bump the LRU clock, renormalizing stamps before long overflow */
  private long nextTargetStamp() {
    if (targetClock == Long.MAX_VALUE) {
      java.util.Arrays.fill(targetStamps, 0);
      targetClock = 0;
    }
    return ++targetClock;
  }

  /** cached target for this exact request-line slice, or null on a miss */
  private RequestTarget cachedTarget(final String requestLine, final int start, final int end) {
    final int len = end - start;
    for (int i = 0; i < TARGET_MEMO_SIZE; i++) {
      final String cached = targetStrings[i];
      if (cached != null && cached.length() == len && requestLine.regionMatches(start, cached, 0, len)) {
        targetStamps[i] = nextTargetStamp();
        return targets[i];
      }
    }
    return null;
  }

  /** insert a freshly parsed target, replacing the least recently used slot */
  private void rememberTarget(final String rawTarget, final RequestTarget target) {
    int slot = 0;
    long oldest = Long.MAX_VALUE;
    for (int i = 0; i < TARGET_MEMO_SIZE; i++) {
      if (targetStrings[i] == null) {
        slot = i;
        break;
      }
      if (targetStamps[i] < oldest) {
        oldest = targetStamps[i];
        slot = i;
      }
    }
    targetStrings[slot] = rawTarget;
    targets[slot] = target;
    targetStamps[slot] = nextTargetStamp();
  }

  private static String commonMethod(final String requestLine, final int space) {
    for (final String method : COMMON_METHODS) {
      if (space == method.length() && requestLine.regionMatches(0, method, 0, space)) {
        return method;
      }
    }
    return requestLine.substring(0, space);
  }

  /** RFC 9110 5.6.2 method = token (1*tchar) */
  private static boolean isMethodToken(final String method) {
    if (method.isEmpty()) {
      return false;
    }
    for (int i = 0; i < method.length(); i++) {
      final char c = method.charAt(i);
      final boolean valid = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '!' || c == '#'
          || c == '$' || c == '%' || c == '&' || c == '\'' || c == '*' || c == '+' || c == '-' || c == '.' || c == '^'
          || c == '_' || c == '`' || c == '|' || c == '~';
      if (!valid) {
        return false;
      }
    }
    return true;
  }

  /**
   * RFC 9112 3.2 request-target forms, kept in step with h2's
   * HeaderFieldValidator: origin-form, absolute-form, authority-form (CONNECT
   * only) and asterisk-form ("*" only for OPTIONS). leniently routing any
   * other token (e.g. "foo" or "GET *") would give h1 a different routing
   * decision than h2 for the same bytes.
   */
  private static void validateTargetForm(final String requestLine, final String method, final int start, final int end,
      final RequestTarget target) throws IOException {
    if ("CONNECT".equals(method)) {
      // RFC 9112 3.2: CONNECT uses authority-form only (host:port). h2 already
      // rejects a CONNECT carrying :path/:scheme with a stream PROTOCOL_ERROR;
      // h1 must enforce the same target grammar here instead of delegating to
      // whichever CONNECT handler happens to be registered. userinfo is not
      // part of authority-form, and the numeric port is checked by the handler.
      // checked on the raw target: RequestTarget.from(URI) parses "host:port"
      // as an opaque scheme-specific URI with no authority/path
      if (isAuthorityFormTarget(requestLine, start, end)) {
        return;
      }
      throw new RequestRejectedException(HttpStatusCode.HTTP_BAD_REQUEST, requestLine, "Invalid request target");
    }
    final char first = requestLine.charAt(start);
    if (first == '/') {
      return; // origin-form (the "//" ambiguity was rejected above)
    }
    if (first == '*') {
      if (end - start == 1 && "OPTIONS".equals(method)) {
        return;
      }
      throw new RequestRejectedException(HttpStatusCode.HTTP_BAD_REQUEST, requestLine, "Invalid request target");
    }
    // absolute-form: the URI parser found both a scheme and an authority.
    // a bare "host:port" parses as scheme + scheme-specific part but has no
    // authority, and is not a valid target for anything but CONNECT
    if (target.scheme() != null && target.authority() != null && !target.authority().isEmpty()) {
      return;
    }
    throw new RequestRejectedException(HttpStatusCode.HTTP_BAD_REQUEST, requestLine, "Invalid request target");
  }

  /** RFC 9112 3.2 authority-form: host ":" port, no userinfo/path/query/fragment */
  private static boolean isAuthorityFormTarget(final String requestLine, final int start, final int end) {
    for (int i = start; i < end; i++) {
      final char c = requestLine.charAt(i);
      if (c == '/' || c == '?' || c == '#' || c == '@') {
        return false;
      }
    }
    final int colon = requestLine.lastIndexOf(':', end - 1);
    if (colon <= start || colon >= end - 1) {
      return false;
    }
    for (int i = colon + 1; i < end; i++) {
      if (!Character.isDigit(requestLine.charAt(i))) {
        return false;
      }
    }
    return true;
  }

  Http1ConnectionRunner(final ServerImpl server, final HttpConnection conn) {
    this.server = server;
    this.connection = conn;
    this.protocol = server.protocolToken();
  }

  @Override
  public void run() {
    this.rawin = connection.getInputStream();
    this.rawout = connection.getOutputStream();

    if (server.logger().isLoggable(Level.TRACE)) {
      server.logger().log(Level.TRACE, "exchange started " + connection);
    }

    long lastRequestStart = System.currentTimeMillis();
    // an h2c prior-knowledge upgrade may hand the reader to a platform thread
    // (beeico.bixi.http2.platformReaderEnabled), making exchange.run() async. once
    // attachHttp2 has run, that thread owns the socket - this loop must stop
    // reading it. in the synchronous/default mode connection is closed by
    // then, so the added guard is a no-op there.
    while (!connection.lifecycle().isClosed() && connection.lifecycle().http2() == null) {
      try {
        lastRequestStart = prepareForNextRequest(lastRequestStart);
        runPerRequest();
      } catch (RequestRejectedException e) {
        // a malformed request: reply and close (sendReply's
        // closeNow sets connection.closed, ending the loop)
        reject(e.code, e.requestLine, e.getMessage());
      } catch (IOException e) {
        // these are common with clients breaking connections etc
        server.logger().log(Level.TRACE, "h1 connection IOException", e);
        server.closeConnection(connection);
        break;
      } catch (Exception e) {
        server.logger().log(Level.WARNING, "h1 connection unexpected exception", e);
        failExchange();
        break;
      } catch (Throwable t) {
        server.closeConnection(connection);
        server.logger().log(Level.ERROR, "h1 connection critical error", t);
        throw t;
      }
    }
    // a handler may call exchange.close() without sending response headers;
    // that path calls HttpConnection.close() directly, bypassing the registry
    // and the connection-count decrement. closeConnection is idempotent
    if (connection.lifecycle().isClosed()) {
      server.closeConnection(connection);
    }
    if (server.logger().isLoggable(Level.TRACE)) {
      server.logger().log(Level.TRACE, "exchange finished " + connection);
    }
  }

  private long prepareForNextRequest(final long lastRequestStart) {
    // between requests: the reader thread owns the input buffer
    // at this point (no fill() in progress), so it is safe to
    // shrink it here. the next fill() grows it back on demand
    if (rawin instanceof UnsyncedBufferedInputStream nis) {
      nis.shrinkForNextRequest();
    }
    // this boundary is the connection VT's own safe point: the
    // previous response was fully flushed before runPerRequest
    // returned, so no write is in flight. release the OUTPUT staging
    // buffer on EVERY request: a parked idle connection then retains
    // nothing, and staged growth re-allocates only 2KB on the next
    // request (not 16KB), which is why this needs no QUIET
    // throttle. the cleaner sends no h1 output-shrink request -
    // a parked connection is blocked in read() and cannot
    // consume one until after the next request anyway
    connection.shrinkOutputBuffer();
    // the FULL shrink still keeps its QUIET throttle: dropping the
    // header-name cache, chunk scratch and response-head assembly
    // buffer on every low-frequency poll cost more than they save
    final long now = System.currentTimeMillis();
    if (now - lastRequestStart > QUIET_OUTPUT_SHRINK_MS) {
      connection.shrinkBuffers();
      // the target memo holds up to 8 RequestTarget values per idle
      // connection; on a quiet connection release them too. the next
      // request re-parses once (memo miss) and repopulates as usual.
      clearTargetMemo();
    }
    return now;
  }

  /**
   * the handler failed: answer 500 when nothing has been committed yet and
   * the exchange can still be answered, otherwise just close the connection.
   * either way the connection is not reused afterwards - an exception leaves
   * the response state (committed-but-unterminated framing, a half-written
   * chunked body, unread request body) unfit for keep-alive parsing
   */
  private void failExchange() {
    if (tx != null && !tx.sentHeaders && !tx.isClosed()) {
      // a fresh status line is safe here because nothing was written yet -
      // interim 1xx excepted, which may legally precede the final status
      server.logReply(500, tx.getRequestMethod() + " " + tx.target().rawTarget(), null);
      final String body = "<h1>500" + HttpStatusCode.msg(500) + "</h1>";
      sendReply(500, true, body, "HEAD".equals(tx.getRequestMethod()));
    } else {
      server.closeConnection(connection);
    }
  }

  private void runPerRequest() throws IOException {
    /* context will be null for new connections */
    server.logger().log(Level.TRACE, "reading request");

    connection.endRequest();

    final HttpRequestParser req;
    final String requestLine;
    try {
      // the connection's parse buffers: reused across its requests, with the
      // per-connection state on the connection rather than a ThreadLocal
      req = new HttpRequestParser(rawin, rawout, connection.parseBuffers(), server.config());
      requestLine = req.requestLine();
    } catch (IOException e) {
      // mark in-request before the error write: with inRequest false
      // the idle cleaner may concurrently shrink the output buffer
      // the reply is written into
      connection.beginRequest();
      // surface the ACTUAL parse error: one fixed message
      // reports every header-line failure as "Request line too
      // long" (the differential harness hit that on the blank-line
      // cap)
      final int code = e instanceof HttpRequestParser.RequestLineTooLongException ? HttpStatusCode.HTTP_REQ_TOO_LONG
          : HttpStatusCode.HTTP_BAD_REQUEST;
      throw new RequestRejectedException(code, "-", e.getMessage() == null ? "malformed request" : e.getMessage(), e);
    }

    if ("PRI * HTTP/2.0".equals(requestLine) && server.config().getHttp2OverPlaintextEnabled()) {
      // mark busy BEFORE the handoff: between the request line and
      // the h2 connection construction no busy marker existed, so
      // stop(delay)'s sweep could close a connection mid-upgrade
      connection.beginRequest();
      server.logger().log(Level.DEBUG, "found http2 request on non-SSL assuming prior knowledge");
      // h2 frames (16KB DATA) must be read at the full buffer size,
      // not the 2KB idle size the connection may carry
      if (rawin instanceof UnsyncedBufferedInputStream nis) {
        nis.growBuffer();
      }
      // protocol-specific TCP_NODELAY (see beeico.bixi.http2.tcpNoDelayEnabled)
      connection.getSocket().setTcpNoDelay(server.config().getHttp2TcpNoDelayEnabled());
      final Http2ConnectionRunner exchange = server.newHttp2Handler(connection);
      // clear the upgrade-window marker: the h2 connection is now
      // registered, and its busy state is tracked by
      // requestsInProgress (the cleaner's h2 branch). leaving
      // inRequest=true forever would make idle h2c connections
      // immortal - never idle-closed, never shrunk, never counted
      // toward connection.maxIdleCount, because the cleaner's h2 branch
      // only consults requestsInProgress
      connection.endRequest();
      exchange.run();
      return;
    }

    connection.beginRequest();

    if (requestLine.isEmpty()) {
      /* connection closed */
      server.logger().log(Level.DEBUG, "no request line: closing");
      server.closeConnection(connection);
      return;
    }
    connection.requestCount.incrementAndGet();

    // isLoggable gate: the supplier lambda allocates even with DEBUG off, so
    // every logger call here is gated the same way the h2 TRACE path is
    if (server.logger().isLoggable(Level.DEBUG)) {
      server.logger().log(Level.DEBUG, () -> "Http1 request line: " + requestLine);
    }
    int space = requestLine.indexOf(' ');
    if (space == -1) {
      throw new RequestRejectedException(HttpStatusCode.HTTP_BAD_REQUEST, requestLine, "Bad request line");
    }
    final String method = commonMethod(requestLine, space);
    // RFC 9112 3: method = token, single SP separators, non-empty target.
    // a lenient parse lets a malformed request line through that a strict
    // front proxy rejects (request-smuggling differential) and can be
    // forwarded verbatim by ProxyHandler.
    if (!isMethodToken(method)) {
      throw new RequestRejectedException(HttpStatusCode.HTTP_BAD_REQUEST, requestLine, "Bad request method");
    }
    final int start = space + 1;
    space = requestLine.indexOf(' ', start);
    if (space == -1 || space == start) {
      throw new RequestRejectedException(HttpStatusCode.HTTP_BAD_REQUEST, requestLine, "Bad request line");
    }
    // reject authority-form ambiguity: "//" can be parsed as an
    // authority component rather than a path (RFC 9110 ambiguity)
    if (space - start >= 2 && requestLine.charAt(start) == '/' && requestLine.charAt(start + 1) == '/') {
      throw new RequestRejectedException(HttpStatusCode.HTTP_BAD_REQUEST, requestLine, "Bad request URI");
    }
    if (requestLine.indexOf('#') >= start && requestLine.indexOf('#') < space) {
      throw new RequestRejectedException(HttpStatusCode.HTTP_BAD_REQUEST, requestLine,
          "fragment not allowed in request target");
    }
    RequestTarget target = cachedTarget(requestLine, start, space);
    if (target == null) {
      final String rawTarget = requestLine.substring(start, space);
      final URI uri;
      try {
        uri = new URI(rawTarget);
      } catch (URISyntaxException e3) {
        throw new RequestRejectedException(HttpStatusCode.HTTP_BAD_REQUEST, requestLine, "URISyntaxException thrown", e3);
      }
      target = RequestTarget.from(uri);
      rememberTarget(rawTarget, target);
    }
    validateTargetForm(requestLine, method, start, space, target);
    // req.protocol() already cached the same substring at Request
    // construction (lastIndexOf(' ')+1): substringing it again here
    // allocated a second String + byte[] per request
    final String version = req.protocol();
    if (!HTTP_1_1.equals(version) && !"HTTP/1.0".equals(version)) {
      // the h2c PRI line was already handled above; anything else
      // is an unsupported protocol version
      throw new RequestRejectedException(HttpStatusCode.HTTP_VERSION, requestLine, "Unsupported HTTP version");
    }
    final HeaderMap headers;
    try {
      headers = req.headers();
    } catch (IOException e) {
      final int code = e instanceof HttpRequestParser.HeaderTooLargeException ? HttpStatusCode.HTTP_REQ_HEADER_FIELDS_TOO_LARGE
          : HttpStatusCode.HTTP_BAD_REQUEST;
      throw new RequestRejectedException(code, requestLine, "Malformed header line", e);
    }
    // size the next request's header table from this one, so a
    // browser-shaped 15-20 field request does not resize 16 -> 32 again
    connection.observeRequestHeaderCount(headers.size());

    // RFC 9112 3.2: an HTTP/1.1 request must carry exactly one Host field.
    // h2 already rejects a Host that disagrees with :authority (ServerImpl's
    // stream setup); leaving h1 permissive made the two protocols route the
    // same bytes differently, which is the differential a front proxy caches
    // on - an absolute-form target naming one authority while Host names
    // another gets served/cached under the wrong key
    if (HTTP_1_1.equals(version)) {
      final java.util.List<String> hosts = headers.get("Host");
      if (hosts == null || hosts.isEmpty()) {
        throw new RequestRejectedException(HttpStatusCode.HTTP_BAD_REQUEST, requestLine, "Missing Host header");
      }
      if (hosts.size() > 1) {
        throw new RequestRejectedException(HttpStatusCode.HTTP_BAD_REQUEST, requestLine, "Multiple Host headers");
      }
      final String authority = target.authority();
      if (authority != null && !hostOnly(authority).equalsIgnoreCase(hostOnly(hosts.getFirst()))) {
        // only the SITE identity is compared: an upstream proxy that rewrote
        // the target through a port mapping legitimately carries a Host
        // without that port, and RFC 9110 7.2 leaves the port question to the
        // authority itself
        throw new RequestRejectedException(HttpStatusCode.HTTP_BAD_REQUEST, requestLine,
            "Host header does not match the request target authority");
      }
    }

    final long clen = resolveBodyLength(requestLine, version, headers);

    // a declared large body: switch to the full-size read buffer so
    // the body is consumed in 16KB reads, not 2KB
    if (clen > UnsyncedBufferedInputStream.GROW_BODY_THRESHOLD && rawin instanceof UnsyncedBufferedInputStream nis) {
      nis.growBuffer();
    }
    final long bodySizeLimit = server.config().getRequestMaxBodySize();
    if (RequestAdmission.exceedsDeclaredBodyLimit(clen, bodySizeLimit)) {
      // declared Content-Length over the opt-in body cap. chunked
      // bodies without a declared length are bounded incrementally
      // in AbstractFramedInputStream
      throw new RequestRejectedException(HttpStatusCode.HTTP_ENTITY_TOO_LARGE, requestLine,
          "Request body exceeds the configured maximum of " + bodySizeLimit + " bytes");
    }
    if (server.logger().isLoggable(Level.TRACE)) {
      server.logger().log(Level.TRACE, "protocol " + protocol + " target " + target.rawTarget() + " headers " + headers);
    }
    // null-check, not Optional.ofNullable: a fresh Optional per request is
    // pure allocation on the dispatch hot path
    String uriPath = target.path();
    if (uriPath == null || uriPath.isEmpty()) {
      // null is authority-form (CONNECT); empty is an absolute-form target
      // with no path component ("GET http://host HTTP/1.1"), whose effective
      // path is "/" (RFC 9110 4.2.3)
      uriPath = "/";
    }
    ctx = server.contexts().findContext(protocol, uriPath);
    if (ctx == null) {
      throw new RequestRejectedException(HttpStatusCode.HTTP_NOT_FOUND, requestLine, "No context found for request");
    }
    connection.setContext(ctx);
    if (ctx.getHandler() == null) {
      throw new RequestRejectedException(HttpStatusCode.HTTP_INTERNAL_ERROR, requestLine, "No handler for context");
    }
    tx = new ExchangeImpl(method, target, req, clen, connection);
    final HeaderMap rheaders = tx.getResponseHeaders();

    // the Connection header is a comma-separated token list and may span
    // several header lines (RFC 9112 7.6.1): a 'close' (or, for 1.0, a
    // 'keep-alive') token ANYWHERE in the list decides the connection's
    // fate. matching whole values instead only sees the FIRST line's exact
    // string, so "keep-alive, close" would keep the connection alive with no
    // 'Connection: close' on the response, and the client waits out the idle
    // timeout on a connection it had closed
    final boolean connectionClose = headers.containsTokenNormalized(CONNECTION_HEADER, "close");
    final boolean connectionKeepAlive = headers.containsTokenNormalized(CONNECTION_HEADER, "keep-alive");

    if (connectionClose) {
      tx.close = true;
    }
    if (version.equalsIgnoreCase("http/1.0")) {
      tx.http10 = true;
      if (connectionKeepAlive) {
        rheaders.setNormalized(CONNECTION_HEADER, "keep-alive");
        // the advertised number is in whole seconds while the window is a duration, and RFC 9112 9.4
        // defines it as the MINIMUM the sender will hold the socket, so it rounds DOWN: a 1500ms
        // window advertised as timeout=1 only ever means the client hangs up a moment early, while
        // timeout=2 hands the client a number the window cannot reach and it reuses a socket this
        // side already dropped at 1.5s. A sub-second window has no honest seconds in it, so it says
        // nothing instead of claiming timeout=1 on a connection that dies in 400ms
        final long idleMillis = server.config().getConnectionIdleDuration();
        if (idleMillis >= 1000) {
          final long idleSeconds = Math.min(idleMillis / 1000, Integer.MAX_VALUE);
          rheaders.setNormalized("Keep-alive", "timeout=" + idleSeconds);
        }
      } else if (!connectionClose) {
        tx.close = true;
      }
    }

    if (tx.close) {
      rheaders.setNormalized(CONNECTION_HEADER, "close");
    }

    /*
     * check if client sent an Expect 100 Continue.
     * In that case, need to send an interim response.
     * In future API may be modified to allow app to
     * be involved in this process.
     */
    // RFC 9110 10.1.1: the expectation is a token that may appear in any
    // value or position of a multi-valued Expect header - containsToken
    // scans every value's comma-separated tokens, not just the first
    // HTTP/1.0 clients have no 1xx concept (RFC 7231 5.1.1: the
    // expectation MUST be ignored): the interim 100 was parsed as
    // the final response and desynced the connection
    if (req.protocol().endsWith("1.1") && headers.containsTokenNormalized("Expect", "100-continue")) {
      server.logReply(100, requestLine, null);
      sendReply(HttpStatusCode.HTTP_CONTINUE, false, null);
    }
    /*
     * the context owns one configuration-time immutable middleware
     * pipeline (system filters + user filters + handler)
     */
    /* set up the two stream references */
    tx.getRequestBody();
    tx.getResponseBody();
    final AbstractFilter.Chain uc = server.buildChain(ctx);
    try {
      server.doFilterTracked(uc, tx);
    } catch (IOException handlerFailure) {
      // A handler's IOException must not reach run()'s generic IOException
      // handler, which treats it as a client socket error and merely closes
      // the connection. Answer 500 when the response is still uncommitted
      server.logger().log(Level.WARNING, "h1 handler IOException", handlerFailure);
      failExchange();
      return;
    }
    // the exchange is complete: stop the absolute request deadline even
    // though inRequest stays true while the connection parks in read().
    // without this the cleaner would judge a parked keep-alive connection
    // at "previous request start + request.timeout" and close it early.
    connection.endRequestClock();
    if (tx.close) {
      server.closeConnection(connection);
    } else {
      final AbstractFramedInputStream is = tx.getOriginalInputStream();
      if (is == null || !is.isEOF()) {
        // the request body was not fully consumed (or the connection
        // was upgraded), so the connection cannot be safely reused
        server.logger().log(Level.DEBUG, "connection not at EOF after exchange, closing");
        server.closeConnection(connection);
      }
      tx = null;
    }
  }

  /**
   * the host portion of an authority: userinfo and port dropped, brackets kept
   * on an IPv6 literal
   */
  static String hostOnly(final String authority) {
    String value = authority.trim();
    final int at = value.lastIndexOf('@');
    if (at >= 0) {
      value = value.substring(at + 1);
    }
    if (value.startsWith("[")) {
      final int close = value.indexOf(']');
      return close > 0 ? value.substring(0, close + 1) : value;
    }
    final int colon = value.lastIndexOf(':');
    return colon > 0 ? value.substring(0, colon) : value;
  }

  /**
   * resolve the request body length from the Content-Length /
   * Transfer-Encoding headers: 0 = none, -1 = chunked. throws
   * RequestRejectedException on conflicting or malformed values
   */
  private long resolveBodyLength(final String requestLine, final String version, final HeaderMap headers) throws IOException {
    final int clCount = headers.countNormalized(CONTENT_LENGTH);
    final int teCount = headers.countNormalized("Transfer-encoding");
    if (clCount > 0 && teCount > 0) {
      throw new RequestRejectedException(HttpStatusCode.HTTP_BAD_REQUEST, requestLine,
          "Conflicting or malformed headers detected");
    }
    if (clCount > 1) {
      checkDuplicateContentLength(headers.get(CONTENT_LENGTH), requestLine);
    }
    if (teCount > 0) {
      return resolveTransferEncoding(teCount, version, headers, requestLine);
    }
    final String headerValue = headers.getFirstNormalized(CONTENT_LENGTH);
    if (headerValue != null) {
      // RFC 7230 5.3: Content-Length is 1*DIGIT only - the JDK's
      // parseLong also accepts a leading '+' or '-'
      if (!isDigits(headerValue)) {
        throw new RequestRejectedException(HttpStatusCode.HTTP_BAD_REQUEST, requestLine, "Illegal Content-length value");
      }
      try {
        return Long.parseLong(headerValue);
      } catch (NumberFormatException e2) {
        throw new RequestRejectedException(HttpStatusCode.HTTP_BAD_REQUEST, requestLine, "NumberFormatException thrown", e2);
      }
    }
    return 0L;
  }

  private static void checkDuplicateContentLength(final java.util.List<String> lengths, final String requestLine)
      throws IOException {
    // RFC 9112 3.3.3: duplicated Content-Length is accepted only when every
    // value is the same; differing values MUST be rejected. an identical
    // duplicate is unambiguous framing, refusing it would break senders
    // that legitimately repeat the header
    if (lengths == null || lengths.isEmpty()) {
      throw new RequestRejectedException(HttpStatusCode.HTTP_BAD_REQUEST, requestLine,
          "Conflicting or malformed headers detected");
    }
    final String first = lengths.getFirst().trim();
    for (final String other : lengths) {
      if (!other.trim().equals(first)) {
        throw new RequestRejectedException(HttpStatusCode.HTTP_BAD_REQUEST, requestLine,
            "Conflicting or malformed headers detected");
      }
    }
  }

  private static long resolveTransferEncoding(final int teCount, final String version, final HeaderMap headers,
      final String requestLine) throws IOException {
    // RFC 9112 6.3: chunked is an HTTP/1.1 transfer coding. a 1.0 message
    // carrying it has no defined framing, so a front entity that ignores the
    // field and this server treating the same bytes as a body are two
    // different messages - the rejection must happen here, at parse time
    if (!HTTP_1_1.equalsIgnoreCase(version)) {
      throw new RequestRejectedException(HttpStatusCode.HTTP_BAD_REQUEST, requestLine,
          "Transfer-Encoding is not valid for " + version);
    }
    final String teValue = headers.getFirstNormalized("Transfer-encoding");
    if (teCount == 1 && "chunked".equalsIgnoreCase(teValue)) {
      return -1L;
    }
    throw new RequestRejectedException(HttpStatusCode.HTTP_NOT_IMPLEMENTED, requestLine, "Unsupported Transfer-Encoding value");
  }

  /**
   * a request was rejected during parsing: run()'s catch replies and
   * closes, so a rejection anywhere in runPerRequest exits through that
   * one path instead of a local reject+return pair
   */
  private static boolean isDigits(final String s) {
    if (s.isEmpty()) {
      return false;
    }
    for (int i = 0; i < s.length(); i++) {
      final char c = s.charAt(i);
      if (c < '0' || c > '9') {
        return false;
      }
    }
    return true;
  }

  /** RequestRejectedException. */
  private static class RequestRejectedException extends IOException {

    private static final long serialVersionUID = 8410134731992176435L;

    /** code. */
    final int code;

    /** requestLine. */
    final String requestLine;

    RequestRejectedException(final int code, final String requestLine, final String message) {
      super(message);
      this.code = code;
      this.requestLine = requestLine;
    }

    RequestRejectedException(final int code, final String requestLine, final String message, final Throwable cause) {
      super(message, cause);
      this.code = code;
      this.requestLine = requestLine;
    }

  }

  void reject(final int code, final String requestStr, final String message) {
    server.logReply(code, requestStr, message);
    // the rejected-request listener events must match the dispatched
    // request shape (method, path, protocol): split the raw (possibly
    // garbage) request line, "-" for anything unparsable
    String method = "-";
    String path = "-";
    String reqProtocol = "-";
    if (requestStr != null) {
      final String[] tokens = requestStr.split(" ");
      if (tokens.length >= 2 && !tokens[0].isEmpty() && !tokens[1].isEmpty()) {
        method = tokens[0];
        path = tokens[1];
        if (tokens.length >= 3 && tokens[2].startsWith("HTTP/")) {
          reqProtocol = tokens[2];
        }
      }
    }
    server.fireRejected(method, path, reqProtocol, code);
    // RFC 9110 9.3.2: a HEAD response carries the same headers as the GET
    // would, but MUST NOT carry content. the reject page is built so the
    // Content-length stays truthful; only the body bytes are suppressed.
    final boolean head = requestStr != null && requestStr.startsWith("HEAD ");
    sendReply(code, true, ErrorHtmlBuilder.htmlString(code, message), head);
  }

  void sendReply(final int code, final boolean closeNow, final String text) {
    sendReply(code, closeNow, text, false);
  }

  void sendReply(final int code, final boolean closeNow, String text, final boolean head) {
    try {
      final StringBuilder builder = new StringBuilder(512);
      builder.append("HTTP/1.1 ").append(code).append(HttpStatusCode.msg(code)).append("\r\n");

      final var informational = code >= 100 && code < 200;

      if (text != null && !text.isEmpty()) {
        builder.append("Content-length: ").append(text.length()).append("\r\nContent-type: text/html\r\n");
      } else {
        if (!informational) {
          // no body for 1xx responses
          builder.append("Content-length: 0\r\n");
        }
        text = "";
      }
      if (closeNow) {
        builder.append("Connection: close\r\n");
      }
      builder.append("\r\n");
      rawout.write(builder.toString().getBytes(ISO_8859_1));
      // a HEAD response carries the same headers but no body bytes
      if (!head && !text.isEmpty()) {
        rawout.write(text.getBytes(ISO_8859_1));
      }
      rawout.flush();
      if (closeNow) {
        // the RST-prevention drain in close() owns whatever the peer still
        // sent (a rejected request's declared body included); nothing to
        // skip here
        server.closeConnection(connection);
      }
    } catch (IOException e) {
      server.logger().log(Level.TRACE, "h1 sendReply", e);
      server.closeConnection(connection);
    }
  }

}
