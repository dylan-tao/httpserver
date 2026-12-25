package com.beeico.bixi.websockets;

import com.beeico.bixi.LoggingFilter;
import com.beeico.bixi.api.AbstractHttpContext;
import com.beeico.bixi.api.HttpHandler;
import com.beeico.bixi.api.AbstractHttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.logging.ConsoleHandler;
import java.util.logging.Level;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.fail;

public class MultipleWebSocketTest {

  static {
    System.setProperty("jdk.httpclient.HttpClient.log", "all");
    System.setProperty("jdk.internal.httpclient.websocket.debug", "true");
  }

  private static final int PORT = 9000;

  private static final String PATH = "/ws";

  private static final String PATH2 = "/ws/sub";

  AbstractHttpServer server;

  @BeforeEach
  public void setUp() throws IOException {
    Logger logger = Logger.getLogger(WebSocketTest.class.getName());
    ConsoleHandler ch = new ConsoleHandler();
    logger.setLevel(Level.ALL);
    ch.setLevel(Level.ALL);
    logger.addHandler(ch);

    server = com.beeico.bixi.TestServers.create(new InetSocketAddress(PORT), 0);
    HttpHandler h = new EchoWebSocketHandler();
    AbstractHttpContext c = server.createContext(PATH, h);
    c.addFilter(new LoggingFilter(logger));
    server.createContext(PATH2, h);
    server.setExecutor(Executors.newCachedThreadPool());
    server.start();
  }

  @AfterEach
  public void tearDown() {
    server.stop(0);
  }

  @Test
  public void testEchoMultiple() throws InterruptedException {
    // fail() on the JDK listener thread never propagates to the test
    // thread: record what arrived and assert on the test thread
    var wrongMsg = new java.util.concurrent.atomic.AtomicReference<String>();
    CountDownLatch latch = new CountDownLatch(1);
    var client = TestWebSocketClient.of(9000, PATH, s -> {
      if ("a_message".equals(s)) {
        latch.countDown();
      } else {
        wrongMsg.compareAndSet(null, s);
      }
    }, null);

    CountDownLatch latch2 = new CountDownLatch(1);
    var client2 = TestWebSocketClient.of(9000, PATH2, s -> {
      if ("a_message".equals(s)) {
        latch2.countDown();
      } else {
        wrongMsg.compareAndSet(null, s);
      }
    }, null);

    client.sendText("a_message", true);
    client2.sendText("a_message", true);

    if (!latch.await(5, TimeUnit.SECONDS)) {
      fail("did not receive message");
    }
    if (!latch2.await(5, TimeUnit.SECONDS)) {
      fail("did not receive message on client 2");
    }
    org.junit.jupiter.api.Assertions.assertNull(wrongMsg.get(), "received wrong message: " + wrongMsg.get());
  }

}
