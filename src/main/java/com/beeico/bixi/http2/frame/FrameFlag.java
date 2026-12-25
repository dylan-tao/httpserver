package com.beeico.bixi.http2.frame;

/**
 * An enumeration to define all the Flags that can be attached to a frame
 */
public enum FrameFlag {

  END_STREAM((byte) 0x1),
  ACK((byte) 0x1),
  END_HEADERS((byte) 0x4),
  PADDED((byte) 0x8),
  PRIORITY((byte) 0x20);

  /** value. */
  private final byte value;

  /** MASK. */
  private static final byte MASK = (byte) (END_STREAM.value | END_HEADERS.value | PADDED.value | PRIORITY.value);

  /** values. */
  private static final FrameFlag[] _values = FrameFlag.values();

  /** FlagSet. */
  public static final FlagSet NONE = new FlagSet(0, false);

  /**
   * the whole FlagSet space pre-materialized: MASK bits (up to 0x2D) x 2
   * ack states = 128 canonical slots, indexed (ack << 6) | (value & MASK).
   * JFR showed the per-frame FlagSet allocation - getEnumSet is now a
   * table lookup and the transient FlagSet never exists (the zero-flags
   * fast path stays)
   */
  private static final FlagSet[] TABLE = new FlagSet[128];

  FrameFlag(final byte value) {
    this.value = value;
  }

  static {
    for (int v = 0; v < 64; v++) {
      TABLE[v] = new FlagSet(v, false);
      TABLE[64 + v] = new FlagSet(v, true);
    }
    TABLE[0] = NONE;
  }

  /** getEnumSet. */
  public static FlagSet getEnumSet(final byte value, final FrameType type) {
    if (value == 0) {
      return NONE;
    }
    final boolean ack = type == FrameType.SETTINGS || type == FrameType.PING;
    return TABLE[(ack ? 64 : 0) | (value & MASK)];
  }

  /** FlagSet. */
  public static class FlagSet {

    /** value. */
    private final int value;

    /** isAck. */
    private final boolean isAck;

    FlagSet(final int value, final boolean isAck) {
      this.value = value;
      this.isAck = isAck;
    }

    public byte value() {
      return (byte) value;
    }

    /** contains. */
    public boolean contains(final FrameFlag flag) {
      return (value & flag.value) == flag.value;
    }

    /** of. */
    public static FlagSet of(final FrameFlag... flags) {
      int value = 0;
      boolean isAck = false;
      for (final FrameFlag flag : flags) {
        value |= flag.value;
        if (flag == ACK) {
          isAck = true;
        }
      }
      return new FlagSet(value, isAck);
    }

    @Override
    public String toString() {
      final StringBuilder sb = new StringBuilder("[");
      var tmp = this.value;

      if ((tmp & 1) == 1) {
        sb.append(isAck ? "ACK" : "END_STREAM");
        // reset the first bit
        tmp = (byte) (tmp ^ 1);
      }
      for (final FrameFlag flag : FrameFlag._values) {
        if ((tmp & flag.value) == flag.value) {
          if (sb.length() > 1) { // not isEmpty: sb always starts with "["
            sb.append(',');
          }
          sb.append(flag);
        }
      }
      sb.append(']');
      return sb.toString();
    }

  }

}
