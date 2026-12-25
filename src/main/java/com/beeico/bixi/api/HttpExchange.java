package com.beeico.bixi.api;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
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
   * @return the live request headers
   */
  HeaderMap getRequestHeaders();

  /**
   * Primary facade alias for request headers.
   * @return the live request headers
   */
  default HeaderMap requestHeaders() {
    return getRequestHeaders();
  }

  /**
   * Returns the mutable live response header table.
   * @return the response headers
   */
  HeaderMap getResponseHeaders();

  /**
   * Primary facade alias for response headers.
   * @return the response headers
   */
  default HeaderMap responseHeaders() {
    return getResponseHeaders();
  }

  /**
   * Primary request target. URI is derived lazily from this value.
   * @return the request target
   */
  RequestTarget target();

  /**
   * Returns the decoded request path, defaulting to {@code /}.
   * @return the request path
   */
  default String getRequestPath() {
    final String path = target().path();
    return path == null ? "/" : path;
  }

  /**
   * Returns the raw (still percent-encoded) request path, defaulting to {@code /}.
   * @return the raw request path
   */
  default String getRequestRawPath() {
    final String path = target().rawPath();
    return path == null ? "/" : path;
  }

  /**
   * Returns the decoded query string.
   * @return the decoded query, or {@code null} when absent
   */
  default String getRequestQuery() { return target().query(); }

  /**
   * Returns the raw query string.
   * @return the raw query, or {@code null} when absent
   */
  default String getRequestRawQuery() { return target().rawQuery(); }

  /**
   * Returns the request authority.
   * @return the authority, or {@code null} when absent
   */
  default String getRequestAuthority() { return target().authority(); }

  /**
   * Returns the request scheme.
   * @return the scheme, or {@code null} when unknown
   */
  default String getRequestScheme() { return target().scheme(); }

  /**
   * Returns the request method.
   * @return the HTTP method, for example {@code GET}
   */
  String getRequestMethod();

  /**
   * Returns the request protocol.
   * @return the protocol string, for example {@code HTTP/1.1} or {@code HTTP/2}
   */
  String getProtocol();

  /**
   * Returns the routing context that serves this exchange.
   * @return the context
   */
  AbstractHttpContext getHttpContext();

  /**
   * the configuration of the server handling this exchange, which is what every size and timeout on
   * the request is bounded by. There is no inherited answer: the process-wide snapshot depends on
   * which server started first, so an implementation states which server it belongs to.
   * @return the configuration of the owning server
   */
  ServerConfig config();

  /**
   * Primary facade alias for the routing context.
   * @return the routing context
   */
  default AbstractHttpContext context() {
    return getHttpContext();
  }

  /**
   * Returns the request body stream.
   * @return the request body
   */
  InputStream getRequestBody();

  /**
   * Bulk-oriented request body view.
   * @return the bulk request body view
   */
  default RequestBody requestBody() {
    return RequestBody.of(getRequestBody(), -1);
  }

  /**
   * Returns the response body stream.
   * @return the response body
   */
  OutputStream getResponseBody();

  /**
   * Structured response body view.
   * @return the structured response body view
   */
  default ResponseBody responseBody() {
    return new ResponseBody.ExchangeBackedResponseBody(this);
  }

  /**
   * Returns the response status code set by the handler.
   * @return the response code, or {@code -1} before headers were sent
   */
  int getResponseCode();

  /**
   * Sends the response status line and headers.
   * @param rCode HTTP status code
   * @param responseLength exact body length in bytes, {@code 0} for chunked, or {@code -1} for no body
   * @throws java.io.IOException if writing fails
   */
  void sendResponseHeaders(int rCode, long responseLength) throws IOException;

  /**
   * Returns the remote peer address.
   * @return the remote address
   */
  InetSocketAddress getRemoteAddress();

  /**
   * Returns the local address the connection is bound to.
   * @return the local address
   */
  InetSocketAddress getLocalAddress();

  /**
   * Exchange-scoped typed attribute store.
   * @return the exchange-scoped attribute store
   */
  AttributeStore attributes();

  /**
   * Exchange-scoped typed attribute; null removes the value.
   * @param <T> type of the attribute value
   * @param key identity-based attribute key
   * @return the attribute value, or {@code null} when absent
   */
  default <T> T getAttribute(final AttributeKey<T> key) {
    Objects.requireNonNull(key, "null attribute key");
    return attributes().get(key);
  }

  /**
   * Exchange-scoped typed attribute; null removes the value.
   * @param <T> type of the attribute value
   * @param key identity-based attribute key
   * @param value value to store, or {@code null} to remove
   */
  default <T> void setAttribute(final AttributeKey<T> key, final T value) {
    Objects.requireNonNull(key, "null attribute key");
    attributes().set(key, value);
  }

  /**
   * Wrap the response body stream, before or after headers are sent.
   * @param wrapper function applied to the response body stream
   * @throws java.lang.UnsupportedOperationException if the exchange does not support wrapping
   */
  default void wrapResponseBody(UnaryOperator<OutputStream> wrapper) {
    throw new UnsupportedOperationException();
  }

  /**
   * Returns the authenticated principal.
   * @return the principal, or {@code null} when unauthenticated
   */
  HttpPrincipal getPrincipal();

  /**
   * Sets the authenticated principal for this exchange.
   * @param principal the principal
   * @throws java.lang.UnsupportedOperationException unless the exchange supports it
   */
  default void setPrincipal(HttpPrincipal principal) {
    throw new UnsupportedOperationException();
  }

  @Override
  void close();

  /**
   * Return a view with the supplied request header replaced.
   * @param headerName header name to replace
   * @param headerValues replacement values
   * @return a view with the header replaced
   */
  default HttpExchange with(final String headerName, final List<String> headerValues) {
    Objects.requireNonNull(headerName, "headerName/headerValues");
    Objects.requireNonNull(headerValues, "headerName/headerValues");
    final HeaderMap headers = getRequestHeaders().overlayNormalized(HeaderMap.normalize(headerName), headerValues);
    return new HeaderOverrideExchange(this, headers);
  }

}
