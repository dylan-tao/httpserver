package com.beeico.bixi.api.internal;

/** small set designed for efficient negative contains */
public final class ExactHeaderNameSet {

  /** bloomHash. */
  private final int bloomHash;

  /** String. */
  private final OpenAddressingTable<String, Boolean> values;

  private ExactHeaderNameSet(final String... values) {
    this.values = new OpenAddressingTable<>(values.length * 2);
    int hash = 0;
    for (final var v : values) {
      hash = hash | v.hashCode();
      this.values.put(v, true);
    }
    this.bloomHash = hash;
  }

  /** of. */
  public static ExactHeaderNameSet of(final String... values) {
    return new ExactHeaderNameSet(values);
  }

  /** contains. */
  public boolean contains(final String value) {
    return (bloomHash & value.hashCode()) == value.hashCode() && Boolean.TRUE.equals(values.get(value));
  }

  public Iterable<String> values() {
    return values.keys();
  }

}
