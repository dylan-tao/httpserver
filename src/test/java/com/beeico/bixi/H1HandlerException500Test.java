package com.beeico.bixi;

import com.beeico.bixi.api.ServerBuilder;
import com.beeico.bixi.api.ServerLifecycle;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

/**
 * h1 handler exception semantics: an exception thrown before the response is
 * committed yields a definite 500 + Connection: close instead of a truncated
 * connection; after the response has been committed no second status may be
 * written.
 */
public class H1HandlerException500Test {

  private ServerLifecycle server;

  @BeforeEach
  void setUp() throws IOException {
    server = ServerBuilder.http().port(0).context("/boom", ex -> {
      throw new IllegalStateException("handler exploded");
    }).context("/boom-closed", com.beeico.bixi.api.HttpExchange::close).context("/after-headers", ex -> {
      ex.sendResponseHeaders(200, 2);
      ex.getResponseBody().write("ok".getBytes(StandardCharsets.US_ASCII));
      throw new IllegalStateException("late failure");
    }).context("/after-headers-open", ex -> {
      ex.sendResponseHeaders(200, 0);
      ex.getResponseBody().write("partial".getBytes(StandardCharsets.US_ASCII));
      throw new IllegalStateException("late failure");
    }).context("/boom-io", ex -> {
      throw new IOException("disk gone");
    }).context("/boom-post", ex -> {
      throw new IllegalStateException("handler ignored the request body");
    }).context("/after-headers-keepalive", ex -> {
      // consume the request body so the exchange is fully at EOF, complete
      // the response and close the exchange: the old post-exception guard
      // then treated the connection as reusable
      ex.getRequestBody().readAllBytes();
      ex.sendResponseHeaders(200, 2);
      ex.getResponseBody().write("ok".getBytes(StandardCharsets.US_ASCII));
      ex.close();
      throw new IllegalStateException("late failure after complete response");
    }).build();
    server.start();
  }

  @AfterEach
  void tearDown() {
    if (server != null) {
      server.stop();
    }
  }

  @Test
  public void exceptionBeforeHeadersYields500AndCloses() throws Exception {
    String response = rawGet("GET /boom HTTP/1.1\r\nHost: localhost\r\nConnection: keep-alive\r\n\r\n");
    String head = response.substring(0, response.indexOf("\r\n\r\n"));
    Assertions.assertTrue(head.startsWith("HTTP/1.1 500"), "expected 500, got: " + head);
    Assertions.assertTrue(head.toLowerCase().contains("connection: close"), "500 must close the connection: " + head);
    Assertions.assertFalse(response.contains("HTTP/1.1 200"), "no second response expected");
  }

  @Test
  public void exceptionBeforeHeadersHeadYields500WithoutBody() throws Exception {
    String response = rawGet("HEAD /boom HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n");
    String head = response.substring(0, response.indexOf("\r\n\r\n"));
    Assertions.assertTrue(head.startsWith("HTTP/1.1 500"), "expected 500, got: " + head);
    Assertions.assertEquals(response.substring(response.indexOf("\r\n\r\n") + 4), "", "HEAD 500 must carry no body");
  }

  @Test
  public void closedExchangeWithoutHeadersClosesConnection() throws Exception {
    String response = rawGet("GET /boom-closed HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n");
    Assertions.assertEquals(response, "", "a handler-closed exchange without headers cannot be answered");
  }

  @Test
  public void exceptionAfterHeadersDoesNotWriteASecondStatus() throws Exception {
    String response = rawGet("GET /after-headers HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n");
    Assertions.assertTrue(response.startsWith("HTTP/1.1 200"), "committed response must survive: " + response);
    Assertions.assertFalse(response.contains("HTTP/1.1 500"), "no 500 may be appended after a committed 200: " + response);
    Assertions.assertTrue(response.endsWith("ok"), "body must be intact: " + response);
  }

  @Test
  public void exceptionAfterHeadersOnChunkedResponseClosesWithoutStatus() throws Exception {
    String response = rawGet("GET /after-headers-open HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n");
    Assertions.assertTrue(response.startsWith("HTTP/1.1 200"), "committed response must survive: " + response);
    Assertions.assertFalse(response.contains("HTTP/1.1 500"), "no 500 may be appended after a committed 200: " + response);
  }

  @Test
  public void exceptionViaIOExceptionYields500AndCloses() throws Exception {
    String response = rawGet("GET /boom-io HTTP/1.1\r\nHost: localhost\r\nConnection: keep-alive\r\n\r\n");
    String head = response.substring(0, response.indexOf("\r\n\r\n"));
    Assertions.assertTrue(head.startsWith("HTTP/1.1 500"), "checked IOException must answer 500 too, got: " + head);
    Assertions.assertTrue(head.toLowerCase().contains("connection: close"), "500 must close the connection: " + head);
  }

  @Test
  public void exceptionWithUnreadRequestBodyYields500AndCloses() throws Exception {
    String body = "x".repeat(200);
    String response = rawGet("POST /boom-post HTTP/1.1\r\nHost: localhost\r\nConnection: keep-alive\r\n" + "Content-Length: "
        + body.length() + "\r\n\r\n" + body);
    String head = response.substring(0, response.indexOf("\r\n\r\n"));
    Assertions.assertTrue(head.startsWith("HTTP/1.1 500"), "expected 500, got: " + head);
    Assertions.assertTrue(head.toLowerCase().contains("connection: close"),
        "an unread request body must not let the connection be reused after a 500: " + head);
  }

  @Test
  public void exceptionAfterCommittedKeepAliveResponseClosesConnection() throws Exception {
    String response;
    try {
      response = rawGet("POST /after-headers-keepalive HTTP/1.1\r\nHost: localhost\r\nConnection: keep-alive\r\n"
          + "Content-Length: 2\r\n\r\nhi");
    } catch (java.net.SocketTimeoutException e) {
      Assertions.fail("connection was reused after a handler exception on a committed keep-alive response");
      return;
    }
    Assertions.assertTrue(response.startsWith("HTTP/1.1 200"), "committed response must survive: " + response);
    Assertions.assertFalse(response.contains("HTTP/1.1 500"), "no 500 may be appended after a committed 200: " + response);
    Assertions.assertTrue(response.endsWith("ok"), "body must be intact: " + response);
  }

  private String rawGet(String raw) throws IOException {
    try (Socket s = new Socket("127.0.0.1", server.address().getPort())) {
      s.setSoTimeout(5000);
      s.getOutputStream().write(raw.getBytes(StandardCharsets.ISO_8859_1));
      s.getOutputStream().flush();
      InputStream in = s.getInputStream();
      return new String(in.readAllBytes(), StandardCharsets.ISO_8859_1);
    }
  }

}
