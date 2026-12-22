package com.beeico.bixi.internal;

import com.beeico.bixi.api.AttributeStore;
import com.beeico.bixi.api.HeaderMap;
import com.beeico.bixi.api.RequestTarget;

/**
 * Shared immutable references for a single exchange facade.
 * <p>Protocol exchanges own the mutable transport state; this object keeps the
 * API-level state together so {@code HttpExchange} can stay a thin interface.</p>
 */
public final class ExchangeBundle {

  private final RequestTarget target;

  private final HeaderMap requestHeaders;

  private final HeaderMap responseHeaders;

  private volatile AttributeStore attributes;

  public ExchangeBundle(RequestTarget target, HeaderMap requestHeaders, HeaderMap responseHeaders) {
    this.target = target;
    this.requestHeaders = requestHeaders;
    this.responseHeaders = responseHeaders;
  }

  public RequestTarget target() {
    return target;
  }

  public HeaderMap requestHeaders() {
    return requestHeaders;
  }

  public HeaderMap responseHeaders() {
    return responseHeaders;
  }

  public AttributeStore attributes() {
    AttributeStore store = attributes;
    if (store != null) {
      return store;
    }
    synchronized (this) {
      store = attributes;
      if (store == null) {
        store = AttributeStore.create();
        attributes = store;
      }
    }
    return store;
  }

}
