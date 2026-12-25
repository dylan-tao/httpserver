package com.beeico.bixi.api.internal;

import java.util.Arrays;

/**
 * an open addressing hash map backed by flat parallel arrays (HPPC-style):
 * no per-entry object, the keys and values live in two separate arrays so
 * value consumers (the header copy and HPACK encode paths) scan a
 * contiguous values region. NOT thread safe - intended for
 * single threaded or externally synchronized use.
 * slot states: {@code keys[i] == null} - empty; {@code keys[i] != null &&
 * values[i] == null} - tombstone, the put-null-as-remove convention
 * shared by HeaderMap, HeaderFieldValidator and the HPACK context (the
 * map itself never allocates a marker object for a stored null).
 */
public class OpenAddressingTable<K, V> {

  /** capacity. */
  private int capacity;

  /** mask. */
  private int mask;

  /** size. */
  private int size;

  /** used. */
  private int used;

  /** keys. */
  private Object[] keys;

  /** values. */
  private Object[] values;

  private static int hash(final int hash) {
    // spread the high bits into the low bits: String.hashCode keeps most
    // information in the high bits, while the table mask only looks at
    // the low bits - without this, clustered keys degrade to linear scans
    return hash ^ (hash >>> 16);
  }

  /** OpenAddressingTable. */
  public OpenAddressingTable(int capacity) {
    // round up to next power of 2. the floor mirrors HeaderEntryTable: without
    // it, capacity 0 (ExactHeaderNameSet.of() with no values) yields a zero-length table
    // whose mask is -1, so the first probe indexes out of bounds
    capacity = Math.max(1, capacity);
    capacity--;
    capacity |= capacity >> 1;
    capacity |= capacity >> 2;
    capacity |= capacity >> 4;
    capacity |= capacity >> 8;
    capacity |= capacity >> 16;
    capacity++;

    this.capacity = capacity;
    this.mask = capacity - 1;
    this.keys = new Object[capacity];
    this.values = new Object[capacity];
  }

  /** put. */
  public V put(final K key, final V value) {
    if (used >= capacity / HeaderEntryTable.LOAD_FACTOR_RECIPROCAL) {
      resize();
    }

    int index = hash(key.hashCode()) & mask;
    int start = index;
    int sentinel = -1;
    Object k;
    while ((k = keys[index]) != null) {
      if (k.equals(key)) {
        final Object oldValue = values[index];
        values[index] = value;
        adjustSizeOnReplace(oldValue, value);
        return (V) oldValue;
      } else if (values[index] == null) {
        sentinel = index;
      }
      index = (index + 1) & mask;
      if (index == start) {
        resize();
        index = hash(key.hashCode()) & mask;
        start = index;
        // the table was replaced, so a tombstone index from the old
        // table must not be reused (it could hold a live entry now)
        sentinel = -1;
      }
    }
    if (value == null) {
      // removing a key that is not present creates no entry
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
      // reviving a tombstone (remove-then-re-add): the entry
      // is live again, so the count must go back up - without
      // this, remove+re-add left size() and isEmpty() lying
      // (size 0 while containsKey is true)
      size++;
    }
  }

  private void resize() {
    // rebuild in place into doubled arrays, dropping tombstones; the
    // live count is below half of the OLD capacity, hence a quarter of
    // the new one, so the re-puts cannot trigger another resize
    final Object[] oldKeys = keys;
    final Object[] oldValues = values;
    final int newCapacity = capacity << 1;
    keys = new Object[newCapacity];
    values = new Object[newCapacity];
    capacity = newCapacity;
    mask = newCapacity - 1;
    size = 0;
    used = 0;
    for (int i = 0; i < oldKeys.length; i++) {
      if (oldKeys[i] != null && oldValues[i] != null) {
        put((K) oldKeys[i], (V) oldValues[i]);
      }
    }
  }

  /** get. */
  public V get(final K key) {
    int index = hash(key.hashCode()) & mask;
    final int start = index;
    Object k;
    while ((k = keys[index]) != null) {
      // identity hit first: canonical/cached keys are often the same
      // String instance on hot paths (HPACK encoder names), skipping the
      // equals() call; falls through to value equality otherwise
      if (k == key || k.equals(key)) {
        return (V) values[index];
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
    // both arrays: a stale non-null key would occupy probe slots and
    // corrupt the empty-slot termination logic
    Arrays.fill(keys, null);
    Arrays.fill(values, null);
    size = 0;
    used = 0;
  }

  /**
   * the next live (non-tombstone) slot at or after {@code from}, or -1:
   * paired with {@link #keyAt}/{@link #valueAt} this walks the live
   * entries in plain indexed loops - no lambda captures, no iterator
   * allocations (the multi-pass response-head assembly). the slot
   * sequence is stable while the map is not mutated between the passes
   */
  public int nextEntry(final int from) {
    for (int i = from; i < keys.length; i++) {
      if (keys[i] != null && values[i] != null) {
        return i;
      }
    }
    return -1;
  }

  /** keyAt. */
  public K keyAt(final int slot) {
    return (K) keys[slot];
  }

  /** valueAt. */
  public V valueAt(final int slot) {
    return (V) values[slot];
  }

  public Iterable<K> keys() {
    return KeyIterator::new;
  }

  /** KeyIterator. */
  private final class KeyIterator implements java.util.Iterator<K> {

    /** index. */
    private int index;

    @Override
    public boolean hasNext() {
      while (index < keys.length) {
        if (keys[index] != null && values[index] != null) {
          return true;
        }
        index++;
      }
      return false;
    }

    @Override
    public K next() {
      if (!hasNext()) {
        throw new java.util.NoSuchElementException();
      }
      return (K) keys[index++];
    }

  }

}
