package com.beeico.httpserver.api;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;

/** Structured view of an exchange response body. */
public interface ResponseBody {

  /** Sets the status for the final response; must be called before commit. */
  ResponseBody status(int status);

  /** Declares a fixed content length and commits response headers. */
  ResponseBody length(long contentLength) throws IOException;

  /** Declares a streamed body; h1 may use chunked framing, h2 uses DATA frames. */
  ResponseBody streamed() throws IOException;

  /** Commits a response with no body. */
  ResponseBody noBody() throws IOException;

  /** Legacy h1-only alias for {@link #streamed()}. */
  ResponseBody chunked() throws IOException;

  /** Writes buffers in order, advancing each buffer by the bytes consumed. */
  void write(ByteBuffer[] buffers) throws IOException;

  /** Sends a file as the body; the handler must not write afterwards. */
  void sendFile(Path file) throws IOException;

  OutputStream asOutputStream();

  void close() throws IOException;

  /** Legacy adapter over an OutputStream-based exchange; built-in exchanges use protocol-specific implementations. */
  static ResponseBody of(HttpExchange exchange) {
    Objects.requireNonNull(exchange, "null exchange");
    return new DefaultResponseBody(exchange);
  }

  static void writeBuffers(OutputStream out, ByteBuffer[] buffers) throws IOException {
    Objects.requireNonNull(out, "null output stream");
    Objects.requireNonNull(buffers, "null buffer array");
    for (ByteBuffer buffer : buffers) {
      if (buffer == null || !buffer.hasRemaining()) {
        continue;
      }
      if (buffer.hasArray()) {
        int n = buffer.remaining();
        out.write(buffer.array(), buffer.arrayOffset() + buffer.position(), n);
        buffer.position(buffer.position() + n);
      } else {
        ByteBuffer view = buffer.duplicate();
        byte[] scratch = new byte[Math.min(8192, view.remaining())];
        while (view.hasRemaining()) {
          int n = Math.min(scratch.length, view.remaining());
          view.get(scratch, 0, n);
          out.write(scratch, 0, n);
        }
        buffer.position(view.position());
      }
    }
  }

  final class DefaultResponseBody extends AbstractResponseBody {

    private final HttpExchange exchange;

    DefaultResponseBody(HttpExchange exchange) {
      this.exchange = exchange;
    }

    @Override
    protected int currentStatus() {
      return exchange.getResponseCode();
    }

    @Override
    protected void commit(int status, long contentLength) throws IOException {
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
        throw new UnsupportedOperationException("legacy stream adapter cannot express h2 streamed bodies");
      }
      return noBody();
    }

    @Override
    public void sendFile(Path file) throws IOException {
      Objects.requireNonNull(file, "null file");
      long len = Files.size(file);
      exchange.sendResponseHeaders(status(), len);
      if (!headRequest()) {
        transferFile(file);
      }
    }

  }

}
