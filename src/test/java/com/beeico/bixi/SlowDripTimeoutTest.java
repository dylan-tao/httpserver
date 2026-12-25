package com.beeico.bixi;

import com.beeico.bixi.api.ServerBuilder;
import com.beeico.bixi.api.ServerConfig;
import com.beeico.bixi.api.ServerLifecycle;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Properties;

/**
 * request.timeout is an absolute bound on how long one request may occupy
 * its connection. A slow-drip client that sends one body byte every 200ms
 * keeps HttpConnection.lastActivityTime permanently fresh, so a cleaner
 * that only compares "now - lastActivityTime" never sees the request as
 * overdue. The per-request start clock must catch this.
 */
public class SlowDripTimeoutTest {

  @Test
  public void slowDripBodyCannotHoldConnectionPastRequestTimeout() throws Exception {
    Properties props = new Properties();
    props.setProperty("request.timeout", "1s");
    props.setProperty("connection.cleanerInterval", "100ms");
    ServerLifecycle server = ServerBuilder.http().port(0).config(ServerConfig.from(props)).context("/slow", exchange -> {
      // read the whole body: blocks while the client dribbles bytes
      exchange.getRequestBody().readAllBytes();
      exchange.sendResponseHeaders(200, -1);
    }).build();
    server.start();

    try (Socket socket = new Socket("127.0.0.1", server.address().getPort())) {
      socket.setSoTimeout(8000);
      var out = socket.getOutputStream();
      // declare a large body but send it a byte at a time, forever
      out.write("POST /slow HTTP/1.1\r\nHost: x\r\nContent-Length: 100000\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
      out.flush();

      long deadline = System.currentTimeMillis() + 6000;
      boolean closed = false;
      int byteNo = 0;
      while (System.currentTimeMillis() < deadline) {
        try {
          out.write('x');
          out.flush();
        } catch (IOException expected) {
          closed = true; // server closed the connection: the timeout fired
          break;
        }
        byteNo++;
        // well under request.timeout: lastActivityTime stays fresh
        Thread.sleep(150);
      }
      Assertions.assertTrue(closed,
          "a slow-drip client (sent " + byteNo + " bytes) must not hold the connection past request.timeout");

      // the socket must be dead: no response should ever arrive. The
      // server may abort with RST (unread request bytes) or a clean EOF.
      InputStream in = socket.getInputStream();
      try {
        Assertions.assertEquals(in.read(), -1, "connection must be closed after the timeout");
      } catch (IOException resetExpected) {
        // RST on a connection closed with unread inbound data: fine
      }
    } finally {
      server.close();
    }
  }

  /**
   * A completed keep-alive connection must not be judged against the
   * PREVIOUS request's start clock. If the request clock is not cleared at
   * exchange completion, a slow handler's connection is closed at
   * "request start + timeout" instead of "last activity + timeout" - early
   * enough to break the next request on that connection.
   */
  @Test
  public void completedKeepAliveConnectionNotKilledByPreviousRequestClock() throws Exception {
    Properties props = new Properties();
    props.setProperty("request.timeout", "2s");
    props.setProperty("connection.cleanerInterval", "100ms");
    ServerLifecycle server = ServerBuilder.http().port(0).config(ServerConfig.from(props)).context("/slow", exchange -> {
      // handler takes 1.2s - under request.timeout - then responds
      try {
        Thread.sleep(1200);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      exchange.sendResponseHeaders(200, -1);
    }).build();
    server.start();

    try (Socket socket = new Socket("127.0.0.1", server.address().getPort())) {
      socket.setSoTimeout(8000);
      var out = socket.getOutputStream();
      var in = socket.getInputStream();

      // first request: 1.2s handler, response at t=1.2s
      out.write("GET /slow HTTP/1.1\r\nHost: x\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
      out.flush();
      String head = readHead(in);
      Assertions.assertTrue(head.startsWith("HTTP/1.1 200"), "first request must succeed: " + head);

      // park for 1.5s: now = request-start + 2.7s (> timeout) but only
      // last-activity + 1.5s. If the clock leaked, the cleaner closed us.
      Thread.sleep(1500);

      // a fresh request on the same connection must still be served
      out.write("GET /slow HTTP/1.1\r\nHost: x\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
      out.flush();
      String head2 = readHead(in);
      Assertions.assertTrue(head2.startsWith("HTTP/1.1 200"),
          "a completed keep-alive connection must not be closed by the previous request's clock: " + head2);
    } finally {
      server.close();
    }
  }

  private static String readHead(InputStream in) throws IOException {
    StringBuilder sb = new StringBuilder();
    int c;
    while ((c = in.read()) != -1) {
      sb.append((char) c);
      if (sb.length() >= 4 && sb.substring(sb.length() - 4).equals("\r\n\r\n")) {
        break;
      }
    }
    return sb.toString();
  }

}
