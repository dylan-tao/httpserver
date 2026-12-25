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
 * The upgrade token may legitimately span several Connection field lines
 * (RFC 9112 7.6.1) - reading only the first value rejected a handshake the h1
 * core accepts for every other token. RFC 6455 4.2.1 also puts the handshake
 * on HTTP/1.1, which a 1.0 request cannot carry.
 */
public class WebSocketHandshakeStrictnessTest {

  private AbstractHttpServer server;

  @BeforeEach
  void setUp() throws IOException {
    server = com.beeico.bixi.TestServers.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/ws", new AbstractWebSocketHandler() {

      @Override
      protected AbstractWebSocket openWebSocket(HttpExchange exchange) {
        return new AbstractWebSocket(exchange) {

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

  private String handshake(String requestLine) throws IOException {
    try (Socket socket = new Socket("127.0.0.1", server.getAddress().getPort())) {
      socket.setSoTimeout(5000);
      OutputStream out = socket.getOutputStream();
      out.write((requestLine + "\r\n" + "Host: 127.0.0.1\r\n" + "Upgrade: websocket\r\n" + "Connection: keep-alive\r\n"
          + "Connection: Upgrade\r\n" + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n" + "Sec-WebSocket-Version: 13\r\n\r\n")
              .getBytes(StandardCharsets.ISO_8859_1));
      out.flush();
      ByteArrayOutputStream bos = new ByteArrayOutputStream();
      byte[] buf = new byte[1024];
      int n;
      while ((n = socket.getInputStream().read(buf)) > 0) {
        bos.write(buf, 0, n);
        if (bos.toString(StandardCharsets.ISO_8859_1).contains("\r\n\r\n")) {
          break;
        }
      }
      return bos.toString(StandardCharsets.ISO_8859_1);
    }
  }

  @Test
  public void upgradeTokenOnSecondConnectionLineIsAccepted() throws IOException {
    String head = handshake("GET /ws HTTP/1.1");
    Assertions.assertTrue(head.startsWith("HTTP/1.1 101"), "a split Connection list must upgrade, got: " + head);
  }

  @Test
  public void http10HandshakeIsRejected() throws IOException {
    String head = handshake("GET /ws HTTP/1.0");
    Assertions.assertTrue(head.startsWith("HTTP/1.1 400"), "RFC 6455 4.2.1 requires HTTP/1.1, got: " + head);
  }

}
