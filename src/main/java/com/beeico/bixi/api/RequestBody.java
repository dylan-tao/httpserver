package com.beeico.bixi.api;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.util.Objects;

/** Bulk-oriented view of an exchange request body. */
public interface RequestBody {

  /**
   * Declared body length, or -1 when unknown/chunked.
   * @return declared content length, or {@code -1} when unknown
   */
  long contentLength();

  /**
   * Single read into {@code dst}; returns bytes read, 0 if dst is full, or -1 at EOF.
   * @param dst destination buffer
   * @return number of bytes read, {@code 0} if {@code dst} is full, or {@code -1} at EOF
   * @throws java.io.IOException if reading fails
   */
  int read(ByteBuffer dst) throws IOException;

  /**
   * Copies the remaining body to {@code out} and returns the byte count.
   * @param out destination stream
   * @return number of bytes copied
   * @throws java.io.IOException if reading or writing fails
   */
  long transferTo(OutputStream out) throws IOException;

  /**
   * Reads the remaining body to EOF without surfacing the bytes.
   * @throws java.io.IOException if reading fails
   */
  void discard() throws IOException;

  /**
   * Creates a bulk request body view over a stream.
   * @param in stream to read from
   * @param contentLength declared content length, or {@code -1} when unknown
   * @return the request body view
   */
  static RequestBody of(final InputStream in, final long contentLength) {
    Objects.requireNonNull(in, "null request body stream");
    return new DefaultRequestBody(in, contentLength);
  }

  /**
   * Default {@link RequestBody} implementation backed by an input stream.
   */
  final class DefaultRequestBody implements RequestBody {

    /** in. */
    private final InputStream in;

    /** contentLength. */
    private final long contentLength;

    /** lazily allocated: most exchanges never call transferTo/discard */
    private byte[] bulkScratch;

    DefaultRequestBody(final InputStream in, final long contentLength) {
      this.in = in;
      this.contentLength = contentLength;
    }

    @Override
    public long contentLength() {
      return contentLength;
    }

    @Override
    public int read(final ByteBuffer dst) throws IOException {
      Objects.requireNonNull(dst, "null destination buffer");
      if (!dst.hasRemaining()) {
        return 0;
      }
      if (dst.hasArray()) {
        final int n = in.read(dst.array(), dst.arrayOffset() + dst.position(), dst.remaining());
        if (n > 0) {
          dst.position(dst.position() + n);
        }
        return n;
      }
      final byte[] scratch = new byte[Math.min(8192, dst.remaining())];
      final int n = in.read(scratch, 0, scratch.length);
      if (n > 0) {
        dst.put(scratch, 0, n);
      }
      return n;
    }

    @Override
    public long transferTo(final OutputStream out) throws IOException {
      Objects.requireNonNull(out, "null output stream");
      final byte[] scratch = bulkScratch();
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
      in.transferTo(java.io.OutputStream.nullOutputStream());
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
