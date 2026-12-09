package robaho.net.httpserver;

import robaho.net.httpserver.api.HeaderMap;
import robaho.net.httpserver.api.HttpContext;
import robaho.net.httpserver.api.HttpExchange;
import robaho.net.httpserver.api.HttpPrincipal;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;

public class StubHttpExchange extends HttpExchange {

  @Override
  public HeaderMap getRequestHeaders() { return null; }

  @Override
  public HeaderMap getResponseHeaders() { return null; }

  @Override
  public URI getRequestURI() { return null; }

  @Override
  public String getRequestMethod() { return null; }

  @Override
  public HttpContext getHttpContext() { return null; }

  @Override
  public void close() {}

  @Override
  public InputStream getRequestBody() { return null; }

  @Override
  public OutputStream getResponseBody() { return null; }

  @Override
  public void sendResponseHeaders(int rCode, long responseLength) {}

  @Override
  public InetSocketAddress getRemoteAddress() { return null; }

  @Override
  public int getResponseCode() { return 0; }

  @Override
  public InetSocketAddress getLocalAddress() { return null; }

  @Override
  public String getProtocol() { return null; }

  @Override
  public Object getAttribute(String name) {
    return null;
  }

  @Override
  public void setAttribute(String name, Object value) {}

  @Override
  public HttpPrincipal getPrincipal() { return null; }

}
