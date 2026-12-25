package com.beeico.bixi.internal;

import com.beeico.bixi.testutil.Await;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * direct coverage for the connection read buffer. Almost all of its behavior is
 * invisible to request-level tests: the zero-copy line view versus the
 * accumulated one, the buffer sizes that decide whether a socket read happens,
 * the safe-point shrinks the idle cleaner requests, and the partial-line flag
 * stop() reads. Those are the contracts that break silently (a view aliasing the
 * wrong offset, a shrink that eats unread bytes) while every HTTP test still
 * passes.
 */
public class UnsyncedBufferedInputStreamTest {

  /**
   * hands out canned chunks the way a socket does - one chunk per read, never
   * more than asked for - and can park a read until the test releases it
   */
  static final class Scripted extends InputStream {

    private final Deque<byte[]> chunks = new ArrayDeque<>();

    private byte[] leftover;

    private int leftoverPos;

    /** the buffer capacity fill() handed each read(byte[]) call */
    final List<Integer> fillCapacities = new ArrayList<>();

    int directReads;

    int skips;

    boolean closed;

    int parkOnRead = -1;

    boolean released;

    final CountDownLatch parked = new CountDownLatch(1);

    /** park the {@code n}th fill read (1-based), so earlier chunks still arrive */
    Scripted parkOnFill(int n) {
      parkOnRead = n;
      return this;
    }

    synchronized Scripted feed(String text) {
      chunks.add(text.getBytes(StandardCharsets.UTF_8));
      return this;
    }

    synchronized Scripted feed(byte[] bytes) {
      chunks.add(bytes);
      return this;
    }

    synchronized void release() {
      released = true;
      notifyAll();
    }

    private synchronized void takePark() {
      parked.countDown();
      while (!released) {
        try {
          wait();
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          return;
        }
      }
    }

    /** one chunk per call, capped by the caller's room: like a socket read */
    private int transfer(byte[] b, int off, int len) {
      while (true) {
        if (leftover == null) {
          byte[] next = chunks.poll();
          if (next == null) {
            return -1;
          }
          leftover = next;
          leftoverPos = 0;
        }
        int n = Math.min(len, leftover.length - leftoverPos);
        if (n > 0) {
          System.arraycopy(leftover, leftoverPos, b, off, n);
          leftoverPos += n;
          if (leftoverPos >= leftover.length) {
            leftover = null;
          }
          return n;
        }
        leftover = null;
      }
    }

    @Override
    public synchronized int read() throws IOException {
      byte[] one = new byte[1];
      int n = transfer(one, 0, 1);
      return n < 0 ? -1 : one[0] & 0xff;
    }

    @Override
    public synchronized int read(byte[] b) throws IOException {
      fillCapacities.add(b.length);
      if (fillCapacities.size() == parkOnRead) {
        takePark();
      }
      return transfer(b, 0, b.length);
    }

    @Override
    public synchronized int read(byte[] b, int off, int len) throws IOException {
      directReads++;
      if (directReads == parkOnRead) {
        takePark();
      }
      return transfer(b, off, len);
    }

    @Override
    public synchronized long skip(long n) {
      skips++;
      byte[] scratch = new byte[(int) Math.min(n, 8192)];
      int nread = transfer(scratch, 0, scratch.length);
      return Math.max(nread, 0);
    }

    @Override
    public synchronized int available() {
      int remaining = leftover == null ? 0 : leftover.length - leftoverPos;
      for (byte[] chunk : chunks) {
        remaining += chunk.length;
      }
      return remaining;
    }

    @Override
    public void close() {
      closed = true;
    }

  }

  private static String readView(UnsyncedBufferedInputStream stream, int len) {
    return new String(stream.lineBuffer(), stream.lineBufferOffset(), len, StandardCharsets.UTF_8);
  }

  @Test
  public void constructorRejectsNonPositiveSizes() {
    Assertions.assertThrows(IllegalArgumentException.class, () -> new UnsyncedBufferedInputStream(new Scripted(), 0));
    Assertions.assertThrows(IllegalArgumentException.class, () -> new UnsyncedBufferedInputStream(new Scripted(), -1));
    Assertions.assertEquals(new UnsyncedBufferedInputStream(new Scripted(), 16384).buf.length, 0,
        "the buffer is allocated lazily, so a port probe never pays for one");
  }

  /**
   * the no-churn scheme: fill() starts at the idle size rather than the
   * configured 16KB, so small keep-alive traffic allocates nothing per request
   */
  @Test
  public void firstFillAllocatesTheSmallBuffer() throws IOException {
    Scripted scripted = new Scripted().feed("GET / HTTP/1.1\n");
    UnsyncedBufferedInputStream stream = new UnsyncedBufferedInputStream(scripted, 16384);
    Assertions.assertEquals(stream.readLine(100), 14);
    Assertions.assertEquals(stream.buf.length, 2048, "fill() must start at the idle read size");
    Assertions.assertEquals(scripted.fillCapacities, List.of(2048));
  }

  /**
   * the fast path hands out a view of the stream buffer itself. if it ever
   * copied, or reported the wrong offset, the request-line parser would read
   * stale or shifted bytes while every test still passed
   */
  @Test
  public void readLineViewsAFullyBufferedLineWithoutCopying() throws IOException {
    Scripted scripted = new Scripted().feed("GET /a HTTP/1.1\nHost: h\n\n");
    UnsyncedBufferedInputStream stream = new UnsyncedBufferedInputStream(scripted, 16384);

    Assertions.assertEquals(stream.readLine(100), 15);
    Assertions.assertSame(stream.lineBuffer(), stream.buf, "the whole line was buffered: no copy allowed");
    Assertions.assertEquals(stream.lineBufferOffset(), 0);
    Assertions.assertEquals(readView(stream, 15), "GET /a HTTP/1.1");

    Assertions.assertEquals(stream.readLine(100), 7);
    Assertions.assertEquals(stream.lineBufferOffset(), 16, "the view must advance past the consumed LF");
    Assertions.assertEquals(readView(stream, 7), "Host: h");

    Assertions.assertEquals(stream.readLine(100), 0, "the blank separator line is a zero-length view");
    Assertions.assertEquals(scripted.fillCapacities.size(), 1, "the entire head came from one fill");
    Assertions.assertFalse(stream.hasPartialLine());
  }

  /** CR handling belongs to the parsers, so the reader must not eat it */
  @Test
  public void carriageReturnsStayInTheLine() throws IOException {
    UnsyncedBufferedInputStream stream =
        new UnsyncedBufferedInputStream(new Scripted().feed("GET / HTTP/1.1\r\nHost: h\r\n"), 16384);
    Assertions.assertEquals(stream.readLine(100), 15);
    Assertions.assertEquals(readView(stream, 15), "GET / HTTP/1.1\r");
    Assertions.assertEquals(stream.readLine(100), 8);
    Assertions.assertEquals(readView(stream, 8), "Host: h\r");
  }

  /** a line spanning chunks falls back to the accumulated buffer at offset 0 */
  @Test
  public void readLineAccumulatesAcrossChunkBoundaries() throws IOException {
    Scripted scripted = new Scripted().feed("GET /spi").feed("der/path HTTP/1.1\n");
    UnsyncedBufferedInputStream stream = new UnsyncedBufferedInputStream(scripted, 16384);

    int len = stream.readLine(100);
    Assertions.assertEquals(len, 25);
    Assertions.assertNotSame(stream.lineBuffer(), stream.buf, "an accumulated line lives in the line buffer");
    Assertions.assertEquals(stream.lineBufferOffset(), 0, "accumulation always starts at index 0");
    Assertions.assertEquals(new String(stream.lineBuffer(), 0, len, StandardCharsets.UTF_8), "GET /spider/path HTTP/1.1");
    Assertions.assertEquals(scripted.fillCapacities.size(), 2);
    Assertions.assertEquals(stream.buf.length, 16384, "a line that spans the small buffer grows it to full size");
  }

  /**
   * stop(delay)'s busy check must see a half-received
   * request the moment the reader parks, or shutdown silently abandons it
   */
  @Test
  public void partialLineIsVisibleWhileTheReaderParks() throws Exception {
    Scripted scripted = new Scripted().feed("GET /HTT").parkOnFill(2);
    UnsyncedBufferedInputStream stream = new UnsyncedBufferedInputStream(scripted, 16384);
    Assertions.assertFalse(stream.hasPartialLine(), "no read has happened yet");

    int[] result = new int[1];
    Thread reader = Thread.ofVirtual().start(() -> {
      try {
        result[0] = stream.readLine(100);
      } catch (IOException e) {
        result[0] = -99;
      }
    });
    try {
      Assertions.assertTrue(scripted.parked.await(5, TimeUnit.SECONDS), "the reader never reached the blocking fill");
      Assertions.assertTrue(Await.until(2_000, stream::hasPartialLine),
          "the partial-line mark was not set before the reader parked");
      Assertions.assertFalse(stream.hasBufferedInput(),
          "the partial bytes moved out of the stream buffer into the line buffer");

      scripted.feed("P/1.1\n");
    } finally {
      // never leave the reader parked: a hung fork hides every other result
      scripted.release();
    }
    reader.join(10_000);
    Assertions.assertFalse(reader.isAlive(), "the reader never finished after the line terminated");
    Assertions.assertEquals(result[0], 13);
    Assertions.assertEquals(new String(stream.lineBuffer(), stream.lineBufferOffset(), result[0], StandardCharsets.UTF_8),
        "GET /HTTP/1.1");
    Assertions.assertFalse(stream.hasPartialLine(), "a completed line must clear the busy signal");
  }

  /** a truncated line at EOF is discarded, and the busy signal must not leak */
  @Test
  public void eofMidLineEndsTheReadAndClearsPartialState() throws IOException {
    Scripted scripted = new Scripted().feed("GET /trunc");
    UnsyncedBufferedInputStream stream = new UnsyncedBufferedInputStream(scripted, 16384);
    Assertions.assertEquals(stream.readLine(100), -1, "no LF before EOF means no line");
    Assertions.assertFalse(stream.hasPartialLine());
    Assertions.assertEquals(stream.readLine(100), -1, "the drained stream stays at EOF");
  }

  @Test
  public void readLineEnforcesTheLimitOnBothPaths() {
    UnsyncedBufferedInputStream buffered = new UnsyncedBufferedInputStream(new Scripted().feed("0123456789\r\n"), 16384);
    IOException view = Assertions.assertThrows(IOException.class, () -> buffered.readLine(5));
    Assertions.assertEquals(view.getMessage(), "line too long (limit 5 bytes)");
    Assertions.assertFalse(buffered.hasPartialLine(), "a rejected line must not leave the connection looking busy");

    // the accumulating path: 12 bytes arrive with no LF, so the overflow is
    // caught while copying a chunk rather than from a view
    UnsyncedBufferedInputStream spanning =
        new UnsyncedBufferedInputStream(new Scripted().feed("abcdefghijkl").feed("mnop\r\n"), 16384);
    IOException accumulated = Assertions.assertThrows(IOException.class, () -> spanning.readLine(14));
    Assertions.assertEquals(accumulated.getMessage(), "line too long (limit 14 bytes)");
    Assertions.assertFalse(spanning.hasPartialLine());
  }

  @Test
  public void bufferedInputDrivesTheDeferredFlushDecision() throws IOException {
    UnsyncedBufferedInputStream stream = new UnsyncedBufferedInputStream(new Scripted().feed("A\nB\n"), 16384);
    Assertions.assertFalse(stream.hasBufferedInput(), "nothing read yet");
    Assertions.assertEquals(stream.readLine(10), 1);
    Assertions.assertTrue(stream.hasBufferedInput(), "the pipelined line is already in hand");
    Assertions.assertEquals(stream.readLine(10), 1);
    Assertions.assertFalse(stream.hasBufferedInput(), "a drained buffer must not claim pending work");
  }

  /** the parser fast path must never hand back a partial read */
  @Test
  public void readFullyIsAllOrNothing() throws IOException {
    UnsyncedBufferedInputStream stream = new UnsyncedBufferedInputStream(new Scripted().feed("0123456789"), 16384);
    Assertions.assertEquals(stream.read(), '0');
    byte[] nine = new byte[9];
    Assertions.assertTrue(stream.readFully(nine, 9));
    Assertions.assertEquals(new String(nine, StandardCharsets.UTF_8), "123456789");
    Assertions.assertFalse(stream.hasBufferedInput());
    Assertions.assertFalse(stream.readFully(new byte[1], 1), "nothing buffered: no partial fill allowed");
    Assertions.assertEquals(stream.readLine(4), -1, "the stream is at EOF, not merely out of buffer");
  }

  @Test
  public void readFullyExactSpansChunksAndReportsEof() throws IOException {
    Scripted scripted = new Scripted().feed("123").feed("456789");
    UnsyncedBufferedInputStream stream = new UnsyncedBufferedInputStream(scripted, 16409);
    byte[] nine = new byte[9];
    stream.readFullyExact(nine, 9);
    Assertions.assertEquals(new String(nine, StandardCharsets.UTF_8), "123456789");

    EOFException clean = Assertions.assertThrows(EOFException.class, () -> stream.readFullyExact(new byte[1], 1));
    Assertions.assertEquals(clean.getMessage(), "end of stream detected");

    UnsyncedBufferedInputStream partial = new UnsyncedBufferedInputStream(new Scripted().feed("abc"), 16409);
    EOFException mid = Assertions.assertThrows(EOFException.class, () -> partial.readFullyExact(new byte[5], 5));
    Assertions.assertEquals(mid.getMessage(), "connection closed mid-frame (read 3 of 5 bytes)");
  }

  @Test
  public void ensureBufferCapacityRaisesTheGrowthCeilingWithoutShrinkingIt() {
    UnsyncedBufferedInputStream stream = new UnsyncedBufferedInputStream(new Scripted(), 16384);
    stream.ensureBufferCapacity(16409);
    stream.growBuffer();
    Assertions.assertEquals(stream.buf.length, 16409, "h2 frame header + payload must fit one fill");
    stream.ensureBufferCapacity(8192);
    stream.growBuffer();
    Assertions.assertEquals(stream.buf.length, 16409, "lowering the ceiling is not allowed");
  }

  @Test
  public void growPreservesUnconsumedBytesAndClampsToTheConfiguredSize() throws IOException {
    UnsyncedBufferedInputStream stream = new UnsyncedBufferedInputStream(new Scripted().feed("ABCD"), 16384);
    Assertions.assertEquals(stream.read(), 'A');
    stream.growBufferTo(4096);
    Assertions.assertEquals(stream.buf.length, 4096);
    Assertions.assertEquals(stream.read(), 'B', "the grown buffer must keep what was not consumed");
    stream.growBufferTo(8);
    Assertions.assertEquals(stream.buf.length, 4096, "growing is never a shrink");
    stream.growBuffer();
    Assertions.assertEquals(stream.buf.length, 16384, "growBuffer reaches the configured size and no further");
  }

  /**
   * the request-boundary safe point: a body-sized buffer is released, an
   * idle-sized one is kept, and neither drop may eat unread bytes
   */
  @Test
  public void shrinkForNextRequestOnlyReleasesLargeBuffers() throws IOException {
    Scripted scripted = new Scripted().feed("A\n").feed(new byte[8000]);
    UnsyncedBufferedInputStream stream = new UnsyncedBufferedInputStream(scripted, 16384);
    Assertions.assertEquals(stream.readLine(10), 1);
    stream.growBufferTo(16384);
    Assertions.assertEquals(stream.buf.length, 16384);
    Assertions.assertEquals(stream.skip(8000), 8000);
    Assertions.assertFalse(stream.hasBufferedInput(), "the buffer must be drained for the drop to be safe");
    stream.shrinkForNextRequest();
    Assertions.assertEquals(stream.buf.length, 0, "a body-sized buffer is not retained across a request");

    UnsyncedBufferedInputStream small = new UnsyncedBufferedInputStream(new Scripted().feed("A\n"), 16384);
    small.readLine(10);
    small.shrinkForNextRequest();
    Assertions.assertEquals(small.buf.length, 2048,
        "the idle buffer is cheap to keep and saves the next request an allocation");
    Assertions.assertEquals(small.readLine(10), -1, "a retained buffer stays consistent with EOF state");
  }

  @Test
  public void shrinkForNextRequestKeepsUnreadPipelineBytes() throws IOException {
    UnsyncedBufferedInputStream stream = new UnsyncedBufferedInputStream(new Scripted().feed("A\nGET /b HTTP/1.1\n"), 16384);
    stream.readLine(20);
    stream.growBufferTo(16384);
    Assertions.assertTrue(stream.hasBufferedInput());
    stream.shrinkForNextRequest();
    Assertions.assertEquals(stream.buf.length, 16384, "dropping a buffer with unread bytes would swallow the next request");
    Assertions.assertEquals(stream.readLine(20), 15);
    Assertions.assertEquals(new String(stream.lineBuffer(), stream.lineBufferOffset(), 15, StandardCharsets.UTF_8),
        "GET /b HTTP/1.1");
  }

  /**
   * the cleaner runs on another thread and may only flip a flag: the swap has to
   * land at the reader's fill() safe point, and only once
   */
  @Test
  public void requestedInputShrinkLandsAtTheFillSafePoint() throws Exception {
    Scripted scripted = new Scripted().feed("A\n").feed("B\n").feed("C\n");
    UnsyncedBufferedInputStream stream = new UnsyncedBufferedInputStream(scripted, 16384);
    stream.readLine(10);
    stream.growBufferTo(16384);
    Assertions.assertEquals(stream.buf.length, 16384);

    Thread.ofVirtual().start(stream::requestInputShrink).join(5_000);
    Assertions.assertEquals(stream.buf.length, 16384, "the request must not swap the buffer out from under the reader");
    stream.readLine(10);
    Assertions.assertEquals(stream.buf.length, 2048, "fill() consumed the request at the safe point");
    stream.growBufferTo(16384);
    stream.readLine(10);
    Assertions.assertEquals(stream.buf.length, 16384, "the request is one-shot");
  }

  /**
   * a deferred pipelined response must reach the wire before the reader waits
   * for more input - otherwise the client waits for the response while the
   * server waits for the next request
   */
  @Test
  public void preReadFlushRunsBeforeTheBlockingRead() throws Exception {
    Scripted scripted = new Scripted().feed("A\n").parkOnFill(2);
    UnsyncedBufferedInputStream stream = new UnsyncedBufferedInputStream(scripted, 16384);
    List<String> log = java.util.Collections.synchronizedList(new ArrayList<>());
    stream.setPreReadFlush(() -> log.add("flush"));
    Assertions.assertEquals(stream.readLine(10), 1);
    Assertions.assertEquals(log, List.of("flush"), "the first fill blocks too, so it must flush first");

    Thread reader = Thread.ofVirtual().start(() -> {
      try {
        stream.readLine(10);
      } catch (IOException ignored) {
        // the parked read is the point of the test
      }
    });
    try {
      // the hook runs immediately before read(), so by the time the stream
      // reports itself parked the second flush has necessarily happened
      Assertions.assertTrue(scripted.parked.await(5, TimeUnit.SECONDS), "the second read never blocked");
      Assertions.assertEquals(log, List.of("flush", "flush"));
    } finally {
      scripted.release();
    }
    reader.join(10_000);
  }

  /** a handler that readAllBytes() never goes through fill(), so the hook has to be wired there too */
  @Test
  public void preReadFlushRunsOnTheDirectBodyReadPath() throws IOException {
    Scripted scripted = new Scripted().feed(new byte[40]);
    UnsyncedBufferedInputStream stream = new UnsyncedBufferedInputStream(scripted, 8);
    int[] flushes = new int[1];
    stream.setPreReadFlush(() -> flushes[0]++);
    byte[] out = new byte[16];
    Assertions.assertEquals(stream.read(out, 0, 16), 16, "a request at or above the buffer size reads straight through");
    Assertions.assertEquals(scripted.directReads, 1);
    Assertions.assertEquals(stream.buf.length, 0, "the direct path must not stage anything in the read buffer");
    Assertions.assertEquals(flushes[0], 1, "a large body read can block exactly like fill()");
  }

  @Test
  public void markAndResetAreRefused() throws IOException {
    UnsyncedBufferedInputStream stream = new UnsyncedBufferedInputStream(new Scripted().feed("abc"), 16384);
    Assertions.assertFalse(stream.markSupported());
    stream.mark(10);
    Assertions.assertEquals(stream.read(), 'a');
    Assertions.assertEquals(Assertions.assertThrows(IOException.class, stream::reset).getMessage(), "mark/reset not supported");
  }

  /** the buffered read stops at what one fill provided instead of blocking for a full array */
  @Test
  public void readReturnsWhatIsBufferedRatherThanBlockingForMore() throws IOException {
    UnsyncedBufferedInputStream stream = new UnsyncedBufferedInputStream(new Scripted().feed("abc"), 16384);
    byte[] out = new byte[100];
    Assertions.assertEquals(stream.read(out, 0, 100), 3, "nothing more is pending on the stream");
    Assertions.assertEquals(new String(out, 0, 3, StandardCharsets.UTF_8), "abc");
    Assertions.assertEquals(stream.read(out, 0, 100), -1);
    Assertions.assertEquals(stream.read(out, 0, 0), 0, "a zero-length read is not an EOF signal");
    Assertions.assertThrows(IndexOutOfBoundsException.class, () -> stream.read(out, -1, 2));
  }

  @Test
  public void skipUsesBufferedBytesBeforeTouchingTheStream() throws IOException {
    Scripted scripted = new Scripted().feed("ABCDEFGH").feed("IJKL");
    UnsyncedBufferedInputStream stream = new UnsyncedBufferedInputStream(scripted, 16384);
    Assertions.assertEquals(stream.skip(0), 0);
    Assertions.assertEquals(stream.skip(-3), 0);
    Assertions.assertEquals(stream.read(), 'A', "prime the buffer");
    Assertions.assertEquals(stream.skip(3), 3, "buffered bytes are skipped without touching the socket");
    Assertions.assertEquals(scripted.skips, 0);
    Assertions.assertEquals(stream.available(), 4, "available reports what is buffered before consulting the stream");
    Assertions.assertEquals(stream.read(), 'E');
    Assertions.assertEquals(stream.read(), 'F');
    Assertions.assertEquals(stream.read(), 'G');
    Assertions.assertEquals(stream.read(), 'H');
    Assertions.assertEquals(stream.skip(2), 2, "past the buffer the delegate does the skipping");
    Assertions.assertEquals(scripted.skips, 1);
    Assertions.assertEquals(stream.available(), 2, "the rest of the chunk is still on the wire");
  }

  @Test
  public void transferToDrainsTheBufferThenTheStream() throws IOException {
    UnsyncedBufferedInputStream stream = new UnsyncedBufferedInputStream(new Scripted().feed("hel").feed("lo"), 16384);
    byte[] probe = new byte[2];
    Assertions.assertEquals(stream.read(probe, 0, 2), 2);
    ByteArrayOutputStream sink = new ByteArrayOutputStream();
    Assertions.assertEquals(stream.transferTo(sink), 3, "the already-buffered tail counts too");
    Assertions.assertEquals(sink.toString(StandardCharsets.UTF_8), "llo");
    Assertions.assertEquals(stream.transferTo(sink), 0);
    Assertions.assertEquals(sink.size(), 3);
  }

  /**
   * close is the connection teardown path: every later read attempt must fail
   * rather than serve bytes from a socket the kernel may have recycled
   */
  @Test
  public void closeReleasesTheDelegateAndFailsLaterReads() throws IOException {
    Scripted scripted = new Scripted().feed("ABCDE");
    UnsyncedBufferedInputStream stream = new UnsyncedBufferedInputStream(scripted, 16384);
    Assertions.assertEquals(stream.read(), 'A');
    stream.close();
    Assertions.assertTrue(scripted.closed, "closing the wrapper closes the socket stream it owns");
    Assertions.assertEquals(Assertions.assertThrows(IOException.class, stream::read).getMessage(), "Stream closed");
    Assertions.assertEquals(Assertions.assertThrows(IOException.class, () -> stream.read(new byte[8], 0, 8)).getMessage(),
        "Stream closed");
    Assertions.assertEquals(Assertions.assertThrows(IOException.class, () -> stream.skip(1)).getMessage(), "Stream closed");
    Assertions.assertEquals(
        Assertions.assertThrows(IOException.class, () -> stream.transferTo(new ByteArrayOutputStream())).getMessage(),
        "Stream closed");
    Assertions.assertEquals(Assertions.assertThrows(IOException.class, () -> stream.readLine(10)).getMessage(),
        "Stream closed");
    // buffered bytes are still counted in the delegate's terms: the closed flag
    // has to win, or a drain loop reads "bytes pending" off a dead socket
    Assertions.assertEquals(Assertions.assertThrows(IOException.class, stream::available).getMessage(), "Stream closed");
    stream.close();
    Assertions.assertTrue(scripted.closed, "a second close is a no-op, not a failure");
  }

}
