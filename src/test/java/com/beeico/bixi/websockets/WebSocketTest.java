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

public class WebSocketTest {

  private static final int PORT = 9000;

  private static final String PATH = "/ws";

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
    server.setExecutor(Executors.newCachedThreadPool());
    server.start();
  }

  @AfterEach
  public void tearDown() {
    server.stop(0);
  }

  @Test
  public void testEcho() throws InterruptedException {
    CountDownLatch latch = new CountDownLatch(1);
    var client = TestWebSocketClient.of(9000, PATH, s -> {
      if ("a_message".equals(s)) {
        latch.countDown();
      } else {
        fail("received wrong message");
      }
    }, null);

    client.sendText("a_message", true);

    if (!latch.await(5, TimeUnit.SECONDS)) {
      fail("did not receive message");
    }
  }

}
