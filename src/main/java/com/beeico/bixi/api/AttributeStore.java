package com.beeico.bixi.api;

import java.util.IdentityHashMap;
import java.util.Objects;

/**
 * Exchange-scoped typed attribute view.
 * <p>This store is intentionally separate from {@link AbstractHttpContext#getAttributes()}.
 * Context attributes are shared by all exchanges routed to one context; values
 * stored here belong to a single exchange and are discarded when it closes.</p>
 */
public interface AttributeStore {

  /**
   * Returns the value stored under the given key.
   * @param <T> value type
   * @param key identity-based attribute key
   * @return the stored value, or {@code null} when absent
   */
  <T> T get(AttributeKey<T> key);

  /**
   * Stores a value under the given key; a {@code null} value removes the entry.
   * @param <T> value type
   * @param key identity-based attribute key
   * @param value value to store, or {@code null} to remove
   */
  <T> void set(AttributeKey<T> key, T value);

  /**
   * Removes and returns the value stored under the given key.
   * @param <T> value type
   * @param key identity-based attribute key
   * @return the previous value, or {@code null} when absent
   */
  <T> T remove(AttributeKey<T> key);

  /**
   * Tests whether a value is stored under the given key.
   * @param key identity-based attribute key
   * @return {@code true} when present
   */
  boolean contains(AttributeKey<?> key);

  /**
   * Creates a standalone exchange-local store.
   * @return a new empty store
   */
  static AttributeStore create() {
    return new MemoryAttributeStore();
  }

  /**
   * Default {@link AttributeStore} implementation backed by an identity map that is allocated lazily.
   */
  final class MemoryAttributeStore implements AttributeStore {

    /** NULL_ATTRIBUTE_KEY. */
    private static final String NULL_ATTRIBUTE_KEY = "null attribute key";

    /** values. */
    private IdentityHashMap<AttributeKey<?>, Object> values;

    @Override
    public <T> T get(final AttributeKey<T> key) {
      Objects.requireNonNull(key, NULL_ATTRIBUTE_KEY);
      return values == null ? null : (T) values.get(key);
    }

    @Override
    public <T> void set(final AttributeKey<T> key, final T value) {
      Objects.requireNonNull(key, NULL_ATTRIBUTE_KEY);
      if (values == null) {
        if (value == null) {
          return;
        }
        values = new IdentityHashMap<>();
      }
      if (value == null) {
        values.remove(key);
      } else {
        values.put(key, value);
      }
    }

    @Override
    public <T> T remove(final AttributeKey<T> key) {
      Objects.requireNonNull(key, NULL_ATTRIBUTE_KEY);
      if (values == null) {
        return null;
      }
      final T previous = (T) values.remove(key);
      if (values.isEmpty()) {
        values = null;
      }
      return previous;
    }

    @Override
    public boolean contains(final AttributeKey<?> key) {
      Objects.requireNonNull(key, NULL_ATTRIBUTE_KEY);
      return values != null && values.containsKey(key);
    }

  }

}
