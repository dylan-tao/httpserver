package com.beeico.bixi.http2.frame;

/** SettingId. */
public enum SettingId {

  SETTINGS_HEADER_TABLE_SIZE(0x1),
  SETTINGS_ENABLE_PUSH(0x2),
  SETTINGS_MAX_CONCURRENT_STREAMS(0x3),
  SETTINGS_INITIAL_WINDOW_SIZE(0x4),
  SETTINGS_MAX_FRAME_SIZE(0x5),
  SETTINGS_MAX_HEADER_LIST_SIZE(0x6),
  SETTINGS_NONE(0x0); // Not part of RFC // RFC

  /** value. */
  final int value;

  /** values. */
  static final SettingId[] _values = SettingId.values();

  SettingId(final int value) {
    this.value = value;
  }

  public int getValue() { return value; }

  /** getEnum. */
  public static SettingId getEnum(final int value) {
    SettingId result = SettingId.SETTINGS_NONE;

    for (final SettingId e : _values) {
      if (e.getValue() == value) {
        result = e;
      }
    }
    return result;
  }

  /** validateValue. */
  public boolean validateValue(final long value) {
    return switch (this) {
      case SETTINGS_HEADER_TABLE_SIZE, SETTINGS_INITIAL_WINDOW_SIZE -> true;
      // INITIAL_WINDOW_SIZE is hackish: it must be checked in the application, since a different error must be thrown
      case SETTINGS_MAX_FRAME_SIZE -> value >= 16_384 && value <= 16_777_215;
      case SETTINGS_MAX_HEADER_LIST_SIZE -> value >= 0;
      // RFC 9113 6.5.2 bounds the domain to {0, 1}; 1 merely GRANTS a push
      // permission this server never uses, so accepting it costs nothing
      // while rejecting it GOAWAYs conforming clients that send it
      case SETTINGS_ENABLE_PUSH -> value == 0 || value == 1;
      // RFC 9113 6.5.2 bounds no domain for MAX_CONCURRENT_STREAMS beyond the
      // 32-bit field (that is how the peer says "as many as you can"); a
      // stricter check here would GOAWAY a conforming client
      case SETTINGS_MAX_CONCURRENT_STREAMS -> value >= 0 && value <= 0xFFFFFFFFL;
      default -> false;
    };
  }

}
