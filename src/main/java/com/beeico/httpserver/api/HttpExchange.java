package com.beeico.httpserver.api;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.util.List;
import java.util.function.UnaryOperator;

/** Handler-visible request/response exchange. */
public abstract class HttpExchange implements AutoCloseable {

  public abstract HeaderMap getRequestHeaders();

  public abstract HeaderMap getResponseHeaders();

  public abstract URI getRequestURI();

  public abstract String getRequestMethod();

  public abstract String getProtocol();

  public abstract HttpContext getHttpContext();

  public abstract InputStream getRequestBody();

  public abstract OutputStream getResponseBody();

  public abstract int getResponseCode();

  public abstract void sendResponseHeaders(int rCode, long responseLength) throws IOException;

  public abstract InetSocketAddress getRemoteAddress();

  public abstract InetSocketAddress getLocalAddress();

  public abstract Object getAttribute(String name);

  public abstract void setAttribute(String name, Object value);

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
    HeaderMap headers = new HeaderMap(getRequestHeaders());
    headers.put(headerName, List.copyOf(headerValues));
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
    public String getRequestMethod() { return delegate.getRequestMethod(); }

    @Override
    public String getProtocol() { return delegate.getProtocol(); }

    @Override
    public HttpContext getHttpContext() { return delegate.getHttpContext(); }

    @Override
    public InputStream getRequestBody() { return delegate.getRequestBody(); }

    @Override
    public OutputStream getResponseBody() { return delegate.getResponseBody(); }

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
