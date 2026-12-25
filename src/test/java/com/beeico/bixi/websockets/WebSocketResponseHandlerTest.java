package com.beeico.bixi.websockets;

import com.beeico.bixi.HttpStatusCode;
import com.beeico.bixi.StubHttpExchange;
import com.beeico.bixi.api.HeaderMap;
import com.beeico.bixi.api.HttpExchange;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/*
 * #%L
 * NanoHttpd-Websocket
 * %%
 * Copyright (C) 2012 - 2015 nanohttpd
 * %%
 * Redistribution and use in source and binary forms, with or without modification,
 * are permitted provided that the following conditions are met:
 *
 * 1. Redistributions of source code must retain the above copyright notice, this
 *    list of conditions and the following disclaimer.
 *
 * 2. Redistributions in binary form must reproduce the above copyright notice,
 *    this list of conditions and the following disclaimer in the documentation
 *    and/or other materials provided with the distribution.
 *
 * 3. Neither the name of the nanohttpd nor the names of its contributors
 *    may be used to endorse or promote products derived from this software without
 *    specific prior written permission.
 *
 * THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS" AND
 * ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED
 * WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE DISCLAIMED.
 * IN NO EVENT SHALL THE COPYRIGHT HOLDER OR CONTRIBUTORS BE LIABLE FOR ANY DIRECT,
 * INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES (INCLUDING,
 * BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES; LOSS OF USE,
 * DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON ANY THEORY OF
 * LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT (INCLUDING NEGLIGENCE
 * OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE OF THIS SOFTWARE, EVEN IF ADVISED
 * OF THE POSSIBILITY OF SUCH DAMAGE.
 * #L%
 */

public class WebSocketResponseHandlerTest {

  HeaderMap headers;

  AbstractWebSocketHandler handler;

  HttpExchange exchange;

  @BeforeEach
  public void setUp() {
    this.headers = new HeaderMap();
    this.headers.add("upgrade", "websocket");
    this.headers.add("connection", "Upgrade");
    this.headers.add("sec-websocket-key", "x3JJHMbDL1EzLkh9GBhXDw==");
    this.headers.add("sec-websocket-protocol", "chat, superchat");
    this.headers.add("sec-websocket-version", "13");

    handler = new TestWebsocketHandler();
    exchange = new TestHttpExchange(headers, new HeaderMap());
  }

  private static class TestWebsocketHandler extends AbstractWebSocketHandler {

    @Override
    protected String supportsProtocol(String protocol) {
      // this test handler accepts any requested sub protocol
      return protocol;
    }

    @Override
    protected AbstractWebSocket openWebSocket(HttpExchange exchange) {
      return new TestWebSocket(exchange);
    }

    private static class TestWebSocket extends AbstractWebSocket {

      TestWebSocket(HttpExchange exchange) {
        super(exchange);
      }

      protected void onClose(CloseCode code, String reason, boolean initiatedByRemote) { /* no-op callback */ }

      @Override
      protected void onMessage(WebSocketFrame message) throws WebSocketException { /* no-op callback */ }

      @Override
      protected void onPong(WebSocketFrame pong) throws WebSocketException { /* no-op callback */ }

    }

  }

  private static class TestHttpExchange extends StubHttpExchange {

    private final HeaderMap request, response;

    private final InputStream in = new ByteArrayInputStream(new byte[0]);

    private final OutputStream out = new ByteArrayOutputStream();

    private int responseCode;

    TestHttpExchange(HeaderMap request, HeaderMap response) {
      this.request = request;
      this.response = response;
    }

    @Override
    public HeaderMap getRequestHeaders() { return request; }

    @Override
    public HeaderMap getResponseHeaders() { return response; }

    @Override
    public InputStream getRequestBody() { return in; }

    @Override
    public OutputStream getResponseBody() { return out; }

    @Override
    public void sendResponseHeaders(int rCode, long responseLength) {
      responseCode = rCode;
    }

    @Override
    public int getResponseCode() { return responseCode; }

  }

  private void testResponseHeader(String key, String expected) {
    String value = exchange.getResponseHeaders().getFirst(key);
    if (expected == null && value == null) {
      return;
    }
    if (expected == null && value != null) {
      Assertions.fail(key + " should not have a value " + value);
    }
    assertEquals(value, expected);
  }

  @Test
  public void testConnectionHeaderHandlesKeepAlive_FixingFirefoxConnectIssue() throws IOException {
    this.headers.set("connection", "keep-alive, Upgrade");
    handler.handle(exchange);
    testResponseHeader(WebSocketHandshake.HEADER_WEBSOCKET_ACCEPT, "HSmrc0sMlYUkAGmm5OPpG2HaGWk=");
    testResponseHeader(WebSocketHandshake.HEADER_WEBSOCKET_PROTOCOL, "chat");
  }

  @Test
  public void testHandshakeReturnsResponseWithExpectedHeaders() throws IOException {
    handler.handle(exchange);

    testResponseHeader(WebSocketHandshake.HEADER_WEBSOCKET_ACCEPT, "HSmrc0sMlYUkAGmm5OPpG2HaGWk=");
    testResponseHeader(WebSocketHandshake.HEADER_WEBSOCKET_PROTOCOL, "chat");
  }

  @Test
  public void testMissingKeyReturnsErrorResponse() throws IOException {
    this.headers.remove("sec-websocket-key");

    handler.handle(exchange);

    assertEquals(exchange.getResponseCode(), HttpStatusCode.HTTP_BAD_REQUEST);
  }

  @Test
  public void testWrongConnectionHeaderReturnsNullResponse() throws IOException {
    this.headers.set("connection", "Junk");
    handler.handle(exchange);
    testResponseHeader(WebSocketHandshake.HEADER_UPGRADE, null);
  }

  @Test
  public void testWrongUpgradeHeaderReturnsNullResponse() throws IOException {
    this.headers.set("upgrade", "not a websocket");
    handler.handle(exchange);
    testResponseHeader(WebSocketHandshake.HEADER_UPGRADE, null);
  }

  @Test
  public void testWrongWebsocketVersionReturnsErrorResponse() throws IOException {
    this.headers.set("sec-websocket-version", "12");
    handler.handle(exchange);
    // RFC 6455 4.2.2: unsupported version -> 426 Upgrade Required + supported version
    assertEquals(exchange.getResponseCode(), 426);
    testResponseHeader(WebSocketHandshake.HEADER_WEBSOCKET_VERSION, WebSocketHandshake.HEADER_WEBSOCKET_VERSION_VALUE);
  }

  @Test
  public void testSetMaskingKeyThrowsExceptionMaskingKeyLengthIsNotFour() {
    WebSocketFrame webSocketFrame = new WebSocketFrame(OpCode.TEXT, true, new byte[0]);
    for (int maskingKeyLength = 0; maskingKeyLength < 10; maskingKeyLength++) {
      if (maskingKeyLength == 4)
        continue;
      try {
        webSocketFrame.setMaskingKey(new byte[maskingKeyLength]);
        Assertions.fail("IllegalArgumentException expected but not thrown");
      } catch (IllegalArgumentException e) {
        // expected: invalid masking key length
      }
    }
  }

  @Test
  public void testIsMasked() {
    WebSocketFrame webSocketFrame = new WebSocketFrame(OpCode.TEXT, true, new byte[0]);
    Assertions.assertFalse(webSocketFrame.isMasked(), "isMasked should return true if masking key is not set.");

    webSocketFrame.setMaskingKey(new byte[4]);
    Assertions.assertTrue(webSocketFrame.isMasked(), "isMasked should return true if correct masking key is set.");

  }

  @Test
  public void testWriteWhenNotMasked() throws IOException {
    ByteArrayOutputStream byteArrayOutputStream = new ByteArrayOutputStream();
    WebSocketFrame webSocketFrame = new WebSocketFrame(OpCode.TEXT, true, "payload".getBytes());
    webSocketFrame.write(byteArrayOutputStream);
    byte[] writtenBytes = byteArrayOutputStream.toByteArray();
    Assertions.assertEquals(writtenBytes.length, 9);
    Assertions.assertEquals(writtenBytes[0], -127, "Header byte incorrect.");
    Assertions.assertEquals(writtenBytes[1], 7, "Payload length byte incorrect.");
    Assertions.assertArrayEquals(writtenBytes, new byte[] {-127, 7, 112, 97, 121, 108, 111, 97, 100});
  }

  @Test
  public void testWriteWhenMasked() throws IOException {
    ByteArrayOutputStream byteArrayOutputStream = new ByteArrayOutputStream();
    WebSocketFrame webSocketFrame = new WebSocketFrame(OpCode.BINARY, true, "payload".getBytes());
    webSocketFrame.setMaskingKey(new byte[] {12, 45, 33, 32});
    webSocketFrame.write(byteArrayOutputStream);
    byte[] writtenBytes = byteArrayOutputStream.toByteArray();
    Assertions.assertEquals(writtenBytes.length, 13);
    Assertions.assertEquals(writtenBytes[0], -126, "Header byte incorrect.");
    Assertions.assertEquals(writtenBytes[1], -121, "Payload length byte incorrect.");
    Assertions.assertArrayEquals(writtenBytes, new byte[] {-126, -121, 12, 45, 33, 32, 124, 76, 88, 76, 99, 76, 69});
  }

  /**
   * control frame payloads are capped at 125 bytes (RFC 6455 5.5): an
   * oversized Ping frame makes every compliant peer fail the connection,
   * so writing one must be rejected outright
   */
  @Test
  public void testWriteWhenNotMaskedPayloadLengthGreaterThan125() throws IOException {
    Assertions.assertThrows(IllegalArgumentException.class, () -> {
      WebSocketFrame webSocketFrame = new WebSocketFrame(OpCode.PING, true, new byte[257]);
      webSocketFrame.write(new ByteArrayOutputStream());
    });
  }

  @Test
  public void testWriteWhenMaskedPayloadLengthGreaterThan125() throws IOException {
    Assertions.assertThrows(IllegalArgumentException.class, () -> {
      WebSocketFrame webSocketFrame = new WebSocketFrame(OpCode.PING, false, new byte[257]);
      webSocketFrame.setMaskingKey(new byte[] {19, 25, 79, 11});
      webSocketFrame.write(new ByteArrayOutputStream());
    });
  }

  @Test
  public void testWriteWhenNotMaskedPayloadLengthGreaterThan65535() throws IOException {
    Assertions.assertThrows(IllegalArgumentException.class, () -> {
      WebSocketFrame webSocketFrame = new WebSocketFrame(OpCode.PING, true, new byte[65536]);
      webSocketFrame.write(new ByteArrayOutputStream());
    });
  }

}
