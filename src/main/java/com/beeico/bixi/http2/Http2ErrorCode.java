package com.beeico.bixi.http2;

/**
 * HTTP/2 error codes (RFC 7540 7) carried in RST_STREAM and GOAWAY frames.
 */
public enum Http2ErrorCode {

  /**
   * No error.
   */
  NO_ERROR(0x0),
  /**
   * The peer violated the HTTP/2 protocol.
   */
  PROTOCOL_ERROR(0x1),
  /**
   * An unexpected internal error occurred.
   */
  INTERNAL_ERROR(0x2),
  /**
   * The peer exceeded a flow-control window.
   */
  FLOW_CONTROL_ERROR(0x3),
  /**
   * A SETTINGS acknowledgement was not received in time.
   */
  SETTINGS_TIMEOUT(0x4),
  /**
   * A frame arrived on a stream that is not open.
   */
  STREAM_CLOSED(0x5),
  /**
   * A frame exceeded the size allowed for its type.
   */
  FRAME_SIZE_ERROR(0x6),
  /**
   * The stream was refused before any processing.
   */
  REFUSED_STREAM(0x7),
  /**
   * The stream was cancelled.
   */
  CANCEL(0x8),
  /**
   * The HPACK compression context could not be decoded.
   */
  COMPRESSION_ERROR(0x9),
  /**
   * Creating a CONNECT tunnel failed.
   */
  CONNECT_ERROR(0xa),
  /**
   * The peer detected excessive or abusive behaviour.
   */
  ENHANCE_YOUR_CALM(0xb),
  /**
   * The TLS requirements of the connection were not met.
   */
  INADEQUATE_SECURITY(0xc),
  /**
   * The peer requires HTTP/1.1 instead of HTTP/2.
   */
  HTTP_1_1_REQUIRED(0xd);

  /** value. */
  final int value;

  /** lookup by wire value; index 0 is the NO_ERROR fallback slot */
  private static final Http2ErrorCode[] BY_VALUE = buildLookup();

  Http2ErrorCode(final int value) {
    this.value = value;
  }

  /**
   * Returns the 32-bit wire value of this error code.
   * @return the error code value
   */
  public int getValue() { return value; }

  private static Http2ErrorCode[] buildLookup() {
    // codes0x0..0xd: a 14-slot array indexed by value; slot 0 doubles
    // as the unknown-value fallback (NO_ERROR), the same default a
    // linear scan returns. values() clones an array per call, so a scan
    // would pay that clone on every GOAWAY parse
    final Http2ErrorCode[] table = new Http2ErrorCode[14];
    for (final Http2ErrorCode e : values()) {
      table[e.value] = e;
    }
    table[0] = NO_ERROR;
    return table;
  }

  /**
   * Returns the constant for {@code value}. Unknown wire values fall back
   * to {@link #NO_ERROR}; callers that must distinguish an unknown code
   * from a genuine NO_ERROR should re-check the result's value
   * (see GoAwayFrame.parse).
   * @param value the wire error code
   * @return the matching constant, or {@link #NO_ERROR} when unknown
   */
  public static Http2ErrorCode getEnum(final int value) {
    if (value < 0 || value >= BY_VALUE.length) {
      return NO_ERROR;
    }
    return BY_VALUE[value];
  }

}
