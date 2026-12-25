package com.beeico.bixi.internal;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.GatheringByteChannel;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * staged output-buffer growth: small responses must not allocate 16KB,
 * while the h1 writev path and h2's header+16KB-payload coalescing must
 * keep their existing wire behaviour.
 */
public class UnsyncedBufferedOutputStreamTest {

  private static byte[] bytes(int n, int seed) {
    byte[] b = new byte[n];
    for (int i = 0; i < n; i++) {
      b[i] = (byte) (seed + i);
    }
    return b;
  }

  private static byte[] concat(byte[]... parts) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    for (byte[] part : parts) {
      out.write(part, 0, part.length);
    }
    return out.toByteArray();
  }

  private static final class RecordingOutputStream extends ByteArrayOutputStream {

    int writes;

    @Override
    public void write(byte[] b, int off, int len) {
      writes++;
      super.write(b, off, len);
    }

  }

  private static final class RecordingChannel implements GatheringByteChannel {

    final ByteArrayOutputStream sink = new ByteArrayOutputStream();

    int calls;

    private int consume(ByteBuffer src) {
      int n = src.remaining();
      if (n > 0) {
        byte[] tmp = new byte[n];
        src.get(tmp);
        sink.write(tmp, 0, n);
      }
      return n;
    }

    @Override
    public int write(ByteBuffer src) {
      calls++;
      return consume(src);
    }

    @Override
    public long write(ByteBuffer[] srcs, int offset, int length) {
      calls++;
      long total = 0;
      for (int i = offset; i < offset + length; i++) {
        total += consume(srcs[i]);
      }
      return total;
    }

    @Override
    public long write(ByteBuffer[] srcs) {
      return write(srcs, 0, srcs.length);
    }

    @Override
    public boolean isOpen() { return true; }

    @Override
    public void close() { /* no-op callback */ }

  }

  @Test
  public void firstSmallWriteAllocatesOnlyInitialBuffer() throws IOException {
    var sink = new ByteArrayOutputStream();
    var out = new UnsyncedBufferedOutputStream(sink, 16448);
    assertEquals(out.buf.length, 0);
    byte[] head = "HTTP/1.1 200 OK\r\n".getBytes(StandardCharsets.ISO_8859_1);
    out.write(head);
    assertEquals(out.buf.length, 2048);
    out.flush();
    assertArrayEquals(sink.toByteArray(), head);
  }

  @Test
  public void growsAndPreservesBytes() throws IOException {
    var sink = new ByteArrayOutputStream();
    var out = new UnsyncedBufferedOutputStream(sink, 16448);
    byte[] a = bytes(1000, 1);
    byte[] b = bytes(4000, 2);
    byte[] c = bytes(3000, 3);
    out.write(a);
    assertEquals(out.buf.length, 2048);
    out.write(b);
    assertEquals(out.buf.length, 8192);
    out.write(c);
    assertEquals(out.buf.length, 8192);
    out.flush();
    assertArrayEquals(sink.toByteArray(), concat(a, b, c));
  }

  @Test
  public void h2HeaderAndFullFramePayloadStayInOneWrite() throws IOException {
    var sink = new RecordingOutputStream();
    var out = new UnsyncedBufferedOutputStream(sink, 16448);
    byte[] header = bytes(9, 7);
    byte[] payload = bytes(16384, 11);
    out.write(header);
    out.write(payload);
    // the 9-byte header is carried into the grown array, not flushed away
    assertEquals(out.buf.length, 16448);
    assertEquals(out.count, 16393);
    assertEquals(sink.writes, 0);
    out.flush();
    assertEquals(sink.writes, 1);
    assertArrayEquals(sink.toByteArray(), concat(header, payload));
  }

  @Test
  public void pendingHeadTooLargeForFullBufferIsFlushedFirst() throws IOException {
    var sink = new RecordingOutputStream();
    var out = new UnsyncedBufferedOutputStream(sink, 16448);
    byte[] head = bytes(16390, 3);
    byte[] tail = bytes(100, 9);
    out.write(head);
    assertEquals(out.buf.length, 16448);
    out.write(tail);
    assertEquals(sink.writes, 1);
    out.flush();
    assertEquals(sink.writes, 2);
    assertArrayEquals(sink.toByteArray(), concat(head, tail));
  }

  @Test
  public void largeWriteStillUsesWritevWithPendingHead() throws IOException {
    var sink = new RecordingOutputStream();
    var channel = new RecordingChannel();
    var out = new UnsyncedBufferedOutputStream(sink, 16448);
    out.setGatherTarget(channel);
    byte[] head = bytes(100, 4);
    byte[] body = bytes(20000, 5);
    out.write(head);
    out.write(body);
    assertEquals(channel.calls, 1);
    assertEquals(sink.writes, 0);
    out.flush();
    assertArrayEquals(channel.sink.toByteArray(), concat(head, body));
  }

  @Test
  public void shrinkThenWriteIntAndBytesWork() throws IOException {
    var sink = new ByteArrayOutputStream();
    var out = new UnsyncedBufferedOutputStream(sink, 16448);
    byte[] head = bytes(10, 1);
    out.write(head);
    out.flush();
    out.releaseBuffer();
    assertEquals(out.buf.length, 0);
    out.write(42);
    assertEquals(out.buf.length, 2048);
    byte[] tail = bytes(100, 2);
    out.write(tail);
    out.flush();
    assertArrayEquals(sink.toByteArray(), concat(head, new byte[] {42}, tail));
  }

  @Test
  public void requestBoundaryShrinkRetainsSmallBuffer() throws IOException {
    var sink = new ByteArrayOutputStream();
    var out = new UnsyncedBufferedOutputStream(sink, 16448);
    byte[] first = bytes(100, 1);
    out.write(first);
    out.flush();
    byte[] retained = out.buf;
    out.shrinkBuffers();
    assertSame(out.buf, retained);
    byte[] second = bytes(50, 2);
    out.write(second);
    out.flush();
    assertArrayEquals(sink.toByteArray(), concat(first, second));
  }

  @Test
  public void requestBoundaryShrinkDropsOversizedBuffer() throws IOException {
    var sink = new ByteArrayOutputStream();
    var out = new UnsyncedBufferedOutputStream(sink, 16448);
    out.write(bytes(9000, 3));
    out.flush();
    assertEquals(out.buf.length, 16384);
    out.shrinkBuffers();
    assertEquals(out.buf.length, 0);
  }

  @Test
  public void smallConfiguredBufferIsHonoured() throws IOException {
    var sink = new ByteArrayOutputStream();
    var out = new UnsyncedBufferedOutputStream(sink, 512);
    out.write(1);
    assertEquals(out.buf.length, 512);
    out.flush();
    assertArrayEquals(sink.toByteArray(), new byte[] {1});
  }

  @Test
  public void zeroLengthWriteDoesNotAllocate() throws IOException {
    var sink = new ByteArrayOutputStream();
    var out = new UnsyncedBufferedOutputStream(sink, 16448);
    out.write(new byte[0], 0, 0);
    assertEquals(out.buf.length, 0);
    out.flush();
    assertEquals(sink.size(), 0);
  }

}
