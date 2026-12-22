package com.beeico.bixi.http2.frame;

import java.util.function.Consumer;

public class SettingsMap {

  private final SettingEntry[] settings = new SettingEntry[SettingId._values.length];

  public SettingEntry get(SettingId identifier) {
    return settings[identifier.getValue()];
  }

  public SettingEntry getOrDefault(SettingId identifier, SettingEntry defaultValue) {
    SettingEntry setting = settings[identifier.getValue()];
    return setting == null ? defaultValue : setting;
  }

  public void set(SettingEntry setting) {
    settings[setting.identifier.getValue()] = setting;
  }

  public void forEach(Consumer<SettingEntry> consumer) {
    for (SettingEntry setting : settings) {
      if (setting != null) {
        consumer.accept(setting);
      }
    }
  }

}