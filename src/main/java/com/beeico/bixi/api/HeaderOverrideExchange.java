package com.beeico.bixi.api;

/** HeaderOverrideExchange. */
final class HeaderOverrideExchange extends AbstractDelegatingExchange {

  /** requestHeaders. */
  private final HeaderMap requestHeaders;

  HeaderOverrideExchange(final HttpExchange delegate, final HeaderMap requestHeaders) {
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
