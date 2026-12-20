package com.beeico.httpserver.websockets;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.testng.Assert;
import org.testng.annotations.Test;
import com.beeico.httpserver.api.HttpExchange;
import com.beeico.httpserver.api.HttpServer;

/**
 * RFC 6455 8.1 leaves the close-handshake timeout to the endpoint, which made it a setting rather
 * than a fact. It used to be a private 10s constant, so a peer that never echoed the close frame
 * held its socket - and the watchdog slot behind it - for ten seconds no matter what the server was
 * meant to do. With the bound set to 500ms the same silent peer is gone in well under a second and
 * a half, while a server left on its own default is still waiting.
 */
public class WebSocketCloseHandshakeTimeoutTest {

  /** a peer that reads the close frame and never answers it */
  @Test
  public void silentPeerIsDroppedOnTheConfiguredBound() throws Exception {
    java.util.Properties props = new java.util.Properties();
    props.setProperty("webSocket.closeHandshakeTimeout", "500ms");
    HttpServer server = com.beeico.httpserver.TestServers.create(new InetSocketAddress("127.0.0.1", 0), 0, props);
    CountDownLatch opened = new CountDownLatch(1);
    AtomicReference<WebSocket> session = new AtomicReference<>();
    server.createContext("/ws", new WebSocketHandler() {

      @Override
      protected WebSocket openWebSocket(HttpExchange exchange) {
        WebSocket ws = new WebSocket(exchange) {

          @Override
          protected void onClose(CloseCode code, String reason, boolean initiatedByRemote) {}

          @Override
          protected void onMessage(WebSocketFrame message) {}

          @Override
          protected void onPong(WebSocketFrame pong) {}

        };
        session.set(ws);
        opened.countDown();
        return ws;
      }

    });
    server.start();
    try (Socket socket = new Socket("127.0.0.1", server.getAddress().getPort())) {
      socket.getOutputStream()
          .write(("GET /ws HTTP/1.1\r\nHost: x\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
              + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n\r\n")
                  .getBytes(StandardCharsets.US_ASCII));
      socket.getOutputStream().flush();
      Assert.assertTrue(opened.await(5, TimeUnit.SECONDS), "the upgrade must reach the handler");
      InputStream in = socket.getInputStream();
      Assert.assertTrue(readHead(in).startsWith("HTTP/1.1 101"), "the handshake must succeed");

      session.get().close(CloseCode.NormalClosure, "bye");
      Assert.assertEquals(in.read(), 0x88, "the close frame must reach the peer");

      socket.setSoTimeout(3000);
      long started = System.currentTimeMillis();
      try {
        while (in.read() != -1) {
          // the peer stays silent on purpose: only the watchdog can end this
        }
      } catch (SocketTimeoutException e) {
        throw new AssertionError("a silent peer was still held after the configured 500ms bound", e);
      }
      // the watchdog allows itself one 1s retry when a stalled write holds the session lock, so
      // the window is 3s; the old 10s constant is still far outside it
      Assert.assertTrue(System.currentTimeMillis() - started < 3000,
          "the socket must be dropped on the server's own close-handshake bound, not the old 10s constant");
    } finally {
      server.stop(0);
    }
  }

  /** the bound is per-server: the same silent peer survives far longer behind a default server */
  @Test
  public void anotherKeepsItsOwnBound() throws Exception {
    HttpServer relaxed = com.beeico.httpserver.TestServers.create(new InetSocketAddress("127.0.0.1", 0), 0);
    AtomicReference<WebSocket> session = new AtomicReference<>();
    CountDownLatch opened = new CountDownLatch(1);
    relaxed.createContext("/ws", new WebSocketHandler() {

      @Override
      protected WebSocket openWebSocket(HttpExchange exchange) {
        WebSocket ws = new WebSocket(exchange) {

          @Override
          protected void onClose(CloseCode code, String reason, boolean initiatedByRemote) {}

          @Override
          protected void onMessage(WebSocketFrame message) {}

          @Override
          protected void onPong(WebSocketFrame pong) {}

        };
        session.set(ws);
        opened.countDown();
        return ws;
      }

    });
    relaxed.start();
    try (Socket socket = new Socket("127.0.0.1", relaxed.getAddress().getPort())) {
      socket.getOutputStream()
          .write(("GET /ws HTTP/1.1\r\nHost: x\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
              + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n\r\n")
                  .getBytes(StandardCharsets.US_ASCII));
      socket.getOutputStream().flush();
      Assert.assertTrue(opened.await(5, TimeUnit.SECONDS), "the upgrade must reach the handler");
      InputStream in = socket.getInputStream();
      Assert.assertTrue(readHead(in).startsWith("HTTP/1.1 101"), "the handshake must succeed");

      session.get().close(CloseCode.NormalClosure, "bye");
      Assert.assertEquals(in.read(), 0x88, "the close frame must reach the peer");
      readFrameBody(in);

      socket.setSoTimeout(1200);
      int next;
      try {
        next = in.read();
      } catch (SocketTimeoutException stillConnected) {
        // the point of the pair: 1.2s into a 10s bound, a default server is still waiting
        return;
      }
      Assert.fail("a default server dropped a silent peer after 1.2s, as if it read the other server's bound: " + next);
    } finally {
      relaxed.stop(0);
    }
  }

  /** the close frame carries a code and a reason, so the opcode byte is not the end of it */
  private static void readFrameBody(InputStream in) throws IOException {
    int length = in.read();
    for (int read = 0; read < length; read++) {
      in.read();
    }
  }

  private static String readHead(InputStream in) throws IOException {
    ByteArrayOutputStream buf = new ByteArrayOutputStream();
    int b;
    while ((b = in.read()) >= 0) {
      buf.write(b);
      if (buf.toString(StandardCharsets.ISO_8859_1).endsWith("\r\n\r\n")) {
        return buf.toString(StandardCharsets.ISO_8859_1);
      }
    }
    return buf.toString(StandardCharsets.ISO_8859_1);
  }

}
