package com.beeico.httpserver.api;

import java.util.Objects;

/**
 * Identity-based key for exchange-scoped typed attributes.
 * <p>Keys are compared by object identity on purpose: two independently
 * created keys with the same debug name never collide. Declare one key as a
 * constant and share that instance.</p>
 */
public final class AttributeKey<T> {

  private final String name;

  public AttributeKey(String name) {
    this.name = Objects.requireNonNull(name, "null attribute key name");
  }

  public String name() {
    return name;
  }

  @Override
  public String toString() {
    return "AttributeKey[" + name + "]";
  }

}
