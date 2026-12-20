package com.beeico.httpserver.extras;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import org.testng.Assert;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;
import com.beeico.httpserver.api.HttpServer;

/**
 * The proxy used to bound a single upstream header LINE (16KB) and nothing else:
 * a hostile or broken origin could stream an endless sequence of legal-sized
 * lines and the proxy would allocate all of them into one HeaderMap before the
 * body even started. The field count now follows this server's own inbound header
 * policy and the block gets a byte bound (proxy.maxHeaderBlockSize).
 */
public class ProxyUpstreamHeaderCapTest {

  private HttpServer front;

  private ServerSocket upstream;

  @BeforeMethod
  void setUp() throws IOException {
    upstream = new ServerSocket(0, 16, InetAddress.getLoopbackAddress());
    front = com.beeico.httpserver.TestServers.create(new InetSocketAddress("127.0.0.1", 0), 0);
    front.createContext("/", new ProxyHandler(new ProxyHandler.HostPort("127.0.0.1", upstream.getLocalPort(), "http")));
    front.start();
  }

  @AfterMethod
  void tearDown() throws IOException {
    if (front != null) {
      front.stop(0);
    }
    upstream.close();
  }

  /** answer the proxied request with {@code fields} header lines, then close */
  private void floodUpstream(ServerSocket origin, int fields) throws IOException {
    try (Socket peer = origin.accept()) {
      drainRequest(peer.getInputStream());
      StringBuilder head = new StringBuilder("HTTP/1.1 200 OK\r\n");
      for (int i = 0; i < fields; i++) {
        head.append("X-Flood-").append(i).append(": padding-padding-padding\r\n");
      }
      head.append("Content-length: 2\r\n\r\nok");
      OutputStream out = peer.getOutputStream();
      out.write(head.toString().getBytes(StandardCharsets.ISO_8859_1));
      out.flush();
    }
  }

  private static void drainRequest(InputStream in) throws IOException {
    ByteArrayOutputStream head = new ByteArrayOutputStream();
    int b;
    while ((b = in.read()) >= 0) {
      head.write(b);
      if (head.toString(StandardCharsets.ISO_8859_1).endsWith("\r\n\r\n")) {
        return;
      }
    }
  }

  private String proxyGet(HttpServer via) throws IOException {
    try (Socket socket = new Socket("127.0.0.1", via.getAddress().getPort())) {
      socket.setSoTimeout(8000);
      socket.getOutputStream()
          .write("GET /x HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
      ByteArrayOutputStream buf = new ByteArrayOutputStream();
      InputStream in = socket.getInputStream();
      byte[] b = new byte[4096];
      int n;
      try {
        while ((n = in.read(b)) != -1) {
          buf.write(b, 0, n);
        }
      } catch (java.net.SocketTimeoutException ignored) {
        // bounded by the socket timeout: a flood that was never refused is the failure
      }
      return buf.toString(StandardCharsets.ISO_8859_1);
    }
  }

  /** an ordinary upstream reply still passes through untouched */
  @Test
  public void normalUpstreamHeadersStillForward() throws Exception {
    Thread serving = new Thread(() -> {
      try {
        floodUpstream(upstream, 20);
      } catch (IOException ignored) {
        // the proxy closed early: asserted below
      }
    });
    serving.start();
    String response = proxyGet(front);
    serving.join(5000);
    Assert.assertTrue(response.startsWith("HTTP/1.1 200"), response);
    Assert.assertTrue(response.toLowerCase().contains("x-flood-19"), "an ordinary reply must forward every field: " + response);
  }

  /** a header flood is refused, not absorbed */
  @Test
  public void upstreamHeaderFloodIsRefused() throws Exception {
    Thread serving = new Thread(() -> {
      try {
        floodUpstream(upstream, 400);
      } catch (IOException ignored) {
        // the proxy hung up mid-write: that IS the expected outcome
      }
    });
    serving.start();
    String response = proxyGet(front);
    serving.join(5000);
    Assert.assertFalse(response.startsWith("HTTP/1.1 200"),
        "a flooded upstream header block must not be forwarded: " + response);
    Assert.assertFalse(response.toLowerCase().contains("x-flood-399"),
        "the flood must be bounded, not accumulated: " + response);
  }

  /**
   * the byte ceiling is the same per-server decision as the field count: one process, two fronts,
   * and the one allowed a single byte of header block abandons a 20-field reply the default front
   * forwards whole
   */
  @Test
  public void upstreamBlockCeilingFollowsTheServersOwnConfig() throws Exception {
    java.util.Properties props = new java.util.Properties();
    props.setProperty("proxy.maxHeaderBlockSize", "1b");
    ServerSocket tightOrigin = new ServerSocket(0, 16, InetAddress.getLoopbackAddress());
    HttpServer tight = com.beeico.httpserver.TestServers.create(new InetSocketAddress("127.0.0.1", 0), 0, props);
    tight.createContext("/", new ProxyHandler(new ProxyHandler.HostPort("127.0.0.1", tightOrigin.getLocalPort(), "http")));
    tight.start();
    try {
      Thread serving = new Thread(() -> {
        try {
          floodUpstream(tightOrigin, 20);
        } catch (IOException ignored) {
          // the proxy hung up once the block passed one byte: asserted below
        }
      });
      serving.start();
      String response = proxyGet(tight);
      serving.join(5000);
      Assert.assertFalse(response.startsWith("HTTP/1.1 200"),
          "a front allowed one byte of upstream header block must refuse 20 fields: " + response);
    } finally {
      tight.stop(0);
      tightOrigin.close();
    }
  }

  /**
   * the pair that proves the ceiling is per-server: one process, two servers, and the one
   * configured for 10 fields refuses a 20-field reply the default server forwards. the proxy
   * used to read the process-wide snapshot here, so both behaved like whichever started first
   */
  @Test
  public void upstreamHeaderCapFollowsTheServersOwnConfig() throws Exception {
    java.util.Properties props = new java.util.Properties();
    props.setProperty("request.maxHeaderCount", "10");
    ServerSocket strictOrigin = new ServerSocket(0, 16, InetAddress.getLoopbackAddress());
    HttpServer strict = com.beeico.httpserver.TestServers.create(new InetSocketAddress("127.0.0.1", 0), 0, props);
    strict.createContext("/", new ProxyHandler(new ProxyHandler.HostPort("127.0.0.1", strictOrigin.getLocalPort(), "http")));
    strict.start();
    try {
      Thread serving = new Thread(() -> {
        try {
          floodUpstream(strictOrigin, 20);
        } catch (IOException ignored) {
          // the proxy hung up at field 10: asserted below
        }
      });
      serving.start();
      String response = proxyGet(strict);
      serving.join(5000);
      Assert.assertFalse(response.startsWith("HTTP/1.1 200"),
          "a server capped at 10 fields must refuse 20 from an upstream: " + response);
    } finally {
      strict.stop(0);
      strictOrigin.close();
    }
  }

}
