package com.beeico.httpserver.api;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.util.List;
import java.util.Objects;
import java.util.function.UnaryOperator;

/**
 * Reusable decorator base for {@link HttpExchange}.
 * <p>Every method delegates to the wrapped exchange. Middleware and view
 * implementations only override the capability they actually change, so new
 * exchange APIs do not require another full forwarding table.</p>
 */
public abstract class DelegatingExchange implements HttpExchange {

  protected final HttpExchange delegate;

  protected DelegatingExchange(HttpExchange delegate) {
    this.delegate = Objects.requireNonNull(delegate, "null delegate");
  }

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
  public URI getRequestURI() { return delegate.getRequestURI(); }

  @Override
  public RequestTarget getRequestTarget() { return delegate.getRequestTarget(); }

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
  public HttpContext getHttpContext() { return delegate.getHttpContext(); }

  @Override
  public HttpContext context() {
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
  public void sendResponseHeaders(int rCode, long responseLength) throws IOException {
    delegate.sendResponseHeaders(rCode, responseLength);
  }

  @Override
  public InetSocketAddress getRemoteAddress() { return delegate.getRemoteAddress(); }

  @Override
  public InetSocketAddress getLocalAddress() { return delegate.getLocalAddress(); }

  @Override
  public Object getAttribute(String name) {
    return delegate.getAttribute(name);
  }

  @Override
  public void setAttribute(String name, Object value) {
    delegate.setAttribute(name, value);
  }

  @Override
  public <T> T getAttribute(AttributeKey<T> key) {
    return delegate.getAttribute(key);
  }

  @Override
  public <T> void setAttribute(AttributeKey<T> key, T value) {
    delegate.setAttribute(key, value);
  }

  @Override
  public AttributeStore attributes() {
    return delegate.attributes();
  }

  @Override
  public void wrapResponseBody(UnaryOperator<OutputStream> wrapper) {
    delegate.wrapResponseBody(wrapper);
  }

  @Override
  public HttpPrincipal getPrincipal() { return delegate.getPrincipal(); }

  @Override
  public void setPrincipal(HttpPrincipal principal) {
    delegate.setPrincipal(principal);
  }

  @Override
  public HttpExchange with(String headerName, List<String> headerValues) {
    return delegate.with(headerName, headerValues);
  }

  @Override
  public void close() {
    delegate.close();
  }

}
