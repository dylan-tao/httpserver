package com.beeico.bixi.api.internal;

import java.util.Arrays;

/**
 * special-purpose open-addressing table for {@code HeaderMap}: typed
 * String keys and Object values instead of the generic Object[] pair in
 * {@link OpenAddressingTable}. removes the key casts on every probe and gives
 * the JIT a stable type profile on the header hot path.
 * the slot contract is identical to OpenAddressingTable:
 * {@code keys[i] == null} is empty, {@code keys[i] != null &&
 * values[i] == null} is a tombstone, and put(key, null) removes.
 * NOT thread safe. slot indices stay stable while the table is not
 * mutated between passes (ExchangeImpl/HPACK rely on this).
 */
public final class HeaderEntryTable {

  /**
   * load-factor reciprocal: the table resizes once used >= capacity / this.
   * 0.5 (this == 2) is deliberate for HTTP headers, whose names cluster on
   * shared prefixes (Content-*, Sec-*) and whose short lifetime makes an
   * extra probe cheaper than a rehash. Keep every capacity hint in sync by
   * deriving it from this constant instead of hard-coding "2".
   */
  public static final int LOAD_FACTOR_RECIPROCAL = 2;

  /** capacity. */
  private int capacity;

  /** mask. */
  private int mask;

  /** size. */
  private int size;

  /** used. */
  private int used;

  /** keys. */
  private String[] keys;

  /** values. */
  private Object[] values;

  /** HeaderEntryTable. */
  public HeaderEntryTable(final int capacity) {
    int c = Math.max(1, capacity) - 1;
    c |= c >> 1;
    c |= c >> 2;
    c |= c >> 4;
    c |= c >> 8;
    c |= c >> 16;
    c++;
    this.capacity = c;
    this.mask = c - 1;
    this.keys = new String[c];
    this.values = new Object[c];
  }

  private static int hash(final int hash) {
    return hash ^ (hash >>> 16);
  }

  /** returns the old raw value, with null meaning absent (or a removal) */
  public Object put(final String key, final Object value) {
    if (used >= capacity / LOAD_FACTOR_RECIPROCAL) {
      resize();
    }
    int index = hash(key.hashCode()) & mask;
    int start = index;
    int sentinel = -1;
    String k;
    while ((k = keys[index]) != null) {
      if (k.equals(key)) {
        final Object oldValue = values[index];
        values[index] = value;
        adjustSizeOnReplace(oldValue, value);
        return oldValue;
      } else if (values[index] == null) {
        sentinel = index;
      }
      index = (index + 1) & mask;
      if (index == start) {
        resize();
        index = hash(key.hashCode()) & mask;
        start = index;
        sentinel = -1;
      }
    }
    if (value == null) {
      return null;
    }
    final int slot = sentinel == -1 ? index : sentinel;
    keys[slot] = key;
    values[slot] = value;
    size++;
    if (sentinel == -1) {
      used++;
    }
    return null;
  }

  private void adjustSizeOnReplace(final Object oldValue, final Object value) {
    if (value == null && oldValue != null) {
      size--;
    } else if (value != null && oldValue == null) {
      size++;
    }
  }

  private void resize() {
    final String[] oldKeys = keys;
    final Object[] oldValues = values;
    final int newCapacity = capacity << 1;
    keys = new String[newCapacity];
    values = new Object[newCapacity];
    capacity = newCapacity;
    mask = newCapacity - 1;
    size = 0;
    used = 0;
    for (int i = 0; i < oldKeys.length; i++) {
      if (oldKeys[i] != null && oldValues[i] != null) {
        put(oldKeys[i], oldValues[i]);
      }
    }
  }

  /** get. */
  public Object get(final String key) {
    int index = hash(key.hashCode()) & mask;
    final int start = index;
    String k;
    while ((k = keys[index]) != null) {
      if (k.equals(key)) {
        return values[index];
      }
      index = (index + 1) & mask;
      if (index == start) {
        break;
      }
    }
    return null;
  }

  public int size() {
    return size;
  }

  /** clear. */
  public void clear() {
    Arrays.fill(keys, null);
    Arrays.fill(values, null);
    size = 0;
    used = 0;
  }

  /** next live slot at or after {@code from}, or -1 */
  public int nextEntry(final int from) {
    for (int i = from; i < keys.length; i++) {
      if (keys[i] != null && values[i] != null) {
        return i;
      }
    }
    return -1;
  }

  /** keyAt. */
  public String keyAt(final int slot) {
    return keys[slot];
  }

  /** valueAt. */
  public Object valueAt(final int slot) {
    return values[slot];
  }

}
