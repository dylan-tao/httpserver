package com.beeico.bixi.websockets;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.testng.Assert;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;
import com.beeico.bixi.api.HttpServer;

/**
 * websocket lifecycle regressions: a legal
 * close(code, null) must not NPE, and reserved close codes must be handled
 */
public class WebSocketLifecycleHardeningTest {

  private HttpServer server;

  private final AtomicReference<WebSocket> serverWebSocket = new AtomicReference<>();

  private CountDownLatch closeLatch = new CountDownLatch(1);

  private final AtomicReference<String> closeInfo = new AtomicReference<>();

  @BeforeMethod
  void setUp() throws IOException {
    serverWebSocket.set(null);
    // reset per test (a second latch-consuming test would otherwise
    // inherit a fired latch) - the same pattern as the sibling tests
    closeLatch = new CountDownLatch(1);
    closeInfo.set(null);
    server = com.beeico.bixi.TestServers.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/ws", new WebSocketHandler() {

      @Override
      protected WebSocket openWebSocket(com.beeico.bixi.api.HttpExchange exchange) {
        WebSocket ws = new WebSocket(exchange) {

          @Override
          protected void onClose(CloseCode code, String reason, boolean initiatedByRemote) {
            closeInfo.set("code=" + code + ", reason=" + reason + ", remote=" + initiatedByRemote);
            closeLatch.countDown();
          }

          @Override
          protected void onMessage(WebSocketFrame message) {}

        };
        serverWebSocket.set(ws);
        return ws;
      }

    });
    server.start();
  }

  @AfterMethod
  void tearDown() {
    if (server != null) {
      server.stop(0);
    }
  }

  private WebSocket awaitServerWebSocket() throws InterruptedException {
    long deadline = System.currentTimeMillis() + 5000;
    WebSocket ws = serverWebSocket.get();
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
    var client = WebSocketClientUtil.createWSC(server.getAddress().getPort(), "/ws", s -> {}, null);
    WebSocket ws = awaitServerWebSocket();
    Assert.assertNotNull(ws);
    ws.close(CloseCode.NormalClosure, "bye");
    try {
      ws.send("late");
      Assert.fail("a data frame sent after close() must be rejected");
    } catch (IOException expected) {
      Assert.assertTrue(expected.getMessage().contains("clos"), expected.getMessage());
    }
    client.sendClose(1000, "done").join();
    Assert.assertTrue(closeLatch.await(5, TimeUnit.SECONDS), "the close handshake must still complete");
  }

  /**
   * a send refused against the closing handshake (the RFC 6455 5.5.1 guard
   * firing in an echoing onMessage that races a user-thread close()) must
   * not overwrite the recorded close code: the session closed NormalClosure,
   * and the rejected echo is the guard working, not an abnormal end
   */
  @Test
  public void testFailedEchoDuringCloseKeepsRecordedCode() throws Exception {
    java.util.concurrent.CountDownLatch inMessage = new java.util.concurrent.CountDownLatch(1);
    java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
    java.util.concurrent.CountDownLatch closed = new java.util.concurrent.CountDownLatch(1);
    AtomicReference<CloseCode> observed = new AtomicReference<>();
    AtomicReference<WebSocket> holder = new AtomicReference<>();
    server.createContext("/echo-ws", new WebSocketHandler() {

      @Override
      protected WebSocket openWebSocket(com.beeico.bixi.api.HttpExchange exchange) {
        WebSocket ws = new WebSocket(exchange) {

          @Override
          protected void onMessage(WebSocketFrame message) throws WebSocketException {
            inMessage.countDown();
            try {
              release.await(5, TimeUnit.SECONDS);
              send("echo");
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
            } catch (IOException sendFailure) {
              throw new WebSocketException(CloseCode.AbnormalClosure, sendFailure.getMessage());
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
    var client = WebSocketClientUtil.createWSC(server.getAddress().getPort(), "/echo-ws", s -> {}, null);
    client.sendText("hi", true).join();
    Assert.assertTrue(inMessage.await(5, TimeUnit.SECONDS), "the handler must be inside onMessage");
    WebSocket ws = holder.get();
    Assert.assertNotNull(ws);
    ws.close(CloseCode.NormalClosure, "bye");
    release.countDown();
    client.sendClose(1000, "done").join();
    Assert.assertTrue(closed.await(5, TimeUnit.SECONDS), "the close must complete");
    Assert.assertEquals(observed.get(), CloseCode.NormalClosure, "the refused echo must not replace the recorded close code");
  }

  /** close(code, null) is a legal call and must not NPE */
  @Test
  public void testCloseWithNullReason() throws Exception {
    var client = WebSocketClientUtil.createWSC(server.getAddress().getPort(), "/ws", s -> {}, null);
    {
      WebSocket ws = awaitServerWebSocket();
      Assert.assertNotNull(ws);
      ws.close(CloseCode.NormalClosure, null); // CloseFrame must tolerate a null reason
      client.sendClose(1000, "done").join();
      Assert.assertTrue(closeLatch.await(5, TimeUnit.SECONDS), "onClose must fire");
    }
  }

  /**
   * codes that MUST NOT appear in a Close frame on the wire (RFC 6455
   * 7.4.1) are sanitized to a codeless close; legal ones pass through
   */
  @Test
  public void testReservedCloseCodesSanitized() {
    // must not be sent: 1005, 1006, 1015, unassigned 1016-2999
    Assert.assertNull(WebSocket.sanitizeCloseCode(CloseCode.NoStatusRcvd), "1005");
    Assert.assertNull(WebSocket.sanitizeCloseCode(CloseCode.AbnormalClosure), "1006");
    Assert.assertNull(WebSocket.sanitizeCloseCode(CloseCode.TLSHandshake), "1015");
    Assert.assertNull(WebSocket.sanitizeCloseCode(CloseCode.find(2000)), "unassigned 2000");
    Assert.assertNull(WebSocket.sanitizeCloseCode(null), "null stays null (codeless)");
    // legal to send: 1000-1003, 1007-1011, 3000-4999
    Assert.assertEquals(WebSocket.sanitizeCloseCode(CloseCode.NormalClosure), CloseCode.NormalClosure);
    Assert.assertEquals(WebSocket.sanitizeCloseCode(CloseCode.ProtocolError), CloseCode.ProtocolError);
    Assert.assertEquals(WebSocket.sanitizeCloseCode(CloseCode.find(4000)), CloseCode.find(4000));
  }

}
