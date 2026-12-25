package com.beeico.bixi.api;

/**
 * Normalized response descriptor shared by the HTTP/1 and HTTP/2 exchange
 * implementations. Protocol encoders decide the wire representation; this
 * type only fixes the status/body semantics once.
 */
public final class ResponseDescriptor {

  /** status. */
  private final int status;

  /** contentLength. */
  private final long contentLength;

  /** bodyMode. */
  private final BodyMode bodyMode;

  /** flyweights for the fixed status/length shapes emitted on every response */
  private static final ResponseDescriptor TUNNEL_101 = new ResponseDescriptor(101, 0, BodyMode.RAW_TUNNEL);

  /** NO_BODY. */
  private static final ResponseDescriptor[] NO_BODY = new ResponseDescriptor[600];

  /** NO_BODY_ZERO. */
  private static final ResponseDescriptor[] NO_BODY_ZERO = new ResponseDescriptor[600];

  /** STREAMED_ZERO. */
  private static final ResponseDescriptor[] STREAMED_ZERO = new ResponseDescriptor[600];

  static {
    for (int status = 0; status < NO_BODY.length; status++) {
      NO_BODY[status] = new ResponseDescriptor(status, -1, BodyMode.NO_BODY);
      NO_BODY_ZERO[status] = new ResponseDescriptor(status, 0, BodyMode.NO_BODY);
      STREAMED_ZERO[status] = new ResponseDescriptor(status, 0, BodyMode.STREAMED);
    }
  }

  private ResponseDescriptor(final int status, final long contentLength, final BodyMode bodyMode) {
    this.status = status;
    this.contentLength = contentLength;
    this.bodyMode = bodyMode;
  }

  /**
   * Classifies a response into its wire framing once.
   * @param status HTTP status code
   * @param requestedLength body length passed to {@code sendResponseHeaders}, or {@code -1}
   * @param method request method used to recognise HEAD and CONNECT
   * @param protocol request protocol used to recognise HTTP/2
   * @return the normalized descriptor, possibly a shared instance
   */
  public static ResponseDescriptor of(final int status, final long requestedLength, final String method,
      final String protocol) {

    if (status == 101) {
      return TUNNEL_101;
    }
    if (status >= 100 && status < 200) {
      return new ResponseDescriptor(status, requestedLength, BodyMode.INFORMATIONAL);
    }
    final boolean cached = status >= 0 && status < NO_BODY.length;
    if (isNoBodyStatus(status)) {
      return cached ? NO_BODY[status] : new ResponseDescriptor(status, -1, BodyMode.NO_BODY);
    }
    final boolean h2 = "HTTP/2".equalsIgnoreCase(protocol);
    final boolean connect = "CONNECT".equalsIgnoreCase(method);
    if (connect && !h2) {
      return new ResponseDescriptor(status, requestedLength, BodyMode.RAW_TUNNEL);
    }
    final boolean head = "HEAD".equalsIgnoreCase(method);
    if (head || requestedLength < 0) {
      return noBodyDescriptor(status, requestedLength, cached);
    }
    if (requestedLength == 0) {
      return cached ? STREAMED_ZERO[status] : new ResponseDescriptor(status, 0, BodyMode.STREAMED);
    }
    return new ResponseDescriptor(status, requestedLength, BodyMode.FIXED_LENGTH);
  }

  private static boolean isNoBodyStatus(final int status) {
    return status == 204 || status == 205 || status == 304;
  }

  private static ResponseDescriptor noBodyDescriptor(final int status, final long requestedLength, final boolean cached) {
    if (cached && requestedLength == -1) {
      return NO_BODY[status];
    }
    if (cached && requestedLength == 0) {
      return NO_BODY_ZERO[status];
    }
    return new ResponseDescriptor(status, requestedLength, BodyMode.NO_BODY);
  }

  /**
   * Returns the response status code.
   * @return the HTTP status code
   */
  public int status() {
    return status;
  }

  /**
   * Returns the body length passed to {@code sendResponseHeaders}.
   * @return the requested body length, or {@code -1} when unknown
   */
  public long contentLength() {
    return contentLength;
  }

  /**
   * Returns how the response body is framed.
   * @return the body mode
   */
  public BodyMode bodyMode() {
    return bodyMode;
  }

  /**
   * Tests whether the response is interim or protocol-switching.
   * @return {@code true} for 1xx responses and 101
   */
  public boolean isInformational() { return bodyMode == BodyMode.INFORMATIONAL || status == 101; }

  /**
   * Tests whether the response must omit {@code Content-Length}.
   * @return {@code true} for 1xx, 204, 205 and 304 responses
   */
  public boolean suppressesContentLength() {
    return status == 101 || (status >= 100 && status < 200) || status == 204 || status == 205 || status == 304;
  }

  /**
   * Tests whether the response must not carry a body.
   * @return {@code true} when the body is suppressed
   */
  public boolean suppressesBody() {
    return bodyMode == BodyMode.NO_BODY || bodyMode == BodyMode.INFORMATIONAL;
  }

}
