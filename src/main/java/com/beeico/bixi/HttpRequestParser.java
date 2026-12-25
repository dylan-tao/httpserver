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

import com.beeico.bixi.api.HeaderMap;
import com.beeico.bixi.api.ServerConfig;
import com.beeico.bixi.internal.UnsyncedBufferedInputStream;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 */
class HttpRequestParser {

  /** CR. */
  static final char CR = 13;

  /** RFC 7230 tchar: the only bytes legal in a header field name */
  private static final boolean[] TCHAR = new boolean[128];

  /** SP. */
  private static final byte[] SP = {' '};

  /** is. */
  private final UnsyncedBufferedInputStream is;

  /** os. */
  private final OutputStream os;

  /** requestLine. */
  private final String requestLine;

  /**
   * the protocol token of the request line, cached to avoid a substring
   * allocation on every getProtocol() call
   */
  private final String protocol;

  /** config. */
  private final ServerConfig config;

  /** buffers. */
  private final ParseBuffers buffers;

  /** hdrs. */
  HeaderMap hdrs;

  /**
   * a request with an extraordinary header count grows the table well
   * past the common size; do not pin that capacity for the connection's
   * lifetime (the same policy the parse builders apply)
   */
  private static final int HEADER_TABLE_RETAIN_LIMIT = 64;

  /**
   * cumulative raw header block beyond which the 2KB read buffer is grown
   * to hold the rest of a browser-sized header block in one read
   */
  private static final int HEADER_BLOCK_GROW_THRESHOLD = 2048;

  /** normalized common names: the parser already emits this exact shape (first char upper, rest lower) */
  private static final String[] COMMON_HEADER_NAMES = {"Host", "Content-length", "Connection", "Transfer-encoding",
      "User-agent", "Accept", "Accept-encoding", "Cache-control", "Cookie", "Set-cookie", "Content-type", "Authorization",
      "Upgrade", "Sec-websocket-key", "Origin", "Referer", "Accept-language", "Sec-fetch-dest", "Sec-fetch-mode",
      "Sec-fetch-site", "Sec-fetch-user", "Upgrade-insecure-requests", "X-requested-with", "X-forwarded-for", "Dnt", "Pragma",
      "Range", "If-none-match", "If-modified-since"};

  /**
   * common field values that repeat verbatim across browser requests.
   * only short, high-frequency literals belong here; long or unique values
   * (Cookie, User-Agent, Referer) cost more to compare than to construct.
   */
  private static final String[] COMMON_HEADER_VALUES =
      {"gzip, deflate, br", "gzip, deflate", "keep-alive", "close", "max-age=0", "no-cache", "text/html", "application/json",
          "document", "navigate", "none", "same-origin", "empty", "cors", "XMLHttpRequest", "1", "?1", "true"};

  /** COMMON_HEADER_NAME_BYTES. */
  private static final byte[][] COMMON_HEADER_NAME_BYTES = new byte[COMMON_HEADER_NAMES.length][];

  /** COMMON_HEADER_VALUE_BYTES. */
  private static final byte[][] COMMON_HEADER_VALUE_BYTES = new byte[COMMON_HEADER_VALUES.length][];
  static {
    for (char c = '0'; c <= '9'; c++) {
      TCHAR[c] = true;
    }
    for (char c = 'a'; c <= 'z'; c++) {
      TCHAR[c] = true;
    }
    for (char c = 'A'; c <= 'Z'; c++) {
      TCHAR[c] = true;
    }
    for (final char c : "!#$%&'*+-.^_`|~".toCharArray()) {
      TCHAR[c] = true;
    }
  }

  HttpRequestParser(final InputStream rawInputStream, final OutputStream rawout) throws IOException {
    this(rawInputStream, rawout, new ParseBuffers(), ServerConfig.defaults());
  }

  HttpRequestParser(final InputStream rawInputStream, final OutputStream rawout, final ParseBuffers buffers,
      final ServerConfig config) throws IOException {
    this.config = config;
    // the bulk line reader needs the internal buffer access; production
    // always passes the connection's UnsyncedBufferedInputStream, other
    // callers (unit tests) get wrapped at the configured size
    this.is = rawInputStream instanceof UnsyncedBufferedInputStream buffered ? buffered
        : new UnsyncedBufferedInputStream(rawInputStream, config.getConnectionBufferSize());
    this.os = rawout;
    this.buffers = buffers;

    requestLine = readRequestLine();
    // nginx-style boundary: the request line is charged to the header block
    // budget, but an over-long request line is a 414, not a 431. readLine's
    // own 64KB cap already produces 414; this catches the 8KB..64KB range
    final int headerBudget = config.getRequestMaxHeaderBlockSize();
    if (headerBudget != ServerConfig.UNLIMITED && requestLine.length() + 2L > headerBudget) {
      throw new RequestLineTooLongException("request line too long (limit " + headerBudget + " bytes)");
    }
    final int lastSpace = requestLine.lastIndexOf(' ');
    if (lastSpace < 0) {
      protocol = "";
    } else {
      final int start = lastSpace + 1;
      final int len = requestLine.length() - start;
      if (len == 8 && requestLine.regionMatches(start, "HTTP/1.1", 0, 8)) {
        protocol = "HTTP/1.1";
      } else if (len == 8 && requestLine.regionMatches(start, "HTTP/1.0", 0, 8)) {
        protocol = "HTTP/1.0";
      } else {
        protocol = requestLine.substring(start);
      }
    }
  }

  /**
   * per-connection parse state. the h1 model is one VT per connection, so a
   * ThreadLocal would give each connection its own set anyway - but pinned on
   * the parked VT, the
   * idle cleaner could never reclaim it (~430B per idle connection, 100k
   * connections = 43MB). as a connection field the cleaner's shrink
   * nullability applies, and the next request re-creates it on demand
   */
  static final class ParseBuffers {

    /** sized from the previous request on this connection, clamped by HttpConnection */
    int headerTableCapacityHint;

    /** last request line on this keep-alive connection, reused while byte-identical */
    String memoRequestLine;

    /**
     * connection-level value memo for long/unique field values (Cookie,
     * User-Agent, Referer) that the static literal table cannot cover.
     * keep-alive requests carry byte-identical values, so a small LRU of
     * already-decoded Strings removes the per-request byte[] copy + String
     * allocation without exposing any cross-connection state.
     */
    static final int VALUE_MEMO_SIZE = 8;

    /** memoValues. */
    final String[] memoValues = new String[VALUE_MEMO_SIZE];

    /** memoValueBytes. */
    final byte[][] memoValueBytes = new byte[VALUE_MEMO_SIZE][];

    /** memoValueStamps. */
    final long[] memoValueStamps = new long[VALUE_MEMO_SIZE];

    /** memoValueClock. */
    long memoValueClock;

    /** headerTable. */
    HeaderMap headerTable;

    /**
     * opt-in recycled request header table: only set when the exchange
     * closes with a table that user code is contractually not retaining.
     * kept here (connection-owned) so the next request can take it back.
     */
    HeaderMap pooledHeaderTable;

    /** BufferedBuilder. */
    final BufferedBuilder[] builders = {new BufferedBuilder(64), new BufferedBuilder(32), new BufferedBuilder(128)};

    ParseBuffers() {
      this(16);
    }

    ParseBuffers(final int capacityHint) {
      this.headerTableCapacityHint = capacityHint;
      this.headerTable = new HeaderMap(capacityHint);
    }

    /**
     * refresh the hint learned from the previous request before the next
     * table is detached. the connection owns the learning; ParseBuffers is
     * the long-lived snapshot that hands capacity to each new HeaderMap.
     */
    void updateCapacityHint(final int hint) {
      this.headerTableCapacityHint = hint;
    }

    /**
     * reuse a byte-identical field value decoded on an earlier request on
     * this connection. returns null on a miss, after installing the freshly
     * decoded String (built by the caller) in the least-recently-used slot.
     * the caller passes {@code fresh} so the memo stores exactly the String
     * it returns to the header map.
     */
    private long nextValueStamp() {
      if (memoValueClock == Long.MAX_VALUE) {
        Arrays.fill(memoValueStamps, 0);
        memoValueClock = 0;
      }
      return ++memoValueClock;
    }

    String memoizeValue(final byte[] src, final int start, final int len) {
      for (int i = 0; i < VALUE_MEMO_SIZE; i++) {
        final byte[] cached = memoValueBytes[i];
        if (cached != null && cached.length == len && regionMatchesBytes(cached, 0, src, start, len)) {
          memoValueStamps[i] = nextValueStamp();
          return memoValues[i];
        }
      }
      return null;
    }

    /** miss path: remember a freshly decoded value, evicting the oldest slot */
    void rememberValue(final String value, final byte[] src, final int start, final int len) {
      int slot = 0;
      long oldest = Long.MAX_VALUE;
      for (int i = 0; i < VALUE_MEMO_SIZE; i++) {
        if (memoValueBytes[i] == null) {
          slot = i;
          break;
        }
        if (memoValueStamps[i] < oldest) {
          oldest = memoValueStamps[i];
          slot = i;
        }
      }
      memoValues[slot] = value;
      final byte[] copy = new byte[len];
      System.arraycopy(src, start, copy, 0, len);
      memoValueBytes[slot] = copy;
      memoValueStamps[slot] = nextValueStamp();
    }

    private static boolean regionMatchesBytes(final byte[] a, final int aOff, final byte[] b, final int bOff, final int len) {
      for (int i = 0; i < len; i++) {
        if (a[aOff + i] != b[bOff + i]) {
          return false;
        }
      }
      return true;
    }

  }

  /** inputStream. */
  public InputStream inputStream() {
    return is;
  }

  /** outputStream. */
  public OutputStream outputStream() {
    return os;
  }

  /** the protocol token from the request line, e.g. "HTTP/1.1" */
  public String protocol() {
    return protocol;
  }

  /**
   * read the request line, skipping leading empty lines (RFC 9112 3 allows
   * at least one). the request-line CR rule: a trailing CR run of EXACTLY
   * one is the CRLF terminator and is stripped; a run of two or more is all
   * content (the LF then terminated the line bare); interior CRs are
   * content.
   */
  private String readRequestLine() throws IOException {
    final BufferedBuilder bb = buffers.builders[0];
    bb.reset();
    int emptyLines = 0;
    while (true) {
      final int len = readLineToleratingDisconnect();
      if (len < 0) {
        // EOF: a partial line is discarded rather than returned, so the
        // caller sees an empty line
        return "";
      }
      final String line = finishRequestLine(bb, len);
      if (line != null) {
        return line;
      }
      // empty line: skip it (RFC 9112 3), but bound the count - an
      // unbounded skip lets a peer hold the connection with blank
      // lines for as long as the idle timeout allows
      if (++emptyLines > 4) {
        throw new IOException("too many leading empty lines");
      }
    }
  }

  private int readLineToleratingDisconnect() throws IOException {
    try {
      return is.readLine(config.getRequestMaxLineSize());
    } catch (RequestLineTooLongException e) {
      throw e;
    } catch (IOException e) {
      if (e.getMessage() != null && e.getMessage().startsWith("line too long (limit ")) {
        // readLine's maxLen failure on the request line: 414, not 400
        throw new RequestLineTooLongException(e.getMessage(), e);
      }
      // the peer disconnected mid-line: not a protocol error. a
      // 400 attempt on the dead socket is log noise and pollutes
      // the reply-error stats - close silently, like EOF
      if (e instanceof java.net.SocketException || e instanceof java.io.EOFException) {
        return -1;
      }
      throw e;
    }
  }

  /** returns the decoded line, or null when the line was empty and should be skipped */
  private String finishRequestLine(final BufferedBuilder bb, int len) throws IOException {
    final byte[] raw = is.lineBuffer();
    final int off = is.lineBufferOffset();
    // RFC 9112 2.2: a line terminator is CRLF. readLine() returns the
    // byte count BEFORE the LF, so a bare LF leaves no trailing CR and
    // a bare-LF empty line returns len==0. Accepting either is a
    // request-smuggling differential: a strict front proxy that only
    // honors CRLF sees a different message boundary than we do. A
    // leading empty line (len==0) is allowed ONLY when it was CRLF,
    // which readLine reports as len==1 with a single CR.
    if (len == 0 || raw[off + len - 1] != CR) {
      throw new IOException("bare LF in request line");
    }
    if (len == 1 || raw[off + len - 2] != CR) {
      len--;
    }
    if (len == 0) {
      return null;
    }
    // keep-alive connections repeat the same request line thousands of
    // times. compare the raw slice before paying for a builder copy +
    // String allocation; the memo is per-connection so no cross-thread
    // or lifecycle exposure.
    final String memo = buffers.memoRequestLine;
    if (memo != null && memo.length() == len && regionMatchesIso(memo, raw, off, len)) {
      return memo;
    }
    bb.appendBytes(raw, off, len);
    final String line = bb.trimmed();
    buffers.memoRequestLine = line;
    return line;
  }

  /** true when the ISO_8859_1 String equals raw[off .. off+len) */
  private static boolean regionMatchesIso(final String s, final byte[] raw, final int off, final int len) {
    for (int i = 0; i < len; i++) {
      if (s.charAt(i) != (raw[off + i] & 0xFF)) {
        return false;
      }
    }
    return true;
  }

  /**
   * @return the request line or the empty string if not found
   */
  public String requestLine() {
    return requestLine;
  }

  /** header block exceeds config.getRequestMaxHeaderBlockSize(): reply 431 */
  static final class HeaderTooLargeException extends IOException {

    private static final long serialVersionUID = 1L;

    HeaderTooLargeException(final String message) {
      super(message);
    }

  }

  /** request line exceeds config.getRequestMaxLineSize(): reply 414 */
  static final class RequestLineTooLongException extends IOException {

    private static final long serialVersionUID = 1L;

    RequestLineTooLongException(final String message) {
      super(message);
    }

    RequestLineTooLongException(final String message, final Throwable cause) {
      super(message, cause);
    }

  }

  static {
    for (int i = 0; i < COMMON_HEADER_NAMES.length; i++) {
      COMMON_HEADER_NAME_BYTES[i] = COMMON_HEADER_NAMES[i].getBytes(StandardCharsets.ISO_8859_1);
    }
    for (int i = 0; i < COMMON_HEADER_VALUES.length; i++) {
      COMMON_HEADER_VALUE_BYTES[i] = COMMON_HEADER_VALUES[i].getBytes(StandardCharsets.ISO_8859_1);
    }
  }

  /** BufferedBuilder. */
  private static final class BufferedBuilder {

    /** buffer. */
    private byte[] buffer;

    /** capacity. */
    private int capacity;

    /** count. */
    private int count;

    BufferedBuilder(final int capacity) {
      buffer = new byte[capacity];
      this.capacity = capacity;
    }

    boolean isEmpty() { return count == 0; }

    void append(final char c) {
      if (count == capacity) {
        capacity *= 2;
        buffer = Arrays.copyOf(buffer, capacity);
      }
      buffer[count++] = (byte) c;
    }

    void appendBytes(final byte[] src, final int off, final int len) {
      if (count + len > capacity) {
        capacity = Math.max(capacity * 2, count + len);
        buffer = Arrays.copyOf(buffer, capacity);
      }
      System.arraycopy(src, off, buffer, count, len);
      count += len;
    }

    /**
     * clear the content for reuse; a builder grown by one huge line is
     * shrunk back instead of pinning that capacity for the connection's
     * lifetime (the same policy the input stream applies to lineBuf)
     */
    void reset() {
      count = 0;
      if (buffer.length > 8192) {
        buffer = new byte[256];
        capacity = 256;
      }
    }

    /** trimmed. */
    public String trimmed() {
      int start = 0;
      while (start < count && buffer[start] == ' ') {
        start++;
      }
      int end = count;
      // RFC 9110 5.5: a field value excludes leading AND trailing
      // whitespace, and OWS is SP or HTAB - stripping only SP let a
      // trailing tab leak into every consumer ("Content-Length: 5\t"
      // was rejected as non-digits, "Connection: close\t" ignored)
      while (end > 0 && (buffer[end - 1] == ' ' || buffer[end - 1] == '\t')) {
        end--;
      }
      count = 0;
      // an all-spaces line is reachable on the REQUEST line (the
      // skip-empty-lines loop checks raw emptiness): without the clamp
      // end-start goes negative and String construction throws
      if (end < start) {
        end = start;
      }
      return new String(buffer, start, end - start, StandardCharsets.ISO_8859_1);
    }

    /**
     * field-value path: same OWS trimming as trimmed(), but first tries the
     * short literal table so repeated values on every browser request reuse
     * one immutable String instead of allocating a copy each time. long or
     * unique values (Cookie, User-Agent, Referer) are never in the table.
     */
    String trimmedValue(final ParseBuffers buffers) {
      int start = 0;
      while (start < count && buffer[start] == ' ') {
        start++;
      }
      int end = count;
      while (end > 0 && (buffer[end - 1] == ' ' || buffer[end - 1] == '\t')) {
        end--;
      }
      count = 0;
      if (end < start) {
        end = start;
      }
      final int len = end - start;
      for (int i = 0; i < COMMON_HEADER_VALUES.length; i++) {
        final byte[] candidate = COMMON_HEADER_VALUE_BYTES[i];
        if (candidate.length == len && matches(candidate, start, len)) {
          return COMMON_HEADER_VALUES[i];
        }
      }
      // long/unique values (Cookie, User-Agent, Referer): reuse the exact
      // String decoded on a previous request on this connection.
      if (buffers != null) {
        final String memo = buffers.memoizeValue(buffer, start, len);
        if (memo != null) {
          return memo;
        }
      }
      final String fresh = new String(buffer, start, len, StandardCharsets.ISO_8859_1);
      if (buffers != null) {
        buffers.rememberValue(fresh, buffer, start, len);
      }
      return fresh;
    }

    /** header-name fast path: intern common names before constructing a String */
    String trimmedHeaderName() {
      int start = 0;
      while (start < count && buffer[start] == ' ') {
        start++;
      }
      int end = count;
      while (end > 0 && (buffer[end - 1] == ' ' || buffer[end - 1] == '\t')) {
        end--;
      }
      if (end < start) {
        end = start;
      }
      final int len = end - start;
      count = 0;
      for (int i = 0; i < COMMON_HEADER_NAMES.length; i++) {
        final byte[] candidate = COMMON_HEADER_NAME_BYTES[i];
        if (candidate.length == len && matches(candidate, start, len)) {
          return COMMON_HEADER_NAMES[i];
        }
      }
      return new String(buffer, start, len, StandardCharsets.ISO_8859_1);
    }

    private boolean matches(final byte[] candidate, final int start, final int len) {
      for (int i = 0; i < len; i++) {
        if (candidate[i] != buffer[start + i]) {
          return false;
        }
      }
      return true;
    }

  }

  /** hands the parsed table to the exchange and installs a fresh one for the next request */
  HeaderMap detachHeaders() {
    final HeaderMap detached = hdrs;
    if (detached == null) {
      return new HeaderMap(buffers.headerTableCapacityHint);
    }
    HeaderMap next = null;
    if (config.getConnectionHeaderPoolingEnabled() && buffers.pooledHeaderTable != null) {
      next = buffers.pooledHeaderTable;
      buffers.pooledHeaderTable = null;
    }
    buffers.headerTable = next != null ? next : new HeaderMap(buffers.headerTableCapacityHint);
    hdrs = null;
    return detached;
  }

  /** opt-in: an exchange that promises not to retain its request headers can return the table here */
  void recycleRequestHeaders(final HeaderMap map) {
    if (!config.getConnectionHeaderPoolingEnabled() || map == null || map.size() > HEADER_TABLE_RETAIN_LIMIT) {
      return;
    }
    map.clear();
    buffers.pooledHeaderTable = map;
  }

  HeaderMap headers() throws IOException {
    if (hdrs != null) {
      return hdrs;
    }
    HeaderMap table = buffers.headerTable;
    if (table.size() > HEADER_TABLE_RETAIN_LIMIT) {
      table = new HeaderMap(buffers.headerTableCapacityHint);
      buffers.headerTable = table;
    } else {
      table.clear();
    }
    hdrs = table;

    final BufferedBuilder[] builders = buffers.builders;
    final BufferedBuilder key = builders[1];
    final BufferedBuilder value = builders[2];
    key.reset();
    value.reset();
    final int headerCount = 0;
    final int limit = config.getRequestMaxLineSize();
    // the raw line cap: key(limit) + ':' + value(limit) is the largest
    // line the per-builder checks accept. without the cap, whitespace runs
    // (obs-fold leading, post-colon) grow a line unbounded; the
    // line cap rejects such pathological lines with the
    // "header line too long" error
    final int lineLimit = 2 * limit + 2;
    // total header block budget (RFC 9113 SETTINGS_MAX_HEADER_LIST_SIZE
    // accounting): request line + every raw line + 32 per pair. without
    // it the per-line and count limits alone allow ~25MB per request
    final int budget = config.getRequestMaxHeaderBlockSize();
    long consumed = (requestLine == null ? 0 : requestLine.length()) + 32L;

    while (true) {
      final int len = is.readLine(lineLimit);
      if (len < 0) {
        // EOF with a parsed-but-unflushed header line pending: dropping it
        // silently dispatches the request with the
        // trailing header MISSING (e.g. a Content-Length read as 0) -
        // an incomplete header block must be rejected (RFC 9112 3:
        // 400), not dispatched (a request-smuggling differential
        // against strict front proxies). a clean EOF (no pending line)
        // just ends the header block
        if (!key.isEmpty() || !value.isEmpty()) {
          throw new IOException("incomplete header block: EOF mid-header-line");
        }
        break;
      }
      consumed += len + 2L;
      if (consumed > HEADER_BLOCK_GROW_THRESHOLD) {
        // a browser header block of 15-20 fields is commonly 3-6KB:
        // every field line is short, so readLine()'s "single line spans
        // the small buffer" trigger never fires. grow from the actual
        // accounting total so the rest of the block arrives in one read
        is.growBufferTo((int) Math.min(budget == ServerConfig.UNLIMITED ? Integer.MAX_VALUE : budget, consumed + 1024L));
      }
      if (budget != ServerConfig.UNLIMITED && consumed > budget) {
        throw new HeaderTooLargeException("Maximum header size (" + budget + ") exceeded");
      }
      final byte[] raw = is.lineBuffer();
      // the line may be a zero-copy view into the stream buffer: all
      // indexes below are offset-relative
      final int off = is.lineBufferOffset();
      // RFC 9112 2.2: every header line (including the blank terminator)
      // ends in CRLF. readLine() returns the byte count before the LF, so
      // a bare LF leaves no trailing CR (or len==0 for a bare-LF blank
      // line). Accepting it is a request-smuggling differential against
      // a strict front proxy that honors only CRLF.
      if (len == 0 || raw[off + len - 1] != CR) {
        throw new IOException("bare LF in header line");
      }
      // header CR rule: ALL trailing CRs are swallowed (one per step, so
      // none survives as content); any CR left inside the line was followed
      // by a non-CR/non-LF byte - a bare CR
      int end = off + len;
      while (end > off && raw[end - 1] == CR) {
        end--;
      }
      for (int i = off; i < end; i++) {
        if (raw[i] == CR) {
          throw new IOException("bare CR in header line");
        }
      }
      if (end == off) {
        // blank line: end of headers, flushing a pending header first
        if (!key.isEmpty() || !value.isEmpty()) {
          addHeader(table, key, value, headerCount + 1);
        }
        break;
      }
      // obs-fold: a line starting with whitespace continues the pending
      // value (RFC 9112 5.2: replace obs-fold with SP)
      if (raw[off] == ' ' || raw[off] == '\t') {
        if (key.isEmpty() && value.isEmpty()) {
          // a continuation line before any header field: RFC 9112
          // 5.2 makes the whole message malformed: flushing it here would
          // add a header with an EMPTY NAME
          throw new IOException("obs-fold line before any header field");
        }
        int start = off;
        while (start < end && (raw[start] == ' ' || raw[start] == '\t')) {
          start++;
        }
        if (!value.isEmpty() && start < end) {
          appendLimited(value, SP, 0, 1, limit);
        }
        appendLimited(value, raw, start, end - start, limit);
        continue;
      }
      // a new header line: flush the pending one
      if (!key.isEmpty() || !value.isEmpty()) {
        addHeader(table, key, value, headerCount + 1);
      }
      consumed += 32; // per-pair overhead, RFC 9113 accounting
      // name up to the FIRST colon (first char upper, rest lower, the
      // normalization a header name is keyed by); then the value after
      // leading whitespace
      int colon = off;
      while (colon < end && raw[colon] != ':') {
        colon++;
      }
      if (colon - off > limit) {
        throw new HeaderTooLargeException("header line too long (limit " + limit + " bytes)");
      }
      if (colon == off || colon >= end) {
        // empty name, or no colon at all: both are malformed
        // field-lines (RFC 9112 5) and rejected with 400 by the JDK
        throw new IOException(colon == off ? "empty header name" : "header line without colon");
      }
      // RFC 9112 5.1: "No whitespace is allowed between the field
      // name and colon... A server MUST reject, with a response status
      // code of 400, any received request message that contains
      // whitespace between a header field name and colon." a lenient
      // trim of "KEY : VAL" is a request-smuggling differential against
      // RFC-compliant front proxies, which 400 it
      final int nameEnd = colon;
      if (nameEnd > off && (raw[nameEnd - 1] == ' ' || raw[nameEnd - 1] == '\t')) {
        throw new IOException("whitespace between header field name and colon");
      }
      for (int j = off; j < nameEnd; j++) {
        final char c = (char) (raw[j] & 0xFF);
        if (c >= 128 || !TCHAR[c]) {
          throw new IOException("invalid character in header name");
        }
        key.append(j == off ? Character.toUpperCase(c) : Character.toLowerCase(c));
      }
      int v = colon + 1;
      while (v < end && (raw[v] == ' ' || raw[v] == '\t')) {
        v++;
      }
      appendLimited(value, raw, v, end - v, limit);
    }
    return hdrs;
  }

  /**
   * append a raw slice to a builder under the per-builder line limit. the
   * overflow of a VALUE (or a continuation line) is the same condition the
   * name path raises: one header line past request.maxLineSize, answered 431
   * as the README states - a plain IOException here would demote it to 400
   */
  private void appendLimited(final BufferedBuilder b, final byte[] src, final int off, final int len, final int limit)
      throws IOException {
    if (b.count + len > limit) {
      throw new HeaderTooLargeException("header line too long (limit " + limit + " bytes)");
    }
    // RFC 9110 5.5 field-value: only HTAB, SP, VCHAR and obs-text are
    // allowed; NUL and other C0 controls (except HTAB) plus DEL are
    // rejected. h2 already enforces this, and a lenient h1 path is a
    // request-smuggling differential against a strict front proxy.
    for (int i = off; i < off + len; i++) {
      final int c = src[i] & 0xFF;
      if ((c < 0x20 && c != '\t') || c == 0x7F) {
        throw new IOException("illegal control character in header value");
      }
    }
    b.appendBytes(src, off, len);
  }

  /**
   * enforce the request header count limit and add the header: shared by
   * the end-of-headers and mid-headers paths so the limit cannot drift.
   * the key builder already produced the normalized shape while
   * validating TCHAR (first char upper, rest lower), so the redundant
   * normalize scan in add() is skipped (addNormalized)
   */
  private void addHeader(final HeaderMap table, final BufferedBuilder key, final BufferedBuilder value, final int count)
      throws IOException {
    if (count > config.getRequestMaxHeaderCount()) {
      throw new IOException("too many request headers (limit " + config.getRequestMaxHeaderCount() + ")");
    }
    table.addNormalized(key.trimmedHeaderName(), value.trimmedValue(buffers));
  }

}
