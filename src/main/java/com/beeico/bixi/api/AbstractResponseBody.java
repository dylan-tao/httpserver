package com.beeico.bixi.api;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Shared state and mechanics for protocol-specific {@link ResponseBody}
 * implementations. Subclasses supply only the commit call, the current
 * response code and the output stream; status validation, length framing,
 * writes and close are identical on every protocol.
 */
public abstract class AbstractResponseBody implements ResponseBody {

  /** pendingStatus. */
  private int pendingStatus = -1;

  /** Creates a body with no pending status override. */
  protected AbstractResponseBody() { /* no-op */ }

  /**
   * The exchange's response code before any {@link #status(int)} override.
   * @return the response status set so far
   */
  protected abstract int currentStatus();

  /**
   * Commits headers for the given status and length, or -1 for no body.
   * @param status HTTP status code to send
   * @param contentLength body length in bytes, or {@code -1} for no body
   * @throws java.io.IOException if writing headers fails
   */
  protected abstract void commit(int status, long contentLength) throws IOException;

  /**
   * The stream that carries the response body.
   * @return the stream carrying the body
   */
  protected abstract OutputStream outputStream();

  /**
   * Whether this exchange is a HEAD request; defaults to false.
   * @return {@code true} when the exchange is a HEAD request
   */
  protected boolean headRequest() {
    return false;
  }

  /**
   * Effective status: the pending override, or the current code, or 200.
   * @return the effective status code
   */
  protected final int status() {
    return pendingStatus >= 100 ? pendingStatus : Math.max(currentStatus(), 200);
  }

  @Override
  public final ResponseBody status(final int status) {
    if (status < 100 || status > 599) {
      throw new IllegalArgumentException("invalid response status: " + status);
    }
    pendingStatus = status;
    return this;
  }

  @Override
  public final ResponseBody length(final long contentLength) throws IOException {
    commit(status(), contentLength);
    return this;
  }

  @Override
  public ResponseBody noBody() throws IOException {
    commit(status(), -1);
    return this;
  }

  @Override
  public final void write(final ByteBuffer[] buffers) throws IOException {
    ResponseBody.writeBuffers(outputStream(), buffers);
  }

  @Override
  public final OutputStream asOutputStream() {
    return outputStream();
  }

  @Override
  public final void close() throws IOException {
    outputStream().close();
  }

  /**
   * Streams a file into this body without buffering it in memory.
   * @param file file to stream
   * @throws java.io.IOException if reading or writing fails
   */
  protected final void transferFile(final Path file) throws IOException {
    try (InputStream in = Files.newInputStream(file)) {
      in.transferTo(outputStream());
    }
  }

}
