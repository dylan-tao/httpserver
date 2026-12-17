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

package com.beeico.httpserver;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.net.InetSocketAddress;
import java.net.StandardSocketOptions;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.UnaryOperator;
import javax.net.ssl.SSLSession;
import com.beeico.httpserver.api.AbstractResponseBody;
import com.beeico.httpserver.api.AttributeStore;
import com.beeico.httpserver.api.HeaderMap;
import com.beeico.httpserver.api.HttpExchange;
import com.beeico.httpserver.api.HttpPrincipal;
import com.beeico.httpserver.api.HttpsExchange;
import com.beeico.httpserver.api.ServerConfig;
import com.beeico.httpserver.api.RequestBody;
import com.beeico.httpserver.api.RequestTarget;
import com.beeico.httpserver.api.Response;
import com.beeico.httpserver.api.ResponseBody;
import com.beeico.httpserver.internal.ExchangeState;

class ExchangeImpl implements HttpsExchange {

  HeaderMap reqHdrs;

  HeaderMap rspHdrs;

  Request req;

  String method;

  private final ExchangeState state;

  HttpConnection connection;

  long reqContentLen;

  /* raw streams which access the socket directly */
  InputStream ris;

  OutputStream ros;

  /* close the underlying connection when this exchange finished */
  boolean close;

  /** the Date header value this exchange set (see sendResponseHeaders) */
  private String frameworkDate;

  /**
   * the clock snapshot captured with the framework Date header: keeps
   * the string and the encoded bytes in the same generation
   */
  private CachedClock.ClockValue frameworkClock;

  boolean closed;

  boolean http10 = false;

  private static final String HEAD = "HEAD";

  private static final String CONNECT = "CONNECT";

  /*
   * streams which take care of the HTTP protocol framing
   * and are passed up to higher layers
   */
  InputStream uis;

  OutputStream uos;

  LeftOverInputStream uisOrig; // uis may have be a user supplied wrapper

  PlaceholderOutputStream uosOrig;

  private ResponseBody responseBody;

  private RequestBody requestBody;

  /** Stream identity the cached {@link #requestBody} was built for; h1 may swap it on upgrade. */
  private InputStream requestBodyStream;

  /* true after response headers sent */
  volatile boolean sentHeaders;

  Map<String, Object> attributes;

  /** exchange-scoped sendfile claim used only by the h1 ResponseBody implementation */
  private Path sendfilePath;

  void setSendfilePath(Path file) { sendfilePath = file; }

  Path claimSendfilePath() {
    Path claimed = sendfilePath;
    sendfilePath = null;
    return claimed;
  }

  int rcode = -1;

  private List<UnaryOperator<OutputStream>> bodyWrappers;

  HttpPrincipal principal;

  boolean connectionUpgraded = false;

  ExchangeImpl(String m, RequestTarget target, Request req, long len, HttpConnection connection) throws IOException {
    this.req = req;
    // ownership swap: the parse table becomes request-owned and the
    // connection installs a fresh table for the next request. no per-request
    // header copy, retained references stay valid
    this.reqHdrs = req.detachHeaders();
    // OpenAddressMap-backed response headers: one flat representation,
    // borrowed from this connection's pool when opted in (and sized from
    // the previous response's hint when not) so keep-alive responses do
    // not allocate a table + two arrays each time
    this.rspHdrs = connection.borrowResponseHeaders();
    this.method = m;
    this.state = new ExchangeState(target, this.reqHdrs, this.rspHdrs);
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

  private boolean isHeadRequest() { return HEAD.equals(getRequestMethod()); }

  private boolean isConnectRequest() { return CONNECT.equals(getRequestMethod()); }

  @Override
  public void close() {
    if (closed) {
      return;
    }
    closed = true;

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
      if (!uisOrig.isClosed()) {
        uisOrig.close();
      }
      uos.close();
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
    InputStream in = getRequestBody();
    RequestBody body = requestBody;
    if (body == null || requestBodyStream != in) {
      body = requestBody = RequestBody.of(in, reqContentLen);
      requestBodyStream = in;
    }
    return body;
  }

  LeftOverInputStream getOriginalInputStream() { return uisOrig; }

  /**
   * true when the client may still be sending bytes for this request: the
   * framing stream exists, has not reached EOF, and the request declared a
   * positive Content-Length or a chunked Transfer-Encoding. an unread
   * zero-length body is not pending, so a plain GET keeps the fast close
   */
  boolean requestBodyPending() {
    LeftOverInputStream is = getOriginalInputStream();
    if (is == null || is.isEOF()) {
      return false;
    }
    HeaderMap hdrs = getRequestHeaders();
    if (hdrs.countNormalized("Transfer-encoding") > 0) {
      return true;
    }
    String cl = hdrs.getFirstNormalized("Content-length");
    if (cl == null) {
      return false;
    }
    try {
      return Long.parseLong(cl.trim()) > 0;
    } catch (NumberFormatException e) {
      // a malformed length was already rejected by the request parser;
      // treat it as nothing pending rather than as a drain trigger
      return false;
    }
  }

  /**
   * drain and close the request stream so the connection can be reused.
   * the original stream is null for upgrade/CONNECT requests (the request
   * body is the raw stream): nothing to drain, and dereferencing it would
   * tear down the connection after a perfectly good response
   */
  void drainOriginalInputStream() {
    LeftOverInputStream is = getOriginalInputStream();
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

  private final class Http1ResponseBody extends AbstractResponseBody {

    @Override
    protected int currentStatus() {
      return rcode;
    }

    @Override
    protected void commit(int status, long contentLength) throws IOException {
      commitResponse(status, contentLength);
    }

    @Override
    protected OutputStream outputStream() {
      return getResponseBody();
    }

    @Override
    protected boolean headRequest() {
      return HEAD.equals(getRequestMethod());
    }

    @Override
    public ResponseBody streamed() throws IOException {
      // length 0 commits as chunked framing (or connection-close framing
      // on HTTP/1.0), not a silent Content-length: 0 - matches the h2
      // DATA-frame semantics and the "h1 may use chunked framing" contract
      commit(status(), 0);
      return this;
    }

    @Override
    public void sendFile(Path file) throws IOException {
      long len = Files.size(file);
      setSendfilePath(file);
      commit(status(), len);
      if (claimSendfilePath() != null && !headRequest()) {
        transferFile(file);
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
  public void sendResponseHeaders(int rCode, long contentLen) throws IOException {
    responseBody().status(rCode).length(contentLen);
  }

  void commitResponse(int rCode, long contentLen) throws IOException {
    final Logger logger = getServerImpl().getLogger();
    if (sentHeaders) {
      throw new IOException("headers already sent");
    }
    long requestedContentLen = contentLen;
    Response response = Response.of(rCode, contentLen, getRequestMethod(), getProtocol());
    rCode = response.status();
    contentLen = response.contentLength();
    this.rcode = rCode;
    PlaceholderOutputStream o = getPlaceholderResponseBody();
    // the status line is written as part of writeHeaders' single buffer:
    // if header validation fails nothing reaches the stream, so a
    // handler that catches and retries cannot emit a double status line
    boolean noContentToSend = false; // assume there is content
    boolean noContentLengthHeader = false; // must not be sent if set

    Integer bufferSize = this.getAttribute(AttributeKeys.SOCKET_WRITE_BUFFER);
    if (bufferSize != null) {
      getConnection().getSocket().setOption(StandardSocketOptions.SO_SNDBUF, bufferSize);
    }

    boolean flush = false;

    /* check for response type that is not allowed to send a body */
    var informational = response.isInformational();

    if (informational) {
      if (rCode == 101) {
        logger.log(Level.DEBUG, () -> "switching protocols");
        if (requestedContentLen != 0) {
          String msg = "sendResponseHeaders: rCode = " + rCode + ": forcing contentLen = 0";
          logger.log(Level.WARNING, msg);
          contentLen = 0;
        }
        connectionUpgraded = true;
      }
      noContentLengthHeader = true; // the Content-length header must not be set for interim responses as they cannot have a body
    } else if ((rCode == 204) /* no content */
        || (rCode == 205) /* reset content: MUST NOT carry a body */
        || (rCode == 304)) /* not modified */
    {
      if (requestedContentLen != -1) {
        String msg = "sendResponseHeaders: rCode = " + rCode + ": forcing contentLen = -1";
        logger.log(Level.WARNING, msg);
      }
      contentLen = -1;
      noContentLengthHeader = true;
    }

    if (!informational) {
      // keep the reference: writeHeaders compares against it to use the
      // cached pre-encoded Date bytes (identity comparison is safe
      // because BOTH sides go through this single assignment)
      // ONE snapshot: the old code read the string here and the
      // bytes again in writeHeaders - two volatile reads that could
      // straddle the 750ms tick and pair different generations
      frameworkClock = CachedClock.snapshot();
      frameworkDate = frameworkClock.dateAndTime();
      rspHdrs.setNormalized("Date", frameworkDate);
    }

    if (isHeadRequest() || rCode == 304) {
      /*
       * HEAD requests or 304 responses should not set a content length by passing it
       * through this API, but should instead manually set the required
       * headers.
       */
      if (contentLen >= 0) {
        logger.log(Level.WARNING, "sendResponseHeaders: being invoked with a content length for a HEAD request");
      }
      noContentToSend = true;
      contentLen = 0;
      bindResponseBody(o, new FixedLengthOutputStream(this, ros, contentLen));
    } else if (informational && !connectionUpgraded) {
      // don't want to set the stream for 1xx responses, except 101, the handler must call sendResponseHeaders again with the final code
      flush = true;
    } else if (connectionUpgraded || isConnectRequest()) {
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
          bindResponseBody(o, new UndefinedLengthOutputStream(this, ros));
          close = true;
        } else {
          // the framework owns framing: a handler-set Content-length
          // next to our chunked framing is a CL/TE conflict
          rspHdrs.removeNormalized("Content-length");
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
          rspHdrs.setNormalized("Content-length", contentLengthString(contentLen));
        }
        // the sendfile attribute swaps the body stream for a
        // library-managed file transfer (kernel zero-copy on plain h1)
        SendfileResponse sendfile = SendfileResponse.create(this, ros, contentLen);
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
    if (close) {
      // telling the connection to skip its RST-prevention drain is only
      // sound when the peer really has nothing queued. "Connection: close"
      // is a promise about the NEXT request, not about the body of THIS one:
      // a handler that answers a POST/PUT without consuming the declared
      // body leaves those bytes unread, and closing over queued data sends
      // RST, which erases the response the client is still entitled to read
      // (RFC 9112 9.6). body-less requests keep the fast path
      if (!requestBodyPending()) {
        connection.peerIsDoneSending();
      }
    }

    // body-less responses own their framing: RFC 9110 8.6 forbids
    // Content-Length on 1xx/204/205, and Transfer-encoding is always
    // meaningless there - a handler setting either must not win
    if (informational || rCode == 204 || rCode == 205 || rCode == 304) {
      rspHdrs.removeNormalized("Content-length");
      rspHdrs.removeNormalized("Transfer-encoding");
    }

    writeHeaders(statusLineBytes(rCode), rspHdrs, ros);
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

  static final Charset ISO_CHARSET = StandardCharsets.ISO_8859_1;

  /**
   * digit strings for the common small content lengths: the
   * Content-Length header was the last per-response String allocation on
   * the hot path (Long.toString). shared immutable Strings are safe in
   * the headers map; lengths beyond the table (large bodies) fall back
   * to Long.toString, where one small String is noise next to the body
   */
  private static final String[] SMALL_LENGTHS = new String[1024];
  static {
    for (int i = 0; i < SMALL_LENGTHS.length; i++) {
      SMALL_LENGTHS[i] = Integer.toString(i);
    }
  }

  static String contentLengthString(long len) {
    return len >= 0 && len < SMALL_LENGTHS.length ? SMALL_LENGTHS[(int) len] : Long.toString(len);
  }

  private static final String[] STATUS_CODES = new String[600];
  static {
    for (int i = 0; i < STATUS_CODES.length; i++) {
      STATUS_CODES[i] = Integer.toString(i);
    }
  }

  static String statusCodeString(int code) {
    return code >= 0 && code < STATUS_CODES.length ? STATUS_CODES[code] : Integer.toString(code);
  }

  private static final byte[] STATUS_101 = "HTTP/1.1 101 Switching Protocols\r\n".getBytes(ISO_CHARSET);

  /**
   * status lines are immutable per code: cache the encoded bytes instead of
   * rebuilding the String (and re-encoding it) on every response. a plain
   * array indexed by code, not a ConcurrentHashMap: the map boxed the int
   * key on every response (all real codes are above the Integer cache
   * range), and codes are dense in [100, 599]. the racy store is benign:
   * both racers encode the same immutable value. the release store +
   * acquire load pair is REQUIRED for safe publication: a plain array
   * store has no happens-before edge, so under a weak memory model a
   * reader could observe the non-null reference while the array ELEMENTS
   * still read as zero - a corrupted status line on the wire
   */
  private static final byte[][] STATUS_LINES = new byte[600][];

  private static final java.lang.invoke.VarHandle STATUS_LINES_HANDLE =
      java.lang.invoke.MethodHandles.arrayElementVarHandle(byte[][].class);

  private static byte[] statusLineBytes(int code) {
    if (code == 101) {
      return STATUS_101;
    }
    if (code < 100 || code >= STATUS_LINES.length) {
      // out of range (sendResponseHeaders validates >= 100, but a
      // custom exchange could bypass): fall back to per-call encoding
      return ("HTTP/1.1 " + code + HttpStatus.msg(code) + "\r\n").getBytes(ISO_CHARSET);
    }
    byte[] line = (byte[]) STATUS_LINES_HANDLE.getAcquire(STATUS_LINES, code);
    if (line == null) {
      line = ("HTTP/1.1 " + code + HttpStatus.msg(code) + "\r\n").getBytes(ISO_CHARSET);
      STATUS_LINES_HANDLE.setRelease(STATUS_LINES, code, line);
    }
    return line;
  }

  /**
   * encode a String as ISO-8859-1 directly into the target buffer (zero
   * allocation; unmappable chars become '?' exactly like the charset)
   */
  private static int writeAscii(String s, byte[] buffer, int pos) {
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      buffer[pos++] = (byte) (c > 0xFF ? '?' : c);
    }
    return pos;
  }

  void writeHeaders(byte[] statusLine, HeaderMap map, OutputStream os) throws IOException {
    // assemble the status line and the whole head into ONE buffer and
    // write it once: the old per-header 4-write pattern cost ~18 virtual
    // calls and ~9 byte[] allocations per response. ISO-8859-1 encodes
    // one byte per char, so the char counts size the buffer exactly.
    // including the status line here gives all-or-nothing semantics: a
    // validation failure leaves nothing on the wire
    int total = getTotal(statusLine, map);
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
    // lambda captures. values were validated by getTotal's pass
    for (int slot = map.nextEntry(0); slot >= 0; slot = map.nextEntry(slot + 1)) {
      String key = map.keyAt(slot);
      Object raw = map.rawValueAt(slot);
      if (raw instanceof String single) {
        pos = writeHeaderLine(buf, pos, key, single);
      } else if (raw instanceof List<?> list) {
        for (int li = 0; li < list.size(); li++) {
          pos = writeHeaderLine(buf, pos, key, (String) list.get(li));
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
  private int writeHeaderLine(byte[] head, int pos, String key, String val) {
    byte[] encodedName = connection.cachedHeaderNameBytes(key);
    if (encodedName != null) {
      System.arraycopy(encodedName, 0, head, pos, encodedName.length);
      pos += encodedName.length;
    } else {
      int nameStart = pos;
      pos = writeAscii(key, head, pos);
      connection.cacheHeaderNameBytes(key, head, nameStart, pos - nameStart);
    }
    head[pos++] = ':';
    head[pos++] = ' ';
    if (Objects.equals(val, frameworkDate) && frameworkClock != null) {
      byte[] dateBytes = frameworkClock.dateAndTimeBytes();
      System.arraycopy(dateBytes, 0, head, pos, dateBytes.length);
      pos += dateBytes.length;
    } else {
      pos = writeAscii(val, head, pos);
    }
    head[pos++] = '\r';
    head[pos++] = '\n';
    return pos;
  }

  private static int getTotal(byte[] statusLine, HeaderMap map) throws IOException {
    int total = statusLine.length + 2; // trailing CRLF
    // raw slot scan: validation and sizing share ONE pass
    for (int slot = map.nextEntry(0); slot >= 0; slot = map.nextEntry(slot + 1)) {
      String key = map.keyAt(slot);
      Object raw = map.rawValueAt(slot);
      if (raw instanceof String single) {
        total += checkedLineLen(key, single);
      } else if (raw instanceof List<?> list) {
        for (int li = 0; li < list.size(); li++) {
          total += checkedLineLen(key, (String) list.get(li));
        }
      } else {
        throw new IOException("illegal response header value for " + key);
      }
    }
    return total;
  }

  /**
   * validated "Key: value CRLF" line length: a null or a CR/LF in a
   * response header value would split the response (response
   * splitting); refuse rather than write it through
   */
  private static int checkedLineLen(String key, String val) throws IOException {
    if (val == null || val.indexOf('\r') >= 0 || val.indexOf('\n') >= 0) {
      throw new IOException("illegal response header value for " + key);
    }
    return key.length() + 2 + val.length() + 2;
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
  public Object getAttribute(String name) {
    if (name == null) {
      throw new NullPointerException("null name parameter");
    }
    if (attributes == null) {
      attributes = getHttpContext().getAttributes();
    }
    return attributes.get(name);
  }

  @Override
  public void setAttribute(String name, Object value) {
    if (name == null) {
      throw new NullPointerException("null name parameter");
    }
    if (attributes == null) {
      attributes = getHttpContext().getAttributes();
    }
    if (value != null) {
      attributes.put(name, value);
    } else {
      attributes.remove(name);
    }
  }

  @Override
  public AttributeStore attributes() {
    return state.attributes();
  }

  @Override
  public void wrapResponseBody(UnaryOperator<OutputStream> wrapper) {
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

  private void bindResponseBody(PlaceholderOutputStream placeholder, OutputStream stream) {
    if (bodyWrappers != null) {
      for (UnaryOperator<OutputStream> wrapper : bodyWrappers) {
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
  public void setPrincipal(HttpPrincipal principal) { this.principal = principal; }

}

/**
 * An OutputStream which wraps another stream
 * which is supplied either at creation time, or sometime later.
 * If a caller/user tries to write to this stream before
 * the wrapped stream has been provided, then an IOException will
 * be thrown.
 */
class PlaceholderOutputStream extends java.io.OutputStream {

  OutputStream wrapped;

  PlaceholderOutputStream(OutputStream os) {
    wrapped = os;
  }

  void setWrappedStream(OutputStream os) { wrapped = os; }

  boolean isWrapped() { return wrapped != null; }

  private void checkWrap() throws IOException {
    if (wrapped == null) {
      throw new IOException("response headers not sent yet");
    }
  }

  @Override
  public void write(int b) throws IOException {
    checkWrap();
    wrapped.write(b);
  }

  @Override
  public void write(byte[] b) throws IOException {
    checkWrap();
    wrapped.write(b);
  }

  @Override
  public void write(byte[] b, int off, int len) throws IOException {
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
