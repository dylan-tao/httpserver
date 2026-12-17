package com.beeico.httpserver.api;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.util.List;
import java.util.Objects;
import java.util.function.UnaryOperator;

/** Handler-visible request/response exchange. */
public interface HttpExchange extends AutoCloseable {

  /**
   * Returns the live request header table. The table is borrowed: it is valid
   * only until {@link #close()} returns and must not be retained or shared
   * with another exchange. Call {@link HeaderMap#snapshot()} when a caller
   * needs to keep the values beyond that lifetime.
   */
  HeaderMap getRequestHeaders();

  /** Primary facade alias for request headers. */
  default HeaderMap requestHeaders() {
    return getRequestHeaders();
  }

  HeaderMap getResponseHeaders();

  /** Primary facade alias for response headers. */
  default HeaderMap responseHeaders() {
    return getResponseHeaders();
  }

  /** Primary request target. URI is derived lazily from this value. */
  RequestTarget target();

  /**
   * Compatibility view; prefer {@link #target()} on handler hot paths.
   * @deprecated derive the URI from {@link #target()} instead
   */
  @Deprecated(forRemoval = true)
  default URI getRequestURI() { return target().toURI(); }

  default String getRequestPath() {
    String path = target().path();
    return path == null ? "/" : path;
  }

  default String getRequestRawPath() {
    String path = target().rawPath();
    return path == null ? "/" : path;
  }

  default String getRequestQuery() { return target().query(); }

  default String getRequestRawQuery() { return target().rawQuery(); }

  default String getRequestAuthority() { return target().authority(); }

  default String getRequestScheme() { return target().scheme(); }

  String getRequestMethod();

  String getProtocol();

  HttpContext getHttpContext();

  /** Primary facade alias for the routing context. */
  default HttpContext context() {
    return getHttpContext();
  }

  InputStream getRequestBody();

  /** Bulk-oriented request body view. */
  default RequestBody requestBody() {
    return RequestBody.of(getRequestBody(), -1);
  }

  OutputStream getResponseBody();

  /** Structured response body view. */
  default ResponseBody responseBody() {
    return new ResponseBody.DefaultResponseBody(this);
  }

  int getResponseCode();

  void sendResponseHeaders(int rCode, long responseLength) throws IOException;

  InetSocketAddress getRemoteAddress();

  InetSocketAddress getLocalAddress();

  /**
   * Legacy context-scoped attribute lookup; prefer {@link #context()} or {@link #attributes()}.
   * @deprecated use the exchange-scoped {@link #attributes()} store
   */
  @Deprecated
  Object getAttribute(String name);

  /**
   * Legacy context-scoped attribute mutation; prefer {@link #context()} or {@link #attributes()}.
   * @deprecated use the exchange-scoped {@link #attributes()} store
   */
  @Deprecated
  void setAttribute(String name, Object value);

  /** Exchange-scoped typed attribute store. */
  AttributeStore attributes();

  /** Exchange-scoped typed attribute; null removes the value. */
  default <T> T getAttribute(AttributeKey<T> key) {
    Objects.requireNonNull(key, "null attribute key");
    return attributes().get(key);
  }

  /** Exchange-scoped typed attribute; null removes the value. */
  default <T> void setAttribute(AttributeKey<T> key, T value) {
    Objects.requireNonNull(key, "null attribute key");
    attributes().set(key, value);
  }

  /** Wrap the response body stream, before or after headers are sent. */
  default void wrapResponseBody(UnaryOperator<OutputStream> wrapper) {
    throw new UnsupportedOperationException();
  }

  HttpPrincipal getPrincipal();

  default void setPrincipal(HttpPrincipal principal) {
    throw new UnsupportedOperationException();
  }

  @Override
  void close();

  /** Return a view with the supplied request header replaced. */
  default HttpExchange with(String headerName, List<String> headerValues) {
    if (headerName == null || headerValues == null) {
      throw new NullPointerException("headerName/headerValues");
    }
    HeaderMap headers = getRequestHeaders().overlayNormalized(HeaderMap.normalize(headerName), headerValues);
    return new HeaderOverrideExchange(this, headers);
  }

}
