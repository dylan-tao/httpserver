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

  /** Declares a fixed content length and commits response headers. */
  ResponseBody length(long contentLength) throws IOException;

  /** Declares an unknown-length h1 body and commits response headers. */
  ResponseBody chunked() throws IOException;

  /** Writes buffers in order, advancing each buffer by the bytes consumed. */
  void write(ByteBuffer[] buffers) throws IOException;

  /** Sends a file as the body; the handler must not write afterwards. */
  void sendFile(Path file) throws IOException;

  OutputStream asOutputStream();

  void close() throws IOException;

  static ResponseBody of(HttpExchange exchange) {
    Objects.requireNonNull(exchange, "null exchange");
    return new DefaultResponseBody(exchange);
  }

  final class DefaultResponseBody implements ResponseBody {

    private final HttpExchange exchange;

    DefaultResponseBody(HttpExchange exchange) {
      this.exchange = exchange;
    }

    private int status() {
      int code = exchange.getResponseCode();
      return code >= 200 ? code : 200;
    }

    private OutputStream out() {
      return exchange.getResponseBody();
    }

    @Override
    public ResponseBody length(long contentLength) throws IOException {
      exchange.sendResponseHeaders(status(), contentLength);
      return this;
    }

    @Override
    public ResponseBody chunked() throws IOException {
      if ("HTTP/2".equals(exchange.getProtocol())) {
        throw new UnsupportedOperationException("HTTP/2 has no chunked transfer encoding");
      }
      exchange.sendResponseHeaders(status(), -1);
      return this;
    }

    @Override
    public void write(ByteBuffer[] buffers) throws IOException {
      Objects.requireNonNull(buffers, "null buffer array");
      OutputStream out = out();
      for (ByteBuffer buffer : buffers) {
        if (buffer == null || !buffer.hasRemaining()) {
          continue;
        }
        if (buffer.hasArray()) {
          int n = buffer.remaining();
          out.write(buffer.array(), buffer.arrayOffset() + buffer.position(), n);
          buffer.position(buffer.position() + n);
        } else {
          byte[] scratch = new byte[Math.min(8192, buffer.remaining())];
          int n = Math.min(scratch.length, buffer.remaining());
          buffer.get(scratch, 0, n);
          out.write(scratch, 0, n);
        }
      }
    }

    @Override
    public void sendFile(Path file) throws IOException {
      Objects.requireNonNull(file, "null file");
      long len = Files.size(file);
      HttpExchange.SendfileAware aware = exchange instanceof HttpExchange.SendfileAware hook ? hook : null;
      if (aware != null) {
        aware.setSendfilePath(file);
      }
      exchange.sendResponseHeaders(status(), len);
      boolean coreOwns = aware != null && aware.claimSendfilePath() == null;
      if (coreOwns || "HEAD".equals(exchange.getRequestMethod())) {
        return;
      }
      try (InputStream in = Files.newInputStream(file)) {
        in.transferTo(out());
      }
    }

    @Override
    public OutputStream asOutputStream() {
      return out();
    }

    @Override
    public void close() throws IOException {
      out().close();
    }

  }

}
