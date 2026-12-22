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

  public int status() {
    return status;
  }

  public long contentLength() {
    return contentLength;
  }

  public BodyMode bodyMode() {
    return bodyMode;
  }

  public boolean isInformational() { return bodyMode == BodyMode.INFORMATIONAL || status == 101; }

  public boolean suppressesContentLength() {
    return status == 101 || (status >= 100 && status < 200) || status == 204 || status == 205 || status == 304;
  }

  public boolean suppressesBody() {
    return bodyMode == BodyMode.NO_BODY || bodyMode == BodyMode.INFORMATIONAL;
  }

}
