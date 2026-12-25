package com.beeico.bixi.api;

import java.nio.charset.StandardCharsets;
import java.util.Objects;

/**
 * An immutable, fully materialized HTTP response: status, headers and body
 * bytes are all fixed when the object is constructed. Because nothing about
 * the response is computed while serving a request, the server may take a
 * shortcut that would be unsafe for an ordinary {@link HttpHandler}: it can
 * encode and write the whole response inline on the HTTP/2 connection reader
 * thread, skipping the per-stream virtual-thread submission, without ever
 * running user code on that thread.
 * <p>The contract is what makes that shortcut safe: the body is already in
 * memory (no I/O, no blocking) and its length is known up front, so the
 * server can reserve flow-control credit before writing a single DATA frame.
 * Use {@link AbstractHttpServer#createPreRendered(String, PreRenderedResponse)} to register
 * one. Both headers and body are defensively copied on construction and on
 * access, so a published instance cannot be mutated by its creator or by a
 * request handler.
 */
public final class PreRenderedResponse {

  /** status. */
  private final int status;

  /** headers. */
  private final HeaderMap headers;

  /** body. */
  private final byte[] body;

  private PreRenderedResponse(final int status, final HeaderMap headers, final byte[] body) {
    this.status = status;
    this.headers = headers.snapshot();
    this.body = body.clone();
  }

  /**
   * Create a response from a status, a header map and a UTF-8 body string.
   * @param status HTTP status code
   * @param headers response headers; copied defensively
   * @param body UTF-8 body text
   * @return the immutable response
   * @throws java.lang.IllegalArgumentException if the status or body combination is invalid
   */
  public static PreRenderedResponse of(final int status, final HeaderMap headers, final String body) {
    Objects.requireNonNull(body, "null body");
    return of(status, headers, body.getBytes(StandardCharsets.UTF_8));
  }

  /**
   * Create a response from a status, a header map and raw body bytes.
   * @param status HTTP status code
   * @param headers response headers; copied defensively
   * @param body raw body bytes; copied defensively
   * @return the immutable response
   * @throws java.lang.IllegalArgumentException if the status or body combination is invalid
   */
  public static PreRenderedResponse of(final int status, final HeaderMap headers, final byte[] body) {
    Objects.requireNonNull(headers, "null headers");
    Objects.requireNonNull(body, "null body");
    if (status < 100 || status > 599) {
      throw new IllegalArgumentException("invalid HTTP status: " + status);
    }
    if (body.length > 0 && (status < 200 || status == 204 || status == 205 || status == 304)) {
      throw new IllegalArgumentException("status " + status + " must not carry a response body");
    }
    return new PreRenderedResponse(status, headers, body);
  }

  /**
   * The HTTP status code.
   * @return the status code
   */
  public int status() {
    return status;
  }

  /**
   * A defensive copy of the response headers.
   * @return a defensive copy of the headers
   */
  public HeaderMap headers() {
    return headers.snapshot();
  }

  /**
   * A defensive copy of the response body bytes.
   * @return a defensive copy of the body bytes
   */
  public byte[] body() {
    return body.clone();
  }

  /**
   * The shared body array, for the server's own serving path. The field is
   * final, never mutated and only ever handed to an output stream that copies
   * it onward, so the per-request clone a public {@link #body()} must do is
   * pure waste on the hot path.
   */
  byte[] bodyDirect() {
    return body;
  }

  /**
   * The body length in bytes; {@code 0} means no response body.
   * @return the body length in bytes
   */
  public int bodyLength() {
    return body.length;
  }

  /**
   * Copy this response's headers into {@code target}.
   * @param target map to copy the headers into
   */
  public void copyHeadersInto(final HeaderMap target) {
    headers.copyInto(target);
  }

}
