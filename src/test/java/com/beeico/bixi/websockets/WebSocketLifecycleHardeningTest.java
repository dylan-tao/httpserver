package com.beeico.bixi.websockets;

import com.beeico.bixi.api.AbstractHttpServer;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * websocket lifecycle regressions: a legal
 * close(code, null) must not NPE, and reserved close codes must be handled
 */
public class WebSocketLifecycleHardeningTest {

  private AbstractHttpServer server;

  private final AtomicReference<AbstractWebSocket> serverWebSocket = new AtomicReference<>();

  private CountDownLatch closeLatch = new CountDownLatch(1);

  private final AtomicReference<String> closeInfo = new AtomicReference<>();

  @BeforeEach
  void setUp() throws IOException {
    serverWebSocket.set(null);
    // reset per test (a second latch-consuming test would otherwise
    // inherit a fired latch) - the same pattern as the sibling tests
    closeLatch = new CountDownLatch(1);
    closeInfo.set(null);
    server = com.beeico.bixi.TestServers.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/ws", new AbstractWebSocketHandler() {

      @Override
      protected AbstractWebSocket openWebSocket(com.beeico.bixi.api.HttpExchange exchange) {
        AbstractWebSocket ws = new AbstractWebSocket(exchange) {

          @Override
          protected void onClose(CloseCode code, String reason, boolean initiatedByRemote) {
            closeInfo.set("code=" + code + ", reason=" + reason + ", remote=" + initiatedByRemote);
            closeLatch.countDown();
          }

          @Override
          protected void onMessage(WebSocketFrame message) { /* no-op callback */ }

        };
        serverWebSocket.set(ws);
        return ws;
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

  private AbstractWebSocket awaitServerWebSocket() throws InterruptedException {
    long deadline = System.currentTimeMillis() + 5000;
    AbstractWebSocket ws = serverWebSocket.get();
    while (ws == null && System.currentTimeMillis() < deadline) {
      Thread.sleep(10);
      ws = serverWebSocket.get();
    }
    return ws;
  }

  /**
   * RFC 6455 5.5.1: once close() has begun the handshake no data frame may
   * ride the wire behind the Close. the rejected send must not disturb the
   * handshake itself
   */
  @Test
  public void testSendAfterCloseRejected() throws Exception {
    var client = TestWebSocketClient.of(server.getAddress().getPort(), "/ws", s -> {}, null);
    AbstractWebSocket ws = awaitServerWebSocket();
    Assertions.assertNotNull(ws);
    ws.close(CloseCode.NORMAL_CLOSURE, "bye");
    try {
      ws.send("late");
      Assertions.fail("a data frame sent after close() must be rejected");
    } catch (IOException expected) {
      Assertions.assertTrue(expected.getMessage().contains("clos"), expected.getMessage());
    }
    try {
      client.sendClose(1000, "done").join();
    } catch (java.util.concurrent.CompletionException e) {
      // the JDK client auto-replies to the server's Close (RFC 6455 5.5.1) and
      // may have already closed its output by the time this explicit sendClose runs;
      // only that race is benign, any other failure must still surface
      Assertions.assertTrue(e.getCause() instanceof IOException && e.getCause().getMessage().contains("Output closed"),
          String.valueOf(e.getCause()));
    }
    Assertions.assertTrue(closeLatch.await(5, TimeUnit.SECONDS), "the close handshake must still complete");
  }

  /**
   * a send refused against the closing handshake (the RFC 6455 5.5.1 guard
   * firing in an echoing onMessage that races a user-thread close()) must
   * not overwrite the recorded close code: the session closed NORMAL_CLOSURE,
   * and the rejected echo is the guard working, not an abnormal end
   */
  @Test
  public void testFailedEchoDuringCloseKeepsRecordedCode() throws Exception {
    java.util.concurrent.CountDownLatch inMessage = new java.util.concurrent.CountDownLatch(1);
    java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
    java.util.concurrent.CountDownLatch closed = new java.util.concurrent.CountDownLatch(1);
    AtomicReference<CloseCode> observed = new AtomicReference<>();
    AtomicReference<AbstractWebSocket> holder = new AtomicReference<>();
    server.createContext("/echo-ws", new AbstractWebSocketHandler() {

      @Override
      protected AbstractWebSocket openWebSocket(com.beeico.bixi.api.HttpExchange exchange) {
        AbstractWebSocket ws = new AbstractWebSocket(exchange) {

          @Override
          protected void onMessage(WebSocketFrame message) throws WebSocketException {
            inMessage.countDown();
            try {
              release.await(5, TimeUnit.SECONDS);
              send("echo");
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
            } catch (IOException sendFailure) {
              throw new WebSocketException(CloseCode.ABNORMAL_CLOSURE, sendFailure.getMessage());
            }
          }

          @Override
          protected void onClose(CloseCode code, String reason, boolean initiatedByRemote) {
            observed.set(code);
            closed.countDown();
          }

        };
        holder.set(ws);
        return ws;
      }

    });
    var client = TestWebSocketClient.of(server.getAddress().getPort(), "/echo-ws", s -> {}, null);
    client.sendText("hi", true).join();
    Assertions.assertTrue(inMessage.await(5, TimeUnit.SECONDS), "the handler must be inside onMessage");
    AbstractWebSocket ws = holder.get();
    Assertions.assertNotNull(ws);
    ws.close(CloseCode.NORMAL_CLOSURE, "bye");
    release.countDown();
    client.sendClose(1000, "done").join();
    Assertions.assertTrue(closed.await(5, TimeUnit.SECONDS), "the close must complete");
    Assertions.assertEquals(observed.get(), CloseCode.NORMAL_CLOSURE,
        "the refused echo must not replace the recorded close code");
  }

  /** close(code, null) is a legal call and must not NPE */
  @Test
  public void testCloseWithNullReason() throws Exception {
    var client = TestWebSocketClient.of(server.getAddress().getPort(), "/ws", s -> {}, null);
    {
      AbstractWebSocket ws = awaitServerWebSocket();
      Assertions.assertNotNull(ws);
      ws.close(CloseCode.NORMAL_CLOSURE, null); // CloseFrame must tolerate a null reason
      client.sendClose(1000, "done").join();
      Assertions.assertTrue(closeLatch.await(5, TimeUnit.SECONDS), "onClose must fire");
    }
  }

  /**
   * codes that MUST NOT appear in a Close frame on the wire (RFC 6455
   * 7.4.1) are sanitized to a codeless close; legal ones pass through
   */
  @Test
  public void testReservedCloseCodesSanitized() {
    // must not be sent: 1005, 1006, 1015, unassigned 1016-2999
    Assertions.assertNull(AbstractWebSocket.sanitizeCloseCode(CloseCode.NO_STATUS_RCVD), "1005");
    Assertions.assertNull(AbstractWebSocket.sanitizeCloseCode(CloseCode.ABNORMAL_CLOSURE), "1006");
    Assertions.assertNull(AbstractWebSocket.sanitizeCloseCode(CloseCode.TLS_HANDSHAKE), "1015");
    Assertions.assertNull(AbstractWebSocket.sanitizeCloseCode(CloseCode.find(2000)), "unassigned 2000");
    Assertions.assertNull(AbstractWebSocket.sanitizeCloseCode(null), "null stays null (codeless)");
    // legal to send: 1000-1003, 1007-1011, 3000-4999
    Assertions.assertEquals(AbstractWebSocket.sanitizeCloseCode(CloseCode.NORMAL_CLOSURE), CloseCode.NORMAL_CLOSURE);
    Assertions.assertEquals(AbstractWebSocket.sanitizeCloseCode(CloseCode.PROTOCOL_ERROR), CloseCode.PROTOCOL_ERROR);
    Assertions.assertEquals(AbstractWebSocket.sanitizeCloseCode(CloseCode.find(4000)), CloseCode.find(4000));
  }

  /**
   * a locally initiated close must report the code/reason it was asked to
   * report, even when the peer answers with a codeless close frame (legal per
   * RFC 6455 5.5.1). before the fix the peer's null/null echo overwrote the
   * recorded close info in onClose. a raw client is used because the JDK
   * WebSocket client always echoes a coded close
   */
  @Test
  public void testCodelessEchoKeepsRecordedCloseCode() throws Exception {
    java.net.Socket socket = new java.net.Socket("127.0.0.1", server.getAddress().getPort());
    socket.setSoTimeout(5000);
    java.io.OutputStream out = socket.getOutputStream();
    java.io.InputStream in = socket.getInputStream();
    out.write(("GET /ws HTTP/1.1\r\nHost: x\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
        + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n\r\n")
            .getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
    out.flush();
    StringBuilder head = new StringBuilder();
    int c;
    while ((c = in.read()) != -1) {
      head.append((char) c);
      int n = head.length();
      if (n >= 4 && head.charAt(n - 4) == '\r' && head.charAt(n - 3) == '\n' && head.charAt(n - 2) == '\r'
          && head.charAt(n - 1) == '\n') {
        break;
      }
    }
    Assertions.assertTrue(head.toString().startsWith("HTTP/1.1 101"), "handshake must succeed");
    AbstractWebSocket ws = awaitServerWebSocket();
    Assertions.assertNotNull(ws);
    ws.close(CloseCode.NORMAL_CLOSURE, "bye");

    // read the server's close frame, then answer with a masked, codeless close
    int b0 = in.read();
    int b1 = in.read();
    int len = b1 & 0x7F;
    if (len == 126) {
      len = (in.read() & 0xFF) << 8 | (in.read() & 0xFF);
    }
    in.skipNBytes(len); // consume the close payload
    Assertions.assertEquals(b0 & 0x0F, 0x8, "expected a close frame from the server");
    java.io.ByteArrayOutputStream echo = new java.io.ByteArrayOutputStream();
    echo.write(0x88); // FIN + close opcode
    echo.write(0x80); // masked, zero-length payload
    echo.write(0x12);
    echo.write(0x34);
    echo.write(0x56);
    echo.write(0x78);
    out.write(echo.toByteArray());
    out.flush();

    Assertions.assertTrue(closeLatch.await(5, TimeUnit.SECONDS), "onClose must fire");
    Assertions.assertEquals(closeInfo.get(), "code=NORMAL_CLOSURE, reason=bye, remote=false",
        "the locally recorded close code/reason must survive a codeless echo");
    socket.close();
  }

}
