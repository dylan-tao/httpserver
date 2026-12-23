package com.beeico.bixi.api.internal;

/** small set designed for efficient negative contains */
public class ExactHeaderNameSet {

  private final int bloomHash;

  private final OpenAddressingTable<String, Boolean> values;

  private ExactHeaderNameSet(String... values) {
    this.values = new OpenAddressingTable<>(values.length * 2);
    int bloomHash = 0;
    for (var v : values) {
      bloomHash = bloomHash | v.hashCode();
      this.values.put(v, true);
    }
    this.bloomHash = bloomHash;
  }

  public static ExactHeaderNameSet of(String... values) {
    return new ExactHeaderNameSet(values);
  }

  public boolean contains(String value) {
    return (bloomHash & value.hashCode()) == value.hashCode() && Boolean.TRUE.equals(values.get(value));
  }

  public Iterable<String> values() {
    return values.keys();
  }

}
