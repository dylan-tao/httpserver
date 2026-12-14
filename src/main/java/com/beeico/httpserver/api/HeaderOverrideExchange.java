package com.beeico.httpserver.api;

final class HeaderOverrideExchange extends DelegatingExchange {

  private final HeaderMap requestHeaders;

  HeaderOverrideExchange(HttpExchange delegate, HeaderMap requestHeaders) {
    super(delegate);
    this.requestHeaders = requestHeaders;
  }

  @Override
  public HeaderMap getRequestHeaders() { return requestHeaders; }

  @Override
  public HeaderMap requestHeaders() {
    return requestHeaders;
  }

}
