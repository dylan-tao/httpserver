/*
 * Copyright (c) 2005, 2022, Oracle and/or its affiliates. All rights reserved.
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
import com.beeico.bixi.internal.HeaderEntryTable;
import com.beeico.bixi.internal.UnsyncedBufferedInputStream;
import com.beeico.bixi.internal.UnsyncedBufferedOutputStream;

import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSocket;
import java.io.FilterInputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * encapsulates all the connection specific state for a HTTP/S connection
 * one of these is hung from the selector attachment and is used to locate
 * everything from that.
 */
class HttpConnection implements com.beeico.bixi.internal.ConnectionStateSource {

  private static final Logger logger = System.getLogger("com.beeico.bixi");

  /**
   * connection-owned lingering-close scratch. the drain runs on the
   * connection's own VT only, so a field is enough - and unlike a VT
   * ThreadLocal it can be sized to the bytes actually pending, avoiding
   * an 8KB allocation when only a few bytes need consuming.
   */
  private byte[] drainBuffer;

  HttpContextImpl context;

  /* low level stream that sits directly over channel */
  UnsyncedBufferedInputStream is;

  OutputStream os;

  final Socket socket;

  volatile boolean closed = false;

  volatile long lastActivityTime;

  volatile boolean inRequest;

  /**
   * absolute start of the current request, 0 when none in flight. Unlike
   * lastActivityTime (refreshed on every read/write) this is a deadline
   * anchor: a slow-drip client that sends 1 byte per second keeps the
   * activity clock fresh forever and would otherwise never time out.
   */
  volatile long requestStartedAt;

  /**
   * start time of the socket write currently blocked in the kernel, 0 when no
   * write is in flight. a blocking socket write has no OS timeout, so the
   * cleaner reads this to enforce connection.writeTimeout by closing a
   * connection whose single write made no progress for too long.
   */
  private final AtomicLong writeStartedAt = new AtomicLong();

  /**
   * reusable response-head assembly buffer: h1 responses are written on
   * the connection's single VT, so writeHeaders can reuse one scratch
   * across responses instead of allocating per response. retained up to
   * HEADER_SCRATCH_RETAIN_LIMIT; larger heads fall back to per-response
   * allocation so a huge-header application cannot pin memory
   */
  byte[] headerScratch;

  /**
   * capacity hint for the next response header table: learned from the
   * previous response on this connection so a browser-shaped response
   * (15+ fields) starts at the right size instead of allocating 16 and
   * resizing to 32. bounded so a pathological response cannot pin it.
   */
  private int responseHeaderCapacityHint = 16;

  private static final int RESPONSE_HEADER_HINT_MIN = 16;

  private static final int RESPONSE_HEADER_HINT_MAX = 128;

  /** one-entry response header table pool, single-threaded on this connection's h1 VT */
  private HeaderMap pooledResponseHeaders;

  private static final int RESPONSE_HEADER_RETAIN_LIMIT = 64;

  /** borrow a cleared response table; falls back to a fresh one sized by the learned hint */
  HeaderMap borrowResponseHeaders() {
    HeaderMap pooled = pooledResponseHeaders;
    if (pooled != null) {
      pooledResponseHeaders = null;
      return pooled;
    }
    return new HeaderMap(responseHeaderCapacityHint);
  }

  /** gated by connection.headerPoolingEnabled (on by default), like request-header pooling */
  void recycleResponseHeaders(HeaderMap map) {
    if (!config.getConnectionHeaderPoolingEnabled() || map == null || map.size() > RESPONSE_HEADER_RETAIN_LIMIT) {
      return;
    }
    map.clear();
    pooledResponseHeaders = map;
  }

  /**
   * capacity hint for the next request header table. a browser-shaped
   * request (15+ fields) would otherwise allocate 16 then resize to 32
   * on every keep-alive connection. bounded like the response side.
   */
  private int requestHeaderCapacityHint = 16;

  private static final int REQUEST_HEADER_HINT_MIN = 16;

  private static final int REQUEST_HEADER_HINT_MAX = 128;

  /** single-use-per-response wrapper, reset and reused on the same connection VT */
  private PlaceholderOutputStream placeholderOutputStream;

  /**
   * pre-encoded ISO-8859-1 bytes of response header names already
   * written on this connection: keep-alive connections re-emit the same
   * names every response (Date, Content-length, handler headers), so
   * writeHeaderLine's per-char writeAscii loop becomes one arraycopy.
   * deterministic (writeAscii is a pure function of the String), bounded
   * at 64 entries, single-threaded (the connection's writer thread, same
   * ownership as headerScratch), dies with the connection
   */
  private com.beeico.bixi.internal.OpenAddressingTable<String, byte[]> headerNameBytes;

  /**
   * the pre-encoded bytes for a name already written on this
   * connection, or null (first emission - cache it after writing)
   */
  byte[] cachedHeaderNameBytes(String name) {
    var m = headerNameBytes;
    return m == null ? null : m.get(name);
  }

  /** initial capacity for a response header table on this connection */
  int nextResponseHeaderCapacity() {
    return responseHeaderCapacityHint;
  }

  /** called after a response is finished with its final header count */
  void observeResponseHeaderCount(int count) {
    int needed = Math.min(count * HeaderEntryTable.LOAD_FACTOR_RECIPROCAL + 4, RESPONSE_HEADER_HINT_MAX);
    int want = RESPONSE_HEADER_HINT_MIN;
    while (want < needed && want < RESPONSE_HEADER_HINT_MAX) {
      want <<= 1;
    }
    // h2 closes exchanges concurrently on one connection: a plain assign
    // lets a small response undo a large one's lesson and reintroduce the
    // 16 -> 32 resize. keep the high-water mark (bounded by MAX).
    responseHeaderCapacityHint = Math.max(responseHeaderCapacityHint, Math.min(want, RESPONSE_HEADER_HINT_MAX));
  }

  /** called after a request's header table is detached for the exchange */
  void observeRequestHeaderCount(int count) {
    // HeaderEntryTable resizes when used >= capacity/2, so the table needs
    // ~2x the observed field count to hold the same load without resizing.
    int needed = Math.min(count * HeaderEntryTable.LOAD_FACTOR_RECIPROCAL + 4, REQUEST_HEADER_HINT_MAX);
    int want = REQUEST_HEADER_HINT_MIN;
    while (want < needed && want < REQUEST_HEADER_HINT_MAX) {
      want <<= 1;
    }
    // keep the high-water mark like the response side: alternating
    // large/small requests must not oscillate the hint 32<->64 and rehash
    // every other request. reset on idle via shrinkBuffers().
    requestHeaderCapacityHint = Math.max(requestHeaderCapacityHint, Math.min(want, REQUEST_HEADER_HINT_MAX));
    // push the learned capacity into the long-lived parse buffers before
    // detachHeaders() builds the next table from them. otherwise the hint
    // is learned but never used and every keep-alive request resizes 16->32.
    var b = parseBuffers;
    if (b != null) {
      b.updateCapacityHint(requestHeaderCapacityHint);
    }
  }

  /**
   * intern the just-written slice of the assembly buffer as the name's
   * encoded form; bounded: a connection emitting pathological unique
   * names stops interning rather than growing the table
   */
  void cacheHeaderNameBytes(String name, byte[] src, int off, int len) {
    if (len == 0 || name.isEmpty()) {
      return;
    }
    var m = headerNameBytes;
    if (m == null) {
      m = new com.beeico.bixi.internal.OpenAddressingTable<>(32);
      headerNameBytes = m;
    }
    if (m.size() >= 64) {
      return;
    }
    byte[] copy = new byte[len];
    System.arraycopy(src, off, copy, 0, len);
    m.put(name, copy);
  }

  /**
   * the connection's shared chunked-staging buffer. lent to ONE chunked
   * exchange at a time by borrowChunkBuffer(); the chunked body stream
   * runs on the connection's single writer thread and returns it at
   * close(). null while lent out - a concurrent (pipelined) chunked
   * exchange allocates privately instead
   */
  private byte[] chunkBuffer;

  /**
   * borrow the shared chunked-staging buffer, or null if another
   * exchange currently holds it
   */
  byte[] borrowChunkBuffer() {
    // null while lent out (the holder returns it in close()); a fresh
    // allocation when no buffer is available means every lend is
    // exclusive - a pipelined concurrent chunked exchange never shares
    byte[] b = chunkBuffer;
    if (b != null) {
      chunkBuffer = null;
    } else {
      b = new byte[ChunkedOutputStream.CHUNK_SIZE + ChunkedOutputStream.OFFSET + 2];
    }
    return b;
  }

  /** return a buffer borrowed via borrowChunkBuffer */
  void returnChunkBuffer(byte[] b) {
    chunkBuffer = b;
  }

  /**
   * set when the exchange hands the RAW streams to non-request-loop code
   * (101 upgrade, CONNECT tunnel): reads and writes then come from
   * different threads, so the pre-read flush hook must stand down - its
   * unsynchronized flush would race the external writer on this buffer
   */
  volatile boolean streamsHandedOff;

  /** guards the one-time activeTunnelExchanges increment for this connection */
  private final java.util.concurrent.atomic.AtomicBoolean tunnelCounted = new java.util.concurrent.atomic.AtomicBoolean(false);

  volatile long drainingAt;

  /**
   * the h2 protocol handler for h2c/h2 connections, set when the
   * connection is upgraded; null for plain h1. lets the idle cleaner
   * reach the h2 stream buffer pool for shrinking
   */
  // volatile: written by the connection's VT after registration into
  // allConnections; the cleaner (Timer thread) reads it to pick the h2
  // shrink path - a stale null would route it through the UNSYNCHRONIZED
  // h1 buffer shrink against concurrent h2 frame writes
  volatile com.beeico.bixi.http2.internal.Http2Connection http2Connection;

  /**
   * requests served on this connection. AtomicLong: increments are
   * single-writer in practice (the h1 connection VT, or the h2 reader
   * thread at HEADERS dispatch; an h2c upgrade hands the SAME thread
   * between the roles), but a volatile long increment is a non-atomic
   * read-modify-write that SpotBugs rightly flags
   * (VO_VOLATILE_INCREMENT) and the saving was nanoseconds per request -
   * the RMW stays (a volatile-long downgrade was attempted and reverted
   * by the static gate)
   */
  final AtomicLong requestCount = new AtomicLong();

  /**
   * cached connection endpoints; a socket's peer and local addresses
   * never change over its lifetime
   */
  private volatile InetSocketAddress remoteAddress;

  private volatile InetSocketAddress localAddress;

  @Override
  public long requestCount() {
    return requestCount.get();
  }

  @Override
  public void incrementRequestCount() {
    requestCount.incrementAndGet();
  }

  private final String connectionId;

  @Override
  public boolean isClosed() { return closed; }

  @Override
  public ServerConfig config() {
    return config;
  }

  private final ServerConfig config;

  private final ServerImpl server;

  HttpConnection(Socket socket, ServerImpl server) throws IOException {
    this.socket = socket;
    this.server = Objects.requireNonNull(server, "null server");
    this.config = server.config();
    this.is = new UnsyncedBufferedInputStream(new ActivityTrackingInputStream(socket.getInputStream()),
        config.getConnectionBufferSize());
    // configured size + 64: a full 16KB h2 DATA frame plus its 9-byte
    // frame header accumulate and flush as ONE write/packet. with a plain
    // 16KB buffer the payload bypasses the buffer and the header is
    // flushed as a separate 9-byte syscall (and, with TCP_NODELAY on, a
    // separate packet) per frame
    this.os = new UnsyncedBufferedOutputStream(new ActivityTrackingOutputStream(socket.getOutputStream()),
        (int) Math.min(config.getConnectionBufferSize() + 64L, Integer.MAX_VALUE));
    // writev fast path: on a plain (non-TLS) channel-backed socket, a body
    // chunk that bypasses the buffer coalesces with the pending response
    // head in ONE gathering write instead of flush+write. TLS ciphertext
    // must keep flowing through the SSLSocket; h2 frames are never larger
    // than the buffer so the path stays dormant there
    if (!(socket instanceof SSLSocket) && socket.getChannel() != null) {
      // stamp the writev traffic on the activity clock like buffered writes,
      // and bracket the actual channel write so a stalled gather write is
      // covered by connection.writeTimeout exactly like a buffered write
      ((UnsyncedBufferedOutputStream) this.os)
          .setGatherTarget(com.beeico.bixi.internal.ActivityTrackingChannel.of(socket.getChannel(),
              () -> lastActivityTime = System.currentTimeMillis(), () -> writeStartedAt.set(System.currentTimeMillis()), () -> {
                writeStartedAt.set(0L);
                lastActivityTime = System.currentTimeMillis();
              }));
    }
    // flush deferred response bytes right before a blocking input read:
    // a response deferred because pipelined requests were waiting can
    // never get stuck behind a partially-received request. skipped for
    // h2 connections - their frame writes come from handler threads and
    // would race this reader-thread flush on the shared output buffer
    // (h2 flushes under the connection lock instead)
    this.is.setPreReadFlush(() -> {
      if (http2Connection == null && !streamsHandedOff) {
        try {
          os.flush();
        } catch (IOException e) {
          throw new java.io.UncheckedIOException(e);
        }
      }
    });
    // the cleaner's output-shrink request executes here:
    // fill()'s pre-read safe point runs on this connection's own VT (the
    // guard mirrors the cleaner's h1 branch - h2 shrinks directly under
    // its own locks). see requestOutputShrink
    this.is.outputShrinkHook = () -> {
      if (http2Connection == null && !streamsHandedOff) {
        shrinkBuffers();
      }
    };
    connectionId = "[" + socket.getLocalPort() + "." + socket.getPort() + "]";
  }

  // ---- lifecycle semantics (the encapsulation seam) -------------------------
  // these wrap volatile state that no OTHER class writes directly
  // (ServerImpl: inRequest x6 + http2Connection; ExchangeImpl:
  // streamsHandedOff/headerScratch; FramedInputStream:
  // drainingAt). the fields stay package-visible for the cleaner's reads
  // (busy checks) but every WRITE goes through a method with a name.

  /** mark this connection as mid-request (request-parse/handle window). */
  void beginRequest() {
    inRequest = true;
    beginRequestClock();
  }

  /** clear the mid-request mark (response sent or connection parking). */
  void endRequest() {
    inRequest = false;
    endRequestClock();
  }

  /**
   * start the absolute request deadline. Called from beginRequest() (after
   * the full header block is read) so a slow-drip REQUEST BODY - which
   * refreshes lastActivityTime on every byte - is still bounded by the
   * request's absolute start time. The request-line/header read window is
   * deliberately NOT covered: a parked keep-alive connection and a
   * slowloris partial line are indistinguishable there, and the project
   * reclaims those via the idle interval (see hasPartialLine()).
   */
  void beginRequestClock() {
    requestStartedAt = System.currentTimeMillis();
  }

  /**
   * stop the absolute deadline when the exchange completes. Distinct from
   * endRequest(): a keep-alive connection leaves inRequest=true while
   * parked between requests, but the request CLOCK must be cleared there or
   * the cleaner would close it at "previous request start + timeout".
   */
  void endRequestClock() {
    requestStartedAt = 0;
  }

  /** absolute age of the current request in ms, 0 when none in flight. */
  long requestAgeMillis(long now) {
    long started = requestStartedAt;
    return started == 0 ? 0 : now - started;
  }

  /**
   * attach the h2 protocol handler at the h2c/ALPN upgrade: the connection
   * switches from the h1 request loop to h2 frame processing. volatile
   * publish semantics unchanged (written by the connection VT before
   * registration into allConnections; the cleaner reads it to pick the h2
   * shrink path)
   */
  void attachHttp2(com.beeico.bixi.http2.internal.Http2Connection http2) {
    http2Connection = http2;
  }

  /**
   * raw streams handed to non-request-loop code (101 upgrade / CONNECT
   * tunnel): the pre-read flush hook must stand down - its unsynchronized
   * flush would race the external writer
   */
  void handOffStreams() {
    streamsHandedOff = true;
    // the exchange's doFilter stays blocked until the tunnel closes;
    // exclude it from idle accounting so deep-idle can still run. CAS
    // guards against concurrent handoff calls double-counting.
    if (tunnelCounted.compareAndSet(false, true)) {
      server.exchangeEnteredTunnel();
    }
  }

  /**
   * scratch for the RST-prevention drain in close(). SSL cannot trust
   * available(), so it uses the full 8KB; plain sockets use the pending
   * byte count, clamped to [512, 8192]. called only by the owning thread.
   */
  private byte[] drainScratch(int pending) {
    int want = Math.min(8192, Math.max(512, pending));
    byte[] b = drainBuffer;
    if (b == null || b.length < want) {
      b = new byte[want];
      drainBuffer = b;
    }
    return b;
  }

  /**
   * true when a partially received (unterminated) request or header line is
   * pending: in-flight parse work for stop(delay)'s busy check only, NOT the
   * idle cleaner's - a slowloris partial line must stay reclaimable by the
   * idle interval, only stop() must wait out its delay for it
   */
  boolean hasPartialLine() {
    return is.hasPartialLine();
  }

  /**
   * the h1 parse state (header table + line builders), handed to each
   * HttpRequestParser. it lives on the connection rather than in a ThreadLocal because a
   * ThreadLocal dies only with the parked VT, so the
   * idle cleaner could never reclaim it (~430B per idle connection). null while
   * shrunk - re-created on demand at the next request
   */
  private HttpRequestParser.ParseBuffers parseBuffers;

  /** the connection's parse buffers, lazily (re-)created */
  HttpRequestParser.ParseBuffers parseBuffers() {
    var b = parseBuffers;
    if (b == null) {
      b = new HttpRequestParser.ParseBuffers(requestHeaderCapacityHint);
      parseBuffers = b;
    }
    return b;
  }

  /** start the close-drain window (peer asked to close). */
  void markDraining() {
    drainingAt = System.currentTimeMillis();
  }

  /**
   * the idle cleaner's h1 shrink request: rides the input
   * stream's shrink-request flag - fill() consumes it at its pre-read safe
   * point (the M2 requestInputShrink mechanism) together with the input
   * shrink. the connection's own VT executes the output-side shrink there
   * (an unlocked buf/count swap from the cleaner would race the VT's
   * writes, and a request-boundary flag never reaches a parked idle
   * connection without churning every low-frequency poller past the QUIET
   * threshold)
   */
  void requestOutputShrink() {
    is.requestOutputShrink();
  }

  /** clear the close-drain window (drain completed). */
  void clearDraining() {
    drainingAt = 0;
  }

  /**
   * publish the response-head scratch for the next response on this
   * connection's single writer VT
   */
  void setHeaderScratch(byte[] head) { headerScratch = head; }

  /** borrow a reset response-body placeholder (single writer per connection) */
  PlaceholderOutputStream borrowPlaceholder() {
    PlaceholderOutputStream p = placeholderOutputStream;
    if (p == null) {
      return new PlaceholderOutputStream(null);
    }
    placeholderOutputStream = null;
    p.setWrappedStream(null);
    return p;
  }

  /** return a closed placeholder for the next response on this connection */
  void returnPlaceholder(PlaceholderOutputStream p) {
    if (p != null) {
      // keep wrapped as-is until borrow(): a handler that writes after
      // close still hits the closed stream instead of the next response
      placeholderOutputStream = p;
    }
  }

  /**
   * true when pipelined request bytes are already buffered and waiting:
   * lets response completion defer its flush so a pipelined batch
   * coalesces into one socket write instead of one per response
   */
  boolean hasBufferedInput() {
    return is.hasBufferedInput();
  }

  @Override
  public SSLSession getSSLSession() { return (socket instanceof SSLSocket ssl) ? ssl.getSession() : null; }

  @Override
  public long lastActivityTime() {
    return lastActivityTime;
  }

  @Override
  public void setLastActivityTime(long t) { lastActivityTime = t; }

  @Override
  public boolean isSSL() { return socket instanceof SSLSocket; }

  @Override
  public String toString() {
    return connectionId;
  }

  @Override
  public InetSocketAddress getRemoteAddress() {
    // per-connection addresses are immutable: cache them instead of
    // allocating two InetSocketAddress objects on every exchange's
    // getRemoteAddress()/getLocalAddress() calls
    if (remoteAddress == null) {
      remoteAddress = (InetSocketAddress) socket.getRemoteSocketAddress();
    }
    return remoteAddress;
  }

  @Override
  public InetSocketAddress getLocalAddress() {
    if (localAddress == null) {
      localAddress = (InetSocketAddress) socket.getLocalSocketAddress();
    }
    return localAddress;
  }

  void setContext(HttpContextImpl ctx) { context = ctx; }

  Socket getSocket() { return socket; }

  /**
   * the socket's channel for the sendfile fast path
   * ({@link SendfileOutputStream}): FileChannel.transferTo writes the body
   * straight to it, bypassing the buffered output. null when the socket is
   * TLS-wrapped (the ciphertext must go through the SSLSocket) or not
   * channel-backed (never, with this server's channel-backed accept)
   */
  java.nio.channels.WritableByteChannel sendfileChannel() {
    if (socket instanceof SSLSocket) {
      return null;
    }
    return socket.getChannel();
  }

  /**
   * guards the close transition (flush/close stream + drain). JEP 491
   * (JDK 24) removed virtual-thread carrier pinning on synchronized, so a
   * plain monitor is sufficient even though close() does blocking I/O.
   */
  private final Object closeLock = new Object();

  /**
   * one-shot latch for the connectionOpened listener event: a concurrent
   * stop()/cleaner close can win the race against the dispatcher's
   * post-registration fire, and the listener must never see closed before
   * opened - close() falls back to firing the open event itself
   */
  private final AtomicBoolean openedFired = new AtomicBoolean();

  /** fires connectionOpened exactly once per connection */
  void fireConnectionOpened() {
    if (openedFired.compareAndSet(false, true)) {
      server.fireConnectionOpened(getRemoteAddress());
    }
  }

  void close() {
    close(true);
  }

  /**
   * close the connection.
   * @param flushResponse true from the connection's own thread: deliver a
   *          pending coalesced response (the pipelining optimization defers its
   *          flush until here). false from the cleaner/stop threads: a stalled
   *          peer's full kernel send buffer must not block connection management
   *          on the shared Timer thread - the response is doomed anyway
   */
  void close(boolean flushResponse) {
    synchronized (closeLock) {
      if (closed) {
        return;
      }
      closed = true;
      fireConnectionOpened();
      server.fireConnectionClosed(getRemoteAddress());

      if (requestCount.get() == 0) {
        // a client probing the port (connect + close) lands here - debug,
        // not a warning, or TCP health checks flood the log
        if (logger.isLoggable(Level.DEBUG)) {
          logger.log(Level.DEBUG, () -> "closing connection: remote " + socket.getRemoteSocketAddress() + " with 0 requests");
        }
      } else if (logger.isLoggable(Level.TRACE)) {
        logger.log(Level.TRACE, () -> "closing connection: remote " + socket.getRemoteSocketAddress());
      }

      if (socket.isClosed()) {
        return;
      }

      var h2 = http2Connection;

      // 1. FLUSH BEFORE is.close(): is.close() closes the socket, so
      // flushing after it can throw SocketException with the
      // response still buffered - silently discarded. the fuzzer
      // and the JDK differential both caught this: a pipelined
      // request after Connection: close received 0 bytes
      if (flushResponse) {
        try {
          if (h2 == null) {
            os.flush();
          } else if (h2.tryLock()) {
            try {
              os.flush();
            } finally {
              h2.unlock();
            }
          } // else: a stalled frame write holds the lock; skip
        } catch (IOException e) {
          logger.log(Level.TRACE, "error flushing output stream", e);
        }
      }

      // 2. consume whatever the peer already sent so the kernel
      // receive queue is empty at close: closing with unread data
      // makes TCP send RST instead of FIN, and the RST purges the
      // client's receive queue - erasing a response it was
      // entitled to read (RFC 9112 9.6).
      // HARD wall-clock deadline (the SoTimeout alone only bounds a
      // read when NO data arrives - a peer trickling 1 byte per
      // interval kept the loop returning forever, pinning the
      // closing thread while it holds closeLock: stop() and the
      // cleaner parked behind it). short per-read timeout so a
      // quiet peer costs at most one 50ms wait; plain sockets skip
      // entirely when nothing is pending.
      // OWNING THREAD ONLY: for SSL sockets AppInputStream.read takes
      // an UNTIMED readLock that the connection's own VT holds while
      // parked on the next keep-alive request - a management-thread
      // drain blocks on that lock BEFORE any SoTimeout applies and
      // wedges the single cleaner Timer (or stop()) server-wide.
      // the JDK's own deplete() uses tryLock for exactly this.
      // management closes accept the residual RST risk instead
      try {
        boolean ssl = socket instanceof javax.net.ssl.SSLSocket;
        boolean owningThread = flushResponse;
        if (owningThread) {
          // a close indication is only a statement about the NEXT request /
          // the declared body: bytes can still sit in the receive queue
          // (trailing pipelined bytes, unread body, TLS close_notify).
          // Skipping the drain over queued data makes TCP send RST, which
          // erases the response the client has not read yet. A plain socket
          // with nothing available still skips without waiting.
          int pending = ssl ? 8192 : socket.getInputStream().available();
          if (ssl || pending > 0) {
            long drainDeadline = System.currentTimeMillis() + 250;
            socket.setSoTimeout(50);
            var raw = socket.getInputStream();
            byte[] scratch = drainScratch(pending);
            try {
              while (raw.read(scratch) != -1) {
                if (System.currentTimeMillis() >= drainDeadline) {
                  break;
                }
              }
            } finally {
              // the connection is closing; do not pin the scratch array
              drainBuffer = null;
            }
          }
        }
      } catch (IOException ignored) {}

      // 3. close everything
      try {
        is.close();
      } catch (IOException e) {
        logger.log(Level.TRACE, "error closing input stream", e);
      }
      if (h2 == null && flushResponse) {
        // h1 only, and only from the owning thread: os.close()
        // flushes any residue, which can block on a stalled peer -
        // acceptable on the connection's own thread, never on the
        // cleaner Timer. h2 skips os.close() entirely: its
        // flushBuffer without the connection lock tears frames
        try {
          os.close();
        } catch (IOException e) {
          logger.log(Level.TRACE, "error closing output stream", e);
        }
      }
      try {
        socket.close();
      } catch (IOException e) {
        logger.log(Level.TRACE, "error closing socket", e);
      }
    }
  }

  InputStream getInputStream() { return is; }

  OutputStream getOutputStream() { return os; }

  /**
   * Shrink the internal buffers for an idle connection: the 16KB output
   * buffer and (for h2) the pooled stream buffers are released. the next
   * write/stream re-allocates on demand. only call when the connection
   * is idle (not in a request) and no write is in progress.
   */
  void shrinkBuffers() {
    // the h1 parse state: h1-only, but an h2c connection may have parsed
    // h1 requests before the upgrade, so drop it on both branches
    parseBuffers = null;
    // the request-header hint is a high-water mark while the connection is
    // hot; on a full idle release forget the peak so a connection that once
    // saw a 60-field request does not keep a 128-slot table forever
    requestHeaderCapacityHint = REQUEST_HEADER_HINT_MIN;
    // drop the pooled h1 response table on idle so a connection that once
    // served a 64-field response does not retain it indefinitely
    pooledResponseHeaders = null;
    if (http2Connection != null) {
      // h2 frame writes go through this connection's output buffer from
      // handler threads under the h2 connection lock: shrink it while
      // holding that lock, or the buf swap races a concurrent write
      http2Connection.shrinkConnectionOutputBuffer();
      http2Connection.shrinkBuffers();
      // the response-head encode scratch: this is the only pass that
      // shrinks it, so an idle connection would otherwise keep its peak
      // capacity
      http2Connection.shrinkHeaderBlockScratch();
      // an h2c connection may have served h1 responses before the
      // upgrade: the head-assembly scratch is only touched by this
      // connection's single VT, so it is releasable on the h2 branch
      // too (ALPN h2 never allocates it - the null store is free)
      headerScratch = null;
      // the h2 reader parks inside processFrames and never passes the
      // h1 request-boundary safe point, so the 16KB input buffer
      // cannot be swapped here: only REQUEST the shrink - the reader
      // performs it at its next fill() (the ping keepalive wakes it
      // within ~1s; with pings disabled the buffer survives until the
      // 30s idle close)
      is.requestInputShrink();
    } else if (os instanceof UnsyncedBufferedOutputStream nos) {
      // FULL idle release: drop even the small staging buffer. the
      // request-boundary path keeps 2-8KB buffers so a keep-alive
      // connection does not re-allocate on every response
      nos.releaseBuffer();
      // the read buffer is likewise retained up to 8KB across request
      // boundaries now; ask fill() to bring it back to 2KB on this idle
      // connection (the reader thread owns the swap at its safe point)
      is.requestInputShrink();
      // the response-head assembly scratch: only touched by this
      // connection's single VT during request processing, so it is
      // safe to release here (same argument as the output buffer)
      headerScratch = null;
      // the chunked-staging buffer is only held while lent out to a
      // chunked exchange (the holder returns it at close), and the
      // name-encoding table is single-VT like the scratch: both are
      // idle here and re-allocate on demand on the next response
      chunkBuffer = null;
      headerNameBytes = null;
    }
  }

  /**
   * request-boundary shrink of ONLY the output staging buffer. unlike
   * shrinkBuffers() this keeps headerScratch / headerNameBytes /
   * chunkBuffer: dropping those on every request would defeat the
   * pre-encoded header-name cache and force re-encoding the same names.
   * the staged buffer itself is retained up to 8KB (only oversized ones
   * are released) so a keep-alive connection does not allocate a fresh
   * 2KB array per response. called on the connection VT after the
   * previous response was fully flushed, so count == 0.
   */
  void shrinkOutputBuffer() {
    if (os instanceof UnsyncedBufferedOutputStream nos) {
      nos.shrinkBuffers();
    }
  }

  HttpContextImpl getHttpContext() { return context; }

  private class ActivityTrackingInputStream extends FilterInputStream {

    private ActivityTrackingInputStream(InputStream inputStream) {
      super(inputStream);
      lastActivityTime = System.currentTimeMillis();
    }

    @Override
    public int read() throws IOException {
      try {
        return super.read();
      } finally {
        lastActivityTime = System.currentTimeMillis();
      }
    }

    @Override
    public long skip(long n) throws IOException {
      try {
        return super.skip(n);
      } finally {
        lastActivityTime = System.currentTimeMillis();
      }
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
      try {
        return super.read(b, off, len);
      } finally {
        lastActivityTime = System.currentTimeMillis();
      }
    }

  }

  private class ActivityTrackingOutputStream extends FilterOutputStream {

    private ActivityTrackingOutputStream(OutputStream outputStream) {
      super(outputStream);
      lastActivityTime = System.currentTimeMillis();
    }

    @Override
    public void write(int b) throws IOException {
      long token = beginWrite();
      try {
        out.write(b);
      } finally {
        endWrite(token);
      }
    }

    @Override
    public void write(byte[] b, int off, int len) throws IOException {
      long token = beginWrite();
      try {
        out.write(b, off, len);
      } finally {
        endWrite(token);
      }
    }

  }

  /** mark a socket write as started; returns the token endWrite matches */
  private long beginWrite() {
    long now = System.currentTimeMillis();
    writeStartedAt.set(now);
    return now;
  }

  /** clear the write marker (compareAndSet: a concurrent writer keeps its own) and refresh activity */
  private void endWrite(long token) {
    writeStartedAt.compareAndSet(token, 0L);
    lastActivityTime = System.currentTimeMillis();
  }

  /** absolute age of the socket write in flight in ms, 0 when none is in progress */
  long writeAgeMillis(long now) {
    long started = writeStartedAt.get();
    return started == 0 ? 0 : now - started;
  }

}
