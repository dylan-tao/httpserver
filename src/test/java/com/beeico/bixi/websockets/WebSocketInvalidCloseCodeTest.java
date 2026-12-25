package com.beeico.bixi.websockets;

import com.beeico.bixi.api.HttpExchange;
import com.beeico.bixi.api.AbstractHttpServer;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

/**
 * regression guard for invalid raw close codes: a
 * received close code that can never legally appear on the wire (RFC 6455
 * 7.4.1: 1005/1006/1015, the unassigned 1016-2999) must be answered with
 * 1002, not a codeless close. the enum mapping is null for every unmapped
 * value, so mapping alone cannot distinguish an ILLEGAL code from a legal
 * private-use one (3000-4999, which surface codeless by design) - a raw
 * 2000 would be answered codeless. the raw wire value decides. raw-socket
 * client: the JDK WebSocket client refuses to send close codes in the
 * reserved ranges.
 */
public class WebSocketInvalidCloseCodeTest {

  private AbstractHttpServer server;

  @BeforeEach
  void setUp() throws IOException {
    server = com.beeico.bixi.TestServers.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/ws", new AbstractWebSocketHandler() {

      @Override
      protected com.beeico.bixi.websockets.AbstractWebSocket openWebSocket(HttpExchange exchange) {
        return new com.beeico.bixi.websockets.AbstractWebSocket(exchange) {

          @Override
          protected void onOpen() {
            // no-op
          }

          @Override
          protected void onClose(CloseCode code, String reason, boolean initiatedByRemote) { /* no-op callback */ }

          @Override
          protected void onMessage(WebSocketFrame message) { /* no-op callback */ }

        };
      }

    });
    server.start();
  }

  @AfterEach
  void tearDown() {
    if (server != null) {
      server.stop(0);
    }
  }

  @Test
  public void testUnassignedCloseCodeAnsweredWith1002() throws Exception {
    try (Socket socket = new Socket("127.0.0.1", server.getAddress().getPort())) {
      socket.setSoTimeout(5000);
      OutputStream out = socket.getOutputStream();
      out.write(("GET /ws HTTP/1.1\r\nHost: 127.0.0.1\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
          + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n\r\n")
              .getBytes(StandardCharsets.ISO_8859_1));
      out.flush();
      Assertions.assertTrue(readResponseHead(socket).startsWith("HTTP/1.1 101"), "the websocket handshake must succeed");

      // a masked Close frame carrying the unassigned code 2000
      byte[] key = {1, 2, 3, 4};
      WebSocketFrame close = new WebSocketFrame(OpCode.CLOSE, true, new byte[] {0x07, (byte) 0xD0});
      close.setMaskingKey(key);
      close.write(out);

      // the server must answer with a Close frame carrying 1002
      WebSocketFrame reply = WebSocketFrame.read(socket.getInputStream());
      Assertions.assertEquals(reply.getOpCode(), OpCode.CLOSE, "the reply must be a Close frame");
      var replyClose = new CloseFrame(reply);
      Assertions.assertEquals(replyClose.getCloseCode(), CloseCode.PROTOCOL_ERROR,
          "an unassigned close code must be answered with 1002, got: " + replyClose.getCloseCode());
    }
  }

  /**
   * RFC 6455 5.5.1 reserves the whole 1000-4999 range: a code below 1000 (or
   * above 4999) is no status at all and must fail the connection, not be
   * treated as a codeless close
   */
  @Test
  public void testOutOfRangeCloseCodeAnsweredWith1002() throws Exception {
    try (Socket socket = new Socket("127.0.0.1", server.getAddress().getPort())) {
      socket.setSoTimeout(5000);
      OutputStream out = socket.getOutputStream();
      out.write(("GET /ws HTTP/1.1\r\nHost: 127.0.0.1\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
          + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n\r\n")
              .getBytes(StandardCharsets.ISO_8859_1));
      out.flush();
      Assertions.assertTrue(readResponseHead(socket).startsWith("HTTP/1.1 101"), "the websocket handshake must succeed");

      byte[] key = {1, 2, 3, 4};
      // a masked Close frame carrying the non-status code 999
      WebSocketFrame close = new WebSocketFrame(OpCode.CLOSE, true, new byte[] {0x03, (byte) 0xE7});
      close.setMaskingKey(key);
      close.write(out);

      WebSocketFrame reply = WebSocketFrame.read(socket.getInputStream());
      Assertions.assertEquals(reply.getOpCode(), OpCode.CLOSE, "the reply must be a Close frame");
      var replyClose = new CloseFrame(reply);
      Assertions.assertEquals(replyClose.getCloseCode(), CloseCode.PROTOCOL_ERROR,
          "a close code outside 1000-4999 must be answered with 1002, got: " + replyClose.getCloseCode());
    }
  }

  private static String readResponseHead(Socket socket) throws IOException {
    ByteArrayOutputStream bos = new ByteArrayOutputStream();
    byte[] buf = new byte[1024];
    while (true) {
      int n = socket.getInputStream().read(buf);
      if (n < 0) {
        throw new IOException("EOF while reading the handshake response");
      }
      bos.write(buf, 0, n);
      String s = bos.toString(StandardCharsets.ISO_8859_1);
      if (s.contains("\r\n\r\n")) {
        return s;
      }
    }
  }

}
