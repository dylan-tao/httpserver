package com.beeico.bixi.api;

/**
 * Normalized response descriptor shared by the HTTP/1 and HTTP/2 exchange
 * implementations. Protocol encoders decide the wire representation; this
 * type only fixes the status/body semantics once.
 */
public final class ResponseDescriptor {

  private final int status;

  private final long contentLength;

  private final BodyMode bodyMode;

  /** flyweights for the fixed status/length shapes emitted on every response */
  private static final ResponseDescriptor TUNNEL_101 = new ResponseDescriptor(101, 0, BodyMode.RAW_TUNNEL);

  private static final ResponseDescriptor[] NO_BODY = new ResponseDescriptor[600];

  private static final ResponseDescriptor[] NO_BODY_ZERO = new ResponseDescriptor[600];

  private static final ResponseDescriptor[] STREAMED_ZERO = new ResponseDescriptor[600];

  static {
    for (int status = 0; status < NO_BODY.length; status++) {
      NO_BODY[status] = new ResponseDescriptor(status, -1, BodyMode.NO_BODY);
      NO_BODY_ZERO[status] = new ResponseDescriptor(status, 0, BodyMode.NO_BODY);
      STREAMED_ZERO[status] = new ResponseDescriptor(status, 0, BodyMode.STREAMED);
    }
  }

  private ResponseDescriptor(int status, long contentLength, BodyMode bodyMode) {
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
  public static ResponseDescriptor of(int status, long requestedLength, String method, String protocol) {
    boolean head = "HEAD".equalsIgnoreCase(method);
    boolean connect = "CONNECT".equalsIgnoreCase(method);
    boolean h2 = "HTTP/2".equalsIgnoreCase(protocol);

    if (status == 101) {
      return TUNNEL_101;
    }
    if (status >= 100 && status < 200) {
      return new ResponseDescriptor(status, requestedLength, BodyMode.INFORMATIONAL);
    }
    boolean cached = status >= 0 && status < NO_BODY.length;
    if (status == 204 || status == 205 || status == 304) {
      return cached ? NO_BODY[status] : new ResponseDescriptor(status, -1, BodyMode.NO_BODY);
    }
    if (connect && !h2) {
      return new ResponseDescriptor(status, requestedLength, BodyMode.RAW_TUNNEL);
    }
    if (head || requestedLength < 0) {
      if (cached && requestedLength == -1) {
        return NO_BODY[status];
      }
      if (cached && requestedLength == 0) {
        return NO_BODY_ZERO[status];
      }
      return new ResponseDescriptor(status, requestedLength, BodyMode.NO_BODY);
    }
    if (requestedLength == 0) {
      return cached ? STREAMED_ZERO[status] : new ResponseDescriptor(status, 0, BodyMode.STREAMED);
    }
    return new ResponseDescriptor(status, requestedLength, BodyMode.FIXED_LENGTH);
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
