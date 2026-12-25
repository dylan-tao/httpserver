/*
 * Copyright (c) 2005, 2023, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * This code is free software; you can redistribute it and/or modify it
 * under the terms of the GNU General Public License version 2 only, as
 * published by the Free Software Foundation.  Oracle designates this
 * particular file as subject to the "Classpath" exception as provided
 * by Oracle in the LICENSE file that accompanied this code.
 *
 * This code is distributed in the hope that it will be useful, but WITHOUT
 * ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or
 * FITNESS FOR A PARTICULAR PURPOSE.  See the GNU General Public License
 * version 2 for more details (a copy is included in the LICENSE file that
 * accompanied this code).
 *
 * You should have received a copy of the GNU General Public License version
 * 2 along with this work; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin St, Fifth Floor, Boston, MA 02110-1301 USA.
 *
 * Please contact Oracle, 500 Oracle Parkway, Redwood Shores, CA 94065 USA
 * or visit www.oracle.com if you need additional information or have any
 * questions.
 */

package com.beeico.bixi;

import com.beeico.bixi.api.AbstractResponseBody;
import com.beeico.bixi.api.AttributeStore;
import com.beeico.bixi.api.HeaderMap;
import com.beeico.bixi.api.HttpPrincipal;
import com.beeico.bixi.api.HttpsExchange;
import com.beeico.bixi.api.RequestBody;
import com.beeico.bixi.api.RequestTarget;
import com.beeico.bixi.api.ResponseBody;
import com.beeico.bixi.api.ServerConfig;
import com.beeico.bixi.internal.ExchangeBundle;

import javax.net.ssl.SSLSession;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.net.InetSocketAddress;
import java.net.StandardSocketOptions;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.UnaryOperator;

/** ExchangeImpl. */
class ExchangeImpl implements HttpsExchange, TunnelAwareExchange {

  /** CONTENT_LENGTH. */
  private static final String CONTENT_LENGTH = "Content-length";

  /** reqHdrs. */
  HeaderMap reqHdrs;

  /** rspHdrs. */
  HeaderMap rspHdrs;

  /** req. */
  HttpRequestParser req;

  /** method. */
  String method;

  /** state. */
  private final ExchangeBundle state;

  /** connection. */
  HttpConnection connection;

  /** reqContentLen. */
  long reqContentLen;

  /** raw streams which access the socket directly */
  InputStream ris;

  /** ros. */
  OutputStream ros;

  /** close the underlying connection when this exchange finished */
  boolean close;

  /** the Date header value this exchange set (see sendResponseHeaders) */
  private String frameworkDate;

  /**
   * the clock snapshot captured with the framework Date header: keeps
   * the string and the encoded bytes in the same generation
   */
  private DateHeaderCache.ClockValue frameworkClock;

  /** AtomicBoolean. */
  private final AtomicBoolean closed = new AtomicBoolean();

  /** http10. */
  boolean http10;

  /** HEAD. */
  private static final String HEAD = "HEAD";

  /** CONNECT. */
  private static final String CONNECT = "CONNECT";

  /**
   * streams which take care of the HTTP protocol framing
   * and are passed up to higher layers
   */
  InputStream uis;

  /** uos. */
  OutputStream uos;

  /** uisOrig. */
  AbstractFramedInputStream uisOrig; // uis may have be a user supplied wrapper

  /** uosOrig. */
  PlaceholderOutputStream uosOrig;

  /** responseBody. */
  private ResponseBody responseBody;

  /** requestBody. */
  private RequestBody requestBody;

  /** Stream identity the cached {@link #requestBody} was built for; h1 may swap it on upgrade. */
  private InputStream requestBodyStream;

  /** true after response headers sent */
  volatile boolean sentHeaders;

  /** exchange-scoped sendfile claim used only by the h1 ResponseBody implementation */
  private Path sendfilePath;

  /** rcode. */
  int rcode = -1;

  /** bodyWrappers. */
  private List<UnaryOperator<OutputStream>> bodyWrappers;

  /** principal. */
  HttpPrincipal principal;

  /** connectionUpgraded. */
  boolean connectionUpgraded;

  void setSendfilePath(final Path file) { sendfilePath = file; }

  Path claimSendfilePath() {
    final Path claimed = sendfilePath;
    sendfilePath = null;
    return claimed;
  }

  ExchangeImpl(final String m, final RequestTarget target, final HttpRequestParser req, final long len,
      final HttpConnection connection) {
    this.req = req;
    // ownership swap: the parse table becomes request-owned and the
    // connection installs a fresh table for the next request. no per-request
    // header copy, retained references stay valid
    this.reqHdrs = req.detachHeaders();
    // OpenAddressingTable-backed response headers: one flat representation,
    // borrowed from this connection's pool when opted in (and sized from
    // the previous response's hint when not) so keep-alive responses do
    // not allocate a table + two arrays each time
    this.rspHdrs = connection.borrowResponseHeaders();
    this.method = m;
    this.state = new ExchangeBundle(target, this.reqHdrs, this.rspHdrs);
    this.connection = connection;
    this.reqContentLen = len;
    /* ros only used for headers, body written directly to stream */
    this.ros = req.outputStream();
    this.ris = req.inputStream();
  }

  @Override
  public HeaderMap getRequestHeaders() { return state.requestHeaders(); }

  @Override
  public HeaderMap getResponseHeaders() { return state.responseHeaders(); }

  @Override
  public RequestTarget target() {
    return state.target();
  }

  @Override
  public String getRequestMethod() { return method; }

  @Override
  public HttpContextImpl getHttpContext() { return connection.getHttpContext(); }

  private boolean isConnectRequest() { return CONNECT.equals(getRequestMethod()); }

  @Override
  public boolean isTunnelHandedOff() { return connection != null && connection.lifecycle().isStreamsHandedOff(); }

  boolean isClosed() { return closed.get(); }

  @Override
  public void close() {
    if (!closed.compareAndSet(false, true)) {
      return;
    }

    /*
     * close the underlying connection if,
     * a) the streams not set up yet, no response can be sent, or
     * b) if the wrapper output stream is not set up, or
     * c) if the close of the input/output streams fails
     */
    try {
      if (uisOrig == null || uos == null) {
        connection.close();
        return;
      }
      if (!uosOrig.isWrapped()) {
        connection.close();
        return;
      }
      // flush/close the response first: the response stream's close drains
      // the request body itself, and draining before flushing delayed error
      // responses until a slow request upload finished or timed out
      uos.close();
      if (!uisOrig.isClosed()) {
        uisOrig.close();
      }
    } catch (IOException e) {
      connection.close();
    } finally {
      connection.observeResponseHeaderCount(rspHdrs.size());
      // opt-in: request headers may be reused only when the deployment
      // opts in, i.e. promises no handler retains getRequestHeaders()
      req.recycleRequestHeaders(reqHdrs);
      connection.recycleResponseHeaders(rspHdrs);
      connection.returnPlaceholder(uosOrig);
    }
  }

  @Override
  public InputStream getRequestBody() {
    if (connectionUpgraded && uis != null && uis != ris) {
      // the 101 just switched the connection to a tunnel: the framed
      // stream cached before the upgrade (ServerImpl pre-reads the
      // body) must not be handed to the upgraded protocol. deciding
      // the handoff from the request headers ALONE was wrong: the JDK
      // HttpClient sends "Connection: Upgrade, HTTP2-Settings" +
      // "Upgrade: h2c" on EVERY h1 request (an h2c upgrade attempt
      // this server never completes - prior-knowledge only), so those
      // ordinary requests got the raw unframed socket stream (an auth
      // 401 hung reading it). the handoff now keys on the ACTUAL
      // upgrade having happened
      uis = ris;
      uisOrig = null;
    }
    if (uis != null) {
      return uis;
    }
    if (connectionUpgraded || isConnectRequest()) {
      // connection cannot be re-used
      uis = ris;
    } else if (reqContentLen == -1L) {
      uisOrig = new ChunkedInputStream(this, ris);
      uis = uisOrig;
    } else {
      uisOrig = new FixedLengthInputStream(this, ris, reqContentLen);
      uis = uisOrig;
    }
    return uis;
  }

  @Override
  public RequestBody requestBody() {
    final InputStream in = getRequestBody();
    RequestBody body = requestBody;
    if (body == null || requestBodyStream != in) {
      body = requestBody = RequestBody.of(in, reqContentLen);
      requestBodyStream = in;
    }
    return body;
  }

  AbstractFramedInputStream getOriginalInputStream() { return uisOrig; }

  /**
   * drain and close the request stream so the connection can be reused.
   * the original stream is null for upgrade/CONNECT requests (the request
   * body is the raw stream): nothing to drain, and dereferencing it would
   * tear down the connection after a perfectly good response
   */
  void drainOriginalInputStream() {
    final AbstractFramedInputStream is = getOriginalInputStream();
    if (is != null && !is.isClosed()) {
      try {
        is.close();
      } catch (IOException e) {
        getServerImpl().getLogger().log(Level.DEBUG, "error draining request stream", e);
      }
    }
  }

  @Override
  public int getResponseCode() { return rcode; }

  @Override
  public OutputStream getResponseBody() {
    if (uos == null) {
      uosOrig = connection.borrowPlaceholder();
      uos = uosOrig;
    }
    return uos;
  }

  /*
   * returns the place holder stream, which is the stream
   * returned from the 1st call to getResponseBody()
   * The "real" ouputstream is then placed inside this
   */
  PlaceholderOutputStream getPlaceholderResponseBody() {
    getResponseBody();
    return uosOrig;
  }

  @Override
  public ResponseBody responseBody() {
    ResponseBody body = responseBody;
    if (body == null) {
      body = responseBody = new Http1ResponseBody();
    }
    return body;
  }

  /** Http1ResponseBody. */
  private final class Http1ResponseBody extends AbstractResponseBody {

    @Override
    protected int currentStatus() {
      return rcode;
    }

    @Override
    protected void commit(final int status, final long contentLength) throws IOException {
      commitResponse(status, contentLength);
    }

    @Override
    protected OutputStream outputStream() {
      return getResponseBody();
    }

    @Override
    protected boolean headRequest() {
      return isHeadRequest();
    }

    private boolean isHeadRequest() { return HEAD.equals(getRequestMethod()); }

    @Override
    public ResponseBody streamed() throws IOException {
      // length 0 commits as chunked framing (or connection-close framing
      // on HTTP/1.0), not a silent Content-length: 0 - matches the h2
      // DATA-frame semantics and the "h1 may use chunked framing" contract
      commit(status(), 0);
      return this;
    }

    @Override
    public void sendFile(final Path file) throws IOException {
      final long len = Files.size(file);
      if (len == 0) {
        // an empty file has a KNOWN length of zero: advertise Content-length: 0
        // instead of the contentLen==0 chunked convention, so GET and HEAD
        // answer the same bytes (h1 HEAD needs the header set explicitly)
        getResponseHeaders().setNormalized(CONTENT_LENGTH, "0");
        commit(status(), -1);
        return;
      }
      setSendfilePath(file);
      commit(status(), len);
      try {
        if (claimSendfilePath() != null && !headRequest()) {
          transferFile(file);
        }
      } catch (IOException | RuntimeException e) {
        // the body was only partially streamed: never reuse this connection
        close = true;
        throw e;
      }
      // sendFile owns the entire body - the kernel transfer itself runs on
      // close - and h1 has no framework-side exchange close, so leaving it
      // open would put a Content-length on the wire with no bytes behind it.
      // super.: the outer exchange has a close() too, and the response body
      // one is the only correct target here
      super.close();
    }

  }

  // hard-coded formatting for Date header, rather than using slower DateFormatter

  @Override
  public void sendResponseHeaders(final int rCode, final long contentLen) throws IOException {
    responseBody().status(rCode).length(contentLen);
  }

  void commitResponse(int rCode, long contentLen) throws IOException {
    if (sentHeaders) {
      throw new IOException("headers already sent");
    }
    final long requestedContentLen = contentLen;
    final ResponseHeadPlan plan = ResponseHeadPlan.of(rCode, contentLen, getRequestMethod(), getProtocol());
    rCode = plan.status;
    contentLen = plan.contentLength;
    this.rcode = rCode;
    final PlaceholderOutputStream o = getPlaceholderResponseBody();
    // the status line is written as part of writeHeaders' single buffer:
    // if header validation fails nothing reaches the stream, so a
    // handler that catches and retries cannot emit a double status line
    boolean noContentToSend = false; // assume there is content
    boolean noContentLengthHeader = false; // must not be sent if set

    final Integer bufferSize = this.getAttribute(ExchangeAttributeKeys.SOCKET_WRITE_BUFFER);
    if (bufferSize != null) {
      getConnection().getSocket().setOption(StandardSocketOptions.SO_SNDBUF, bufferSize);
    }

    boolean flush = false;

    /* check for response type that is not allowed to send a body */
    final boolean informational = plan.informational;

    final Logger logger = getServerImpl().getLogger();
    if (informational) {
      if (rCode == 101) {
        logger.log(Level.DEBUG, () -> "switching protocols");
        if (requestedContentLen != 0) {
          final String msg = "sendResponseHeaders: rCode = " + rCode + ": forcing contentLen = 0";
          logger.log(Level.WARNING, msg);
          contentLen = 0;
        }
        connectionUpgraded = true;
      }
      noContentLengthHeader = true; // the Content-length header must not be set for interim responses as they cannot have a body
    } else if (rCode == 204 || rCode == 205 || rCode == 304) {
      if (requestedContentLen != -1) {
        final String msg = "sendResponseHeaders: rCode = " + rCode + ": forcing contentLen = -1";
        logger.log(Level.WARNING, msg);
      }
      contentLen = -1;
      noContentLengthHeader = true;
    }

    if (!informational) {
      // keep the reference: writeHeaders compares against it to use the
      // cached pre-encoded Date bytes (identity comparison is safe
      // because BOTH sides go through this single assignment)
      // ONE snapshot: reading the string here and the bytes again in
      // writeHeaders is two volatile reads that could
      // straddle a second rollover and pair different generations
      frameworkClock = DateHeaderCache.snapshot();
      frameworkDate = frameworkClock.dateAndTime();
      rspHdrs.setNormalized("Date", frameworkDate);
    }

    if (plan.head || rCode == 304) {
      // a HEAD response headers must describe the body a GET would have
      // returned: when the handler passed a known length and did not set
      // Content-length itself, mirror it (the 304 branch stays header-free;
      // 204/205 are cleared below)
      if (plan.head && rCode != 304 && requestedContentLen > 0 && !rspHdrs.containsNormalized(CONTENT_LENGTH)) {
        rspHdrs.setNormalized(CONTENT_LENGTH, ResponseHeadCache.contentLengthString(requestedContentLen));
      }
      noContentToSend = true;
      contentLen = 0;
      bindResponseBody(o, new FixedLengthOutputStream(this, ros, contentLen));
    } else if (informational && !connectionUpgraded) {
      // don't want to set the stream for 1xx responses, except 101, the handler must call sendResponseHeaders again with the final code
      flush = true;
    } else if (connectionUpgraded || (plan.connect && rCode >= 200 && rCode < 300)) {
      // only a successful CONNECT (2xx) actually switches this connection
      // into a tunnel. A rejected CONNECT (403/502/...) is an ordinary
      // response whose doFilter finishes promptly; treating it as a
      // tunnel would exempt its inRequest from noConnectionBusy and
      // subtract it from the active count in fullyIdle() while the error
      // body is still being written.
      bindResponseBody(o, ros);
      close = true;
      flush = true;
      // the raw streams now belong to the upgrade/tunnel code: reads
      // and writes may come from different threads, so the
      // connection's pre-read flush hook must stand down
      connection.handOffStreams();
    } else { /* standard response with possible response data */
      if (contentLen == 0) {
        if (http10) {
          bindResponseBody(o, new CloseDelimitedOutputStream(this, ros));
          close = true;
        } else {
          // the framework owns framing: a handler-set Content-length
          // next to our chunked framing is a CL/TE conflict
          rspHdrs.removeNormalized(CONTENT_LENGTH);
          rspHdrs.setNormalized("Transfer-encoding", "chunked");
          bindResponseBody(o, new ChunkedOutputStream(this, ros));
        }
      } else {
        if (contentLen == -1) {
          noContentToSend = true;
          contentLen = 0;
        }
        // the framework owns framing: a handler-set Transfer-encoding
        // next to our Content-length is a CL/TE conflict
        rspHdrs.removeNormalized("Transfer-encoding");
        if (!noContentLengthHeader) {
          rspHdrs.setNormalized(CONTENT_LENGTH, ResponseHeadCache.contentLengthString(contentLen));
        }
        // the sendfile attribute swaps the body stream for a
        // library-managed file transfer (kernel zero-copy on plain h1)
        final SendfileOutputStream sendfile = SendfileOutputStream.create(this, ros, contentLen);
        if (sendfile != null) {
          bindResponseBody(o, sendfile);
        } else {
          bindResponseBody(o, new FixedLengthOutputStream(this, ros, contentLen));
        }
      }
    }

    // A custom handler can request that the connection be
    // closed after the exchange by supplying Connection: close
    // to the response header. Nothing to do if the exchange is
    // already set up to be closed.
    if (!close && rspHdrs.containsTokenNormalized("Connection", "close")) {
      logger.log(Level.DEBUG, "Connection: close requested by handler");
      close = true;
    }
    // body-less responses own their framing: RFC 9110 8.6 forbids
    // Content-Length on 1xx/204/205, and Transfer-encoding is always
    // meaningless there - a handler setting either must not win
    if (plan.informational || rCode == 204 || rCode == 205 || rCode == 304) {
      plan.removeBodylessFramingHeaders(rspHdrs);
    }

    writeHeaders(ResponseHeadCache.statusLineBytes(rCode), rspHdrs, ros);
    sentHeaders = !informational;
    if (logger.isLoggable(Level.TRACE)) {
      logger.log(Level.TRACE,
          "sendResponseHeaders(), code=" + rCode + ", noContentToSend=" + noContentToSend + ", contentLen=" + contentLen);
    }
    if (flush) {
      ros.flush();
    }
    if (noContentToSend) {
      close();
    }
    getServerImpl().logReply(rCode, req.requestLine(), null);
  }

  void writeHeaders(final byte[] statusLine, final HeaderMap map, final OutputStream os) throws IOException {
    // assemble the status line and the whole head into ONE buffer and
    // write it once: a per-header 4-write pattern costs ~18 virtual
    // calls and ~9 byte[] allocations per response. ISO-8859-1 encodes
    // one byte per char, so the char counts size the buffer exactly.
    // including the status line here gives all-or-nothing semantics: a
    // validation failure leaves nothing on the wire
    final int total = ResponseHeadCache.headSize(statusLine, map);
    // per-connection scratch: the h1 response head is written on the
    // connection's single VT, so the assembly buffer is reused across
    // responses (this was a per-response allocation)
    byte[] head = connection.headerScratch;
    if (head == null || head.length < total) {
      head = new byte[total];
      if (total <= 8192) {
        connection.setHeaderScratch(head);
      }
    }
    final byte[] buf = head;
    int pos = 0;
    System.arraycopy(statusLine, 0, buf, pos, statusLine.length);
    pos += statusLine.length;
    // raw slot scan of the parallel arrays: no entrySet wrappers and no
    // lambda captures. values were validated by ResponseHeadCache.headSize's pass
    for (int slot = map.nextEntry(0); slot >= 0; slot = map.nextEntry(slot + 1)) {
      final String key = map.keyAt(slot);
      final Object raw = map.rawValueAt(slot);
      if (raw instanceof String single) {
        pos = writeHeaderLine(buf, pos, key, single);
      } else if (raw instanceof List<?> list) {
        for (final Object value : list) {
          pos = writeHeaderLine(buf, pos, key, (String) value);
        }
      }
    }
    buf[pos++] = '\r';
    buf[pos++] = '\n';
    os.write(buf, 0, pos);
  }

  /**
   * one "Key: value CRLF" line into the head buffer, with the Date
   * identity fast path (the framework-set Date uses the SAME snapshot's
   * pre-encoded bytes as the string exposed to handlers) and the
   * per-connection pre-encoded name table (keep-alive connections emit
   * the same names every response: one arraycopy instead of the per-char
   * writeAscii loop)
   */
  private int writeHeaderLine(final byte[] head, int pos, final String key, final String val) {
    final byte[] encodedName = connection.cachedHeaderNameBytes(key);
    if (encodedName != null) {
      System.arraycopy(encodedName, 0, head, pos, encodedName.length);
      pos += encodedName.length;
    } else {
      final int nameStart = pos;
      pos = ResponseHeadCache.writeAscii(key, head, pos);
      connection.cacheHeaderNameBytes(key, head, nameStart, pos - nameStart);
    }
    head[pos++] = ':';
    head[pos++] = ' ';
    if (Objects.equals(val, frameworkDate) && frameworkClock != null) {
      final byte[] dateBytes = frameworkClock.dateAndTimeBytes();
      System.arraycopy(dateBytes, 0, head, pos, dateBytes.length);
      pos += dateBytes.length;
    } else {
      pos = ResponseHeadCache.writeAscii(val, head, pos);
    }
    head[pos++] = '\r';
    head[pos++] = '\n';
    return pos;
  }

  @Override
  public InetSocketAddress getRemoteAddress() { return connection.getRemoteAddress(); }

  @Override
  public InetSocketAddress getLocalAddress() { return connection.getLocalAddress(); }

  @Override
  public String getProtocol() { return req.protocol(); }

  @Override
  public SSLSession getSSLSession() { return connection.getSSLSession(); }

  @Override
  public AttributeStore attributes() {
    return state.attributes();
  }

  @Override
  public void wrapResponseBody(final UnaryOperator<OutputStream> wrapper) {
    Objects.requireNonNull(wrapper, "null wrapper");
    if (sentHeaders) {
      uos = wrapper.apply(uos);
    } else {
      if (bodyWrappers == null) {
        bodyWrappers = new ArrayList<>(1);
      }
      bodyWrappers.add(wrapper);
    }
  }

  private void bindResponseBody(final PlaceholderOutputStream placeholder, OutputStream stream) {
    if (bodyWrappers != null) {
      for (final UnaryOperator<OutputStream> wrapper : bodyWrappers) {
        stream = wrapper.apply(stream);
      }
    }
    placeholder.setWrappedStream(stream);
  }

  /**
   * PP
   */
  HttpConnection getConnection() { return connection; }

  ServerImpl getServerImpl() { return getHttpContext().getServerImpl(); }

  @Override
  public ServerConfig config() {
    return getServerImpl().config();
  }

  @Override
  public HttpPrincipal getPrincipal() { return principal; }

  @Override
  public void setPrincipal(final HttpPrincipal principal) { this.principal = principal; }

}

/**
 * An OutputStream which wraps another stream
 * which is supplied either at creation time, or sometime later.
 * If a caller/user tries to write to this stream before
 * the wrapped stream has been provided, then an IOException will
 * be thrown.
 */
class PlaceholderOutputStream extends java.io.OutputStream {

  /** wrapped. */
  OutputStream wrapped;

  PlaceholderOutputStream(final OutputStream os) {
    super();
    wrapped = os;
  }

  void setWrappedStream(final OutputStream os) { wrapped = os; }

  boolean isWrapped() { return wrapped != null; }

  private void checkWrap() throws IOException {
    if (wrapped == null) {
      throw new IOException("response headers not sent yet");
    }
  }

  @Override
  public void write(final int b) throws IOException {
    checkWrap();
    wrapped.write(b);
  }

  @Override
  public void write(final byte[] b) throws IOException {
    checkWrap();
    wrapped.write(b);
  }

  @Override
  public void write(final byte[] b, final int off, final int len) throws IOException {
    checkWrap();
    wrapped.write(b, off, len);
  }

  @Override
  public void flush() throws IOException {
    checkWrap();
    wrapped.flush();
  }

  @Override
  public void close() throws IOException {
    checkWrap();
    wrapped.close();
  }

}
