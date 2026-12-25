package com.beeico.bixi.extras;

import com.beeico.bixi.api.AbstractHttpServer;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * upgrade handling on the proxy forwarding path: the proxy strips Upgrade going
 * upstream, so a client upgrade request must be refused explicitly (501) rather
 * than silently downgraded, and an upstream 101 must not be forwarded as an
 * interim response (the proxy would then wait for a final response that never
 * comes) - it is a bad gateway (502).
 */
public class ProxyUpgrade101Test {

  private AbstractHttpServer front;

  private AbstractHttpServer backend;

  private ServerSocket rawUpstream;

  @AfterEach
  void tearDown() throws IOException {
    if (front != null) {
      front.stop(0);
    }
    if (backend != null) {
      backend.stop(0);
    }
    if (rawUpstream != null) {
      rawUpstream.close();
    }
  }

  @Test
  public void clientUpgradeRequestIsRejected() throws Exception {
    AtomicBoolean hit = new AtomicBoolean();
    backend = com.beeico.bixi.TestServers.create(new InetSocketAddress("127.0.0.1", 0), 0);
    backend.createContext("/", ex -> {
      hit.set(true);
      ex.sendResponseHeaders(200, 2);
      try (OutputStream os = ex.getResponseBody()) {
        os.write("ok".getBytes(StandardCharsets.US_ASCII));
      }
    });
    backend.start();
    startFront(backend.getAddress().getPort());

    String response = sendProxyRequest(
        "GET / HTTP/1.1\r\nHost: localhost\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nConnection: close\r\n\r\n");
    Assertions.assertTrue(response.startsWith("HTTP/1.1 501"), "upgrade must be refused, got: " + response);
    Assertions.assertFalse(hit.get(), "an upgrade request must not be forwarded upstream");
  }

  @Test
  public void h2cUpgradeOfferIsIgnoredAndForwarded() throws Exception {
    AtomicBoolean hit = new AtomicBoolean();
    backend = com.beeico.bixi.TestServers.create(new InetSocketAddress("127.0.0.1", 0), 0);
    backend.createContext("/", ex -> {
      hit.set(true);
      ex.sendResponseHeaders(200, 2);
      try (OutputStream os = ex.getResponseBody()) {
        os.write("ok".getBytes(StandardCharsets.US_ASCII));
      }
    });
    backend.start();
    startFront(backend.getAddress().getPort());

    String response = sendProxyRequest("GET / HTTP/1.1\r\nHost: localhost\r\nConnection: Upgrade, close\r\n"
        + "Upgrade: h2c\r\nHTTP2-Settings: AAMAAABkAAQAAP__\r\n\r\n");
    Assertions.assertTrue(response.startsWith("HTTP/1.1 200"), "h2c offer must be ignored, not refused: " + response);
    Assertions.assertTrue(hit.get(), "the request must reach the upstream as a plain h1 request");
  }

  @Test
  public void upstream101BecomesBadGateway() throws Exception {
    rawUpstream = new ServerSocket(0, 50, java.net.InetAddress.getLoopbackAddress());
    Thread upstreamThread = new Thread(() -> {
      try (Socket s = rawUpstream.accept()) {
        readHead(s.getInputStream());
        s.getOutputStream().write("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n\r\n"
            .getBytes(StandardCharsets.ISO_8859_1));
        s.getOutputStream().flush();
      } catch (IOException ignored) {
        // test teardown
      }
    }, "upstream-101");
    upstreamThread.setDaemon(true);
    upstreamThread.start();
    startFront(rawUpstream.getLocalPort());

    String response = sendProxyRequest("GET / HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n");
    Assertions.assertTrue(response.startsWith("HTTP/1.1 502"), "upstream 101 must surface as 502, got: " + response);
  }

  private void startFront(int upstreamPort) throws IOException {
    var target = new ProxyHandler.HostPort("127.0.0.1", upstreamPort, "http");
    front = com.beeico.bixi.TestServers.create(new InetSocketAddress("127.0.0.1", 0), 0);
    front.createContext("/", new ProxyHandler(target));
    front.start();
  }

  private String sendProxyRequest(String raw) throws IOException {
    try (Socket s = new Socket("127.0.0.1", front.getAddress().getPort())) {
      s.setSoTimeout(5000);
      s.getOutputStream().write(raw.getBytes(StandardCharsets.ISO_8859_1));
      s.getOutputStream().flush();
      return new String(s.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
    }
  }

  private static void readHead(InputStream in) throws IOException {
    int state = 0;
    int b;
    while ((b = in.read()) != -1) {
      state = (b == '\r' || b == '\n') ? state + 1 : 0;
      if (state == 4) {
        return;
      }
    }
  }

}
