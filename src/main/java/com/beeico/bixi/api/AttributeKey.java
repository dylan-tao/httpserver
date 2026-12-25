package com.beeico.bixi.api;

import java.util.Objects;

/**
 * Identity-based key for exchange-scoped typed attributes.
 * <p>Keys are compared by object identity on purpose: two independently
 * created keys with the same debug name never collide. Declare one key as a
 * constant and share that instance.</p>
 * @param <T> type of the attribute value
 * @param name debug name shown in {@link #toString()}
 */
public record AttributeKey<T>(String name) {

  /**
   * Creates a key with the given name.
   * @param name debug name; must not be {@code null}
   */
  public AttributeKey(final String name) {
    this.name = Objects.requireNonNull(name, "null attribute key name");
  }

  @Override
  public String toString() {
    return "AttributeKey[" + name + "]";
  }

}
