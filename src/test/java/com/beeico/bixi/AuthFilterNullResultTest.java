package com.beeico.bixi;

import com.beeico.bixi.api.AuthResult;
import com.beeico.bixi.api.AbstractAuthenticator;
import com.beeico.bixi.api.HttpExchange;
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
import java.nio.charset.StandardCharsets;

/**
 * An AbstractAuthenticator that answers null is a legal (if lazy) implementation, but
 * AuthFilter matched only the three sealed results: no chain, no response. The
 * exchange produced zero bytes and the connection was reused because the
 * request side was already at EOF, so the client hung or desynced.
 */
public class AuthFilterNullResultTest {

  private AbstractHttpServer server;

  @BeforeEach
  void setUp() throws IOException {
    server = com.beeico.bixi.TestServers.create(new InetSocketAddress("127.0.0.1", 0), 0);
    var context = server.createContext("/secret", exchange -> {
      exchange.sendResponseHeaders(200, 6);
      try (var os = exchange.getResponseBody()) {
        os.write("secret".getBytes(StandardCharsets.ISO_8859_1));
      }
    });
    context.setAuthenticator(new AbstractAuthenticator() {

      @Override
      public AuthResult authenticate(HttpExchange exchange) {
        return null;
      }

    });
    server.start();
  }

  @AfterEach
  void tearDown() {
    if (server != null) {
      server.stop(0);
    }
  }

  @Test
  public void nullAuthResultRejectsTheRequest() throws IOException {
    try (Socket socket = new Socket("127.0.0.1", server.getAddress().getPort())) {
      socket.setSoTimeout(5000);
      OutputStream out = socket.getOutputStream();
      out.write("GET /secret HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
      out.flush();
      ByteArrayOutputStream head = new ByteArrayOutputStream();
      byte[] buf = new byte[1024];
      int n;
      while ((n = socket.getInputStream().read(buf)) > 0) {
        head.write(buf, 0, n);
        if (head.toString(StandardCharsets.ISO_8859_1).contains("\r\n\r\n")) {
          break;
        }
      }
      String response = head.toString(StandardCharsets.ISO_8859_1);
      Assertions.assertTrue(response.startsWith("HTTP/1.1 401"), "a null AuthResult must reject, got: " + response);
      Assertions.assertFalse(response.contains("secret"), "the handler must not run: " + response);
    }
  }

}
