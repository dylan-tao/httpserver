package com.beeico.bixi.internal;

import java.io.EOFException;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * simple buffered input stream with no synchronization. mark/reset are not supported.
 */
public class UnsyncedBufferedInputStream extends FilterInputStream {

  /** EMPTY. */
  private static final byte[] EMPTY = new byte[0];

  /** STREAM_CLOSED. */
  private static final String STREAM_CLOSED = "Stream closed";

  /**
   * growth ceiling for the read buffer. raised once a connection is handed to
   * HTTP/2 so a full frame (max frame payload + 9-byte header) fits one fill;
   * h1 connections keep the configured connection.bufferSize.
   */
  private int bufferSize;

  /**
   * lazily allocated on first fill (connections that never read - e.g.
   * port probes - never pay for a buffer); null once closed. 16KB default:
   * large enough that a typical request (headers + small body) is read with
   * a single fill, small enough for many connections
   */
  protected byte[] buf = EMPTY;

  /**
   * The index one greater than the index of the last valid byte in
   * the buffer.
   * This value is always
   * in the range {@code 0} through {@code buf.length};
   * elements {@code buf[0]} through {@code buf[count-1]}
   * contain buffered input data obtained
   * from the underlying input stream.
   */
  protected int count;

  /**
   * The current position in the buffer. This is the index of the next
   * byte to be read from the {@code buf} array.
   * <p>
   * This value is always in the range {@code 0}
   * through {@code count}. If it is less
   * than {@code count}, then {@code buf[pos]}
   * is the next byte to be supplied as input;
   * if it is equal to {@code count}, then
   * the next {@code read} or {@code skip}
   * operation will require more bytes to be
   * read from the contained input stream.
   * @see java.io.BufferedInputStream
   */
  protected int pos;

  /**
   * invoked right before the underlying (potentially blocking) socket
   * read in fill(): lets the connection flush deferred response bytes
   * before it waits for more input, so a response is never stuck in the
   * output buffer behind a partially-received request
   */
  private Runnable preReadFlush;

  /**
   * set by the idle cleaner to request a shrink of the read buffer ON THE
   * READER THREAD. the h2 reader never passes a request boundary (it
   * parks inside processFrames for the connection's lifetime), so the
   * h1-only shrinkForNextRequest() safe point never runs for it and the
   * 16KB read buffer stayed resident on every idle h2 connection. the
   * cleaner only sets this FLAG (one volatile store); the swap itself
   * happens in fill(), the one point where the reader thread is between
   * buffers (pos/count already reset by fill's drained contract, no
   * other read in flight) - the byte[] field store publishes the swap
   * atomically. functionally safe for h2: full-frame bodies bypass this
   * buffer (the len >= bufferSize direct-read path), it only stages
   * 9-byte frame headers, and traffic resumes through fill()'s
   * small-buffer reallocation (then growBuffer on demand)
   */
  private volatile boolean shrinkRequested;

  /**
   * true while the reader is parked mid-line: bytes of an unterminated
   * line (request line or header line) have been consumed from the stream
   * buffer into {@link #lineBuf} but no LF has arrived yet. volatile:
   * written only by the reader thread inside readLine, read by the stop()
   * thread through the connection's busy check - a stop() that ignores it
   * abandons the half-received request at the sweep: stop(5) returns at once
   * while the connection sits parked on "GET / HTT". NOT consulted by the idle cleaner: a slowloris
   * connection must still be reclaimed by the 30s idle interval
   */
  private volatile boolean partialLine;

  /**
   * the small buffer an idle connection holds on either side of it: the reader
   * thread swaps the 16KB read buffer down to this size after each request
   * completes (before blocking on the socket for the next one) and fill()
   * grows it back on demand when a request needs more; the write side allocates
   * its first buffer at this size and returns to it when shrinking. a request
   * head plus a small body fits here, which is why nothing starts larger
   */
  public static final int STAGING_BUFFER_SIZE = 2048;

  /**
   * request bodies larger than this grow the read buffer from the small
   * idle size to the full bufferSize, so bulk body reads are 16KB, not
   * 2KB. related to STAGING_BUFFER_SIZE (the size grown from) and bufferSize
   * (grow target)
   */
  public static final int GROW_BODY_THRESHOLD = 8192;

  /**
   * request-boundary retention ceiling for a buffer on either side of the
   * connection. browser-sized header blocks (3-6KB) grow the 2KB buffer;
   * dropping them at every request boundary forces a grow + copy on the next
   * request, and the drop itself was the largest allocation site in the JFR
   * profile (one array per request). retain up to 8KB, only release genuinely
   * large bodies. a full idle release still drops to the 2KB buffer via
   * shrinkRequested in fill().
   */
  public static final int RETAIN_BUFFER_LIMIT = 8192;

  /**
   * reusable line buffer for {@link #readLine}: grown on demand. shrunk at
   * the start of each read when a previous long line grew it past 8KB, so
   * one huge line does not pin that memory for the connection's lifetime
   */
  private byte[] lineBuf;

  /**
   * the direct view handed out by the last readLine when the whole line
   * was already buffered (zero-copy fast path); null when the result
   * lives in {@link #lineBuf} instead. cleared at the start of every
   * readLine, so a stale view is never observable
   */
  private byte[] viewBuf;

  /** viewOffset. */
  private int viewOffset;

  public void setPreReadFlush(final Runnable r) { this.preReadFlush = r; }

  /**
   * true when pipelined request bytes are already buffered and waiting:
   * response completion can defer its flush (the whole batch flushes
   * once, when the input drains or right before the next blocking read)
   */
  public boolean hasBufferedInput() {
    return pos < count;
  }

  /**
   * Fill {@code b} completely from the buffer when enough bytes are already
   * available, bypassing read(byte[],int,int)'s available() probing and its
   * repeated virtual dispatch. Returns true on success, false when the buffer
   * cannot satisfy the whole request - the caller then uses the general loop.
   * Never returns partial data.
   */
  public boolean readFully(final byte[] b, final int len) throws IOException {
    ensureOpen();
    if (count - pos >= len) {
      System.arraycopy(buf, pos, b, 0, len);
      pos += len;
      return true;
    }
    return false;
  }

  /**
   * Read exactly {@code len} bytes into {@code b}, blocking as needed. Unlike
   * the general read path this never probes {@code in.available()}, so the h2
   * frame reader avoids an ioctl per frame. Large chunks grow the buffer back
   * to its ceiling first, restoring the full-frame buffer after an idle shrink.
   */
  public void readFullyExact(final byte[] b, final int len) throws IOException {
    ensureOpen();
    if (len < 0 || len > b.length) {
      throw new IndexOutOfBoundsException();
    }
    int off = 0;
    while (off < len) {
      int avail = count - pos;
      if (avail <= 0) {
        avail = refillExact(off, len);
      }
      final int n = Math.min(avail, len - off);
      System.arraycopy(getBufIfOpen(), pos, b, off, n);
      pos += n;
      off += n;
    }
  }

  private int refillExact(final int off, final int len) throws IOException {
    if (len - off >= GROW_BODY_THRESHOLD && getBufIfOpen().length < bufferSize) {
      growBuffer();
    }
    fill();
    final int avail = count - pos;
    if (avail <= 0) {
      if (off == 0) {
        throw new EOFException("end of stream detected");
      }
      throw new EOFException("connection closed mid-frame (read " + off + " of " + len + " bytes)");
    }
    return avail;
  }

  /**
   * Raise the growth ceiling for this stream. Called when a connection is
   * handed to HTTP/2: its frame payload plus the 9-byte header must fit in
   * one fill for the fast path to see a whole frame.
   */
  public void ensureBufferCapacity(final int size) {
    if (size > bufferSize) {
      bufferSize = size;
    }
  }

  /**
   * Check to make sure that underlying input stream has not been
   * nulled out due to close; if not return it;
   */
  private InputStream getInIfOpen() throws IOException {
    final InputStream input = in;
    if (input == null) {
      throw new IOException(STREAM_CLOSED);
    }
    return input;
  }

  /**
   * Throws IOException if the stream is closed (buf is null).
   */
  private void ensureOpen() throws IOException {
    if (buf == null) {
      throw new IOException(STREAM_CLOSED);
    }
  }

  /**
   * Throws IOException if the stream is closed (buf is null).
   */
  private byte[] getBufIfOpen() throws IOException {
    if (buf == null) {
      throw new IOException(STREAM_CLOSED);
    }
    return buf;
  }

  /**
   * the buffer size is the connection path's
   * {@code beeico.bixi.connection.bufferSize}; the buffer is not
   * allocated here: fill() starts at STAGING_BUFFER_SIZE and grows on demand
   */
  public UnsyncedBufferedInputStream(final InputStream in, final int size) {
    if (size <= 0) {
      throw new IllegalArgumentException("buffer size " + size);
    }
    super(in);
    this.bufferSize = size;
  }

  /** cleaner thread: request the fill() safe-point shrink (see above) */
  public void requestInputShrink() {
    shrinkRequested = true;
  }

  /** true when a readLine consumed bytes of a still-unterminated line */
  public boolean hasPartialLine() {
    return partialLine;
  }

  /** clear the partial-line mark (line complete, EOF, or stream reset) */
  private void clearPartialLine() {
    partialLine = false;
  }

  /**
   * Fills the buffer with more data.
   * This method also assumes that all data has been read in,
   * hence pos > count.
   */
  private void fill() throws IOException {
    pos = 0;
    count = 0;
    byte[] buffer = getBufIfOpen();
    if (buffer.length == 0) {
      // Start small, since a typical request (headers plus small body) is
      // served from one 2KB fill and the small buffer persists across
      // requests - small-request traffic pays no per-request buffer
      // allocation. Larger requests grow on demand through growBuffer, so
      // eagerly allocating 16KB here would churn 18KB per request
      buffer = new byte[STAGING_BUFFER_SIZE];
      buf = buffer;
    } else if (shrinkRequested) {
      // the idle cleaner asked for a shrink (requestInputShrink). fill
      // runs on the reader thread with the buffer drained (pos >= count
      // is this method's contract), so swapping the buffer HERE is the
      // same safe-point argument shrinkForNextRequest() makes at the h1
      // request boundary - no other read can be in flight. the new
      // buffer must be the SMALL one (not EMPTY): the read at the
      // bottom of this method needs a slot to land bytes in. one-shot:
      // the flag clears whether or not the buffer was already small
      shrinkRequested = false;
      if (buffer.length > STAGING_BUFFER_SIZE) {
        buffer = new byte[STAGING_BUFFER_SIZE];
        buf = buffer;
      }
    }
    final Runnable flushHook = preReadFlush;
    if (flushHook != null) {
      // the read below may block: push any deferred response bytes
      // out first (a no-op when the output buffer is empty)
      flushHook.run();
    }
    final int n = getInIfOpen().read(buffer);
    if (n > 0) {
      count = n;
    }
  }

  /**
   * Shrink the read buffer and line buffer for an idle connection. called
   * by the READER thread (the same thread that owns the buffer) after a
   * request completes and before blocking on the socket for the next one -
   * this is the safe point: no fill() is in progress, so there is no race.
   * the next fill() grows the buffer back to the full size on demand.
   */
  public void shrinkForNextRequest() {
    // buf is null once closed: the run loop checks !connection.closed
    // then calls this, but the cleaner/stop sweep can close in between
    if (buf == null) {
      return;
    }
    if (pos >= count && buf.length > RETAIN_BUFFER_LIMIT) {
      // drop only genuinely large buffers (big request bodies); keep
      // browser-header-sized ones (up to 8KB) so the next request does
      // not re-grow + re-copy from 2KB. full idle release still shrinks
      // to 2KB via the cleaner's shrinkRequested flag in fill().
      buf = EMPTY;
    }
    if (lineBuf != null && lineBuf.length > 256) {
      lineBuf = null;
    }
  }

  /**
   * grow the read buffer to the full size: called when a large request is
   * detected (a line spanning the small buffer, a declared large body, or
   * an h2 upgrade) so bulk reads are not stuck at the small idle size.
   * preserves any unconsumed buffered bytes
   */
  public void growBuffer() {
    growBufferTo(bufferSize);
  }

  /**
   * grow the read buffer to at least {@code needed}, rounded up to a power
   * of two and clamped to bufferSize. preserves unconsumed bytes; no-op
   * when the current buffer is already large enough.
   */
  public void growBufferTo(final int needed) {
    final byte[] b = buf;
    if (b == null || needed <= b.length) {
      return;
    }
    final long want = Math.max(needed, (long) STAGING_BUFFER_SIZE * 2);
    final int target = (int) Math.min(bufferSize, 1L << (64 - Long.numberOfLeadingZeros(want - 1)));
    if (target <= b.length) {
      return;
    }
    final byte[] grown = new byte[target];
    final int buffered = count - pos;
    if (buffered > 0) {
      System.arraycopy(b, pos, grown, 0, buffered);
    }
    pos = 0;
    count = buffered;
    buf = grown;
  }

  /**
   * Bulk line read for the request/header parsers: consumes bytes up to and
   * including the next LF. when the ENTIRE line is already buffered (the
   * common case - request lines and headers arrive far below the buffer
   * size), the result is a direct zero-copy view into the stream buffer;
   * only a line spanning a buffer boundary is accumulated into the
   * reusable internal buffer. one scan per line, zero or one arraycopy.
   * Returns the line length (excluding the LF), or -1 at EOF (partial line
   * content at EOF is discarded, as a per-byte reader that clears its
   * builder on EOF would). CR bytes are copied verbatim: the request-line
   * and header parsers apply different CR rules. Throws IOException when
   * the line exceeds {@code maxLen}.
   */
  public int readLine(final int maxLen) throws IOException {
    if (lineBuf == null) {
      lineBuf = new byte[256];
    } else if (lineBuf.length > 8192) {
      lineBuf = new byte[8192];
    }
    viewBuf = null;
    viewOffset = 0;
    int lineLen = 0;
    while (true) {
      final byte[] b = getBufIfOpen();
      final int lf = findLf(b, pos, count);
      // zero-copy fast path: the whole line (and its LF) sit in the
      // stream buffer - hand out a view instead of copying. valid
      // until the next readLine on this stream, exactly like the
      // accumulated buffer
      if (lf >= 0 && lineLen == 0) {
        return zeroCopyLine(b, lf, maxLen);
      }
      final int chunkEnd = lf >= 0 ? lf : count;
      final int avail = chunkEnd - pos;
      if (avail > 0) {
        lineLen = appendChunk(b, chunkEnd, lineLen, maxLen);
        pos = chunkEnd;
      }
      if (lf >= 0) {
        pos = lf + 1;
        clearPartialLine();
        return lineLen;
      }
      if (refillForLine(lineLen)) {
        return -1;
      }
    }
  }

  private int findLf(final byte[] b, final int from, final int to) {
    for (int i = from; i < to; i++) {
      if (b[i] == '\n') {
        return i;
      }
    }
    return -1;
  }

  private int zeroCopyLine(final byte[] b, final int lf, final int maxLen) throws IOException {
    final int len = lf - pos;
    if (len > maxLen) {
      clearPartialLine();
      throw new IOException("line too long (limit " + maxLen + " bytes)");
    }
    viewBuf = b;
    viewOffset = pos;
    pos = lf + 1;
    clearPartialLine();
    return len;
  }

  private int appendChunk(final byte[] b, final int chunkEnd, final int lineLen, final int maxLen) throws IOException {
    final int avail = chunkEnd - pos;
    if (lineLen + avail > maxLen) {
      clearPartialLine();
      throw new IOException("line too long (limit " + maxLen + " bytes)");
    }
    if (lineBuf.length < lineLen + avail) {
      lineBuf = java.util.Arrays.copyOf(lineBuf, Math.max(lineBuf.length * 2, lineLen + avail));
    }
    System.arraycopy(b, pos, lineBuf, lineLen, avail);
    return lineLen + avail;
  }

  /** returns true on EOF (caller returns -1), false to continue the line loop */
  private boolean refillForLine(final int lineLen) throws IOException {
    // no LF yet and line bytes are already consumed from the stream
    // buffer: mark the connection as mid-line BEFORE the blocking
    // fill below - stop(delay)'s busy check must see this state the
    // moment the reader parks: otherwise the request-line read window
    // between endRequest() and beginRequest() is invisible
    // to stop(), which returns immediately and abandons the
    // half-received request. cleared on line completion, EOF, and the
    // too-long exception. zero-cost when lines complete on the first
    // fill (the common case: the flag store never executes)
    if (lineLen > 0) {
      partialLine = true;
    }
    // no LF buffered. if part of a line is already accumulated the
    // line spans the whole small buffer (a long request line or
    // header): switch to the full size. lineLen == 0 means the
    // buffer is simply drained (e.g. waiting for the next request)
    // - the small buffer is correct there, growing would restore the
    // per-request 16KB churn this scheme exists to remove
    if (lineLen > 0 && getBufIfOpen().length < bufferSize) {
      growBuffer();
    }
    try {
      fill();
    } catch (IOException e) {
      // the connection is failing: the partial-line mark would leak a
      // busy signal on a dying connection
      clearPartialLine();
      throw e;
    }
    if (count <= 0) {
      clearPartialLine();
      return true;
    }
    return false;
  }

  /**
   * the buffer holding the last readLine result; valid until the next
   * readLine call on this stream. may be the stream buffer itself (a
   * zero-copy view) - combine with {@link #lineBufferOffset()}
   */
  public byte[] lineBuffer() {
    return viewBuf != null ? viewBuf : lineBuf;
  }

  /**
   * the start offset of the last readLine result within the array
   * returned by {@link #lineBuffer()}: 0 when the result was accumulated
   * into the internal buffer, the view start otherwise
   */
  public int lineBufferOffset() {
    return viewOffset;
  }

  /**
   * mark/reset are not supported: the buffer is swapped and shrunk by the
   * connection lifecycle, so a saved mark position is meaningless
   */
  @Override
  public boolean markSupported() {
    return false;
  }

  @Override
  public void mark(int readlimit) { /* no-op callback */ }

  @Override
  public void reset() throws IOException {
    throw new IOException("mark/reset not supported");
  }

  /**
   * See
   * the general contract of the {@code read}
   * method of {@code InputStream}.
   * @return the next byte of data, or {@code -1} if the end of the
   *         stream is reached.
   * @throws IOException if this input stream has been closed by
   *           invoking its {@link #close()} method,
   *           or an I/O error occurs.
   * @see java.io.FilterInputStream#in
   */
  @Override
  public int read() throws IOException {
    if (pos >= count) {
      fill();
      if (pos >= count) {
        return -1;
      }
    }
    return getBufIfOpen()[pos++] & 0xff;
  }

  /**
   * Read bytes into a portion of an array, reading from the underlying
   * stream at most once if necessary.
   */
  private int read1(final byte[] b, final int off, final int len) throws IOException {
    int avail = count - pos;
    if (avail <= 0) {
      // compare against the configured size, not buf.length: the buffer
      // is allocated lazily and may still be empty here
      if (len >= bufferSize) {
        // this direct read can block exactly like fill()'s: run the
        // pre-read flush hook here too. without it, a handler body
        // read with a large buffer (readAllBytes) bypassed the hook,
        // so a deferred pipelined response could sit in the output
        // buffer behind a partially-received body forever
        final Runnable flushHook = preReadFlush;
        if (flushHook != null) {
          flushHook.run();
        }
        return getInIfOpen().read(b, off, len);
      }
      fill();
      avail = count - pos;
      if (avail <= 0) {
        return -1;
      }
    }
    final int cnt = Math.min(avail, len);
    System.arraycopy(getBufIfOpen(), pos, b, off, cnt);
    pos += cnt;
    return cnt;
  }

  /**
   * Reads bytes from this byte-input stream into the specified byte array,
   * starting at the given offset.
   * <p> This method implements the general contract of the corresponding
   * {@link InputStream#read(byte[], int, int) read} method of
   * the {@link InputStream} class. As an additional
   * convenience, it attempts to read as many bytes as possible by repeatedly
   * invoking the {@code read} method of the underlying stream. This
   * iterated {@code read} continues until one of the following
   * conditions becomes true: <ul>
   * <li> The specified number of bytes have been read,
   * <li> The {@code read} method of the underlying stream returns
   * {@code -1}, indicating end-of-file, or
   * <li> The {@code available} method of the underlying stream
   * returns zero, indicating that further input requests would block.
   * </ul> If the first {@code read} on the underlying stream returns
   * {@code -1} to indicate end-of-file then this method returns
   * {@code -1}. Otherwise, this method returns the number of bytes
   * actually read.
   * <p> Subclasses of this class are encouraged, but not required, to
   * attempt to read as many bytes as possible in the same fashion.
   * @param b destination buffer.
   * @param off offset at which to start storing bytes.
   * @param len maximum number of bytes to read.
   * @return the number of bytes read, or {@code -1} if the end of
   *         the stream has been reached.
   * @throws IOException if this input stream has been closed by
   *           invoking its {@link #close()} method,
   *           or an I/O error occurs.
   * @throws IndexOutOfBoundsException {@inheritDoc}
   */
  @Override
  public int read(final byte[] b, final int off, final int len) throws IOException {
    ensureOpen();
    if ((off | len | (off + len) | (b.length - (off + len))) < 0) {
      throw new IndexOutOfBoundsException();
    } else if (len == 0) {
      return 0;
    }

    int n = 0;
    for (;;) {
      final int nread = read1(b, off + n, len - n);
      if (nread <= 0) {
        return (n == 0) ? nread : n;
      }
      n += nread;
      if (n >= len) {
        return n;
      }
      // if not closed but no bytes available, return
      final InputStream input = in;
      if (input != null && input.available() <= 0) {
        return n;
      }
    }
  }

  /**
   * See the general contract of the {@code skip}
   * method of {@code InputStream}.
   * @throws IOException if this input stream has been closed by
   *           invoking its {@link #close()} method,
   *           {@code in.skip(n)} throws an IOException,
   *           or an I/O error occurs.
   */
  @Override
  public long skip(final long n) throws IOException {
    ensureOpen();
    if (n <= 0) {
      return 0;
    }
    final long avail = (long) count - pos;

    if (avail <= 0) {
      // If no mark position set then don't keep in buffer
      return getInIfOpen().skip(n);
    }

    final long skipped = Math.min(avail, n);
    pos += (int) skipped;
    return skipped;
  }

  /**
   * Returns an estimate of the number of bytes that can be read (or
   * skipped over) from this input stream without blocking by the next
   * invocation of a method for this input stream. The next invocation might be
   * the same thread or another thread. A single read or skip of this
   * many bytes will not block, but may read or skip fewer bytes.
   * <p>
   * @return an estimate of the number of bytes that can be read (or skipped
   *         over) from this input stream without blocking.
   * @throws IOException if this input stream has been closed by
   *           invoking its {@link #close()} method,
   *           or an I/O error occurs.
   */
  @Override
  public int available() throws IOException {
    if (in == null) {
      throw new IOException(STREAM_CLOSED);
    }
    // since it is an estimate, avoid calling underlying stream if the buffer
    // has some bytes
    final int n = count - pos;
    if (n > 0) {
      return n;
    }
    return getInIfOpen().available();
  }

  /**
   * Closes this input stream and releases any system resources
   * associated with the stream.
   * Once the stream has been closed, further read(), available(), reset(),
   * or skip() invocations will throw an IOException.
   * Closing a previously closed stream has no effect.
   * @throws IOException if an I/O error occurs.
   */
  @Override
  public void close() throws IOException {
    if (buf != null) {
      buf = null;
      // FilterInputStream.close() is a bare in.close(): it never clears the
      // field, so available()'s documented post-close IOException was
      // unreachable - a stream with buffered bytes kept reporting a stale
      // pending count after teardown. The clear goes AFTER the delegate
      // close, not before: read(byte[],int,int) probes the delegate's
      // available() to decide whether to return buffered bytes or keep
      // looping, and a null published first turned that probe into a throw
      // that killed a connection mid-read on the h2 reader thread
      super.close();
      in = null;
    }
  }

  @Override
  public long transferTo(final OutputStream out) throws IOException {
    ensureOpen();
    final int avail = count - pos;
    if (avail > 0) {
      out.write(buf, pos, avail);
      pos = count;
    }
    long total = avail;
    while (true) {
      fill();
      if (count <= 0) {
        break;
      }
      out.write(buf, 0, count);
      total += count;
    }
    return total;
  }

}
