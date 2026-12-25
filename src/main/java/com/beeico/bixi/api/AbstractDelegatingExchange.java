package com.beeico.bixi.api;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.util.Objects;
import java.util.function.UnaryOperator;

/**
 * Reusable decorator base for {@link HttpExchange}.
 * <p>Every method delegates to the wrapped exchange. Middleware and view
 * implementations only override the capability they actually change, so new
 * exchange APIs do not require another full forwarding table.</p>
 */
public abstract class AbstractDelegatingExchange implements HttpExchange {

  /**
   * The wrapped exchange.
   */
  protected final HttpExchange delegate;

  /**
   * Creates a decorator around the given exchange.
   * @param delegate exchange to forward to; must not be {@code null}
   */
  protected AbstractDelegatingExchange(final HttpExchange delegate) {
    this.delegate = Objects.requireNonNull(delegate, "null delegate");
  }

  /**
   * Returns the wrapped exchange.
   * @return the delegate passed to the constructor
   */
  public final HttpExchange delegate() {
    return delegate;
  }

  @Override
  public HeaderMap getRequestHeaders() { return delegate.getRequestHeaders(); }

  @Override
  public HeaderMap requestHeaders() {
    return delegate.requestHeaders();
  }

  @Override
  public HeaderMap getResponseHeaders() { return delegate.getResponseHeaders(); }

  @Override
  public HeaderMap responseHeaders() {
    return delegate.responseHeaders();
  }

  @Override
  public RequestTarget target() {
    return delegate.target();
  }

  @Override
  public String getRequestPath() { return delegate.getRequestPath(); }

  @Override
  public String getRequestRawPath() { return delegate.getRequestRawPath(); }

  @Override
  public String getRequestQuery() { return delegate.getRequestQuery(); }

  @Override
  public String getRequestRawQuery() { return delegate.getRequestRawQuery(); }

  @Override
  public String getRequestAuthority() { return delegate.getRequestAuthority(); }

  @Override
  public String getRequestScheme() { return delegate.getRequestScheme(); }

  @Override
  public String getRequestMethod() { return delegate.getRequestMethod(); }

  @Override
  public String getProtocol() { return delegate.getProtocol(); }

  @Override
  public AbstractHttpContext getHttpContext() { return delegate.getHttpContext(); }

  @Override
  public ServerConfig config() {
    return delegate.config();
  }

  @Override
  public AbstractHttpContext context() {
    return delegate.context();
  }

  @Override
  public InputStream getRequestBody() { return delegate.getRequestBody(); }

  @Override
  public RequestBody requestBody() {
    return delegate.requestBody();
  }

  @Override
  public OutputStream getResponseBody() { return delegate.getResponseBody(); }

  @Override
  public ResponseBody responseBody() {
    return delegate.responseBody();
  }

  @Override
  public int getResponseCode() { return delegate.getResponseCode(); }

  @Override
  public void sendResponseHeaders(final int rCode, final long responseLength) throws IOException {
    delegate.sendResponseHeaders(rCode, responseLength);
  }

  @Override
  public InetSocketAddress getRemoteAddress() { return delegate.getRemoteAddress(); }

  @Override
  public InetSocketAddress getLocalAddress() { return delegate.getLocalAddress(); }

  @Override
  public <T> T getAttribute(final AttributeKey<T> key) {
    return delegate.getAttribute(key);
  }

  @Override
  public <T> void setAttribute(final AttributeKey<T> key, final T value) {
    delegate.setAttribute(key, value);
  }

  @Override
  public AttributeStore attributes() {
    return delegate.attributes();
  }

  @Override
  public void wrapResponseBody(final UnaryOperator<OutputStream> wrapper) {
    delegate.wrapResponseBody(wrapper);
  }

  @Override
  public HttpPrincipal getPrincipal() { return delegate.getPrincipal(); }

  @Override
  public void setPrincipal(final HttpPrincipal principal) {
    delegate.setPrincipal(principal);
  }

  @Override
  public void close() {
    delegate.close();
  }

}
