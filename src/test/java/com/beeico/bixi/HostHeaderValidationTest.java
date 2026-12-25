package com.beeico.bixi;

import com.beeico.bixi.api.ServerBuilder;
import com.beeico.bixi.api.ServerLifecycle;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

/**
 * RFC 9112 3.2 requires exactly one Host field in an HTTP/1.1 request, and an
 * absolute-form target may not name a different authority than Host does. h2
 * already rejects the mismatch; h1 accepting it is the differential a front
 * proxy caches and routes on.
 */
public class HostHeaderValidationTest {

  private ServerLifecycle server;

  @BeforeEach
  void setUp() throws IOException {
    server = ServerBuilder.http().address(new InetSocketAddress("127.0.0.1", 0)).context("/echo", exchange -> {
      exchange.sendResponseHeaders(200, 2);
      try (var os = exchange.getResponseBody()) {
        os.write("ok".getBytes(StandardCharsets.UTF_8));
      }
    }).context("/", exchange -> exchange.sendResponseHeaders(200, -1)).build();
    server.start();
  }

  @AfterEach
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
      Assertions.assertTrue(parts.length >= 2 && parts[0].startsWith("HTTP/"), "no status line: " + line);
      return Integer.parseInt(parts[1]);
    }
  }

  /** HTTP/1.1 without any Host field: 400 */
  @Test
  public void missingHostIsRejected() throws IOException {
    Assertions.assertEquals(status("GET /echo HTTP/1.1\r\nAccept: */*\r\n\r\n"), 400);
  }

  /** two Host fields disagree about the authority: 400, not last-one-wins */
  @Test
  public void duplicateHostIsRejected() throws IOException {
    Assertions.assertEquals(status("GET /echo HTTP/1.1\r\nHost: 127.0.0.1\r\nHost: evil.example\r\n\r\n"), 400);
  }

  /**
   * absolute-form target naming one authority while Host names another: 400
   * (a routing differential for anything in front of this server)
   */
  @Test
  public void authorityMismatchIsRejected() throws IOException {
    String host = "127.0.0.1:" + server.address().getPort();
    Assertions.assertEquals(status("GET http://evil.example/echo HTTP/1.1\r\nHost: " + host + "\r\n\r\n"), 400);
  }

  /** the legitimate absolute-form shape (authority == Host) must still work */
  @Test
  public void matchingAuthorityIsAccepted() throws IOException {
    int port = server.address().getPort();
    Assertions.assertEquals(status("GET http://127.0.0.1:" + port + "/echo HTTP/1.1\r\nHost: 127.0.0.1:" + port + "\r\n\r\n"),
        200);
  }

  /** HTTP/1.0 has no Host requirement: the check must not over-tighten */
  @Test
  public void http10WithoutHostStillWorks() throws IOException {
    Assertions.assertEquals(status("GET /echo HTTP/1.0\r\n\r\n"), 200);
  }

  /** asterisk-form is only valid for OPTIONS (h2 enforces the same rule) */
  @Test
  public void nonOptionsAsteriskTargetIsRejected() throws IOException {
    Assertions.assertEquals(status("GET * HTTP/1.1\r\nHost: x\r\n\r\n"), 400);
    Assertions.assertEquals(status("POST * HTTP/1.1\r\nHost: x\r\n\r\n"), 400);
  }

  /** OPTIONS * is a valid asterisk-form target and must not be rejected as malformed */
  @Test
  public void optionsAsteriskIsAcceptedForm() throws IOException {
    // the root context catches it (same routing as h2's "*")
    Assertions.assertEquals(status("OPTIONS * HTTP/1.1\r\nHost: x\r\n\r\n"), 200);
  }

  /** absolute-form with no path component has "/" as its effective path */
  @Test
  public void absoluteFormEmptyPathRoutesToRoot() throws IOException {
    int port = server.address().getPort();
    String host = "127.0.0.1:" + port;
    Assertions.assertEquals(status("GET http://" + host + " HTTP/1.1\r\nHost: " + host + "\r\n\r\n"), 200);
  }

  /**
   * non-origin targets that are not absolute-form: h2's validator rejects
   * anything but origin-form/asterisk-form (:path must start with "/"), so a
   * bare token or authority-form target on GET must not be routed by h1
   */
  @Test
  public void malformedNonOriginTargetIsRejected() throws IOException {
    Assertions.assertEquals(status("GET foo HTTP/1.1\r\nHost: x\r\n\r\n"), 400);
    Assertions.assertEquals(status("GET example.com:443 HTTP/1.1\r\nHost: x\r\n\r\n"), 400);
    Assertions.assertEquals(status("GET ?q=1 HTTP/1.1\r\nHost: x\r\n\r\n"), 400);
  }

}
