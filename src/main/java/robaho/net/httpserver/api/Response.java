package robaho.net.httpserver.api;

/**
 * Normalized response descriptor shared by the HTTP/1 and HTTP/2 exchange
 * implementations. Protocol encoders decide the wire representation; this
 * type only fixes the status/body semantics once.
 */
public final class Response {

  private final int status;

  private final long contentLength;

  private final BodyMode bodyMode;

  private Response(int status, long contentLength, BodyMode bodyMode) {
    this.status = status;
    this.contentLength = contentLength;
    this.bodyMode = bodyMode;
  }

  public static Response of(int status, long requestedLength, String method, String protocol) {
    boolean head = "HEAD".equalsIgnoreCase(method);
    boolean connect = "CONNECT".equalsIgnoreCase(method);
    boolean h2 = "HTTP/2".equalsIgnoreCase(protocol);

    if (status == 101) {
      return new Response(status, 0, BodyMode.RAW_TUNNEL);
    }
    if (status >= 100 && status < 200) {
      return new Response(status, requestedLength, BodyMode.INFORMATIONAL);
    }
    if (status == 204 || status == 304) {
      return new Response(status, -1, BodyMode.NO_BODY);
    }
    if (connect && !h2) {
      return new Response(status, requestedLength, BodyMode.RAW_TUNNEL);
    }
    if (head || requestedLength < 0) {
      return new Response(status, requestedLength, BodyMode.NO_BODY);
    }
    if (requestedLength == 0) {
      return new Response(status, 0, BodyMode.STREAMED);
    }
    return new Response(status, requestedLength, BodyMode.FIXED_LENGTH);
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
    return status == 101 || (status >= 100 && status < 200) || status == 204 || status == 304;
  }

  public boolean suppressesBody() {
    return bodyMode == BodyMode.NO_BODY || bodyMode == BodyMode.INFORMATIONAL;
  }

}
