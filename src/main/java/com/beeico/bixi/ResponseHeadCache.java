package com.beeico.bixi;

import com.beeico.bixi.api.HeaderMap;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * The stateless half of the h1 response head: the per-code caches (status
 * line bytes, small-content-length and status-code digit strings) and the
 * validated size / ISO-8859-1 encoding helpers. Extracted from
 * {@link ExchangeImpl}, which keeps the connection-bound assembly (scratch
 * buffer, pre-encoded header-name table, the framework Date fast path) on top
 * of these. {@link Http2ExchangeImpl} shares the digit caches, so they no
 * longer have to reach into the h1 exchange class.
 */
final class ResponseHeadCache {

  /** ISO_CHARSET. */
  static final Charset ISO_CHARSET = StandardCharsets.ISO_8859_1;

  /**
   * digit strings for the common small content lengths: the
   * Content-Length header was the last per-response String allocation on
   * the hot path (Long.toString). shared immutable Strings are safe in
   * the headers map; lengths beyond the table (large bodies) fall back
   * to Long.toString, where one small String is noise next to the body
   */
  private static final String[] SMALL_LENGTHS = new String[1024];

  /** STATUS_CODES. */
  private static final String[] STATUS_CODES = new String[600];

  /** getBytes. */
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

  /** STATUS_LINES_HANDLE. */
  private static final java.lang.invoke.VarHandle STATUS_LINES_HANDLE =
      java.lang.invoke.MethodHandles.arrayElementVarHandle(byte[][].class);

  private ResponseHeadCache() {}

  static {
    for (int i = 0; i < SMALL_LENGTHS.length; i++) {
      SMALL_LENGTHS[i] = Integer.toString(i);
    }
  }

  static String contentLengthString(final long len) {
    return len >= 0 && len < SMALL_LENGTHS.length ? SMALL_LENGTHS[(int) len] : Long.toString(len);
  }

  static {
    for (int i = 0; i < STATUS_CODES.length; i++) {
      STATUS_CODES[i] = Integer.toString(i);
    }
  }

  static String statusCodeString(final int code) {
    return code >= 0 && code < STATUS_CODES.length ? STATUS_CODES[code] : Integer.toString(code);
  }

  static byte[] statusLineBytes(final int code) {
    if (code == 101) {
      return STATUS_101;
    }
    if (code < 100 || code >= STATUS_LINES.length) {
      // out of range (sendResponseHeaders validates >= 100, but a
      // custom exchange could bypass): fall back to per-call encoding
      return ("HTTP/1.1 " + code + HttpStatusCode.msg(code) + "\r\n").getBytes(ISO_CHARSET);
    }
    byte[] line = (byte[]) STATUS_LINES_HANDLE.getAcquire(STATUS_LINES, code);
    if (line == null) {
      line = ("HTTP/1.1 " + code + HttpStatusCode.msg(code) + "\r\n").getBytes(ISO_CHARSET);
      STATUS_LINES_HANDLE.setRelease(STATUS_LINES, code, line);
    }
    return line;
  }

  /**
   * encode a String as ISO-8859-1 directly into the target buffer (zero
   * allocation; unmappable chars become '?' exactly like the charset)
   */
  static int writeAscii(final String s, final byte[] buffer, int pos) {
    for (int i = 0; i < s.length(); i++) {
      final char c = s.charAt(i);
      buffer[pos++] = (byte) (c > 0xFF ? '?' : c);
    }
    return pos;
  }

  /**
   * exact byte size of the whole head: status line, every "Key: value CRLF"
   * line and the trailing CRLF. validation and sizing share this ONE pass
   */
  static int headSize(final byte[] statusLine, final HeaderMap map) throws IOException {
    int total = statusLine.length + 2; // trailing CRLF
    for (int slot = map.nextEntry(0); slot >= 0; slot = map.nextEntry(slot + 1)) {
      final String key = map.keyAt(slot);
      final Object raw = map.rawValueAt(slot);
      switch (raw) {
        case String single -> total += checkedLineLen(key, single);
        case List<?> list -> {
          for (final Object value : list) {
            total += checkedLineLen(key, (String) value);
          }
        }
        default -> throw new IOException("illegal response header value for " + key);
      }
    }
    return total;
  }

  /**
   * validated "Key: value CRLF" line length. HeaderMap already enforces a
   * token/':'-token name and rejects CR/LF on every mutation, so only the
   * remaining C0/DEL characters need checking here; this keeps the response
   * splitting guard without re-running the full name grammar per line.
   */
  private static int checkedLineLen(final String key, final String val) throws IOException {
    if (key == null || key.isEmpty()) {
      throw new IOException("illegal response header name: " + key);
    }
    if (val == null) {
      throw new IOException("illegal response header value for " + key);
    }
    for (int i = 0; i < val.length(); i++) {
      final char c = val.charAt(i);
      if (c == 0x7f || (c < 0x20 && c != '\t')) {
        throw new IOException("illegal response header value for " + key);
      }
    }
    return key.length() + 2 + val.length() + 2;
  }

}
