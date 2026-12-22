package com.beeico.bixi;

import com.beeico.bixi.api.AttributeKey;

/**
 * Typed exchange attributes used by framework internals.
 */
public final class ExchangeAttributeKeys {

  private ExchangeAttributeKeys() {}

  /**
   * An {@link Integer} kernel socket write buffer size. This value is
   * exchange-scoped; use {@code exchange.attributes()} to read or set it.
   */
  public static final AttributeKey<Integer> SOCKET_WRITE_BUFFER = new AttributeKey<>("__SOCKET_WRITE_BUFFER");

}
