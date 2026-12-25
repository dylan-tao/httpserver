package com.beeico.bixi.http2.frame;

/**
 * [rfc7540: Section 11.2] A enumeration of all the Frame types introduced in
 * HTTP2 This specification defines a number of frame types, each identified by
 * a unique 8-bit type code. Each frame type serves a distinct purpose in the
 * establishment and management either of the connection as a whole or of
 * individual streams.
 */
public enum FrameType {

  DATA((byte) 0x0),
  HEADERS((byte) 0x1),
  PRIORITY((byte) 0x2),
  RST_STREAM((byte) 0x3),
  SETTINGS((byte) 0x4),
  PUSH_PROMISE((byte) 0x5),
  PING((byte) 0x6),
  GOAWAY((byte) 0x7),
  WINDOW_UPDATE((byte) 0x8),
  CONTINUATION((byte) 0x9),
  UNKNOWN((byte) 0xA);

  /** value. */
  final byte value;

  /** values. */
  private static final FrameType[] _values = FrameType.values();

  FrameType(final byte value) {
    this.value = value;
  }

  /** getEnum. */
  public static FrameType getEnum(final int value) {
    if (value < 0 || value > 0x9) {
      return UNKNOWN;
    }
    return _values[value];
  }

}
