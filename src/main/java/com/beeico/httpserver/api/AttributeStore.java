package com.beeico.httpserver.api;

import java.util.IdentityHashMap;
import java.util.Objects;

/**
 * Exchange-scoped typed attribute view.
 * <p>This store is intentionally separate from {@link HttpContext#getAttributes()}.
 * Context attributes are shared by all exchanges routed to one context; values
 * stored here belong to a single exchange and are discarded when it closes.</p>
 */
public interface AttributeStore {

  <T> T get(AttributeKey<T> key);

  <T> void set(AttributeKey<T> key, T value);

  <T> T remove(AttributeKey<T> key);

  boolean contains(AttributeKey<?> key);

  /** Creates a standalone exchange-local store. */
  static AttributeStore create() {
    return new MemoryAttributeStore();
  }

  final class MemoryAttributeStore implements AttributeStore {

    private IdentityHashMap<AttributeKey<?>, Object> values;

    @Override
    @SuppressWarnings("unchecked")
    public <T> T get(AttributeKey<T> key) {
      Objects.requireNonNull(key, "null attribute key");
      return values == null ? null : (T) values.get(key);
    }

    @Override
    public <T> void set(AttributeKey<T> key, T value) {
      Objects.requireNonNull(key, "null attribute key");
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
    @SuppressWarnings("unchecked")
    public <T> T remove(AttributeKey<T> key) {
      Objects.requireNonNull(key, "null attribute key");
      if (values == null) {
        return null;
      }
      T previous = (T) values.remove(key);
      if (values.isEmpty()) {
        values = null;
      }
      return previous;
    }

    @Override
    public boolean contains(AttributeKey<?> key) {
      Objects.requireNonNull(key, "null attribute key");
      return values != null && values.containsKey(key);
    }

  }

}
