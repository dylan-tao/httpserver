package com.beeico.httpserver;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import org.testng.Assert;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;
import com.beeico.httpserver.api.HttpServer;

/**
 * h1 P0 protocol-correctness regressions: HEAD rejects must not carry a
 * body, the streamed() declaration must produce chunked framing, handler-set
 * framing headers must not conflict with framework framing, and a multi-valued
 * Expect header must trigger the interim 100.
 */
public class H1HardeningTest {

  private HttpServer server;

  @BeforeMethod
  void setUp() throws IOException {
    server = com.beeico.httpserver.TestServers.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/echo", exchange -> {
      byte[] body = exchange.getRequestBody().readAllBytes();
      exchange.sendResponseHeaders(200, body.length);
      try (var os = exchange.getResponseBody()) {
        os.write(body);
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

  private static String sendAndReadAll(Socket socket, String request) throws IOException {
    socket.getOutputStream().write(request.getBytes(StandardCharsets.ISO_8859_1));
    socket.getOutputStream().flush();
    return readAll(socket);
  }

  private static String readAll(Socket socket) throws IOException {
    ByteArrayOutputStream buf = new ByteArrayOutputStream();
    InputStream in = socket.getInputStream();
    byte[] b = new byte[4096];
    int n;
    try {
      while ((n = in.read(b)) != -1) {
        buf.write(b, 0, n);
      }
    } catch (java.net.SocketTimeoutException ignored) {
      // the caller reads until close; a timeout means everything was taken
    }
    return buf.toString(StandardCharsets.ISO_8859_1);
  }

  /** HEAD on a rejected path: truthful Content-length, zero body bytes (RFC 9110 9.3.2) */
  @Test
  public void testHeadRejectHasNoBody() throws Exception {
    try (Socket socket = new Socket("127.0.0.1", server.getAddress().getPort())) {
      socket.setSoTimeout(8000);
      String response = sendAndReadAll(socket, "HEAD /nope HTTP/1.1\r\nHost: x\r\n\r\n");
      Assert.assertTrue(response.startsWith("HTTP/1.1 404"), response);
      Assert.assertTrue(response.contains("Content-length:"), response);
      int headEnd = response.indexOf("\r\n\r\n");
      Assert.assertEquals(response.substring(headEnd + 4), "", "a HEAD reject must not carry a body");
    }
  }

  /** streamed() commits chunked framing, not a silent Content-length: 0 */
  @Test
  public void testStreamedCommitsChunked() throws Exception {
    server.createContext("/streamed", exchange -> {
      var body = exchange.responseBody();
      body.status(200).streamed();
      body.asOutputStream().write("hello".getBytes(StandardCharsets.UTF_8));
      body.close();
    });
    try (Socket socket = new Socket("127.0.0.1", server.getAddress().getPort())) {
      socket.setSoTimeout(8000);
      String response = sendAndReadAll(socket, "GET /streamed HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n");
      Assert.assertTrue(response.startsWith("HTTP/1.1 200"), response);
      Assert.assertTrue(response.contains("Transfer-encoding: chunked"), response);
      Assert.assertFalse(response.contains("Content-length:"), response);
      Assert.assertTrue(response.contains("hello"), response);
    }
  }

  /** a handler-set Transfer-encoding must not survive a framework-owned Content-length */
  @Test
  public void testHandlerTransferEncodingStrippedFromFixedLength() throws Exception {
    server.createContext("/clte", exchange -> {
      exchange.getResponseHeaders().set("Transfer-encoding", "chunked");
      exchange.sendResponseHeaders(200, 5);
      try (var os = exchange.getResponseBody()) {
        os.write("hello".getBytes(StandardCharsets.UTF_8));
      }
    });
    try (Socket socket = new Socket("127.0.0.1", server.getAddress().getPort())) {
      socket.setSoTimeout(8000);
      String response = sendAndReadAll(socket, "GET /clte HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n");
      Assert.assertTrue(response.startsWith("HTTP/1.1 200"), response);
      Assert.assertTrue(response.contains("Content-length: 5"), response);
      Assert.assertFalse(response.contains("Transfer-encoding"), "CL/TE conflict must be resolved: " + response);
    }
  }

  /** 204/205 own their framing: handler-set Content-length/Transfer-encoding must be stripped */
  @Test
  public void testBodylessStatusesStripHandlerFraming() throws Exception {
    server.createContext("/no-content", exchange -> {
      exchange.getResponseHeaders().set("Content-length", "99");
      exchange.getResponseHeaders().set("Transfer-encoding", "chunked");
      exchange.sendResponseHeaders(204, -1);
    });
    server.createContext("/reset-content", exchange -> {
      exchange.getResponseHeaders().set("Content-length", "99");
      exchange.getResponseHeaders().set("Transfer-encoding", "chunked");
      exchange.sendResponseHeaders(205, -1);
    });
    for (int code : new int[] {204, 205}) {
      String path = code == 204 ? "/no-content" : "/reset-content";
      try (Socket socket = new Socket("127.0.0.1", server.getAddress().getPort())) {
        socket.setSoTimeout(8000);
        String response = sendAndReadAll(socket, "GET " + path + " HTTP/1.1\r\nHost: x\r\n\r\n");
        Assert.assertTrue(response.startsWith("HTTP/1.1 " + code), response);
        Assert.assertFalse(response.contains("Content-length:"), code + " must not carry CL: " + response);
        Assert.assertFalse(response.contains("Transfer-encoding"), code + " must not carry TE: " + response);
        int headEnd = response.indexOf("\r\n\r\n");
        Assert.assertEquals(response.substring(headEnd + 4), "", code + " must not carry a body");
      }
    }
  }

  /**
   * RFC 9110 10.1.1: the 100-continue expectation may appear in any value
   * of a multi-valued Expect header - only the FIRST value used to be checked
   */
  @Test
  public void testExpectSecondValueTriggersInterim100() throws Exception {
    server.createContext("/expect", exchange -> {
      byte[] body = exchange.getRequestBody().readAllBytes();
      exchange.sendResponseHeaders(200, body.length);
      try (var os = exchange.getResponseBody()) {
        os.write(body);
      }
    });
    try (Socket socket = new Socket("127.0.0.1", server.getAddress().getPort())) {
      socket.setSoTimeout(8000);
      socket.getOutputStream().write("POST /expect HTTP/1.1\r\nHost: x\r\nContent-length: 5\r\nExpect: 100-bogus\r\n"
          .getBytes(StandardCharsets.ISO_8859_1));
      socket.getOutputStream().write("Expect: 100-continue\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
      socket.getOutputStream().flush();
      // the interim 100 must arrive before the body is sent
      ByteArrayOutputStream interim = new ByteArrayOutputStream();
      InputStream in = socket.getInputStream();
      byte[] b = new byte[1024];
      while (!interim.toString(StandardCharsets.ISO_8859_1).contains("100 Continue")) {
        int n = in.read(b);
        Assert.assertTrue(n > 0, "server must send the interim 100 before the body is sent");
        interim.write(b, 0, n);
      }
      socket.getOutputStream().write("hello".getBytes(StandardCharsets.ISO_8859_1));
      socket.getOutputStream().flush();
      String response = readAll(socket);
      Assert.assertTrue(response.contains("HTTP/1.1 200"), response);
    }
  }

}
