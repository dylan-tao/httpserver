package com.beeico.bixi;

import com.beeico.bixi.api.HttpExchange;
import com.beeico.bixi.api.ServerBuilder;
import com.beeico.bixi.api.ServerLifecycle;
import org.opentest4j.TestAbortedException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.System.Logger;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * an ephemeral wildcard bind can silently own nothing. macOS and the BSDs let a
 * dual-stack IPv6 wildcard bind take a port number that another process already
 * listens on at 127.0.0.1, and the more specific IPv4 binding is what answers -
 * bind() succeeds, the server accepts nothing, and nothing reports it. The
 * resident listeners sitting in the ephemeral range are IDE and agent backends,
 * so a suite that starts hundreds of port-0 servers hits it within minutes
 */
public class LoopbackOwnershipTest {

  private static final Logger LOG = System.getLogger("com.beeico.bixi");

  private ServerLifecycle server;

  @AfterEach
  void tearDown() {
    if (server != null) {
      server.stop();
      server = null;
    }
  }

  /**
   * the shadow, rebuilt inside one JVM: a loopback listener and a wildcard bind
   * sharing a port number. The probe has to tell the two cases apart, or the
   * guard that retries onto a different port is guessing
   */
  @Test
  public void probeSeparatesItsOwnPortFromAShadowedOne() throws IOException {
    try (ServerSocket wildcard = new ServerSocket()) {
      wildcard.bind(new InetSocketAddress(0));
      int port = wildcard.getLocalPort();
      if (!ServerImpl.loopbackIsUnclaimed(port)) {
        throw new TestAbortedException("this stack folds IPv4 into the wildcard bind, so there is no shadow to detect");
      }
      try (ServerSocket shadow = new ServerSocket()) {
        shadow.bind(new InetSocketAddress("127.0.0.1", port));
        assertFalse(ServerImpl.loopbackIsUnclaimed(port), "a loopback listener on our own port must read as shadowed");
      }
      assertTrue(ServerImpl.loopbackIsUnclaimed(port), "the port must read as ours again once the shadow closes");
    }
  }

  /**
   * every port the bind helper hands back must be usable from the loopback
   * address, which is precisely what a shadowed bind is not
   */
  @Test
  public void ephemeralBindsNeverComeBackShadowed() throws IOException {
    try (ServerSocket deferred = ServerImpl.openListeningSocket(null, 0, LOG)) {
      assertFalse(deferred.isBound(), "a null address must stay unbound for a deferred bind");
    }
    for (int i = 0; i < 25; i++) {
      try (ServerSocket bound = ServerImpl.openListeningSocket(new InetSocketAddress(0), 0, LOG)) {
        int port = bound.getLocalPort();
        assertTrue(port > 0, "iteration " + i + " came back with no port assigned");
        if (ServerImpl.shadowProbeValid()) {
          assertTrue(ServerImpl.loopbackIsUnclaimed(port),
              "iteration " + i + " kept port " + port + " while another listener shared it");
        }
      }
    }
  }

  /**
   * a caller that names a port keeps it even when the loopback address is
   * shared, because there is no other port to move to - the guard only warns
   */
  @Test
  public void namedPortIsKeptEvenWhenLoopbackIsShared() throws IOException {
    try (ServerSocket shadow = new ServerSocket()) {
      shadow.bind(new InetSocketAddress("127.0.0.1", 0));
      int port = shadow.getLocalPort();
      server = ServerBuilder.http().port(port).context("/ping", LoopbackOwnershipTest::pong).build();
      server.start();
      assertEquals(server.address().getPort(), port, "a named port must never be moved");
    }
  }

  /** the property that silently broke: a port-0 server answers on 127.0.0.1 */
  @Test
  public void ephemeralServerAnswersOnTheLoopbackAddress() throws IOException {
    server = ServerBuilder.http().port(0).context("/ping", LoopbackOwnershipTest::pong).build();
    server.start();
    int port = server.address().getPort();
    // a foreign listener answers too, so the whole exchange has to be checked
    // and not just the ability to connect
    try (Socket socket = new Socket()) {
      socket.connect(new InetSocketAddress("127.0.0.1", port), 5000);
      socket.setSoTimeout(5000);
      socket.getOutputStream().write("GET /ping HTTP/1.1\r\nHost: own.test\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
      socket.getOutputStream().flush();
      InputStream in = socket.getInputStream();
      String head = readHead(in);
      assertTrue(head.startsWith("HTTP/1.1 200"), "the answer on 127.0.0.1:" + port + " was not ours: " + head);
      assertTrue(head.toLowerCase(java.util.Locale.ROOT).contains("content-length: 4"), "wrong declared length: " + head);
      assertEquals(readBody(in, 4), "pong", "the body must come from this server too");
    }
  }

  private static void pong(HttpExchange ex) throws IOException {
    ex.sendResponseHeaders(200, 4);
    try (OutputStream os = ex.getResponseBody()) {
      os.write("pong".getBytes(StandardCharsets.UTF_8));
    }
  }

  private static String readHead(InputStream in) throws IOException {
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

  /**
   * a response can arrive in pieces, so a single read would make this test its
   * own flake
   */
  private static String readBody(InputStream in, int count) throws IOException {
    byte[] buf = new byte[count];
    int read = 0;
    while (read < count) {
      int r = in.read(buf, read, count - read);
      assertTrue(r > 0, "the connection closed after " + read + " of " + count + " body bytes");
      read += r;
    }
    return new String(buf, StandardCharsets.UTF_8);
  }

}
