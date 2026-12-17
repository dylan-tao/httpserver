package com.beeico.httpserver.http2.frame;

public enum SettingIdentifier {

  SETTINGS_HEADER_TABLE_SIZE(0x1),
  SETTINGS_ENABLE_PUSH(0x2),
  SETTINGS_MAX_CONCURRENT_STREAMS(0x3),
  SETTINGS_INITIAL_WINDOW_SIZE(0x4),
  SETTINGS_MAX_FRAME_SIZE(0x5),
  SETTINGS_MAX_HEADER_LIST_SIZE(0x6),
  SETTINGS_NONE(0x0); // Not part of RFC // RFC

  int value;

  SettingIdentifier(int value) {
    this.value = value;
  }

  public int getValue() { return value; }

  static final SettingIdentifier[] _values = SettingIdentifier.values();

  public static SettingIdentifier getEnum(int value) {
    SettingIdentifier result = SettingIdentifier.SETTINGS_NONE;

    for (SettingIdentifier e : _values) {
      if (e.getValue() == value)
        result = e;
    }
    return result;
  }

  public boolean validateValue(long value) {
    return switch (this) {
      case SETTINGS_HEADER_TABLE_SIZE, SETTINGS_INITIAL_WINDOW_SIZE -> true;
      // INITIAL_WINDOW_SIZE is hackish: it must be checked in the application, since a different error must be thrown
      case SETTINGS_MAX_FRAME_SIZE -> value >= 16384 && value <= 16777215;
      case SETTINGS_MAX_HEADER_LIST_SIZE -> value >= 0;
      // RFC 9113 6.5.2: a server that does not use server push must treat
      // any ENABLE_PUSH value other than 0 as a connection error
      case SETTINGS_ENABLE_PUSH -> value == 0;
      case SETTINGS_MAX_CONCURRENT_STREAMS -> value >= 0 && value <= 0x7FFFFFFF;
      default -> false;
    };
  }

}
