package com.beeico.httpserver.internal;

import com.beeico.httpserver.api.AttributeStore;
import com.beeico.httpserver.api.HeaderMap;
import com.beeico.httpserver.api.RequestTarget;

/**
 * Shared immutable references for a single exchange facade.
 * <p>Protocol exchanges own the mutable transport state; this object keeps the
 * API-level state together so {@code HttpExchange} can stay a thin interface.</p>
 */
public final class ExchangeState {

  private final RequestTarget target;

  private final HeaderMap requestHeaders;

  private final HeaderMap responseHeaders;

  private volatile AttributeStore attributes;

  public ExchangeState(RequestTarget target, HeaderMap requestHeaders, HeaderMap responseHeaders) {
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
