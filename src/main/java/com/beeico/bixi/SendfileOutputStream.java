package com.beeico.bixi;

import com.beeico.bixi.api.ServerConfig;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.channels.FileChannel;
import java.nio.channels.WritableByteChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.locks.LockSupport;

/**
 * Response body stream for {@code ResponseBody.sendFile(Path)}. The library
 * streams the file itself, the handler must not write. The kernel fast path
 * (FileChannel.transferTo) is used when the response is plain h1 on a
 * channel-backed socket - the bytes never enter user space on the handler
 * thread. TLS falls back to a user-space copy through the normal
 * fixed-length accounting.
 */
final class SendfileOutputStream extends OutputStream {

  /** t. */
  private final ExchangeImpl t;

  /** inner. */
  private final FixedLengthOutputStream inner;

  /** file. */
  private final Path file;

  /** length. */
  private final long length;

  /** closed. */
  private boolean closed;

  private SendfileOutputStream(final ExchangeImpl t, final FixedLengthOutputStream inner, final Path file, final long length) {
    super();
    this.t = t;
    this.inner = inner;
    this.file = file;
    this.length = length;
  }

  /**
   * claims the exchange-private sendfile slot. the extras helper sees a null
   * claim after a successful core claim; h2 exchanges do not implement the
   * hook and keep streaming the file themselves.
   */
  static SendfileOutputStream create(final ExchangeImpl t, final OutputStream ros, final long contentLen) {
    if (contentLen > 0) {
      final Path file = t.claimSendfilePath();
      if (file != null) {
        return new SendfileOutputStream(t, new FixedLengthOutputStream(t, ros, contentLen), file, contentLen);
      }
    }
    return null;
  }

  @Override
  public void write(int b) throws IOException {
    throw new IOException("sendfile response: the library streams the body, the handler must not write");
  }

  @Override
  public void write(byte[] b, int off, int len) throws IOException {
    throw new IOException("sendfile response: the library streams the body, the handler must not write");
  }

  @Override
  public void close() throws IOException {
    if (closed) {
      return;
    }
    closed = true;
    try {
      final WritableByteChannel channel = t.getConnection().sendfileChannel();
      if (channel != null) {
        // headers first: the transfer bypasses the connection's buffered
        // output, so the response head must be on the wire before any file
        // bytes - pipelined coalescing cannot apply here
        inner.flush();
        try (FileChannel fc = FileChannel.open(file, StandardOpenOption.READ)) {
          transferLoop(fc, channel);
        }
        inner.markBodySent();
      } else {
        // TLS (or no channel): user-space copy through the normal path.
        // a file longer than the content-length fails the inner write guard,
        // a shorter one fails the close guard - both are existing semantics
        try (InputStream in = Files.newInputStream(file)) {
          in.transferTo(inner);
        }
      }
      inner.close();
    } catch (IOException | RuntimeException e) {
      // an incomplete file response must never leave the connection reusable
      // when the handler swallows the failure
      t.close = true;
      throw e;
    }
  }

  private long stallLimit() {
    // a client that stops reading leaves transferTo returning 0 forever:
    // the park loop is bounded so the connection cannot be pinned past the
    // idle budget (request.timeout cannot help here - the sendfile bypass kept
    // the activity clock stale, which is also stamped below)
    long limit = Math.max(1000, t.config().getConnectionIdleDuration());
    // an explicit connection.writeTimeout also bounds a stalled sendfile:
    // the transfer bypasses the stream/writev paths the cleaner watches,
    // so its own park loop has to honor the tighter bound
    final long writeTimeout = t.config().getConnectionWriteTimeout();
    if (writeTimeout != ServerConfig.UNLIMITED) {
      limit = Math.min(limit, writeTimeout);
    }
    return limit;
  }

  private void transferLoop(final FileChannel fc, final WritableByteChannel channel) throws IOException {
    final long stallLimit = stallLimit();
    long pos = 0;
    long parkNanos = 0;
    long stalledSince = 0;
    while (pos < length) {
      final long n = fc.transferTo(pos, length - pos, channel);
      if (n > 0) {
        pos += n;
        parkNanos = 0;
        stalledSince = 0;
        t.getConnection().setLastActivityTime(System.currentTimeMillis());
      } else {
        if (pos >= fc.size()) {
          // the file is exhausted short of the declared length
          break;
        }
        if (stalledSince == 0) {
          stalledSince = System.currentTimeMillis();
        } else if (System.currentTimeMillis() - stalledSince > stallLimit) {
          throw new IOException("sendfile: the client stopped reading for over " + stallLimit + "ms");
        }
        // zero bytes transferred with the file not exhausted: on a
        // virtual thread the socket fd is non-blocking (the VT
        // read/write machinery emulates blocking in software) and
        // sendfile honors the fd state - it returns 0 when the send
        // buffer is full instead of blocking. wait for the kernel to
        // drain, then retry. the park frees the carrier thread
        parkNanos = backoffParkNanos(parkNanos);
        LockSupport.parkNanos(parkNanos);
      }
    }
    if (pos < length) {
      t.close();
      throw new IOException("sendfile: file is shorter than the declared content-length");
    }
  }

  private static long backoffParkNanos(final long parkNanos) {
    if (parkNanos == 0) {
      return 100_000;
    }
    return parkNanos < 2_000_000 ? parkNanos * 2 : parkNanos;
  }

}
