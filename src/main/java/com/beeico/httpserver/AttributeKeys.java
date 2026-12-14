package com.beeico.httpserver;

import com.beeico.httpserver.api.AttributeKey;

/**
 * Typed exchange attributes used by framework internals.
 */
public final class AttributeKeys {

  private AttributeKeys() {}

  /**
   * An {@link Integer} kernel socket write buffer size. This value is
   * exchange-scoped; use {@code exchange.attributes()} to read or set it.
   */
  public static final AttributeKey<Integer> SOCKET_WRITE_BUFFER = new AttributeKey<>("__SOCKET_WRITE_BUFFER");

}
