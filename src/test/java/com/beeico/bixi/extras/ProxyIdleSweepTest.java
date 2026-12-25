package com.beeico.bixi.extras;

import com.beeico.bixi.api.AbstractHttpServer;
import com.beeico.bixi.api.ServerConfig;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

/**
 * A pooled upstream socket is only ever expired by the code that borrows it, so a
 * target that stops receiving traffic keeps its sockets - and the file descriptors
 * behind them - for the life of the process. {@link ProxyHandler#reclaimIdle(ServerConfig)} is
 * the sweeper dormancy needs, and it has to get both directions right: an entry
 * still inside its TTL must survive (otherwise the idle pass tears down a live
 * keep-alive pool), an expired one must go along with its target key.
 */
public class ProxyIdleSweepTest {

  private AbstractHttpServer front;

  private ServerSocket upstream;

  private ProxyHandler proxy;

  private volatile Socket served;

  @BeforeEach
  void setUp() throws IOException {
    upstream = new ServerSocket(0, 16, InetAddress.getLoopbackAddress());
    front = com.beeico.bixi.TestServers.create(new InetSocketAddress("127.0.0.1", 0), 0);
    proxy = new ProxyHandler(new ProxyHandler.HostPort("127.0.0.1", upstream.getLocalPort(), "http"));
    front.createContext("/", proxy);
    front.start();
  }

  @AfterEach
  void tearDown() throws IOException {
    if (front != null) {
      front.stop(0);
    }
    if (served != null) {
      served.close();
    }
    upstream.close();
  }

  @Test
  public void freshPooledSocketSurvivesTheSweep() throws Exception {
    answerKeepAlive("first");
    get("/a");
    Assertions.assertTrue(awaitPooled(1), "the upstream socket was never returned to the pool");
    Assertions.assertEquals(proxy.sweepIdle(60_000), 0, "a pooled socket younger than the TTL must not be closed");
    Assertions.assertEquals(proxy.idlePoolSize(), 1, "the survivor count must match what the sweep skipped");
    Assertions.assertFalse(served.isClosed(), "the sweep closed a socket it reported keeping");
  }

  @Test
  public void expiredPooledSocketAndItsTargetKeyAreDropped() throws Exception {
    answerKeepAlive("first");
    get("/a");
    Assertions.assertTrue(awaitPooled(1), "the upstream socket was never returned to the pool");
    // TTL 0: every entry is expired, so this is the dormancy case - no further
    // traffic will ever reach acquire(), the only other place the TTL is checked
    Assertions.assertEquals(proxy.sweepIdle(0), 1, "an expired pooled socket was not closed");
    Assertions.assertEquals(proxy.idlePoolSize(), 0, "the expired socket stayed in its queue");
    Assertions.assertEquals(proxy.idleTargetKeys(), 0,
        "the emptied target key must be dropped: it still eats a MAX_IDLE_KEYS slot");
    served.setSoTimeout(3000);
    Assertions.assertEquals(readOne(served.getInputStream()), -1,
        "the upstream side never saw the socket close: the fd is still held");
    Assertions.assertEquals(proxy.sweepIdle(0), 0, "a second sweep must find nothing left");
  }

  /** the entry point the server's idle pass calls must respect the configured TTL */
  @Test
  public void reclaimIdleKeepsAYoungPoolAndDropsAnOldOne() throws Exception {
    answerKeepAlive("body");
    get("/a");
    Assertions.assertTrue(awaitPooled(1), "the upstream socket was never returned to the pool");
    Assertions.assertEquals(proxy.reclaimIdle(ServerConfig.defaults()), 0,
        "reclaimIdle() closed a socket still inside the 30s default retention");
    Assertions.assertEquals(proxy.sweepIdle(0), 1, "the same entry must drop once it is past its TTL");
  }

  /**
   * the sweep belongs to the server asking for it: a short proxy.idleRetentionDuration expires the
   * same young entry the default retention keeps, which one shared TTL could not express
   */
  @Test
  public void reclaimIdleExpiresByTheSweepingServersRetention() throws Exception {
    answerKeepAlive("body");
    get("/a");
    Assertions.assertTrue(awaitPooled(1), "the upstream socket was never returned to the pool");
    java.util.Properties props = new java.util.Properties();
    props.setProperty("proxy.idleRetentionDuration", "1ms");
    Thread.sleep(20);
    Assertions.assertEquals(proxy.reclaimIdle(ServerConfig.from(props)), 1,
        "a server retaining pooled sockets for one millisecond kept one anyway");
  }

  private static boolean awaitPoolSize(java.util.function.IntSupplier probe, int expected, long millis)
      throws InterruptedException {
    long deadline = System.currentTimeMillis() + millis;
    while (System.currentTimeMillis() < deadline) {
      if (probe.getAsInt() == expected) {
        return true;
      }
      Thread.sleep(10);
    }
    return probe.getAsInt() == expected;
  }

  /** the release happens after the last response byte, so wait for the observable state */
  private boolean awaitPooled(int expected) throws InterruptedException {
    return awaitPoolSize(proxy::idlePoolSize, expected, 3000);
  }

  /** accept one upstream connection, answer it, and leave it open so the proxy pools it */
  private void answerKeepAlive(String body) {
    Thread responder = new Thread(() -> {
      try {
        Socket peer = upstream.accept();
        served = peer;
        drainRequest(peer.getInputStream());
        OutputStream out = peer.getOutputStream();
        out.write(("HTTP/1.1 200 OK\r\nContent-Length: " + body.length() + "\r\nConnection: keep-alive\r\n\r\n" + body)
            .getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
      } catch (IOException e) {
        // the assertions report the outcome; a failed upstream needs no second signal
      }
    });
    responder.setDaemon(true);
    responder.start();
  }

  /** one client request through the front, read to EOF (the client asks to close) */
  private String get(String path) throws IOException {
    try (Socket client = new Socket("127.0.0.1", front.getAddress().getPort())) {
      client.setSoTimeout(10_000);
      OutputStream out = client.getOutputStream();
      out.write(("GET " + path + " HTTP/1.1\r\nHost: a.b\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
      out.flush();
      return readAll(client.getInputStream());
    }
  }

  private static String readAll(InputStream in) throws IOException {
    ByteArrayOutputStream buf = new ByteArrayOutputStream();
    byte[] chunk = new byte[4096];
    int n;
    while ((n = in.read(chunk)) > 0) {
      buf.write(chunk, 0, n);
    }
    return buf.toString(StandardCharsets.ISO_8859_1);
  }

  private static int readOne(InputStream in) {
    try {
      return in.read();
    } catch (IOException e) {
      return -1;
    }
  }

  private static void drainRequest(InputStream in) throws IOException {
    ByteArrayOutputStream head = new ByteArrayOutputStream();
    int b;
    while ((b = in.read()) >= 0) {
      head.write(b);
      if (head.toString(StandardCharsets.ISO_8859_1).endsWith("\r\n\r\n")) {
        return;
      }
    }
  }

}
