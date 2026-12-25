package com.beeico.bixi.extras;

import com.beeico.bixi.api.HttpExchange;
import com.beeico.bixi.api.AbstractHttpServer;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.net.SocketFactory;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * End-to-end checks for the ProxyHandler forwarding path
 * the proxied response must not carry both Content-length and
 * Transfer-encoding, and a request whose headers are all restricted must
 * still be forwarded - an empty forwarded-header array is not a refusal.
 */
public class ProxyForwardingTest {

  private AbstractHttpServer backend;

  private AbstractHttpServer front;

  @BeforeEach
  void setUp() throws IOException {
    backend = com.beeico.bixi.TestServers.create(new InetSocketAddress("127.0.0.1", 0), 0);
    backend.createContext("/", ProxyForwardingTest::serveFixedLength);
    backend.start();

    var target = new ProxyHandler.HostPort("127.0.0.1", backend.getAddress().getPort(), "http");
    front = com.beeico.bixi.TestServers.create(new InetSocketAddress("127.0.0.1", 0), 0);
    front.createContext("/", new ProxyHandler(target));
    front.start();
  }

  @AfterEach
  void tearDown() {
    if (front != null) {
      front.stop(0);
    }
    if (backend != null) {
      backend.stop(0);
    }
  }

  @Test
  public void testForwardedResponseHasNoContentLengthAndChunked() throws Exception {
    String response = proxyGet("User-Agent: proxy-test\r\n");
    String head = headOf(response);
    Assertions.assertTrue(head.startsWith("HTTP/1.1 200"), head);
    boolean hasContentLength = head.toLowerCase().contains("content-length");
    boolean hasTransferEncoding = head.toLowerCase().contains("transfer-encoding");
    Assertions.assertFalse(hasContentLength && hasTransferEncoding,
        "proxied response must not carry both Content-length and Transfer-encoding: " + head);
    Assertions.assertTrue(response.contains("hello world"), "body must be forwarded");
  }

  @Test
  public void testRequestWithOnlyRestrictedHeaders() throws Exception {
    // Host and Connection are both stripped before forwarding: the empty
    // forwarded-header array must not break the upstream request
    String response = proxyGet("");
    Assertions.assertTrue(response.contains("hello world"),
        "request with only restricted headers must still be proxied: " + response);
  }

  /**
   * header names listed in the UPSTREAM's Connection header are hop-by-hop
   * too (RFC 7230 6.1) and must not be forwarded to the client, exactly as
   * the request side strips them. if the response side lets them through,
   * X-Upstream-Hop arrives forwarded to the client.
   */
  @Test
  public void testUpstreamConnectionListedHeadersStripped() throws Exception {
    // an upstream that names a custom header in its Connection header
    backend.createContext("/hop", exchange -> {
      exchange.getResponseHeaders().set("Connection", "X-Upstream-Hop");
      exchange.getResponseHeaders().set("X-Upstream-Hop", "leak");
      exchange.sendResponseHeaders(200, 0);
      exchange.getResponseBody().close();
    });
    String response = proxyGet("User-Agent: proxy-test\r\n", "/hop");
    Assertions.assertFalse(response.toLowerCase().contains("x-upstream-hop"),
        "a header listed in the upstream Connection list must not be forwarded: " + headOf(response));
  }

  /**
   * the W12-era rule - a BODYFUL forward carries no response timeout because the JDK request
   * timeout spanned the upload - died with the JDK client: the raw-socket bound starts ticking
   * where the forwarded request (body included) has been fully written, so the upload spends
   * none of it. What the bound must cover is the upstream going quiet AFTER the upload: an
   * origin that consumes a whole request body and then says nothing would otherwise hold the
   * handler thread and the socket indefinitely; request.timeout now defaults to 60s, while this
   * proxy-specific bound covers the post-upload read directly
   */
  @Test
  public void testBodyfulForwardIsBoundedByResponseTimeout() throws Exception {
    backend.createContext("/slow-upload", exchange -> {
      exchange.getRequestBody().readAllBytes(); // consume the uploaded body
      try {
        Thread.sleep(1000);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      exchange.sendResponseHeaders(200, 2);
      try (var os = exchange.getResponseBody()) {
        os.write("ok".getBytes(StandardCharsets.UTF_8));
      }
    });
    // a 300ms bound on this front server alone: the setting is per-server, so the shared
    // default-configured front keeps its 60s and is not affected by this test
    AbstractHttpServer strict = fastTimeoutFront();
    try {
      long start = System.currentTimeMillis();
      String response = proxyPost("/slow-upload", "upload-payload", strict);
      long elapsed = System.currentTimeMillis() - start;
      Assertions.assertFalse(response.startsWith("HTTP/1.1 200"),
          "an upstream that goes quiet after the upload must be cut: " + headOf(response));
      Assertions.assertTrue(elapsed < 2000,
          "the cut must arrive at the timeout, not at the upstream's delay (" + elapsed + "ms)");
    } finally {
      strict.stop(0);
    }
  }

  /**
   * the slow-upload property W12 actually protected, now held by placement instead of by
   * exemption: a 1s trickle upload against a 300ms bound succeeds because the bound only
   * covers reads on the upstream socket, and none happens before the body is fully forwarded
   */
  @Test
  public void testSlowUploadIsNotCutByResponseTimeout() throws Exception {
    backend.createContext("/count-upload", exchange -> {
      exchange.getRequestBody().readAllBytes();
      exchange.sendResponseHeaders(200, 2);
      try (var os = exchange.getResponseBody()) {
        os.write("ok".getBytes(StandardCharsets.UTF_8));
      }
    });
    AbstractHttpServer strict = fastTimeoutFront();
    try {
      String response;
      try (Socket socket = new Socket("127.0.0.1", strict.getAddress().getPort())) {
        socket.setSoTimeout(10_000);
        OutputStream out = socket.getOutputStream();
        out.write(("POST http://127.0.0.1:" + backend.getAddress().getPort() + "/count-upload HTTP/1.1\r\n"
            + "Host: 127.0.0.1\r\nContent-length: 16\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
        for (int i = 0; i < 4; i++) {
          Thread.sleep(250);
          out.write("abcd".getBytes(StandardCharsets.ISO_8859_1));
          out.flush();
        }
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        InputStream in = socket.getInputStream();
        byte[] b = new byte[4096];
        int n;
        while ((n = in.read(b)) != -1) {
          buf.write(b, 0, n);
        }
        response = buf.toString(StandardCharsets.ISO_8859_1);
      }
      Assertions.assertTrue(response.startsWith("HTTP/1.1 200"),
          "a slow upload must not spend the response-arrival bound: " + headOf(response));
    } finally {
      strict.stop(0);
    }
  }

  /** control: a BODYLESS forward against a slow upstream IS cut by the timeout */
  @Test
  public void testBodylessForwardIsBoundedByResponseTimeout() throws Exception {
    backend.createContext("/slow-get", exchange -> {
      try {
        Thread.sleep(1000);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      exchange.sendResponseHeaders(200, 2);
      try (var os = exchange.getResponseBody()) {
        os.write("ok".getBytes(StandardCharsets.UTF_8));
      }
    });
    // a 300ms bound on this front server alone: the setting is per-server, so the shared
    // default-configured front keeps its 60s and is not affected by this test
    AbstractHttpServer strict = fastTimeoutFront();
    try {
      long start = System.currentTimeMillis();
      String response = proxyGet("User-Agent: proxy-test\r\n", "/slow-get", strict);
      long elapsed = System.currentTimeMillis() - start;
      Assertions.assertFalse(response.startsWith("HTTP/1.1 200"),
          "a bodyless forward must be cut by the response timeout, got: " + headOf(response));
      Assertions.assertTrue(elapsed < 2000,
          "the cut must arrive at the timeout, not at the upstream's delay (" + elapsed + "ms)");
    } finally {
      strict.stop(0);
    }
  }

  /**
   * a completed CONNECT tunnel must not fall through into the forwarding
   * path (a finally-return around the tunnel branch would let it): the
   * tunnel itself must round-trip bytes in both directions
   */
  @Test
  public void testConnectTunnelRoundTrip() throws Exception {
    try (java.net.ServerSocket target = new java.net.ServerSocket(0, 0, java.net.InetAddress.getLoopbackAddress())) {
      Thread echoThread = new Thread(() -> {
        try (java.net.Socket t = target.accept()) {
          byte[] b = new byte[1024];
          int n;
          while ((n = t.getInputStream().read(b)) != -1) {
            t.getOutputStream().write(b, 0, n);
            t.getOutputStream().flush();
          }
        } catch (IOException ignored) { /* best-effort close; failure is not actionable */ }
      });
      echoThread.setDaemon(true);
      echoThread.start();

      // the default authorizeConnect denies; allow this test's tunnel
      ProxyHandler allowing = new ProxyHandler() {

        @Override
        protected boolean authorizeConnect(HttpExchange exchange) {
          return true;
        }

      };
      AbstractHttpServer proxy = com.beeico.bixi.TestServers.create(new InetSocketAddress("127.0.0.1", 0), 0);
      proxy.createContext("/", allowing);
      proxy.start();
      // NOTE: the CONNECT target must be a hostname, not an IP
      // literal: the generic request-line URI parser rejects
      // authority-form IP targets (new URI("127.0.0.1:443") throws -
      // not a valid scheme) before ProxyHandler ever sees them
      String host = java.net.InetAddress.getLoopbackAddress().getHostName();
      try (Socket socket = new Socket("127.0.0.1", proxy.getAddress().getPort())) {
        socket.setSoTimeout(10_000);
        socket.getOutputStream().write(("CONNECT " + host + ":" + target.getLocalPort() + " HTTP/1.1\r\n" + "Host: " + host
            + ":" + target.getLocalPort() + "\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
        socket.getOutputStream().flush();
        String head = readHead(socket);
        Assertions.assertTrue(head.startsWith("HTTP/1.1 200"), "CONNECT must be tunneled: " + head);
        // bytes must flow both ways through the tunnel
        socket.getOutputStream().write("ping".getBytes(StandardCharsets.UTF_8));
        socket.getOutputStream().flush();
        byte[] b = new byte[4];
        int off = 0;
        while (off < 4) {
          int n = socket.getInputStream().read(b, off, 4 - off);
          if (n == -1) {
            throw new IOException("tunnel closed after " + off + " of 4 bytes");
          }
          off += n;
        }
        Assertions.assertEquals(new String(b, StandardCharsets.UTF_8), "ping", "tunnel must echo");
      } finally {
        proxy.stop(0);
      }
      echoThread.join(5000);
    }
  }

  /**
   * the pooled upstream socket must be reused and its Content-Length framing
   * copied exactly; a one-byte drift would desync the next borrow
   */
  @Test
  public void testPooledUpstreamIsReusedWithExactContentLength() throws Exception {
    var accepts = new java.util.concurrent.atomic.AtomicInteger();
    try (var upstream = new java.net.ServerSocket(0, 0, java.net.InetAddress.getLoopbackAddress())) {
      Thread serverThread = Thread.ofVirtual().start(() -> {
        while (!upstream.isClosed()) {
          try (Socket s = upstream.accept()) {
            accepts.incrementAndGet();
            var reader =
                new java.io.BufferedReader(new java.io.InputStreamReader(s.getInputStream(), StandardCharsets.ISO_8859_1));
            while (true) {
              String line = reader.readLine();
              while (line != null && !line.isEmpty()) {
                // consume the request head
                line = reader.readLine();
              }
              if (line == null) {
                break;
              }
              s.getOutputStream()
                  .write("HTTP/1.1 200 OK\r\nContent-length: 11\r\n\r\nhello world".getBytes(StandardCharsets.ISO_8859_1));
              s.getOutputStream().flush();
            }
          } catch (IOException ignored) {
            return;
          }
        }
      });
      var target = new ProxyHandler.HostPort("127.0.0.1", upstream.getLocalPort(), "http");
      AbstractHttpServer proxy = com.beeico.bixi.TestServers.create(new InetSocketAddress("127.0.0.1", 0), 0);
      proxy.createContext("/", new ProxyHandler(target));
      proxy.start();
      try {
        for (int i = 0; i < 3; i++) {
          String response = rawExchange(
              "GET http://127.0.0.1:" + upstream.getLocalPort() + "/ HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n",
              proxy);
          Assertions.assertTrue(headOf(response).toLowerCase().contains("content-length: 11"), headOf(response));
          Assertions.assertTrue(response.endsWith("hello world"), "frame must be copied exactly: " + response);
        }
        Assertions.assertEquals(accepts.get(), 1, "the upstream connection must be pooled across requests");
      } finally {
        proxy.stop(0);
        upstream.close();
        serverThread.join(5000);
      }
    }
  }

  /**
   * a broken upstream length - a negative Content-Length or a signed chunk
   * size - is channel data, not a server fault: it must fail on the
   * IOException path (never forwarding the malformed head to the client and
   * never throwing a RuntimeException-shaped 500), discard the pooled socket,
   * and leave the proxy serving the next request cleanly
   */
  @Test
  public void testMalformedUpstreamLengthIsADiscardedChannelError() throws Exception {
    var accepts = new java.util.concurrent.atomic.AtomicInteger();
    try (var upstream = new java.net.ServerSocket(0, 0, java.net.InetAddress.getLoopbackAddress())) {
      Thread serverThread = Thread.ofVirtual().start(() -> {
        while (!upstream.isClosed()) {
          try (Socket s = upstream.accept()) {
            accepts.incrementAndGet();
            var reader =
                new java.io.BufferedReader(new java.io.InputStreamReader(s.getInputStream(), StandardCharsets.ISO_8859_1));
            while (true) {
              String line = reader.readLine();
              while (line != null && !line.isEmpty()) {
                // consume the request head
                line = reader.readLine();
              }
              if (line == null) {
                break;
              }
              String head = switch (accepts.get()) {
                case 1 -> "HTTP/1.1 200 OK\r\nContent-length: -17\r\n\r\n";
                case 2 -> "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n-1\r\nxyz";
                default -> "HTTP/1.1 200 OK\r\nContent-length: 5\r\n\r\nlucky";
              };
              s.getOutputStream().write(head.getBytes(StandardCharsets.ISO_8859_1));
              s.getOutputStream().flush();
            }
          } catch (IOException ignored) {
            return;
          }
        }
      });
      var target = new ProxyHandler.HostPort("127.0.0.1", upstream.getLocalPort(), "http");
      AbstractHttpServer proxy = com.beeico.bixi.TestServers.create(new InetSocketAddress("127.0.0.1", 0), 0);
      proxy.createContext("/", new ProxyHandler(target));
      proxy.start();
      try {
        String probe =
            "GET http://127.0.0.1:" + upstream.getLocalPort() + "/ HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n";
        String first = rawExchange(probe, proxy);
        Assertions.assertFalse(first.toLowerCase().contains("content-length: -17"),
            "the malformed upstream head must not be forwarded to the client: " + headOf(first));
        rawExchange(probe, proxy);
        String third = rawExchange(probe, proxy);
        Assertions.assertTrue(third.endsWith("lucky"), "the next request must be served cleanly: " + third);
        Assertions.assertEquals(accepts.get(), 3, "each poisoned socket must be discarded, not pooled");
      } finally {
        proxy.stop(0);
        upstream.close();
        serverThread.join(5000);
      }
    }
  }

  /** RFC 9110 9.2.2: a bodyless non-idempotent request must not be replayed */
  @Test
  public void testBodylessPostIsNotReplayedOnStalePooledSocket() throws Exception {
    var accepts = new java.util.concurrent.atomic.AtomicInteger();
    try (var upstream = new java.net.ServerSocket(0, 0, java.net.InetAddress.getLoopbackAddress())) {
      Thread serverThread = Thread.ofVirtual().start(() -> {
        while (!upstream.isClosed()) {
          try (Socket s = upstream.accept()) {
            accepts.incrementAndGet();
            var reader =
                new java.io.BufferedReader(new java.io.InputStreamReader(s.getInputStream(), StandardCharsets.ISO_8859_1));
            String line = reader.readLine();
            while (line != null && !line.isEmpty()) {
              // drain the request head
              line = reader.readLine();
            }
            // accept a request and immediately close without answering
          } catch (IOException ignored) {
            return;
          }
        }
      });
      var target = new ProxyHandler.HostPort("127.0.0.1", upstream.getLocalPort(), "http");
      AbstractHttpServer proxy = com.beeico.bixi.TestServers.create(new InetSocketAddress("127.0.0.1", 0), 0);
      proxy.createContext("/", new ProxyHandler(target));
      proxy.start();
      try {
        rawExchange(
            "GET http://127.0.0.1:" + upstream.getLocalPort() + "/ HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n",
            proxy);
        int before = accepts.get();
        rawExchange("POST http://127.0.0.1:" + upstream.getLocalPort()
            + "/ HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-length: 0\r\nConnection: close\r\n\r\n", proxy);
        Assertions.assertEquals(accepts.get() - before, 1, "a bodyless POST must reach the upstream at most once");
      } finally {
        proxy.stop(0);
        upstream.close();
        serverThread.join(5000);
      }
    }
  }

  /**
   * the proxy sizes its own copy buffers from {@code connection.bufferSize}, not a private
   * constant no server could change: a front allowed 512 bytes per
   * buffer still moves a 4KB upload and an 8KB reply byte for byte
   */
  @Test
  public void testCopyBuffersComeFromTheServersConnectionBufferSize() throws Exception {
    backend.createContext("/count", exchange -> {
      byte[] body = exchange.getRequestBody().readAllBytes();
      byte[] reply = Integer.toString(body.length).getBytes(StandardCharsets.UTF_8);
      exchange.sendResponseHeaders(200, reply.length);
      try (OutputStream os = exchange.getResponseBody()) {
        os.write(reply);
      }
    });
    backend.createContext("/bulk", exchange -> {
      exchange.sendResponseHeaders(200, 8192);
      try (OutputStream os = exchange.getResponseBody()) {
        os.write(new byte[8192]);
      }
    });
    java.util.Properties props = new java.util.Properties();
    props.setProperty("connection.bufferSize", "512b");
    AbstractHttpServer tight = com.beeico.bixi.TestServers.create(new InetSocketAddress("127.0.0.1", 0), 0, props);
    tight.createContext("/", new ProxyHandler(new ProxyHandler.HostPort("127.0.0.1", backend.getAddress().getPort(), "http")));
    tight.start();
    try {
      String counted = proxyPost("/count", "x".repeat(4096), tight);
      Assertions.assertTrue(headOf(counted).startsWith("HTTP/1.1 200"), headOf(counted));
      Assertions.assertTrue(counted.endsWith("4096"),
          "a 512 byte buffer must still forward the whole upload: " + headOf(counted));

      String bulk = proxyGet("", "/bulk", tight);
      Assertions.assertTrue(bulk.startsWith("HTTP/1.1 200"), headOf(bulk));
      Assertions.assertEquals(bulk.indexOf("\r\n\r\n") + 4, bulk.length() - 8192,
          "every reply byte must survive a 512 byte buffer: " + headOf(bulk));
    } finally {
      tight.stop(0);
    }
  }

  /**
   * the socket a forward dials upstream carries this server's option instead of
   * a hardcoded one: the default is the value the constant used, so an
   * unconfigured proxy is unchanged, and a front that switches it off hands
   * Nagle back to the stack on the connection it just made
   */
  @Test
  public void testUpstreamTcpNoDelayComesFromTheServersConfig() throws Exception {
    Assertions.assertTrue(forwardTcpNoDelay(new java.util.Properties()), "the default keeps TCP_NODELAY on the forward");

    java.util.Properties off = new java.util.Properties();
    off.setProperty("proxy.tcpNoDelayEnabled", "false");
    Assertions.assertFalse(forwardTcpNoDelay(off), "a front that switches the option off dials without it");
  }

  /**
   * the tunnel builds its own socket rather than borrowing the pooled one, so
   * it is the upstream path whose option 5.0 changes: a tunneled write used to
   * wait an acknowledgement instead of going out the way the forward's does
   */
  @Test
  public void testConnectTunnelSocketCarriesTheServersTcpNoDelay() throws Exception {
    Assertions.assertTrue(tunnelTcpNoDelay(new java.util.Properties()), "the default puts TCP_NODELAY on the tunnel");

    java.util.Properties off = new java.util.Properties();
    off.setProperty("proxy.tcpNoDelayEnabled", "false");
    Assertions.assertFalse(tunnelTcpNoDelay(off), "a front that switches the option off tunnels without it too");
  }

  /** one absolute-form GET through a front whose proxy records the socket it dialed */
  private boolean forwardTcpNoDelay(java.util.Properties props) throws IOException {
    List<Socket> dialed = new ArrayList<>();
    AbstractHttpServer watched = com.beeico.bixi.TestServers.create(new InetSocketAddress("127.0.0.1", 0), 0, props);
    watched.createContext("/",
        new ProxyHandler(new ProxyHandler.HostPort("127.0.0.1", backend.getAddress().getPort(), "http")) {

          @Override
          protected SocketFactory upstreamSocketFactory() {
            return new RecordingFactory(SocketFactory.getDefault(), dialed);
          }

        });
    watched.start();
    try {
      String response = proxyGet("", "/", watched);
      Assertions.assertTrue(headOf(response).startsWith("HTTP/1.1 200"), headOf(response));
      Assertions.assertEquals(dialed.size(), 1, "one forward dials one upstream socket");
      // read it before the front stops: a closed socket refuses the option back
      return dialed.getFirst().getTcpNoDelay();
    } finally {
      watched.stop(0);
    }
  }

  /** one CONNECT round trip through a front whose proxy records the socket it dialed */
  private boolean tunnelTcpNoDelay(java.util.Properties props) throws IOException, InterruptedException {
    List<Socket> dialed = new ArrayList<>();
    try (var target = new java.net.ServerSocket(0, 0, java.net.InetAddress.getLoopbackAddress())) {
      Thread echo = Thread.ofVirtual().start(() -> {
        try (java.net.Socket t = target.accept()) {
          byte[] b = new byte[64];
          int n;
          while ((n = t.getInputStream().read(b)) != -1) {
            t.getOutputStream().write(b, 0, n);
            t.getOutputStream().flush();
          }
        } catch (IOException ignored) {
          // the tunnel going away is how an echo ends
        }
      });
      AbstractHttpServer proxy = com.beeico.bixi.TestServers.create(new InetSocketAddress("127.0.0.1", 0), 0, props);
      proxy.createContext("/", new ProxyHandler() {

        @Override
        protected boolean authorizeConnect(HttpExchange exchange) {
          return true;
        }

        @Override
        protected SocketFactory upstreamSocketFactory() {
          return new RecordingFactory(SocketFactory.getDefault(), dialed);
        }

      });
      proxy.start();
      // the CONNECT target must be a hostname, not an IP literal, for the
      // same reason testConnectTunnelRoundTrip spells it out
      String host = java.net.InetAddress.getLoopbackAddress().getHostName();
      try (Socket socket = new Socket("127.0.0.1", proxy.getAddress().getPort())) {
        socket.setSoTimeout(10_000);
        socket.getOutputStream().write(("CONNECT " + host + ":" + target.getLocalPort() + " HTTP/1.1\r\nHost: " + host + ":"
            + target.getLocalPort() + "\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
        socket.getOutputStream().flush();
        String head = readHead(socket);
        Assertions.assertTrue(head.startsWith("HTTP/1.1 200"), "CONNECT must be tunneled: " + head);
        Assertions.assertEquals(dialed.size(), 1, "one tunnel dials one upstream socket");
        boolean noDelay = dialed.getFirst().getTcpNoDelay();
        socket.getOutputStream().write("ping".getBytes(StandardCharsets.UTF_8));
        socket.getOutputStream().flush();
        byte[] b = new byte[4];
        int read = 0;
        while (read < 4) {
          int n = socket.getInputStream().read(b, read, 4 - read);
          if (n == -1) {
            throw new IOException("tunnel closed after " + read + " of 4 bytes");
          }
          read += n;
        }
        Assertions.assertEquals(new String(b, StandardCharsets.UTF_8), "ping", "tunnel must echo");
        return noDelay;
      } finally {
        proxy.stop(0);
        target.close();
        echo.join(5000);
      }
    }
  }

  /** hands out real sockets and remembers them */
  private static final class RecordingFactory extends SocketFactory {

    private final SocketFactory delegate;

    private final List<Socket> sink;

    RecordingFactory(SocketFactory delegate, List<Socket> sink) {
      this.delegate = delegate;
      this.sink = sink;
    }

    private Socket recorded(Socket socket) {
      sink.add(socket);
      return socket;
    }

    @Override
    public Socket createSocket() throws IOException {
      return recorded(delegate.createSocket());
    }

    @Override
    public Socket createSocket(String host, int port) throws IOException {
      return recorded(delegate.createSocket(host, port));
    }

    @Override
    public Socket createSocket(String host, int port, InetAddress localHost, int localPort) throws IOException {
      return recorded(delegate.createSocket(host, port, localHost, localPort));
    }

    @Override
    public Socket createSocket(InetAddress host, int port) throws IOException {
      return recorded(delegate.createSocket(host, port));
    }

    @Override
    public Socket createSocket(InetAddress address, int port, InetAddress localAddress, int localPort) throws IOException {
      return recorded(delegate.createSocket(address, port, localAddress, localPort));
    }

  }

  /** send an absolute-form GET through the proxy and return the raw response */
  private String proxyGet(String extraHeaders) throws IOException {
    return proxyGet(extraHeaders, "/");
  }

  /** a front server whose own upstream response-arrival bound is 300ms */
  private AbstractHttpServer fastTimeoutFront() throws IOException {
    java.util.Properties props = new java.util.Properties();
    props.setProperty("proxy.upstreamResponseTimeout", "300ms");
    AbstractHttpServer strict = com.beeico.bixi.TestServers.create(new InetSocketAddress("127.0.0.1", 0), 0, props);
    strict.createContext("/", new ProxyHandler(new ProxyHandler.HostPort("127.0.0.1", backend.getAddress().getPort(), "http")));
    strict.start();
    return strict;
  }

  /** send an absolute-form POST with a fixed body through the proxy */
  private String proxyPost(String path, String body) throws IOException {
    String request = "POST http://127.0.0.1:" + backend.getAddress().getPort() + path + " HTTP/1.1\r\n" + "Host: 127.0.0.1:"
        + backend.getAddress().getPort() + "\r\n" + "Content-length: " + body.length() + "\r\nConnection: close\r\n\r\n" + body;
    return rawExchange(request);
  }

  private String proxyPost(String path, String body, AbstractHttpServer via) throws IOException {
    String request = "POST http://127.0.0.1:" + backend.getAddress().getPort() + path + " HTTP/1.1\r\n" + "Host: 127.0.0.1:"
        + backend.getAddress().getPort() + "\r\n" + "Content-length: " + body.length() + "\r\nConnection: close\r\n\r\n" + body;
    return rawExchange(request, via);
  }

  private String proxyGet(String extraHeaders, String path) throws IOException {
    String request = "GET http://127.0.0.1:" + backend.getAddress().getPort() + path + " HTTP/1.1\r\n" + "Host: 127.0.0.1:"
        + backend.getAddress().getPort() + "\r\n" + extraHeaders + "Connection: close\r\n\r\n";
    return rawExchange(request);
  }

  private String proxyGet(String extraHeaders, String path, AbstractHttpServer via) throws IOException {
    String request = "GET http://127.0.0.1:" + backend.getAddress().getPort() + path + " HTTP/1.1\r\n" + "Host: 127.0.0.1:"
        + backend.getAddress().getPort() + "\r\n" + extraHeaders + "Connection: close\r\n\r\n";
    return rawExchange(request, via);
  }

  /** write the raw request to the proxy and read to EOF */
  private String rawExchange(String request) throws IOException {
    return rawExchange(request, front);
  }

  private String rawExchange(String request, AbstractHttpServer target) throws IOException {
    try (Socket socket = new Socket("127.0.0.1", target.getAddress().getPort())) {
      socket.setSoTimeout(10_000);
      OutputStream out = socket.getOutputStream();
      out.write(request.getBytes(StandardCharsets.ISO_8859_1));
      out.flush();
      InputStream in = socket.getInputStream();
      ByteArrayOutputStream buf = new ByteArrayOutputStream();
      byte[] b = new byte[4096];
      int n;
      while ((n = in.read(b)) != -1) {
        buf.write(b, 0, n);
      }
      return buf.toString(StandardCharsets.ISO_8859_1);
    }
  }

  private static String headOf(String response) {
    int idx = response.indexOf("\r\n\r\n");
    return idx >= 0 ? response.substring(0, idx) : response;
  }

  private static String readHead(Socket socket) throws IOException {
    InputStream in = socket.getInputStream();
    StringBuilder sb = new StringBuilder();
    int c;
    while ((c = in.read()) != -1) {
      sb.append((char) c);
      int n = sb.length();
      if (n >= 4 && sb.charAt(n - 4) == '\r' && sb.charAt(n - 3) == '\n' && sb.charAt(n - 2) == '\r'
          && sb.charAt(n - 1) == '\n') {
        break;
      }
    }
    return sb.toString();
  }

  private static void serveFixedLength(HttpExchange exchange) throws IOException {
    byte[] body = "hello world".getBytes(StandardCharsets.UTF_8);
    exchange.sendResponseHeaders(200, body.length);
    try (OutputStream os = exchange.getResponseBody()) {
      os.write(body);
    }
  }

}
