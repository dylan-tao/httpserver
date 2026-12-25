package com.beeico.bixi.http2.frame;

import java.util.function.Consumer;

/** SettingsMap. */
public class SettingsMap {

  /** settings. */
  private final SettingEntry[] settings = new SettingEntry[SettingId._values.length];

  /** get. */
  public SettingEntry get(final SettingId identifier) {
    return settings[identifier.getValue()];
  }

  /** getOrDefault. */
  public SettingEntry getOrDefault(final SettingId identifier, final SettingEntry defaultValue) {
    final SettingEntry setting = settings[identifier.getValue()];
    return setting == null ? defaultValue : setting;
  }

  /** set. */
  public void set(final SettingEntry setting) {
    settings[setting.identifier.getValue()] = setting;
  }

  /** forEach. */
  public void forEach(final Consumer<SettingEntry> consumer) {
    for (final SettingEntry setting : settings) {
      if (setting != null) {
        consumer.accept(setting);
      }
    }
  }

}
