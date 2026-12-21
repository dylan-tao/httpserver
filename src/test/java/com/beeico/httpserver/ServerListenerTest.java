package com.beeico.httpserver;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import org.testng.Assert;
import org.testng.annotations.Test;
import com.beeico.httpserver.api.ServerBuilder;
import com.beeico.httpserver.api.ServerListener;

/** Contract checks for listener fan-out: one failing listener must not silence the others. */
public class ServerListenerTest {

  @Test
  public void testThrowingListenerDoesNotSilenceOthers() throws Exception {
    AtomicInteger opened = new AtomicInteger();
    AtomicInteger started = new AtomicInteger();
    AtomicInteger completed = new AtomicInteger();
    AtomicInteger closed = new AtomicInteger();
    ServerListener throwing = new ServerListener() {

      @Override
      public void connectionOpened(InetSocketAddress remote) {
        throw new AssertionError("boom");
      }

      @Override
      public void connectionClosed(InetSocketAddress remote) {
        throw new AssertionError("boom");
      }

      @Override
      public void requestStarted(String method, String path, String protocol) {
        throw new IllegalStateException("boom");
      }

      @Override
      public void requestCompleted(String method, String path, int status, long elapsedNanos) {
        throw new IllegalStateException("boom");
      }

    };
    ServerListener counting = new ServerListener() {

      @Override
      public void connectionOpened(InetSocketAddress remote) {
        opened.incrementAndGet();
      }

      @Override
      public void connectionClosed(InetSocketAddress remote) {
        closed.incrementAndGet();
      }

      @Override
      public void requestStarted(String method, String path, String protocol) {
        started.incrementAndGet();
      }

      @Override
      public void requestCompleted(String method, String path, int status, long elapsedNanos) {
        completed.incrementAndGet();
      }

    };
    var server = ServerBuilder.http().port(0).listener(throwing).listener(counting).context("/", exchange -> {
      byte[] body = "ok".getBytes(StandardCharsets.UTF_8);
      exchange.sendResponseHeaders(200, body.length);
      try (var os = exchange.getResponseBody()) {
        os.write(body);
      }
    }).build();
    server.start();
    try {
      int port = ((InetSocketAddress) server.address()).getPort();
      try (Socket s = new Socket("127.0.0.1", port)) {
        s.setSoTimeout(5000);
        s.getOutputStream()
            .write("GET / HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
        s.getOutputStream().flush();
        String head = readHead(s.getInputStream());
        Assert.assertTrue(head.startsWith("HTTP/1.1 200"), "a throwing listener must not break the request: " + head);
      }
      long deadline = System.currentTimeMillis() + 5000;
      while (closed.get() == 0 && System.currentTimeMillis() < deadline) {
        Thread.sleep(20);
      }
      Assert.assertEquals(opened.get(), 1);
      Assert.assertEquals(started.get(), 1);
      Assert.assertEquals(completed.get(), 1);
      Assert.assertEquals(closed.get(), 1);
    } finally {
      server.stop();
    }
  }

  /**
   * a server built without any listener must still serve: every event site must
   * tolerate a null listener, including the rejection path a 404 takes
   */
  @Test
  public void testServerWithoutListenersStillServes() throws Exception {
    var server = ServerBuilder.http().port(0).context("/only", exchange -> {
      byte[] body = "ok".getBytes(StandardCharsets.UTF_8);
      exchange.sendResponseHeaders(200, body.length);
      try (var os = exchange.getResponseBody()) {
        os.write(body);
      }
    }).build();
    server.start();
    try {
      int port = ((InetSocketAddress) server.address()).getPort();
      try (Socket s = new Socket("127.0.0.1", port)) {
        s.setSoTimeout(5000);
        s.getOutputStream()
            .write("GET /only HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
        s.getOutputStream().flush();
        Assert.assertTrue(readHead(s.getInputStream()).startsWith("HTTP/1.1 200"), "the served request must be unaffected");
      }
      try (Socket s = new Socket("127.0.0.1", port)) {
        s.setSoTimeout(5000);
        s.getOutputStream()
            .write("GET /none HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
        s.getOutputStream().flush();
        Assert.assertTrue(readHead(s.getInputStream()).startsWith("HTTP/1.1 404"), "the rejection path must not fail");
      }
    } finally {
      server.stop();
    }
  }

  private static String readHead(InputStream in) throws IOException {
    StringBuilder sb = new StringBuilder();
    int c;
    while ((c = in.read()) != -1) {
      sb.append((char) c);
      int n = sb.length();
      if (n >= 4 && sb.charAt(n - 4) == '\r' && sb.charAt(n - 3) == '\n' && sb.charAt(n - 2) == '\r'
          && sb.charAt(n - 1) == '\n') {
        break;
      }
    }
    return sb.toString();
  }

}
