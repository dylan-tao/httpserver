package com.beeico.bixi.websockets;

import com.beeico.bixi.api.HttpExchange;
import com.beeico.bixi.api.AbstractHttpServer;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * regression for the double-close lock deadlock: calling
 * doClose on an already-CLOSING socket while holding the lock deadlocks -
 * AbstractBufferedWebSocket.doClose waits for the drain task, whose sendFrames
 * flushes under the same lock. the wait burns the whole
 * webSocket.drainTimeout and then cancels the drain, losing every queued
 * frame.
 */
public class WebSocketDoubleCloseTest {

  private static final int PORT = 9107;

  private static final String PATH = "/ws";

  private static final int FRAMES = 100;

  private static final String PAYLOAD = "x".repeat(2 * 1024);

  private static CountDownLatch queued;

  private static CountDownLatch go;

  private static CountDownLatch serverClosed;

  private static volatile long closeMillis;

  /** the server-side instance, for state polling from the test thread */
  static volatile DoubleCloseSocket serverSocket;

  static class DoubleCloseSocket extends AbstractBufferedWebSocket {

    DoubleCloseSocket(HttpExchange exchange) {
      super(exchange);
      serverSocket = this;
    }

    @Override
    protected void onOpen() {
      try {
        for (int i = 0; i < FRAMES; i++) {
          send(PAYLOAD);
        }
      } catch (IOException e) {
        // queue cap etc: the frame-count assertion will catch it
      }
      queued.countDown();
      // the app-thread double close: the socket is already CLOSING by
      // then (the client's Close frame was answered by the read loop)
      Thread.startVirtualThread(() -> {
        try {
          go.await();
        } catch (InterruptedException e) {
          // test cancellation: proceed to close
        }
        long t0 = System.nanoTime();
        try {
          close(CloseCode.NORMAL_CLOSURE, "double-close", false);
        } catch (IOException e) {
          // close is best-effort in this double-close scenario
        }
        closeMillis = (System.nanoTime() - t0) / 1_000_000;
        serverClosed.countDown();
      });
    }

    @Override
    protected void onMessage(WebSocketFrame message) { /* no-op callback */ }

    @Override
    protected void onClose(CloseCode code, String reason, boolean initiatedByRemote) { /* no-op callback */ }

    @Override
    protected void onPong(WebSocketFrame pong) { /* no-op callback */ }

  }

  AbstractHttpServer server;

  /** the config the server under test runs, so the drain budget asserted below is the one enforced */
  com.beeico.bixi.api.ServerConfig config;

  @BeforeEach
  void setUp() throws IOException {
    queued = new CountDownLatch(1);
    go = new CountDownLatch(1);
    serverClosed = new CountDownLatch(1);
    closeMillis = -1;
    serverSocket = null;
    java.util.Properties props = new Properties();
    config = com.beeico.bixi.api.ServerConfig.from(props);
    server = com.beeico.bixi.TestServers.create(new InetSocketAddress("127.0.0.1", PORT), 0, props);
    server.createContext(PATH, new AbstractWebSocketHandler() {

      @Override
      protected AbstractWebSocket openWebSocket(HttpExchange exchange) {
        return new DoubleCloseSocket(exchange);
      }

    });
    server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
    server.start();
  }

  @AfterEach
  void tearDown() {
    server.stop(0);
  }

  @Test
  public void testDoubleCloseFlushesQueuedFrames() throws Exception {
    var received = new AtomicInteger();
    var clientDone = new CountDownLatch(1);
    var client = TestWebSocketClient.of(PORT, PATH, s -> {
      received.incrementAndGet();
    }, clientDone::countDown);

    Assertions.assertTrue(queued.await(5, TimeUnit.SECONDS), "server must queue its frames");
    // the client's Close puts the server into CLOSING (the read loop's
    // close(OPEN) PATH queues its CloseFrame behind the backlog)
    client.sendClose(1000, "");
    // wait for the server read loop to actually process the Close frame
    // (a fixed sleep exercised the wrong PATH - close from OPEN - on
    // slow runs, silently losing the double-close-during-CLOSING coverage)
    long deadline = System.currentTimeMillis() + 5000;
    while (serverSocket.state == com.beeico.bixi.websockets.WebSocketState.OPEN && System.currentTimeMillis() < deadline) {
      Thread.sleep(10);
    }
    Assertions.assertNotEquals(serverSocket.state, com.beeico.bixi.websockets.WebSocketState.OPEN,
        "the client's close must be processed before the second close fires");
    go.countDown();

    Assertions.assertTrue(serverClosed.await(10, TimeUnit.SECONDS), "server close must complete");
    Assertions.assertTrue(clientDone.await(10, TimeUnit.SECONDS), "client must see the close");
    Assertions.assertEquals(received.get(), FRAMES,
        "every queued frame must be flushed before the close; close took " + closeMillis + "ms");
    Assertions.assertTrue(closeMillis < config.getWebSocketDrainTimeout() - 100,
        "close() must not burn the full webSocket.drainTimeout budget: " + closeMillis + "ms");
  }

}
