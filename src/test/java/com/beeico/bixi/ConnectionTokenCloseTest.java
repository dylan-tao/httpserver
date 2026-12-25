package com.beeico.bixi;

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
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;

/**
 * regression guard for h1 Connection-header token-list parsing:
 * Connection is a comma-separated token list and may arrive as several
 * header lines - a "close" token anywhere (e.g.
 * "Connection: keep-alive, close") must close the connection after the
 * response. comparing only the FIRST header line's value as a whole
 * string lets such a request keep the connection alive with no
 * "Connection: close" on the response - a differential against
 * RFC 9112 9.3-compliant front proxies (request smuggling surface).
 * <p>
 * the single-value control case pins the plain "close"/"keep-alive"
 * behaviour the token-list parsing must not disturb.
 */
public class ConnectionTokenCloseTest {

  private AbstractHttpServer server;

  private int port;

  @BeforeEach
  void setUp() throws IOException {
    server = com.beeico.bixi.TestServers.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/", exchange -> {
      exchange.sendResponseHeaders(200, 2);
      try (var os = exchange.getResponseBody()) {
        os.write("ok".getBytes(StandardCharsets.UTF_8));
      }
    });
    server.start();
    port = server.getAddress().getPort();
  }

  @AfterEach
  void tearDown() {
    if (server != null) {
      server.stop(0);
    }
  }

  @Test
  public void testCloseTokenInListClosesConnection() throws Exception {
    Result result = request("GET / HTTP/1.1\r\nHost: x\r\nConnection: keep-alive, close\r\n\r\n");
    Assertions.assertTrue(result.response().toLowerCase().contains("connection: close"),
        "a 'close' token in the Connection list must be honored: " + result.response());
    Assertions.assertTrue(result.serverClosed(), "the connection must be closed after the response");
  }

  @Test
  public void testCloseTokenInSecondHeaderLineClosesConnection() throws Exception {
    Result result = request("GET / HTTP/1.1\r\nHost: x\r\nConnection: keep-alive\r\nConnection: close\r\n\r\n");
    Assertions.assertTrue(result.response().toLowerCase().contains("connection: close"),
        "a 'close' token on any Connection header line must be honored: " + result.response());
    Assertions.assertTrue(result.serverClosed(), "the connection must be closed after the response");
  }

  /** control: the single-value form keeps working */
  @Test
  public void testSingleCloseValueClosesConnection() throws Exception {
    Result result = request("GET / HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n");
    Assertions.assertTrue(result.response().toLowerCase().contains("connection: close"),
        "the single-value close form must keep working: " + result.response());
    Assertions.assertTrue(result.serverClosed(), "the connection must be closed after the response");
  }

  private record Result(String response, boolean serverClosed) {}

  /**
   * send a raw request, read the response until EOF (the server closed the
   * connection) or a 2s timeout (the server kept it alive)
   */
  private Result request(String raw) throws Exception {
    try (Socket socket = new Socket("127.0.0.1", port)) {
      socket.setSoTimeout(2000);
      OutputStream out = socket.getOutputStream();
      out.write(raw.getBytes(StandardCharsets.ISO_8859_1));
      out.flush();
      ByteArrayOutputStream bos = new ByteArrayOutputStream();
      byte[] buf = new byte[4096];
      boolean serverClosed = false;
      try {
        int n;
        while ((n = socket.getInputStream().read(buf)) != -1) {
          bos.write(buf, 0, n);
        }
        serverClosed = true; // clean EOF: the server closed the connection
      } catch (SocketTimeoutException stillOpen) {
        // no EOF within the timeout: the server kept the connection alive
      }
      return new Result(bos.toString(StandardCharsets.ISO_8859_1), serverClosed);
    }
  }

}
