package com.beeico.bixi.http2.internal;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

public class Http2OutputWriterTest {

  @Test
  public void protocolWritesStayNonBlockingWhileSinkIsStalled() throws Exception {
    CountDownLatch sinkEntered = new CountDownLatch(1);
    CountDownLatch releaseSink = new CountDownLatch(1);
    OutputStream stalled = new OutputStream() {

      @Override
      public void write(int b) throws IOException {
        sinkEntered.countDown();
        try {
          releaseSink.await();
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw new IOException(e);
        }
      }

      @Override
      public void write(byte[] b, int off, int len) throws IOException {
        write(b[off]);
      }

    };
    Http2OutputWriter writer = new Http2OutputWriter(stalled, 32768, e -> {});
    try {
      writer.write(new byte[] {1, 2, 3}, 0, 3);
      writer.flush();
      Assertions.assertTrue(sinkEntered.await(5, TimeUnit.SECONDS), "writer thread should reach the stalled sink");

      // a control frame / another stream's frame must enqueue without waiting
      // for the blocked sink write
      long start = System.nanoTime();
      writer.write(new byte[] {4, 5, 6, 7}, 0, 4);
      writer.flush();
      long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
      Assertions.assertTrue(elapsedMillis < 1000, "enqueue should not block on a stalled sink, took " + elapsedMillis + "ms");
    } finally {
      releaseSink.countDown();
      writer.shutdown();
    }
  }

  @Test
  public void writerFailureIsReportedAndRejectsFurtherWrites() throws Exception {
    CountDownLatch failed = new CountDownLatch(1);
    AtomicReference<IOException> reported = new AtomicReference<>();
    OutputStream broken = new OutputStream() {

      @Override
      public void write(int b) throws IOException {
        throw new IOException("broken sink");
      }

    };
    Http2OutputWriter writer = new Http2OutputWriter(broken, 32768, e -> {
      reported.set(e);
      failed.countDown();
    });
    try {
      writer.write(new byte[] {1}, 0, 1);
      writer.flush();
      Assertions.assertTrue(failed.await(5, TimeUnit.SECONDS), "failure callback must fire");
      Assertions.assertEquals(reported.get().getMessage(), "broken sink");
      Assertions.assertThrows(IOException.class, () -> writer.write(new byte[] {2}, 0, 1));
    } finally {
      writer.shutdown();
    }
  }

}
