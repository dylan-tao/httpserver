package com.beeico.bixi.extras;

import com.beeico.bixi.api.HeaderMap;
import com.beeico.bixi.api.HttpExchange;
import com.beeico.bixi.api.HttpHandler;
import com.beeico.bixi.api.Reclaimable;
import com.beeico.bixi.api.ServerConfig;

import javax.net.SocketFactory;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * proxy requests to another host
 */
public class ProxyHandler implements HttpHandler, Reclaimable {

  /**
   * Upstream proxy target.
   * @param server upstream host name or address
   * @param port upstream port
   * @param scheme upstream URI scheme ({@code http} or {@code https})
   */
  public record HostPort(String server, int port, String scheme) {}

  private final Optional<HostPort> defaultProxy;

  /**
   * idle upstream keep-alive sockets, bounded per target and expired by the proxy.* keys of
   * whichever server the request arrived on
   */
  private final Map<PoolKey, ArrayDeque<Pooled>> pool = new HashMap<>();

  /**
   * Logger shared by proxy handler instances.
   */
  protected final System.Logger logger = System.getLogger("com.beeico.bixi.ProxyHandler");

  /**
   * Creates a handler that forwards requests to the target selected by {@link #proxyTo(HttpExchange)}.
   */
  public ProxyHandler() {
    this(Optional.empty());
  }

  /**
   * Creates a handler that forwards requests to the given proxy by default.
   * @param defaultProxy the default upstream proxy target
   */
  public ProxyHandler(HostPort defaultProxy) {
    this(Optional.of(Objects.requireNonNull(defaultProxy, "null proxy")));
  }

  private ProxyHandler(Optional<HostPort> defaultProxy) {
    this.defaultProxy = defaultProxy;
  }

  /**
   * forward the exchange to the target selected by proxyTo(exchange):
   * streams request and response bodies through, hop-by-hop headers are
   * not forwarded
   */
  @Override
  public void handle(HttpExchange exchange) throws IOException {
    if (exchange.getRequestMethod().equals("CONNECT")) {
      if (!authorizeConnect(exchange))
        return;
      try (Socket s = upstreamSocketFactory().createSocket()) {
        var uri = exchange.target().toURI();
        int port;
        try {
          port = Integer.parseInt(uri.getSchemeSpecificPart());
        } catch (NumberFormatException e) {
          logger.log(System.Logger.Level.WARNING, "invalid CONNECT target port: " + uri);
          exchange.sendResponseHeaders(400, -1);
          return;
        }
        if (port < 1 || port > 65535) {
          // parseInt accepts "-1"/"70000": InetSocketAddress would
          // then throw IAE and kill the connection with an
          // "unexpected exception" instead of a clean 400
          logger.log(System.Logger.Level.WARNING, "CONNECT target port out of range: " + uri);
          exchange.sendResponseHeaders(400, -1);
          return;
        }
        var addr = new InetSocketAddress(uri.getScheme(), port);
        try {
          // a tunneled write waiting on Nagle is a stall the client feels
          // as latency, so the tunnel takes the same option the forward
          // dials with rather than the stack default it used to get
          s.setTcpNoDelay(exchange.config().getProxyTcpNoDelayEnabled());
          // bound the connect attempt so a stalled upstream cannot
          // hold the tunnel thread indefinitely
          s.connect(addr, (int) exchange.config().getProxyConnectTimeout());
        } catch (Exception e) {
          logger.log(System.Logger.Level.WARNING, "failed to connect to " + addr + ": " + e);
          exchange.sendResponseHeaders(502, -1);
          return;
        }
        logger.log(System.Logger.Level.DEBUG, "connected to " + s.getRemoteSocketAddress());
        exchange.sendResponseHeaders(200, 0);

        var executor = exchange.getHttpContext().getServer().getExecutor();
        if (executor == null) {
          // no executor configured on the server: fall back rather
          // than failing with an NPE
          executor = java.util.concurrent.ForkJoinPool.commonPool();
        }
        pumpBothDirections(exchange, s, executor);
        logger.log(System.Logger.Level.DEBUG, "proxy connection to " + s.getRemoteSocketAddress() + " ended");
      }
      // the CONNECT exchange is complete: return instead of falling
      // through into the forwarding path below, which would hand a
      // finished tunnel to the proxy-forwarding code and error it there
      return;
    }
    // upgrade tunnels (101 Switching Protocols) are not forwarded: Upgrade is
    // hop-by-hop and stripped on the way upstream, so a client upgrade request
    // cannot be honoured. h2c is exempt: RFC 7540 3.2 treats it as an
    // opportunistic offer a non-upgrading server simply ignores (the JDK
    // HttpClient advertises it on every plain h1 request). any other upgrade
    // is refused explicitly instead of silently downgraded while the client
    // still expects a protocol switch
    String upgrade = exchange.getRequestHeaders().getFirstNormalized("Upgrade");
    if (upgrade != null && !isIgnorableUpgrade(upgrade)) {
      logger.log(System.Logger.Level.DEBUG, "rejecting Upgrade request on proxy path: " + upgrade);
      exchange.sendResponseHeaders(501, -1);
      return;
    }
    var proxy =
        proxyTo(exchange).orElseThrow(() -> new IOException("proxy not configured for " + exchange.target().rawTarget()));
    var uri = exchange.target().toURI();
    if (uri.isAbsolute()) {
      // reverse-proxy mode pins the upstream to the configured HostPort:
      // an absolute-form request whose authority/scheme differs must not
      // steer the forwarded request (Host header + absolute target) to a
      // different host through an upstream HTTP proxy (open forward proxy /
      // SSRF). origin-form requests are rebuilt from raw components below.
      String scheme = uri.getScheme();
      String host = uri.getHost();
      int port = uri.getPort() > 0 ? uri.getPort()
          : ("https".equalsIgnoreCase(scheme) ? 443 : "http".equalsIgnoreCase(scheme) ? 80 : -1);
      boolean matches = proxy != null && host != null && proxy.scheme().equalsIgnoreCase(scheme)
          && stripBrackets(proxy.server()).equalsIgnoreCase(stripBrackets(host)) && proxy.port() == port;
      if (!matches) {
        logger.log(System.Logger.Level.WARNING, "rejecting absolute proxy target on " + exchange.target().rawTarget());
        exchange.sendResponseHeaders(403, -1);
        return;
      }
    }
    if (uri.getScheme() == null) {
      try {
        // rebuild from RAW components: getPath()/getQuery() return
        // DECODED values and the multi-arg URI constructor does not
        // re-escape characters that are legal in path/query, so a
        // proxied "/foo%2Fbar?q=a%26b" reached the origin as
        // "/foo/bar?q=a&b" - path confusion and query splitting
        String rawPath = uri.getRawPath() == null ? "" : uri.getRawPath();
        String rawQuery = uri.getRawQuery();
        // http upstreams get an absolute-form URI whose authority is the
        // proxy's client-facing address (the upstream acts as an HTTP proxy);
        // an https upstream is a TLS origin and needs its real authority for
        // SNI and the Host header
        boolean tlsUpstream = "https".equalsIgnoreCase(proxy.scheme());
        String authority = tlsUpstream ? proxy.server() + ":" + proxy.port()
            : exchange.getLocalAddress().getHostString() + ":" + exchange.getLocalAddress().getPort();
        String target = proxy.scheme() + "://" + authority + rawPath + (rawQuery == null ? "" : "?" + rawQuery);
        uri = new URI(target);
      } catch (URISyntaxException ex) {
        throw new IOException("invalid proxy uri ", ex);
      }
    }

    boolean https = "https".equalsIgnoreCase(uri.getScheme());
    String targetHost = uri.getHost();
    if (targetHost == null) {
      throw new IOException("no upstream host for " + uri);
    }
    int targetPort = uri.getPort() > 0 ? uri.getPort() : (https ? 443 : 80);
    String connectHost = proxy != null ? proxy.server() : targetHost;
    int connectPort = proxy != null ? proxy.port() : targetPort;

    String contentLength = exchange.getRequestHeaders().getFirstNormalized("Content-length");
    boolean incomingChunked = isChunked(exchange.getRequestHeaders());
    boolean hasRequestBody = incomingChunked || (contentLength != null && !"0".equals(contentLength.trim()));
    String requestTarget = proxy != null && !https ? uri.toString() : originForm(uri);
    String hostHeader = targetHost + (uri.getPort() > 0 ? ":" + uri.getPort() : "");
    String method = exchange.getRequestMethod();
    // RFC 9110 9.2.2: never replay a non-idempotent request - the upstream
    // may already have executed it before closing the pooled idle socket
    boolean replayable = "GET".equals(method) || "HEAD".equals(method) || "OPTIONS".equals(method) || "TRACE".equals(method);

    PoolKey key = new PoolKey(connectHost, connectPort, https);
    ServerConfig config = exchange.config();
    Pooled upstream = acquire(key, https, config);
    boolean reusable = false;
    boolean retried = false;
    try {
      boolean done = false;
      while (!done) {
        Socket socket = upstream.socket;
        OutputStream out = socket.getOutputStream();
        ByteArrayOutputStream head = new ByteArrayOutputStream(512);
        writeAscii(head, exchange.getRequestMethod() + " " + requestTarget + " HTTP/1.1\r\n");
        writeAscii(head, "Host: " + hostHeader + "\r\n");
        writeAscii(head, "Connection: keep-alive\r\n");
        String[] forwarded = headers(exchange.getRequestHeaders());
        for (int i = 0; i < forwarded.length; i += 2) {
          writeAscii(head, forwarded[i] + ": " + forwarded[i + 1] + "\r\n");
        }
        if (incomingChunked) {
          // the decoded client body has no framing; re-chunk it for the
          // upstream so a chunked upload keeps a bounded memory profile
          writeAscii(head, "Transfer-encoding: chunked\r\n");
        } else if (contentLength != null) {
          // Content-length is not hop-by-hop for the request direction
          writeAscii(head, "Content-length: " + contentLength + "\r\n");
        }
        writeAscii(head, "\r\n");
        // one write for the whole request head: per-line writes cost
        // one syscall and one String->byte[] per header
        head.writeTo(out);

        if (hasRequestBody) {
          try (InputStream requestBody = exchange.getRequestBody()) {
            if (incomingChunked) {
              writeChunkedBody(requestBody, out, config.getConnectionBufferSize());
            } else {
              transfer(requestBody, out, config.getConnectionBufferSize());
            }
          }
        }
        out.flush();
        // the upstream owes a response now, so bound how long it may stay silent
        // on this socket - whether or not a body was forwarded. Only the bodyless
        // forward was ever bounded, which left an upstream that read a whole
        // upload and then went quiet holding this handler thread and the socket
        // indefinitely: the one other bound, request.timeout, defaults to
        // unlimited. It is a per-read idle bound, not a response deadline, so a
        // slow live download is never cut off by it
        socket.setSoTimeout((int) config.getProxyUpstreamResponseTimeout());

        BufferedInputStream in = upstream.input;
        int status;
        try {
          // interim responses are forwarded as interim; only the final
          // status line decides how the body is framed
          boolean interimOnly;
          HeaderMap responseHeaders = exchange.getResponseHeaders();
          HeaderMap preserved = responseHeaders.snapshot();
          do {
            status = readStatus(in, config.getProxyMaxHeaderBlockSize());
            if (status == 101) {
              // an upstream answered with a protocol switch the proxy never
              // forwarded (Upgrade is stripped): 101 is NOT an interim
              // response - forwarding it as one would tell the client the
              // protocol switched and then wait for a final response that
              // never arrives. drop the upstream and fail as a bad gateway.
              logger.log(System.Logger.Level.WARNING, "upstream sent 101 Switching Protocols for a non-upgrade request");
              exchange.getResponseHeaders().setNormalized("Connection", "close");
              exchange.sendResponseHeaders(502, -1);
              return;
            }
            interimOnly = status < 200;
            if (interimOnly) {
              HeaderMap interim = readResponseHeaders(in, config);
              for (String h : hopByHopUnion(interim)) {
                interim.remove(h);
              }
              interim.copyInto(responseHeaders);
              exchange.sendResponseHeaders(status, -1);
              // interim-only headers must not leak into the final response;
              // restore any pre-existing (filter-set) response headers
              responseHeaders.clear();
              preserved.copyInto(responseHeaders);
            }
          } while (interimOnly);
        } catch (EOFException stale) {
          // an upstream may have closed a pooled idle socket while it sat
          // in the pool; replay an idempotent bodyless request once
          if (upstream.fromPool && !hasRequestBody && replayable && !retried) {
            discard(upstream);
            upstream = acquire(key, https, config);
            retried = true;
            continue;
          }
          throw stale;
        }
        HeaderMap responseHeaders = readResponseHeaders(in, config);
        boolean upstreamClose = responseHeaders.containsTokenNormalized("Connection", "close");
        String responseLength = responseHeaders.getFirstNormalized("Content-length");
        boolean chunked = isChunked(responseHeaders);
        responseHeaders.copyInto(exchange.getResponseHeaders());
        for (String h : hopByHopUnion(exchange.getResponseHeaders())) {
          exchange.getResponseHeaders().remove(h);
        }
        // RFC 9110 9.3.2 / 15.3.x: HEAD, 1xx, 204 and 304 never carry a
        // message body. reading one here would block until the response
        // timeout and desync the pooled upstream socket
        boolean noResponseBody = "HEAD".equals(method) || status == 204 || status == 304 || (status >= 100 && status < 200);
        if (noResponseBody) {
          exchange.sendResponseHeaders(status, -1);
          reusable = !upstreamClose;
        } else if (chunked) {
          exchange.sendResponseHeaders(status, 0);
          try (InputStream body = new ChunkedDecoder(in, config.getProxyMaxHeaderBlockSize()); OutputStream os =
              exchange.getResponseBody()) {
            transfer(body, os, config.getConnectionBufferSize());
          }
          reusable = !upstreamClose;
        } else if (responseLength != null) {
          // keeping the upstream socket aligned requires consuming exactly
          // the declared body; forwarding the length also avoids re-chunking
          // the copy. an unparseable or negative length is a broken upstream
          // response, not a server fault: refuse on the IOException channel
          // (reusable stays false, so the pooled socket is discarded) rather
          // than a NumberFormatException/IAE that surfaces as a 500
          long len;
          try {
            len = Long.parseLong(responseLength.trim());
          } catch (NumberFormatException bad) {
            throw new IOException("upstream sent an unparseable Content-Length", bad);
          }
          if (len < 0) {
            throw new IOException("upstream sent a negative Content-Length");
          }
          exchange.sendResponseHeaders(status, len);
          try (OutputStream os = exchange.getResponseBody()) {
            copyFully(in, os, len, config.getConnectionBufferSize());
          }
          // an upstream that sent MORE than its declared length leaves those
          // bytes queued on the socket, where the NEXT pooled request would
          // read them as its response: any bytes readable right now prove the
          // framing was broken, so the socket must not be reused
          if (in.available() > 0) {
            throw new IOException("upstream body exceeded its declared Content-Length");
          }
          reusable = !upstreamClose;
        } else {
          // unframed response: EOF is the only boundary, so the socket
          // cannot be reused
          exchange.sendResponseHeaders(status, 0);
          try (OutputStream os = exchange.getResponseBody()) {
            transfer(in, os, config.getConnectionBufferSize());
          }
        }
        done = true;
      }
    } finally {
      if (reusable) {
        release(key, upstream, config);
      } else {
        discard(upstream);
      }
    }
  }

  /** true when every token of an Upgrade header is the opportunistic h2c offer */
  private static boolean isIgnorableUpgrade(String upgrade) {
    boolean any = false;
    for (String token : upgrade.split(",")) {
      String trimmed = token.trim();
      if (trimmed.isEmpty()) {
        continue;
      }
      if (!"h2c".equalsIgnoreCase(trimmed)) {
        return false;
      }
      any = true;
    }
    return any;
  }

  /**
   * Socket factory used when the configured upstream is an HTTPS origin.
   * @return the socket factory for TLS upstream connections
   */
  protected SocketFactory sslSocketFactory() {
    return SSLSocketFactory.getDefault();
  }

  /**
   * Socket factory used when the configured upstream is a plain origin. Kept
   * beside {@link #sslSocketFactory()} so the socket a forward is dialed on is
   * reachable from a subclass: it is where the server's
   * {@code proxy.tcpNoDelayEnabled} lands, and nothing else on the upstream
   * side can observe that option
   * @return the socket factory for plain upstream connections
   */
  protected SocketFactory upstreamSocketFactory() {
    return SocketFactory.getDefault();
  }

  /**
   * override to check authorization headers. if returning false,
   * the implementation must call exchange.sendResponseHeaders() with the appropriate code.
   * @return true if the CONNECT should proceed, else false
   * @param exchange the CONNECT exchange being authorized
   */
  protected boolean authorizeConnect(HttpExchange exchange) {
    // deny by default: an unauthenticated CONNECT is an open relay
    try {
      exchange.sendResponseHeaders(403, -1);
    } catch (IOException e) {
      logger.log(System.Logger.Level.WARNING, "failed to send 403 for unauthorized CONNECT: " + e);
    }
    return false;
  }

  private static String originForm(URI uri) {
    String path = uri.getRawPath() == null || uri.getRawPath().isEmpty() ? "/" : uri.getRawPath();
    String query = uri.getRawQuery();
    return path + (query == null ? "" : "?" + query);
  }

  private static void writeAscii(OutputStream out, String text) throws IOException {
    out.write(text.getBytes(StandardCharsets.ISO_8859_1));
  }

  private static void writeChunkedBody(InputStream in, OutputStream out, int bufferSize) throws IOException {
    byte[] buffer = new byte[bufferSize];
    int n;
    while ((n = in.read(buffer)) >= 0) {
      if (n == 0) {
        continue;
      }
      writeAscii(out, Integer.toHexString(n) + "\r\n");
      out.write(buffer, 0, n);
      writeAscii(out, "\r\n");
    }
    writeAscii(out, "0\r\n\r\n");
  }

  private static int readStatus(BufferedInputStream in, int maxLine) throws IOException {
    String line = readAsciiLine(in, maxLine);
    if (!line.regionMatches(true, 0, "HTTP/", 0, 5)) {
      throw new IOException("invalid upstream status line: " + line);
    }
    int first = line.indexOf(' ');
    int second = first < 0 ? -1 : line.indexOf(' ', first + 1);
    if (first < 0 || second < 0) {
      throw new IOException("invalid upstream status line: " + line);
    }
    try {
      int status = Integer.parseInt(line, first + 1, second, 10);
      if (status < 100 || status > 599) {
        throw new IOException("invalid upstream status: " + status);
      }
      return status;
    } catch (NumberFormatException e) {
      throw new IOException("invalid upstream status line: " + line, e);
    }
  }

  /**
   * backstop on one upstream response's header block, deliberately wider than any configured
   * inbound ceiling. A single line is bounded by that same block budget: the block total only
   * advances once a line ends, so an endless line has to be stopped on its own, and a second, private
   * 16KB figure both allocated memory nobody configured and refused a legal 40KB Set-Cookie the block
   * budget had room for. The field count is {@code request.maxHeaderCount} and the byte ceiling
   * {@code proxy.maxHeaderBlockSize}, both read from the server that received the request
   */
  private HeaderMap readResponseHeaders(BufferedInputStream in, ServerConfig config) throws IOException {
    HeaderMap headers = new HeaderMap();
    // the front server's own inbound header policy, read from the exchange: one ProxyHandler can be
    // mounted on two servers with different ceilings, and a process-wide snapshot would make the
    // stricter one forward blocks it refuses to accept from its own clients
    int maxFields = config.getRequestMaxHeaderCount();
    int maxBlockBytes = config.getProxyMaxHeaderBlockSize();
    int blockBytes = 0;
    while (true) {
      String line = readAsciiLine(in, maxBlockBytes);
      if (line.isEmpty()) {
        return headers;
      }
      blockBytes += line.length() + 2;
      if (blockBytes > maxBlockBytes) {
        throw new IOException("upstream header block exceeds " + maxBlockBytes + " bytes");
      }
      int colon = line.indexOf(':');
      if (colon > 0) {
        if (headers.size() >= maxFields) {
          throw new IOException("upstream sent more than " + maxFields + " response headers");
        }
        headers.add(line.substring(0, colon).trim(), line.substring(colon + 1).trim());
      }
    }
  }

  private static String readAsciiLine(BufferedInputStream in, int maxLine) throws IOException {
    ByteArrayOutputStream line = new ByteArrayOutputStream(128);
    int c;
    while ((c = in.read()) >= 0 && c != '\n') {
      if (c != '\r') {
        line.write(c);
      }
      // bounded where the byte lands, not before the read: a check ahead of
      // it let maxLine + 1 through and named a bound one byte narrower than
      // the one enforced
      if (line.size() > maxLine) {
        throw new IOException("upstream header line exceeds " + maxLine + " bytes");
      }
    }
    if (c < 0) {
      // EOFException, not plain IOException: the retry below only catches
      // EOFException, so a pooled socket the upstream had already closed
      // failed an idempotent bodyless request instead of replaying it
      throw line.size() == 0 ? new EOFException("unexpected EOF from upstream")
          : new java.io.IOException("truncated header line from upstream");
    }
    return line.toString(StandardCharsets.ISO_8859_1);
  }

  private static boolean isChunked(HeaderMap headers) {
    return headers.containsTokenNormalized("Transfer-encoding", "chunked");
  }

  /** Minimal HTTP/1.1 chunked decoder for upstream responses. */
  private static final class ChunkedDecoder extends InputStream {

    private final BufferedInputStream in;

    /** a chunk size line or a trailer is still one upstream line, so it gets the same bound */
    private final int maxLine;

    private int remaining;

    private boolean done;

    ChunkedDecoder(BufferedInputStream in, int maxLine) {
      this.in = in;
      this.maxLine = maxLine;
    }

    @Override
    public int read() throws IOException {
      byte[] one = new byte[1];
      int n = read(one, 0, 1);
      return n < 0 ? -1 : one[0] & 0xff;
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
      Objects.checkFromIndexSize(off, len, b.length);
      if (len == 0) {
        return 0;
      }
      if (remaining == 0) {
        if (done) {
          return -1;
        }
        nextChunk();
        if (remaining == 0) {
          return -1;
        }
      }
      int n = in.read(b, off, Math.min(len, remaining));
      if (n < 0) {
        throw new IOException("truncated chunked response");
      }
      remaining -= n;
      if (remaining == 0) {
        expectCrlf();
      }
      return n;
    }

    private void nextChunk() throws IOException {
      String line = readAsciiLine(in, maxLine);
      int semicolon = line.indexOf(';');
      String size = (semicolon < 0 ? line : line.substring(0, semicolon)).trim();
      try {
        remaining = Integer.parseInt(size, 16);
      } catch (NumberFormatException e) {
        throw new IOException("invalid chunk size: " + line, e);
      }
      if (remaining < 0) {
        // parseInt accepts a sign: "-1" decodes to a negative length that
        // would reach read(b, off, negative) as an IndexOutOfBounds - a
        // malformed upstream response, refused on the IOException channel
        throw new IOException("negative chunk size: " + line);
      }
      if (remaining == 0) {
        done = true;
        while (!readAsciiLine(in, maxLine).isEmpty()) {
          // trailers are intentionally dropped: this server has no
          // response-trailer emit API, and buffering the body only to
          // promote them would add latency and memory to every proxy call
        }
      }
    }

    private void expectCrlf() throws IOException {
      int cr = in.read();
      int lf = in.read();
      if (cr != '\r' || lf != '\n') {
        throw new IOException("malformed chunk boundary");
      }
    }

  }

  /**
   * drive both tunnel directions to completion: closing the whole remote socket
   * on EITHER direction's EOF truncates the upstream response still in flight, so
   * a client half-close (TLS-over-CONNECT close_notify flows, HTTP/1.0-style
   * clients) loses data, and returning from handle() as soon as the
   * client-to-upstream direction ends lets the
   * connection loop's post-exchange close kill the still-streaming
   * upstream-to-client pump.
   * <p>
   * the client-to-upstream direction runs inline and mirrors the client's
   * (half-)close with a {@code shutdownOutput} toward the upstream instead
   * of a full close; the upstream-to-client direction runs on the executor.
   * handle() blocks here until BOTH directions ended, so the connection
   * loop's close (with its RST-prevention input drain) is the one that
   * delivers EOF to the client - closing the response body from the pump
   * would bypass that drain and could purge undelivered bytes with an RST.
   * <p>
   * bounded drain: an unbounded await lets a
   * silent upstream park the tunnel forever - the client half-closes, the
   * upstream neither answers nor closes, and the handler VT + executor VT
   * + fd sit there permanently (the idle cleaner exempts handed-off
   * tunnels, so nothing else reclaims them). once the CLIENT direction
   * ends, a watchdog bounds the remaining drain: after a full silent
   * interval with no tunnel progress the upstream socket is closed (the
   * close unblocks a pump already parked in a read - a mid-read
   * setSoTimeout is NOT picked up by the JDK's NIO socket). the watchdog
   * bounds SILENCE, not duration: any progress resets the window, so a
   * slowly streaming response survives. a quiet tunnel BEFORE the client's
   * half-close stays unbounded by design (the idle-connection cap owns it)
   */
  private void pumpBothDirections(com.beeico.bixi.api.HttpExchange exchange, Socket s, java.util.concurrent.Executor executor) {
    var done = new java.util.concurrent.CountDownLatch(2);
    // the last tunnel progress timestamp: every pump read/write advances it,
    // the drain watchdog compares against it
    var lastProgress = new java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis());
    Runnable progress = () -> lastProgress.set(System.currentTimeMillis());
    try {
      executor.execute(() -> {
        try {
          transfer(s.getInputStream(), exchange.getResponseBody(), progress, exchange.config().getConnectionBufferSize());
        } catch (IOException ex) {
          logger.log(System.Logger.Level.DEBUG, "tunnel upstream->client ended: " + ex);
        } finally {
          done.countDown();
        }
      });
    } catch (java.util.concurrent.RejectedExecutionException rejected) {
      // the executor is shutting down: the pump will never run, and the
      // latch owns two directions. without this compensation done.await()
      // parks the handler VT - and the tunnel fd with it - forever, past
      // even the watchdog (which closes the socket, not the latch)
      done.countDown();
    }
    try {
      transfer(exchange.getRequestBody(), s.getOutputStream(), progress, exchange.config().getConnectionBufferSize());
    } catch (IOException ex) {
      logger.log(System.Logger.Level.DEBUG, "tunnel client->upstream ended: " + ex);
    } finally {
      // the client finished sending: mirror the half-close toward the
      // upstream - a full close here RSTs the still-streaming response
      // direction
      try {
        s.shutdownOutput();
      } catch (IOException ignored) {
        // the upstream socket already failed: nothing to mirror
      }
      // bound the remaining drain (see the method comment)
      watchDrain(done, lastProgress, s, exchange.config().getProxyTunnelSilenceDuration());
      done.countDown();
    }
    try {
      done.await();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    closeQuietly(s);
  }

  /** the drain watchdog: one daemon thread, shared by every tunnel */
  private static final java.util.concurrent.ScheduledExecutorService TUNNEL_WATCHDOG =
      java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "beeico-bixi-proxy-drain");
        t.setDaemon(true);
        return t;
      });

  /**
   * wake every silent interval while the drain is still running; if no
   * progress happened since the last wake, close the upstream socket -
   * closing is the only reliable way to unblock a pump already parked in a
   * read. progress (a slowly streaming response) reschedules the check
   */
  private void watchDrain(java.util.concurrent.CountDownLatch done, java.util.concurrent.atomic.AtomicLong lastProgress,
      Socket s, long silenceMillis) {
    TUNNEL_WATCHDOG.schedule(() -> {
      if (done.getCount() == 0) {
        return; // the drain finished: nothing to bound
      }
      if (System.currentTimeMillis() - lastProgress.get() >= silenceMillis) {
        closeQuietly(s);
        return;
      }
      watchDrain(done, lastProgress, s, silenceMillis);
    }, silenceMillis, java.util.concurrent.TimeUnit.MILLISECONDS);
  }

  private record PoolKey(String host, int port, boolean tls) {}

  /** one upstream socket plus the buffered reader bound to it */
  private static final class Pooled {

    final Socket socket;

    final BufferedInputStream input;

    boolean fromPool;

    long lastUsed;

    Pooled(Socket socket, int bufferSize) throws IOException {
      this.socket = socket;
      this.input = new BufferedInputStream(socket.getInputStream(), bufferSize);
    }

  }

  private Pooled acquire(PoolKey key, boolean tls, ServerConfig config) throws IOException {
    long now = System.currentTimeMillis();
    long retention = config.getProxyIdleRetentionDuration();
    synchronized (pool) {
      ArrayDeque<Pooled> queue = pool.get(key);
      while (queue != null && !queue.isEmpty()) {
        Pooled pooled = queue.pollLast();
        if (now - pooled.lastUsed <= retention && pooled.socket.isConnected() && !pooled.socket.isClosed()) {
          // the pool is keyed by upstream target, not by the server that opened the socket, and one
          // handler registered on two servers shares one pool: this socket carries the TCP_NODELAY
          // whichever config created it. That option changes what goes on the wire, so the borrowing
          // server's own setting is applied rather than inherited
          try {
            pooled.socket.setTcpNoDelay(config.getProxyTcpNoDelayEnabled());
            pooled.fromPool = true;
            return pooled;
          } catch (java.net.SocketException e) {
            // a socket that will not take the option is not a socket to send this
            // request on: drop it and look at the next pooled entry
            closeQuietly(pooled.socket);
            continue;
          }
        }
        closeQuietly(pooled.socket);
      }
    }
    return dial(key, tls, config);
  }

  /** open a fresh upstream socket, delegating TLS upstreams to {@link #dialTls}. */
  private Pooled dial(PoolKey key, boolean tls, ServerConfig config) throws IOException {
    SocketFactory sslFactory = tls ? sslSocketFactory() : null;
    if (sslFactory instanceof SSLSocketFactory sslSocketFactory) {
      return dialTls(key, sslSocketFactory, config);
    }
    // plain upstream, or a legacy custom factory that only produces sockets
    SocketFactory factory = tls ? sslFactory : upstreamSocketFactory();
    Socket socket = factory.createSocket();
    try {
      socket.setTcpNoDelay(config.getProxyTcpNoDelayEnabled());
      socket.connect(new InetSocketAddress(key.host(), key.port()), (int) config.getProxyConnectTimeout());
      return new Pooled(socket, config.getConnectionBufferSize());
    } catch (IOException | RuntimeException e) {
      closeQuietly(socket);
      throw e;
    }
  }

  /**
   * open a TLS upstream: a plain TCP socket first, then wrapped with the peer
   * host/port so SNI and hostname verification have the configured authority
   * (creating an unbound SSLSocket instead silently skips both), with the
   * handshake bounded by {@code ssl.handshakeTimeout}.
   */
  private Pooled dialTls(PoolKey key, SSLSocketFactory sslSocketFactory, ServerConfig config) throws IOException {
    Socket raw = upstreamSocketFactory().createSocket();
    try {
      raw.setTcpNoDelay(config.getProxyTcpNoDelayEnabled());
      raw.connect(new InetSocketAddress(key.host(), key.port()), (int) config.getProxyConnectTimeout());
      SSLSocket ssl = (SSLSocket) sslSocketFactory.createSocket(raw, key.host(), key.port(), true);
      SSLParameters params = ssl.getSSLParameters();
      // fail the handshake when the certificate does not match the configured
      // upstream host: without this any certificate chained to a trusted CA
      // is accepted for any host
      params.setEndpointIdentificationAlgorithm("HTTPS");
      try {
        params.setServerNames(List.of(new SNIHostName(key.host())));
      } catch (IllegalArgumentException ipLiteral) {
        // RFC 6066: SNI must not carry an IP literal; hostname verification
        // still runs through endpoint identification above
      }
      ssl.setSSLParameters(params);
      long timeout = config.getSslHandshakeTimeout();
      ssl.setSoTimeout((int) Math.min(Math.max(timeout, 1L), Integer.MAX_VALUE));
      ssl.startHandshake();
      // a pooled socket waits without a read deadline
      ssl.setSoTimeout(0);
      return new Pooled(ssl, config.getConnectionBufferSize());
    } catch (IOException | RuntimeException e) {
      closeQuietly(raw);
      throw e;
    }
  }

  private void release(PoolKey key, Pooled pooled, ServerConfig config) {
    if (pooled.socket.isClosed()) {
      return;
    }
    try {
      // a pooled socket waits without a read deadline; the next borrow
      // restores the response timeout before it is used
      pooled.socket.setSoTimeout(0);
    } catch (IOException e) {
      closeQuietly(pooled.socket);
      return;
    }
    pooled.lastUsed = System.currentTimeMillis();
    pooled.fromPool = true;
    synchronized (pool) {
      if (!pool.containsKey(key) && pool.size() >= config.getProxyMaxIdleHostCount()) {
        // evict only the least-recently-used target instead of dropping the
        // whole pool (which flushed every live keep-alive socket)
        PoolKey oldestKey = null;
        long oldest = Long.MAX_VALUE;
        for (var entry : pool.entrySet()) {
          ArrayDeque<Pooled> q = entry.getValue();
          long t = q.isEmpty() ? 0 : q.peekFirst().lastUsed;
          if (oldestKey == null || t < oldest) {
            oldest = t;
            oldestKey = entry.getKey();
          }
        }
        if (oldestKey != null) {
          ArrayDeque<Pooled> removed = pool.remove(oldestKey);
          if (removed != null) {
            while (!removed.isEmpty()) {
              closeQuietly(removed.pollFirst().socket);
            }
          }
        }
      }
      ArrayDeque<Pooled> queue = pool.computeIfAbsent(key, k -> new ArrayDeque<>());
      while (queue.size() >= config.getProxyMaxIdlePerHostCount()) {
        closeQuietly(queue.pollFirst().socket);
      }
      queue.addLast(pooled);
    }
  }

  private void discard(Pooled pooled) {
    if (pooled != null) {
      closeQuietly(pooled.socket);
    }
  }

  @Override
  public int reclaimIdle(ServerConfig config) {
    return sweepIdle(config.getProxyIdleRetentionDuration());
  }

  /**
   * expire pooled upstream sockets that went quiet for longer than the TTL and
   * drop the target keys left empty. the TTL was only ever compared inside
   * {@link #acquire}, so a target that stopped receiving traffic kept its
   * sockets - and the file descriptors behind them - indefinitely: the sweep a
   * dormant pool needs is the one nothing ever calls it for. Entries are
   * appended on release with the release timestamp, so each deque is ordered
   * oldest-first and the scan can stop at the first live entry.
   * @param ttlMillis close the entries quiet for longer than this
   * @return how many sockets were closed
   */
  int sweepIdle(long ttlMillis) {
    long now = System.currentTimeMillis();
    int closed = 0;
    synchronized (pool) {
      for (var keys = pool.keySet().iterator(); keys.hasNext();) {
        ArrayDeque<Pooled> queue = pool.get(keys.next());
        while (!queue.isEmpty()) {
          Pooled head = queue.peekFirst();
          if (head.lastUsed + ttlMillis > now) {
            break;
          }
          queue.pollFirst();
          closeQuietly(head.socket);
          closed++;
        }
        if (queue.isEmpty()) {
          keys.remove();
        }
      }
    }
    return closed;
  }

  /**
   * how many upstream sockets the pool currently holds. a read-only seam so
   * ProxyIdleSweepTest can wait for a release to land in the pool instead of
   * guessing a settle window (a non-destructive probe is the only way to tell
   * "pooled" from "not yet pooled")
   */
  int idlePoolSize() {
    int size = 0;
    synchronized (pool) {
      for (ArrayDeque<Pooled> queue : pool.values()) {
        size += queue.size();
      }
    }
    return size;
  }

  /**
   * how many target keys the pool still carries. empty keys are not free: the
   * {@code proxy.maxIdleHostCount} budget is counted in keys, so a stale one
   * displaces the least-recently-used target on the next release
   */
  int idleTargetKeys() {
    synchronized (pool) {
      return pool.size();
    }
  }

  private static void closeQuietly(Socket s) {
    try {
      s.close();
    } catch (IOException ignored) {}
  }

  private static void transfer(InputStream in, OutputStream out, int bufferSize) throws IOException {
    transfer(in, out, null, bufferSize);
  }

  /** copy exactly {@code length} bytes so a keep-alive upstream stays framed */
  private static void copyFully(InputStream in, OutputStream out, long length, int bufferSize) throws IOException {
    byte[] buffer = new byte[bufferSize];
    long remaining = length;
    while (remaining > 0) {
      int n = in.read(buffer, 0, (int) Math.min(buffer.length, remaining));
      if (n < 0) {
        throw new IOException("truncated upstream response: expected " + length + " bytes");
      }
      out.write(buffer, 0, n);
      remaining -= n;
    }
  }

  /** a tunneled copy; {@code progress} (when non-null) marks each read+write as tunnel progress */
  private static void transfer(InputStream in, OutputStream out, Runnable progress, int bufferSize) throws IOException {
    Objects.requireNonNull(out, "out");
    byte[] buffer = new byte[bufferSize];
    int read;
    while ((read = in.read(buffer, 0, bufferSize)) >= 0) {
      out.write(buffer, 0, read);
      out.flush();
      if (progress != null) {
        progress.run();
      }
    }
  }

  /**
   * hop-by-hop headers that must not be forwarded in either direction (RFC 7230 6.1).
   * CONTENT-LENGTH is not hop-by-hop, but is stripped from the copied headers
   * here: framing is re-declared through sendResponseHeaders (fixed length when
   * the upstream supplied one, chunked otherwise), so copying it as well would
   * produce two conflicting length declarations
   */
  private static final Set<String> HOP_BY_HOP_HEADERS = Set.of("Connection", "Content-length", "Keep-alive",
      "Proxy-authenticate", "Proxy-authorization", "Proxy-connection", "Te", "Trailer", "Transfer-encoding", "Upgrade");

  private static final Set<String> restrictedHeaders =
      Set.of("Connection", "Host", "Upgrade", "Transfer-encoding", "Te", "Trailer", "Keep-alive", "Proxy-authorization",
          // never forwarded: an interim 100 response would otherwise desync
          // the raw upstream socket
          "Expect");

  private static String[] headers(HeaderMap headers) {
    // hop-by-hop: the static set plus the headers the request's own
    // Connection header named - they must not be forwarded (RFC 7230 6.1)
    Set<String> hopByHop = hopByHopUnion(headers);
    int slots = 0;
    for (int s = headers.nextEntry(0); s >= 0; s = headers.nextEntry(s + 1)) {
      Object raw = headers.rawValueAt(s);
      slots += raw instanceof List<?> values ? values.size() * 2 : 2;
    }
    String[] copy = new String[slots];
    int n = 0;
    for (int s = headers.nextEntry(0); s >= 0; s = headers.nextEntry(s + 1)) {
      String key = headers.keyAt(s);
      if (restrictedHeaders.contains(key) || hopByHop.contains(key)) {
        continue;
      }
      Object raw = headers.rawValueAt(s);
      if (raw instanceof String single) {
        copy[n++] = key;
        copy[n++] = single;
      } else if (raw instanceof List<?> values) {
        for (Object value : values) {
          copy[n++] = key;
          copy[n++] = (String) value;
        }
      }
    }
    return n == copy.length ? copy : Arrays.copyOf(copy, n);
  }

  /**
   * the static hop-by-hop set plus the headers NAMED IN the Connection
   * header (RFC 7230 6.1: those are hop-by-hop too). shared by the request
   * filter and the response strip so the two sides cannot drift
   */
  private static Set<String> hopByHopUnion(HeaderMap headers) {
    if (!headers.containsNormalized("Connection")) {
      return HOP_BY_HOP_HEADERS;
    }
    Set<String> union = new java.util.HashSet<>(HOP_BY_HOP_HEADERS);
    headers.forEachRawValue("Connection", value -> forEachToken(value, (v, start, end) -> {
      if (end > start && !setContainsToken(HOP_BY_HOP_HEADERS, v, start, end)) {
        union.add(HeaderMap.normalize(v.substring(start, end)));
      }
    }));
    return union;
  }

  private static boolean setContainsToken(Set<String> set, String value, int start, int end) {
    int len = end - start;
    for (String candidate : set) {
      if (candidate.length() == len && value.regionMatches(true, start, candidate, 0, len)) {
        return true;
      }
    }
    return false;
  }

  @FunctionalInterface
  private interface TokenConsumer {

    void accept(String value, int start, int end);

  }

  private static void forEachToken(String value, TokenConsumer action) {
    int i = 0;
    int n = value.length();
    while (i < n) {
      while (i < n && (value.charAt(i) == ' ' || value.charAt(i) == '\t')) {
        i++;
      }
      int start = i;
      while (i < n && value.charAt(i) != ',') {
        i++;
      }
      int end = i;
      while (end > start && (value.charAt(end - 1) == ' ' || value.charAt(end - 1) == '\t')) {
        end--;
      }
      action.accept(value, start, end);
      if (i < n) {
        i++;
      }
    }
  }

  private static String stripBrackets(String host) {
    if (host != null && host.length() >= 2 && host.charAt(0) == '[' && host.charAt(host.length() - 1) == ']') {
      return host.substring(1, host.length() - 1);
    }
    return host;
  }

  /**
   * Selects the upstream target for a request.
   * The default forwards to the configured proxy; override to route per request.
   * @param exchange the request being proxied
   * @return the upstream target, or empty to handle the request locally
   */
  protected Optional<HostPort> proxyTo(HttpExchange exchange) {
    return defaultProxy;
  }

}
