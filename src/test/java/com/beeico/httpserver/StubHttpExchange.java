package com.beeico.httpserver;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import com.beeico.httpserver.api.AttributeStore;
import com.beeico.httpserver.api.HeaderMap;
import com.beeico.httpserver.api.HttpContext;
import com.beeico.httpserver.api.HttpExchange;
import com.beeico.httpserver.api.HttpPrincipal;
import com.beeico.httpserver.api.RequestTarget;

public class StubHttpExchange implements HttpExchange {

  private final AttributeStore typedAttributes = AttributeStore.create();

  @Override
  public AttributeStore attributes() {
    return typedAttributes;
  }

  @Override
  public HeaderMap getRequestHeaders() { return null; }

  @Override
  public HeaderMap getResponseHeaders() { return null; }

  @Override
  public RequestTarget target() {
    return RequestTarget.ofRaw("/");
  }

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
