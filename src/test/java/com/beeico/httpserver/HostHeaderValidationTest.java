package com.beeico.httpserver;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import org.testng.Assert;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;
import com.beeico.httpserver.api.ServerRuntime;
import com.beeico.httpserver.api.ServerBuilder;

/**
 * RFC 9112 3.2 requires exactly one Host field in an HTTP/1.1 request, and an
 * absolute-form target may not name a different authority than Host does. h2
 * already rejects the mismatch; h1 accepting it is the differential a front
 * proxy caches and routes on.
 */
public class HostHeaderValidationTest {

  private ServerRuntime server;

  @BeforeMethod
  void setUp() throws IOException {
    server = ServerBuilder.http().address(new InetSocketAddress("127.0.0.1", 0)).context("/echo", exchange -> {
      exchange.sendResponseHeaders(200, 2);
      try (var os = exchange.getResponseBody()) {
        os.write("ok".getBytes(StandardCharsets.UTF_8));
      }
    }).build();
    server.start();
  }

  @AfterMethod
  void tearDown() {
    if (server != null) {
      server.stop();
    }
  }

  /** status code of the response to one raw request line set */
  private int status(String request) throws IOException {
    try (Socket socket = new Socket("127.0.0.1", server.address().getPort())) {
      socket.setSoTimeout(5000);
      OutputStream out = socket.getOutputStream();
      out.write(request.getBytes(StandardCharsets.ISO_8859_1));
      out.flush();
      InputStream in = socket.getInputStream();
      ByteArrayOutputStream firstLine = new ByteArrayOutputStream();
      int prev = -1;
      int b;
      while ((b = in.read()) != -1) {
        firstLine.write(b);
        if (prev == '\r' && b == '\n') {
          break;
        }
        prev = b;
      }
      String line = firstLine.toString(StandardCharsets.ISO_8859_1).trim();
      String[] parts = line.split(" ");
      Assert.assertTrue(parts.length >= 2 && parts[0].startsWith("HTTP/"), "no status line: " + line);
      return Integer.parseInt(parts[1]);
    }
  }

  /** HTTP/1.1 without any Host field: 400 */
  @Test
  public void missingHostIsRejected() throws IOException {
    Assert.assertEquals(status("GET /echo HTTP/1.1\r\nAccept: */*\r\n\r\n"), 400);
  }

  /** two Host fields disagree about the authority: 400, not last-one-wins */
  @Test
  public void duplicateHostIsRejected() throws IOException {
    Assert.assertEquals(status("GET /echo HTTP/1.1\r\nHost: 127.0.0.1\r\nHost: evil.example\r\n\r\n"), 400);
  }

  /**
   * absolute-form target naming one authority while Host names another: 400
   * (a routing differential for anything in front of this server)
   */
  @Test
  public void authorityMismatchIsRejected() throws IOException {
    String host = "127.0.0.1:" + server.address().getPort();
    Assert.assertEquals(status("GET http://evil.example/echo HTTP/1.1\r\nHost: " + host + "\r\n\r\n"), 400);
  }

  /** the legitimate absolute-form shape (authority == Host) must still work */
  @Test
  public void matchingAuthorityIsAccepted() throws IOException {
    int port = server.address().getPort();
    Assert.assertEquals(status("GET http://127.0.0.1:" + port + "/echo HTTP/1.1\r\nHost: 127.0.0.1:" + port + "\r\n\r\n"), 200);
  }

  /** HTTP/1.0 has no Host requirement: the check must not over-tighten */
  @Test
  public void http10WithoutHostStillWorks() throws IOException {
    Assert.assertEquals(status("GET /echo HTTP/1.0\r\n\r\n"), 200);
  }

}
