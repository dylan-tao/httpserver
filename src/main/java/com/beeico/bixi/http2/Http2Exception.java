package com.beeico.bixi.http2;

/**
 * An HTTP/2 protocol error carrying the error code (RFC 7540 7) that a
 * RST_STREAM or GOAWAY should be sent with.
 */
public class Http2Exception extends Exception {

  private static final long serialVersionUID = 6638545812909078098L;

  /**
   * The protocol error code to signal to the peer.
   */
  private final Http2ErrorCode errorCode;

  /**
   * Creates an exception for the given error code with an empty message.
   * @param errorCode the protocol error code
   */
  public Http2Exception(final Http2ErrorCode errorCode) {
    this(errorCode, "");
  }

  /**
   * Creates an exception for the given error code and message.
   * @param errorCode the protocol error code
   * @param message the detail message
   */
  public Http2Exception(final Http2ErrorCode errorCode, final String message) {
    super(message);
    this.errorCode = errorCode;
  }

  /**
   * Creates an exception for the given error code with a cause.
   * @param errorCode the protocol error code
   * @param cause the underlying failure
   */
  public Http2Exception(final Http2ErrorCode errorCode, final Throwable cause) {
    super(cause);
    this.errorCode = errorCode;
  }

  /**
   * generic failure, signaled to the peer as
   * {@link Http2ErrorCode#INTERNAL_ERROR}
   * @param message the detail message
   * @param cause the underlying failure
   */
  public Http2Exception(final String message, final Throwable cause) {
    super(message, cause);
    errorCode = Http2ErrorCode.INTERNAL_ERROR;
  }

  /**
   * the protocol error code to signal to the peer
   * @return the protocol error code
   */
  public Http2ErrorCode getErrorCode() { return errorCode; }

}
