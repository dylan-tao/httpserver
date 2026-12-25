package com.beeico.bixi.api;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;

/** Structured view of an exchange response body. */
public interface ResponseBody {

  /**
   * Sets the status for the final response; must be called before commit.
   * @param status HTTP status code for the final response
   * @return this body
   */
  ResponseBody status(int status);

  /**
   * Declares a fixed content length and commits response headers.
   * @param contentLength exact body length in bytes
   * @return this body
   * @throws java.io.IOException if committing headers fails
   */
  ResponseBody length(long contentLength) throws IOException;

  /**
   * Declares a streamed body; h1 may use chunked framing, h2 uses DATA frames.
   * @return this body
   * @throws java.io.IOException if committing headers fails
   */
  ResponseBody streamed() throws IOException;

  /**
   * Commits a response with no body.
   * @return this body
   * @throws java.io.IOException if committing headers fails
   */
  ResponseBody noBody() throws IOException;

  /**
   * Writes buffers in order, advancing each buffer by the bytes consumed.
   * @param buffers buffers to write in order
   * @throws java.io.IOException if writing fails
   */
  void write(ByteBuffer[] buffers) throws IOException;

  /**
   * Sends a file as the body and closes it; the handler must not write afterwards.
   * @param file file whose bytes become the body
   * @throws java.io.IOException if the file cannot be sent
   */
  void sendFile(Path file) throws IOException;

  /**
   * Returns a stream view of the response body.
   * @return the body output stream
   */
  OutputStream asOutputStream();

  /**
   * Closes the response body and releases its resources.
   * @throws java.io.IOException if closing fails
   */
  void close() throws IOException;

  /**
   * Writes every remaining byte of the buffers to the stream, advancing each buffer.
   * @param out destination stream
   * @param buffers buffers to write in order
   * @throws java.io.IOException if writing fails
   */
  static void writeBuffers(final OutputStream out, final ByteBuffer[] buffers) throws IOException {
    Objects.requireNonNull(out, "null output stream");
    Objects.requireNonNull(buffers, "null buffer array");
    // reused scratch: a non-array buffer (mmap, off-heap, native slice) would
    // otherwise allocate a fresh heap array on every writeBuffers call
    byte[] scratch = null;
    for (final ByteBuffer buffer : buffers) {
      if (buffer == null || !buffer.hasRemaining()) {
        continue;
      }
      if (buffer.hasArray()) {
        final int n = buffer.remaining();
        out.write(buffer.array(), buffer.arrayOffset() + buffer.position(), n);
        buffer.position(buffer.position() + n);
      } else {
        final ByteBuffer view = buffer.duplicate();
        while (view.hasRemaining()) {
          final int n = Math.min(8192, view.remaining());
          if (scratch == null) {
            scratch = new byte[8192];
          }
          view.get(scratch, 0, n);
          out.write(scratch, 0, n);
        }
        buffer.position(view.position());
      }
    }
  }

  /**
   * The response body for an exchange that does not supply its own view: every
   * call goes back through {@link HttpExchange#sendResponseHeaders} and
   * {@link HttpExchange#getResponseBody()}, so this adapter can only express what
   * that raw path can - a fixed length, no body, or HTTP/1 chunked framing.
   */
  final class ExchangeBackedResponseBody extends AbstractResponseBody {

    /** exchange. */
    private final HttpExchange exchange;

    ExchangeBackedResponseBody(final HttpExchange exchange) {
      super();
      this.exchange = exchange;
    }

    @Override
    protected int currentStatus() {
      return exchange.getResponseCode();
    }

    @Override
    protected void commit(final int status, final long contentLength) throws IOException {
      exchange.sendResponseHeaders(status, contentLength);
    }

    @Override
    protected OutputStream outputStream() {
      return exchange.getResponseBody();
    }

    @Override
    protected boolean headRequest() {
      return "HEAD".equals(exchange.getRequestMethod());
    }

    @Override
    public ResponseBody streamed() throws IOException {
      if ("HTTP/2".equals(exchange.getProtocol())) {
        // h2 has no chunked framing: a streamed body is an open DATA-frame
        // sequence, which the raw sendResponseHeaders path cannot express. an h2
        // exchange supplies its own ResponseBody view instead
        throw new UnsupportedOperationException(
            "the exchange-backed response body streams only on HTTP/1; an HTTP/2 exchange must provide its own ResponseBody");
      }
      // length 0 commits as chunked framing (or close-delimited on
      // HTTP/1.0), not a silent Content-length: 0
      commit(super.status(), 0);
      return this;
    }

    @Override
    public void sendFile(final Path file) throws IOException {
      Objects.requireNonNull(file, "null file");
      final long len = Files.size(file);
      if (len == 0) {
        // known zero length: explicit Content-length: 0 rather than the
        // contentLen==0 chunked convention
        exchange.getResponseHeaders().setNormalized("Content-length", "0");
        exchange.sendResponseHeaders(super.status(), -1);
        return;
      }
      exchange.sendResponseHeaders(super.status(), len);
      if (!headRequest()) {
        transferFile(file);
      }
      super.close();
    }

  }

}
