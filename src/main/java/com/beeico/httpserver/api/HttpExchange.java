package com.beeico.httpserver.api;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.function.UnaryOperator;

/** Handler-visible request/response exchange. */
public abstract class HttpExchange implements AutoCloseable {

  /**
   * Internal hook used by {@code extras.Sendfile} to hand a file to the core
   * without going through the generic attribute map. Applications should use
   * {@code Sendfile.serve(...)} instead.
   */
  public interface SendfileAware {

    void setSendfilePath(Path file);

    Path claimSendfilePath();

  }

  /**
   * Returns the live request header table. The table is borrowed: it is valid
   * only until {@link #close()} returns and must not be retained or shared
   * with another exchange. Call {@link HeaderMap#snapshot()} when a caller
   * needs to keep the values beyond that lifetime.
   */
  public abstract HeaderMap getRequestHeaders();

  public abstract HeaderMap getResponseHeaders();

  public abstract URI getRequestURI();

  /** Lightweight request target; built-in exchanges override this to avoid URI construction. */
  public RequestTarget getRequestTarget() {
    return RequestTarget.from(getRequestURI());
  }

  public String getRequestPath() {
    String path = getRequestTarget().path();
    return path == null ? "/" : path;
  }

  public String getRequestRawPath() {
    String path = getRequestTarget().rawPath();
    return path == null ? "/" : path;
  }

  public String getRequestQuery() { return getRequestTarget().query(); }

  public String getRequestRawQuery() { return getRequestTarget().rawQuery(); }

  public String getRequestAuthority() { return getRequestTarget().authority(); }

  public String getRequestScheme() { return getRequestTarget().scheme(); }

  public abstract String getRequestMethod();

  public abstract String getProtocol();

  public abstract HttpContext getHttpContext();

  public abstract InputStream getRequestBody();

  /** Bulk-oriented request body view. */
  public RequestBody requestBody() {
    return RequestBody.of(getRequestBody(), -1);
  }

  public abstract OutputStream getResponseBody();

  /** Structured response body view. */
  public ResponseBody responseBody() {
    return ResponseBody.of(this);
  }

  public abstract int getResponseCode();

  public abstract void sendResponseHeaders(int rCode, long responseLength) throws IOException;

  public abstract InetSocketAddress getRemoteAddress();

  public abstract InetSocketAddress getLocalAddress();

  public abstract Object getAttribute(String name);

  public abstract void setAttribute(String name, Object value);

  /** Exchange-scoped typed attribute; null removes the value. */
  @SuppressWarnings("unchecked")
  public <T> T getAttribute(AttributeKey<T> key) {
    Objects.requireNonNull(key, "null attribute key");
    return (T) getAttribute(key.name());
  }

  /** Exchange-scoped typed attribute; null removes the value. */
  public <T> void setAttribute(AttributeKey<T> key, T value) {
    Objects.requireNonNull(key, "null attribute key");
    setAttribute(key.name(), value);
  }

  /** Wrap the response body stream, before or after headers are sent. */
  public void wrapResponseBody(UnaryOperator<OutputStream> wrapper) {
    throw new UnsupportedOperationException();
  }

  public abstract HttpPrincipal getPrincipal();

  public void setPrincipal(HttpPrincipal principal) {
    throw new UnsupportedOperationException();
  }

  @Override
  public abstract void close();

  /** Return a view with the supplied request header replaced. */
  public HttpExchange with(String headerName, List<String> headerValues) {
    if (headerName == null || headerValues == null) {
      throw new NullPointerException("headerName/headerValues");
    }
    HeaderMap headers = getRequestHeaders().overlayNormalized(HeaderMap.normalize(headerName), headerValues);
    return new HeaderOverrideExchange(this, headers);
  }

  private static final class HeaderOverrideExchange extends HttpExchange {

    private final HttpExchange delegate;

    private final HeaderMap requestHeaders;

    HeaderOverrideExchange(HttpExchange delegate, HeaderMap requestHeaders) {
      this.delegate = delegate;
      this.requestHeaders = requestHeaders;
    }

    @Override
    public HeaderMap getRequestHeaders() { return requestHeaders; }

    @Override
    public HeaderMap getResponseHeaders() { return delegate.getResponseHeaders(); }

    @Override
    public URI getRequestURI() { return delegate.getRequestURI(); }

    @Override
    public RequestTarget getRequestTarget() { return delegate.getRequestTarget(); }

    @Override
    public String getRequestMethod() { return delegate.getRequestMethod(); }

    @Override
    public String getProtocol() { return delegate.getProtocol(); }

    @Override
    public HttpContext getHttpContext() { return delegate.getHttpContext(); }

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
    public void sendResponseHeaders(int code, long length) throws IOException {
      delegate.sendResponseHeaders(code, length);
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
    public void wrapResponseBody(UnaryOperator<OutputStream> wrapper) {
      delegate.wrapResponseBody(wrapper);
    }

    @Override
    public HttpPrincipal getPrincipal() { return delegate.getPrincipal(); }

    @Override
    public void setPrincipal(HttpPrincipal p) {
      delegate.setPrincipal(p);
    }

    @Override
    public void close() {
      delegate.close();
    }

  }

}
