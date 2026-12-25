package com.beeico.bixi.extras;

import com.beeico.bixi.api.AbstractBasicAuthenticator;
import com.beeico.bixi.api.HttpExchange;
import com.beeico.bixi.api.HttpHandler;
import com.beeico.bixi.api.AbstractHttpServer;
import com.beeico.bixi.api.HttpsConfigurator;
import com.beeico.bixi.api.AbstractHttpsServer;
import com.beeico.bixi.testutil.SimpleSSLContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.net.ssl.SSLContext;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.PasswordAuthentication;
import java.net.ProxySelector;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * JUnit Jupiter end-to-end coverage of the proxy paths: an HTTPS request tunneled
 * through CONNECT, plain forwarding with a POST echo, and a BasicAuth
 * challenge answered THROUGH the proxy. the raw-socket siblings
 * (ProxyForwardingTest, ConnectTunnelTest) pin the wire shape; these pin what
 * a real client experiences through the proxy.
 */
public class ProxyTunnelEndToEndTest {

  private static final String REALM = "UÿU@realm"; // non-ASCII, from the original

  private AbstractHttpServer backend;

  private AbstractHttpServer proxy;

  private AbstractHttpsServer tlsBackend;

  /**
   * the backend of the original three harnesses: 200 + "hello", echoing a
   * POST body back
   */
  private static HttpHandler helloOrEcho() {
    return (HttpExchange exchange) -> {
      exchange.sendResponseHeaders(200, 0);
      if (exchange.getRequestMethod().equals("POST")) {
        exchange.getRequestBody().transferTo(exchange.getResponseBody());
        exchange.getResponseBody().close();
      } else {
        try (var os = exchange.getResponseBody()) {
          os.write("hello".getBytes(StandardCharsets.ISO_8859_1));
        }
      }
    };
  }

  @BeforeEach
  void setUp() {
    // per-method, not per-class: each test builds the servers it needs and
    // stop(0)s them itself; the fields just give tearDown a safety net
    backend = null;
    proxy = null;
    tlsBackend = null;
  }

  @AfterEach
  void tearDown() {
    // every test closes its own servers in a finally; this is only the
    // net for a failure path that threw past it
    if (proxy != null) {
      proxy.stop(0);
    }
    if (backend != null) {
      backend.stop(0);
    }
    if (tlsBackend != null) {
      tlsBackend.stop(0);
    }
  }

  @Test
  public void testHttpsOverConnectTunnel() throws Exception {
    SSLContext sslContext = new SimpleSSLContext().get();

    tlsBackend = com.beeico.bixi.TestServers.createHttps(new InetSocketAddress("127.0.0.1", 0), 100);
    tlsBackend.setHttpsConfigurator(new HttpsConfigurator(sslContext));
    tlsBackend.createContext("/test", helloOrEcho());

    proxy = com.beeico.bixi.TestServers.create(new InetSocketAddress("127.0.0.1", 0), 100);
    proxy.createContext("/", new ProxyHandler() {

      @Override
      protected boolean authorizeConnect(HttpExchange exchange) {
        // this port exercises tunneling only; authorization is
        // ConnectDefaultDenyTest's subject
        return true;
      }

    });

    tlsBackend.start();
    proxy.start();

    // the client trusts the SimpleSSLContext CA and tunnels HTTPS through
    // the plain proxy: the CONNECT handshake, the TLS session inside the
    // tunnel, and the response all have to survive the proxy's piping
    try (HttpClient client =
        HttpClient.newBuilder().proxy(ProxySelector.of(proxy.getAddress())).sslContext(sslContext).build()) {
      HttpRequest request = HttpRequest.newBuilder()
          .uri(tlsBackend.getAddress().getHostName().equals("127.0.0.1")
              ? java.net.URI.create("https://localhost:" + tlsBackend.getAddress().getPort() + "/test")
              : java.net.URI.create(
                  "https://" + tlsBackend.getAddress().getHostName() + ":" + tlsBackend.getAddress().getPort() + "/test"))
          .build();
      HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
      assertEquals(response.statusCode(), 200);
      assertEquals(response.body(), "hello");
    } finally {
      proxy.stop(0);
      tlsBackend.stop(0);
    }
  }

  @Test
  public void testPlainForwardGetAndPostEcho() throws Exception {
    backend = com.beeico.bixi.TestServers.create(new InetSocketAddress("127.0.0.1", 0), 100);
    backend.createContext("/test", helloOrEcho());

    proxy = com.beeico.bixi.TestServers.create(new InetSocketAddress("127.0.0.1", 0), 100);
    proxy.createContext("/test", new ProxyHandler(
        new ProxyHandler.HostPort(backend.getAddress().getHostName(), backend.getAddress().getPort(), "http")));

    backend.start();
    proxy.start();

    try (HttpClient client = HttpClient.newHttpClient()) {
      java.net.URI viaProxy = java.net.URI.create("http://localhost:" + proxy.getAddress().getPort() + "/test");

      HttpResponse<String> get = client.send(HttpRequest.newBuilder(viaProxy).build(), HttpResponse.BodyHandlers.ofString());
      assertEquals(get.statusCode(), 200);
      assertEquals(get.body(), "hello");

      HttpResponse<String> post =
          client.send(HttpRequest.newBuilder(viaProxy).POST(HttpRequest.BodyPublishers.ofString("senditback")).build(),
              HttpResponse.BodyHandlers.ofString());
      assertEquals(post.statusCode(), 200);
      assertEquals(post.body(), "senditback");
    } finally {
      proxy.stop(0);
      backend.stop(0);
    }
  }

  @Test
  public void testBasicAuthChallengeAnsweredThroughProxy() throws Exception {
    backend = com.beeico.bixi.TestServers.create(new InetSocketAddress("127.0.0.1", 0), 100);
    var ctx = backend.createContext("/test", helloOrEcho());
    ctx.setAuthenticator(new ServerAuthenticator(REALM));

    proxy = com.beeico.bixi.TestServers.create(new InetSocketAddress("127.0.0.1", 0), 100);
    proxy.createContext("/test", new ProxyHandler(
        new ProxyHandler.HostPort(backend.getAddress().getHostName(), backend.getAddress().getPort(), "http")));

    backend.start();
    proxy.start();

    // the 401 challenge (with its non-ASCII realm) must pass through the
    // proxy un-mangled for the client's AbstractAuthenticator to answer it; the
    // credentials must then reach the backend intact
    try (HttpClient client = HttpClient.newBuilder().authenticator(new ClientAuthenticator()).build()) {
      java.net.URI direct = java.net.URI.create("http://localhost:" + backend.getAddress().getPort() + "/test");
      java.net.URI viaProxy = java.net.URI.create("http://localhost:" + proxy.getAddress().getPort() + "/test");

      HttpResponse<String> directGet =
          client.send(HttpRequest.newBuilder(direct).build(), HttpResponse.BodyHandlers.ofString());
      assertEquals(directGet.statusCode(), 200);
      assertEquals(directGet.body(), "hello");

      HttpResponse<String> proxiedGet =
          client.send(HttpRequest.newBuilder(viaProxy).build(), HttpResponse.BodyHandlers.ofString());
      assertEquals(proxiedGet.statusCode(), 200);
      assertEquals(proxiedGet.body(), "hello");

      HttpResponse<String> proxiedPost =
          client.send(HttpRequest.newBuilder(viaProxy).POST(HttpRequest.BodyPublishers.ofString("senditback")).build(),
              HttpResponse.BodyHandlers.ofString());
      assertEquals(proxiedPost.statusCode(), 200);
      assertEquals(proxiedPost.body(), "senditback");
    } finally {
      proxy.stop(0);
      backend.stop(0);
    }
  }

  @Test
  public void testChunkedPostBodyForwarding() throws Exception {
    backend = com.beeico.bixi.TestServers.create(new InetSocketAddress("127.0.0.1", 0), 100);
    backend.createContext("/test", helloOrEcho());
    proxy = com.beeico.bixi.TestServers.create(new InetSocketAddress("127.0.0.1", 0), 100);
    proxy.createContext("/test", new ProxyHandler(
        new ProxyHandler.HostPort(backend.getAddress().getHostName(), backend.getAddress().getPort(), "http")));

    backend.start();
    proxy.start();
    try (HttpClient client = HttpClient.newHttpClient()) {
      java.net.URI viaProxy = java.net.URI.create("http://localhost:" + proxy.getAddress().getPort() + "/test");
      HttpResponse<String> response = client.send(
          HttpRequest.newBuilder(viaProxy)
              .POST(HttpRequest.BodyPublishers
                  .ofInputStream(() -> new ByteArrayInputStream("senditback".getBytes(StandardCharsets.UTF_8))))
              .build(),
          HttpResponse.BodyHandlers.ofString());
      assertEquals(response.statusCode(), 200);
      assertEquals(response.body(), "senditback");
    } finally {
      proxy.stop(0);
      backend.stop(0);
    }
  }

  @Test
  public void testHttpsUpstreamViaProxyHandler() throws Exception {
    SSLContext sslContext = new SimpleSSLContext().get();
    tlsBackend = com.beeico.bixi.TestServers.createHttps(new InetSocketAddress("127.0.0.1", 0), 100);
    tlsBackend.setHttpsConfigurator(new HttpsConfigurator(sslContext));
    tlsBackend.createContext("/test", helloOrEcho());

    proxy = com.beeico.bixi.TestServers.create(new InetSocketAddress("127.0.0.1", 0), 100);
    String tlsHost =
        tlsBackend.getAddress().getHostName().equals("127.0.0.1") ? "localhost" : tlsBackend.getAddress().getHostName();
    proxy.createContext("/test",
        new ProxyHandler(new ProxyHandler.HostPort(tlsHost, tlsBackend.getAddress().getPort(), "https")) {

          @Override
          protected javax.net.SocketFactory sslSocketFactory() {
            return sslContext.getSocketFactory();
          }

        });

    tlsBackend.start();
    proxy.start();
    try (HttpClient client = HttpClient.newHttpClient()) {
      java.net.URI viaProxy = java.net.URI.create("http://localhost:" + proxy.getAddress().getPort() + "/test");
      HttpResponse<String> response =
          client.send(HttpRequest.newBuilder(viaProxy).build(), HttpResponse.BodyHandlers.ofString());
      assertEquals(response.statusCode(), 200);
      assertEquals(response.body(), "hello");
    } finally {
      proxy.stop(0);
      tlsBackend.stop(0);
    }
  }

  /**
   * the configured upstream host must be verified against the certificate:
   * an HTTPS upstream reached under a hostname not present in the cert SAN
   * must fail the handshake instead of silently trusting any CA-signed cert.
   */
  @Test
  public void testHttpsUpstreamHostnameMismatchIsRejected() throws Exception {
    SSLContext sslContext = new SimpleSSLContext().get();
    tlsBackend = com.beeico.bixi.TestServers.createHttps(new InetSocketAddress("127.0.0.1", 0), 100);
    tlsBackend.setHttpsConfigurator(new HttpsConfigurator(sslContext));
    tlsBackend.createContext("/test", helloOrEcho());

    proxy = com.beeico.bixi.TestServers.create(new InetSocketAddress("127.0.0.1", 0), 100);
    java.util.concurrent.atomic.AtomicBoolean dialed = new java.util.concurrent.atomic.AtomicBoolean();
    proxy.createContext("/test",
        new ProxyHandler(new ProxyHandler.HostPort("wrong.example", tlsBackend.getAddress().getPort(), "https")) {

          @Override
          protected javax.net.SocketFactory sslSocketFactory() {
            return sslContext.getSocketFactory();
          }

          @Override
          protected javax.net.SocketFactory upstreamSocketFactory() {
            // dial the real backend regardless of the configured host, so
            // only hostname verification can reject the connection
            return new javax.net.SocketFactory() {

              @Override
              public java.net.Socket createSocket() {
                return new java.net.Socket() {

                  @Override
                  public void connect(java.net.SocketAddress endpoint, int timeout) throws IOException {
                    dialed.set(true);
                    super.connect(new InetSocketAddress("127.0.0.1", ((InetSocketAddress) endpoint).getPort()), timeout);
                  }

                };
              }

              @Override
              public java.net.Socket createSocket(String host, int port) throws IOException {
                throw new IOException("not used");
              }

              @Override
              public java.net.Socket createSocket(String host, int port, java.net.InetAddress localHost, int localPort)
                  throws IOException {
                throw new IOException("not used");
              }

              @Override
              public java.net.Socket createSocket(java.net.InetAddress host, int port) throws IOException {
                throw new IOException("not used");
              }

              @Override
              public java.net.Socket createSocket(java.net.InetAddress address, int port, java.net.InetAddress localAddress,
                  int localPort) throws IOException {
                throw new IOException("not used");
              }

            };
          }

        });
    tlsBackend.start();
    proxy.start();
    try (java.net.Socket socket = new java.net.Socket("127.0.0.1", proxy.getAddress().getPort())) {
      socket.setSoTimeout(5000);
      socket.getOutputStream().write("GET /test HTTP/1.1\r\nHost: wrong.example\r\nConnection: close\r\n\r\n"
          .getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
      socket.getOutputStream().flush();
      java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
      byte[] b = new byte[512];
      int n;
      try {
        while ((n = socket.getInputStream().read(b)) != -1) {
          buf.write(b, 0, n);
        }
      } catch (java.net.SocketException resetExpected) {
        // RST on failure is fine
      }
      String response = buf.toString(java.nio.charset.StandardCharsets.ISO_8859_1);
      org.junit.jupiter.api.Assertions.assertTrue(dialed.get(),
          "the TCP dial must have happened (failure is TLS verification, not DNS)");
      org.junit.jupiter.api.Assertions.assertFalse(response.startsWith("HTTP/1.1 200"),
          "hostname mismatch must be rejected, got: " + response);
    } finally {
      proxy.stop(0);
      tlsBackend.stop(0);
    }
  }

  static class ServerAuthenticator extends AbstractBasicAuthenticator {

    ServerAuthenticator(String realm) {
      super(realm);
    }

    @Override
    public boolean checkCredentials(String username, String password) {
      return getRealm().equals(REALM) && "password".equals(password);
    }

  }

  static class ClientAuthenticator extends java.net.Authenticator {

    @Override
    public PasswordAuthentication getPasswordAuthentication() {
      if (!getRequestingPrompt().equals(REALM)) {
        // the realm crossed the proxy mangled - fail loud, not with bad
        // credentials that would just 401 again
        throw new RuntimeException("realm does not match: " + getRequestingPrompt());
      }
      return new PasswordAuthentication("username", "password".toCharArray());
    }

  }

}
