package com.beeico.bixi;

import com.beeico.bixi.api.HttpsConfigurator;
import com.beeico.bixi.api.ServerConfig;
import com.beeico.bixi.api.ServerOptions;
import com.beeico.bixi.testutil.SimpleSSLContext;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.Properties;

/**
 * behavioural coverage for ssl.handshakeTimeout: a connected client that
 * stalls (or sends a partial TLS record) before completing the handshake must
 * be timed out and closed, and the server must keep serving normal TLS clients.
 */
public class SslHandshakeTimeoutTest {

  private static final long HANDSHAKE_TIMEOUT_MILLIS = 200;

  private ServerFacadeImpl server;

  private SSLContext ctx;

  @BeforeEach
  void setUp() throws IOException {
    ctx = new SimpleSSLContext().get();
    Properties props = new Properties();
    props.setProperty("beeico.bixi.ssl.handshakeTimeout", HANDSHAKE_TIMEOUT_MILLIS + "ms");
    server =
        new HttpsServerImpl(new InetSocketAddress("127.0.0.1", 0), 0, ServerOptions.defaults(), ServerConfig.from(props), null);
    server.setHttpsConfigurator(new HttpsConfigurator(ctx));
    server.createContext("/hello", exchange -> {
      exchange.getResponseHeaders().set("X-Marker", "alive");
      exchange.sendResponseHeaders(200, 2);
      try (var os = exchange.getResponseBody()) {
        os.write("ok".getBytes(StandardCharsets.US_ASCII));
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

  private int port() {
    return server.getAddress().getPort();
  }

  @Test
  public void silentClientHandshakeIsTimedOut() throws Exception {
    long elapsed = elapsedUntilClosed(new byte[0]);
    Assertions.assertTrue(elapsed >= HANDSHAKE_TIMEOUT_MILLIS - 50,
        "connection closed before the handshake timeout elapsed: " + elapsed + "ms");
    assertServerStillServes();
  }

  @Test
  public void partialClientHelloIsTimedOut() throws Exception {
    // a TLS handshake record header claiming an 80-byte ClientHello body that never arrives
    byte[] partial = {0x16, 0x03, 0x01, 0x00, 0x50, 0x01, 0x00, 0x00, 0x4c};
    long elapsed = elapsedUntilClosed(partial);
    Assertions.assertTrue(elapsed >= HANDSHAKE_TIMEOUT_MILLIS - 50,
        "connection closed before the handshake timeout elapsed: " + elapsed + "ms");
    assertServerStillServes();
  }

  private long elapsedUntilClosed(byte[] initialBytes) throws IOException {
    long started = System.nanoTime();
    try (Socket socket = new Socket("127.0.0.1", port())) {
      socket.setSoTimeout(4000);
      if (initialBytes.length > 0) {
        socket.getOutputStream().write(initialBytes);
        socket.getOutputStream().flush();
      }
      InputStream in = socket.getInputStream();
      int received = 0;
      try {
        // a timed-out handshake may emit a TLS alert record before closing;
        // only EOF (or a reset) proves the server actually tore it down
        while (true) {
          int b = in.read();
          if (b < 0) {
            break;
          }
          received++;
        }
      } catch (SocketTimeoutException stillOpen) {
        Assertions
            .fail("server kept a stalled TLS handshake open past the 4s client read timeout (received " + received + " bytes)");
      } catch (IOException reset) {
        // an RST/connection-reset close is the other valid server-side teardown
      }
      long millis = (System.nanoTime() - started) / 1_000_000L;
      Assertions.assertTrue(millis < 4000, "handshake teardown took far longer than ssl.handshakeTimeout: " + millis + "ms");
      return millis;
    }
  }

  private void assertServerStillServes() throws Exception {
    try (SSLSocket socket = (SSLSocket) ctx.getSocketFactory().createSocket("127.0.0.1", port())) {
      socket.setSoTimeout(5000);
      socket.startHandshake();
      socket.getOutputStream()
          .write("GET /hello HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
      socket.getOutputStream().flush();
      String response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.US_ASCII);
      Assertions.assertTrue(response.startsWith("HTTP/1.1 200"), response);
      Assertions.assertTrue(response.toLowerCase().contains("x-marker: alive"), response);
      Assertions.assertTrue(response.endsWith("ok"), response);
    }
  }

}
