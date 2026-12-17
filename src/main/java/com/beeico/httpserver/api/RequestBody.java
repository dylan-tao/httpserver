package com.beeico.httpserver.api;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.util.Objects;

/** Bulk-oriented view of an exchange request body. */
public interface RequestBody {

  /** Declared body length, or -1 when unknown/chunked. */
  long contentLength();

  /** Single read into {@code dst}; returns bytes read, 0 if dst is full, or -1 at EOF. */
  int read(ByteBuffer dst) throws IOException;

  /** Copies the remaining body to {@code out} and returns the byte count. */
  long transferTo(OutputStream out) throws IOException;

  /** Reads the remaining body to EOF without surfacing the bytes. */
  void discard() throws IOException;

  static RequestBody of(InputStream in, long contentLength) {
    Objects.requireNonNull(in, "null request body stream");
    return new DefaultRequestBody(in, contentLength);
  }

  final class DefaultRequestBody implements RequestBody {

    private final InputStream in;

    private final long contentLength;

    /** lazily allocated: most exchanges never call transferTo/discard */
    private byte[] bulkScratch;

    DefaultRequestBody(InputStream in, long contentLength) {
      this.in = in;
      this.contentLength = contentLength;
    }

    @Override
    public long contentLength() {
      return contentLength;
    }

    @Override
    public int read(ByteBuffer dst) throws IOException {
      Objects.requireNonNull(dst, "null destination buffer");
      if (!dst.hasRemaining()) {
        return 0;
      }
      if (dst.hasArray()) {
        int n = in.read(dst.array(), dst.arrayOffset() + dst.position(), dst.remaining());
        if (n > 0) {
          dst.position(dst.position() + n);
        }
        return n;
      }
      byte[] scratch = new byte[Math.min(8192, dst.remaining())];
      int n = in.read(scratch, 0, scratch.length);
      if (n > 0) {
        dst.put(scratch, 0, n);
      }
      return n;
    }

    @Override
    public long transferTo(OutputStream out) throws IOException {
      Objects.requireNonNull(out, "null output stream");
      byte[] scratch = bulkScratch();
      long total = 0;
      int n;
      while ((n = in.read(scratch)) >= 0) {
        if (n > 0) {
          out.write(scratch, 0, n);
          total += n;
        }
      }
      return total;
    }

    @Override
    public void discard() throws IOException {
      byte[] scratch = bulkScratch();
      while (in.read(scratch) >= 0) {
        // drain to EOF
      }
    }

    private byte[] bulkScratch() {
      byte[] scratch = bulkScratch;
      if (scratch == null) {
        scratch = new byte[8192];
        bulkScratch = scratch;
      }
      return scratch;
    }

  }

}
