/*
 * Copyright (c) 2005, 2007, Oracle and/or its affiliates. All rights reserved.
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

import com.beeico.bixi.api.ServerConfig;
import com.beeico.bixi.internal.UnsyncedBufferedInputStream;

import java.io.EOFException;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * a (filter) input stream which can tell us if bytes are "left over"
 * on the underlying stream which can be read (without blocking)
 * on another instance of this class.
 * <p>
 * The class can also report if all bytes "expected" to be read
 * were read, by the time close() was called. In that case,
 * bytes may be drained to consume them (by calling drain() ).
 * <p>
 * isEOF() returns true, when all expected bytes have been read
 */
abstract class AbstractFramedInputStream extends FilterInputStream {

  /** t. */
  final ExchangeImpl t;

  /** server. */
  final ServerImpl server;

  /** closed. */
  protected volatile boolean closed;

  /** eof. */
  protected volatile boolean eof;

  /** one. */
  byte[] one = new byte[1];

  /**
   * guards read/skip/close against each other. a plain monitor suffices:
   * JEP 491 (JDK 24) removed virtual-thread pinning on synchronized.
   */
  private final Object lock = new Object();

  /**
   * total body bytes delivered through this stream: enforces the opt-in
   * request.maxBodySize cap incrementally for chunked bodies (a declared
   * Content-Length is rejected up front in the request parser)
   */
  private long totalRead;

  // lazily allocated: fully-consumed bodies and bodyless requests never
  // drain, so a per-exchange 16KB buffer here was the single largest
  // allocation on the request path. sized to the connection read buffer:
  // draining a capped 64KB body in 2KB chunks cost ~32 readImpl rounds per
  // teardown; at buffer granularity the syscall count drops to the
  // socket-buffer refill minimum
  /** drainBuffer. */
  private byte[] drainBuffer;

  /** DRAIN_TIMEOUT. */
  private static final long DRAIN_TIMEOUT = -1;

  /** DRAIN_EOF. */
  private static final long DRAIN_EOF = -2;

  /** AbstractFramedInputStream. */
  protected AbstractFramedInputStream(final ExchangeImpl t, final InputStream src) {
    super(src);
    this.t = t;
    this.server = t.getServerImpl();
  }

  /**
   * matches read(): a concurrent close (e.g. from a timeout task) must not
   * interleave with a read and corrupt stream state
   */
  @Override
  public void close() throws IOException {
    synchronized (lock) {
      if (closed) {
        return;
      }
      closed = true;
      if (!eof) {
        eof = atEof() || drain(server.config().getConnectionDrainSize());
      }
    }
  }

  public boolean isClosed() { return closed; }

  /** returns true if all expected bytes have been read (or drained) */
  public boolean isEOF() { return eof; }

  /**
   * these streams carry HTTP framing state (Content-Length / chunked):
   * mark and reset would desync it, so they are unsupported regardless of
   * what the underlying stream supports (FilterInputStream would otherwise
   * delegate)
   */
  @Override
  public boolean markSupported() {
    return false;
  }

  @Override
  public void mark(int l) { /* no-op */ }

  @Override
  public void reset() throws IOException {
    throw new IOException("mark/reset not supported");
  }

  /** readImpl. */
  protected abstract int readImpl(byte[] b, int off, int len) throws IOException;

  /**
   * returns true if the stream is already at eof without reading. the
   * default reflects the last readImpl result; subclasses with a known
   * length can detect eof without any read at all.
   */
  protected boolean atEof() {
    return eof;
  }

  @Override
  public int read() throws IOException {
    synchronized (lock) {
      if (closed) {
        throw new EOFException("Stream is closed");
      }
      final int c = readImpl(one, 0, 1);
      if (c == -1) {
        return c;
      }
      final long cap = server.config().getRequestMaxBodySize();
      if (cap != ServerConfig.UNLIMITED && ++totalRead > cap) {
        throw new IOException("request body exceeds the configured maximum of " + cap + " bytes");
      }
      return one[0] & 0xFF;
    }
  }

  @Override
  public int read(final byte[] b, final int off, final int len) throws IOException {
    synchronized (lock) {
      if (closed) {
        throw new EOFException("Stream is closed");
      }
      final int n = readImpl(b, off, len);
      if (n > 0) {
        final long cap = server.config().getRequestMaxBodySize();
        totalRead += n;
        if (cap != ServerConfig.UNLIMITED && totalRead > cap) {
          throw new IOException("request body exceeds the configured maximum of " + cap + " bytes");
        }
      }
      return n;
    }
  }

  /**
   * FilterInputStream.skip would delegate to the raw socket stream and
   * bypass HTTP framing entirely (Content-Length/chunked state would not
   * advance), desyncing the connection: discard through the framing-aware
   * readImpl instead
   */
  @Override
  public long skip(final long n) throws IOException {
    synchronized (lock) {
      if (closed) {
        throw new EOFException("Stream is closed");
      }
      long remaining = n;
      final byte[] buffer = drainBuffer();
      while (remaining > 0) {
        int len = (int) Math.min(buffer.length, remaining);
        len = readImpl(buffer, 0, len);
        if (len == -1) {
          break;
        }
        // the same incremental body cap the read paths enforce: a skip()
        // that bypasses it lets a handler discarding the body
        // consume an unbounded chunked stream
        final long cap = server.config().getRequestMaxBodySize();
        totalRead += len;
        if (cap != ServerConfig.UNLIMITED && totalRead > cap) {
          throw new IOException("request body exceeds the configured maximum of " + cap + " bytes");
        }
        remaining -= len;
      }
      return n - remaining;
    }
  }

  private byte[] drainBuffer() {
    byte[] buffer = drainBuffer;
    if (buffer == null) {
      final int configured = server.config().getConnectionBufferSize();
      buffer = new byte[Math.max(UnsyncedBufferedInputStream.STAGING_BUFFER_SIZE, configured)];
      drainBuffer = buffer;
    }
    return buffer;
  }

  /**
   * read and discard up to l bytes or "eof" occurs,
   * (whichever is first). Then return true if the stream
   * is at eof (ie. all bytes were read) or false if not
   * (still bytes to be read).
   * Data that has not arrived yet is waited for, bounded by
   * connection.drainTimeout: a blocking read with no bound would stall the
   * response forever when the client stops sending its body, while giving
   * up immediately would drop keep-alive for slow clients that are still
   * sending a small body.
   */
  public boolean drain(long l) throws IOException {
    if (atEof()) {
      eof = true;
      return true;
    }
    final long waitMillis = server.config().getConnectionDrainTimeout();
    final long deadline = System.currentTimeMillis() + waitMillis;
    final var socket = t.connection.getSocket();
    final int previousTimeout = socket.getSoTimeout();
    try {
      socket.setSoTimeout((int) waitMillis);
      while (l > 0 && !server.isFinishing()) {
        if (atEof()) {
          // the stream is at eof without needing to read (e.g. a
          // zero length request body): readImpl would never be
          // called to set the flag, so check it here
          eof = true;
          return true;
        }
        final int available = in.available();
        l = available <= 0 ? drainNoData(l, deadline, socket) : drainWithData(l, available, deadline, socket);
        if (l == DRAIN_TIMEOUT) {
          return false;
        }
        if (l == DRAIN_EOF) {
          eof = true;
          return true;
        }
      }
      return false;
    } finally {
      try {
        socket.setSoTimeout(previousTimeout);
      } finally {
        t.connection.clearDraining();
      }
    }
  }

  private long drainNoData(final long l, final long deadline, final java.net.Socket socket) throws IOException {
    // nothing has arrived yet: block for the remaining window
    // instead of 10ms polling. one bounded read reacts
    // instantly to straggler bytes; polling at 10ms costs up to
    // 100 sleep/wake cycles plus ~100 available() calls per
    // teardown. the socket read timeout is set to the
    // remaining window and restored afterwards
    final long remaining = deadline - System.currentTimeMillis();
    if (remaining <= 0) {
      return DRAIN_TIMEOUT;
    }
    t.connection.markDraining();
    final int len = drainRead(socket, l, Integer.MAX_VALUE, (int) Math.min(remaining, Integer.MAX_VALUE));
    if (len == 0) {
      return DRAIN_TIMEOUT;
    }
    return len == -1 ? DRAIN_EOF : l - len;
  }

  private long drainWithData(final long l, final int available, final long deadline, final java.net.Socket socket)
      throws IOException {
    t.connection.markDraining();
    // the buffered bytes may not complete the chunk framing
    // (a withheld CRLF makes readImpl block in a socket read):
    // bound it with the same SoTimeout the empty branch uses, or
    // connection.drainTimeout is bypassed and the connection VT is
    // pinned until the cleaner's next connection.cleanerInterval pass
    // the REMAINING budget (deadline already includes the
    // wait): counting the wait twice (remaining + MAX) goes NEGATIVE
    // once elapsed exceeds 2s (a drip-fed chunked body
    // reaches that), and setSoTimeout(<0) throws
    // IllegalArgumentException; clamp to >=1ms
    final int len = drainRead(socket, l, available, (int) Math.max(deadline - System.currentTimeMillis(), 1));
    if (len == 0) {
      return DRAIN_TIMEOUT;
    }
    return len == -1 ? DRAIN_EOF : l - len;
  }

  /** returns bytes read (>0), 0 on socket timeout, -1 on EOF */
  private int drainRead(final java.net.Socket socket, final long l, final int limit, final int soTimeoutMillis)
      throws IOException {
    socket.setSoTimeout(soTimeoutMillis);
    try {
      final byte[] buffer = drainBuffer();
      final int len = (int) Math.min(Math.min(buffer.length, limit), l);
      return readImpl(buffer, 0, len);
    } catch (java.net.SocketTimeoutException e) {
      return 0;
    }
  }

}
