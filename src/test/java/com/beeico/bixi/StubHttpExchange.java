package com.beeico.bixi;

import com.beeico.bixi.api.AttributeStore;
import com.beeico.bixi.api.HeaderMap;
import com.beeico.bixi.api.AbstractHttpContext;
import com.beeico.bixi.api.HttpExchange;
import com.beeico.bixi.api.HttpPrincipal;
import com.beeico.bixi.api.RequestTarget;
import com.beeico.bixi.api.ServerConfig;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;

public class StubHttpExchange implements HttpExchange {

  private final AttributeStore typedAttributes = AttributeStore.create();

  @Override
  public ServerConfig config() {
    return ServerConfig.defaults();
  }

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
  public AbstractHttpContext getHttpContext() { return null; }

  @Override
  public void close() { /* no-op callback */ }

  @Override
  public InputStream getRequestBody() { return null; }

  @Override
  public OutputStream getResponseBody() { return null; }

  @Override
  public void sendResponseHeaders(int rCode, long responseLength) { /* no-op callback */ }

  @Override
  public InetSocketAddress getRemoteAddress() { return null; }

  @Override
  public int getResponseCode() { return 0; }

  @Override
  public InetSocketAddress getLocalAddress() { return null; }

  @Override
  public String getProtocol() { return null; }

  @Override
  public HttpPrincipal getPrincipal() { return null; }

}
