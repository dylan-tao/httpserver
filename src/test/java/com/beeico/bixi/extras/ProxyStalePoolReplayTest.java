package com.beeico.bixi.extras;

import com.beeico.bixi.api.AbstractHttpServer;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

/**
 * A pooled upstream socket the far end has already closed must be discarded
 * and the idempotent request replayed. The replay only catches EOFException,
 * while the status-line reader threw a plain IOException, so the branch was
 * unreachable and a perfectly retryable GET failed.
 */
public class ProxyStalePoolReplayTest {

  private AbstractHttpServer front;

  private ServerSocket upstream;

  private Socket served;

  @BeforeEach
  void setUp() throws IOException {
    upstream = new ServerSocket(0, 16, InetAddress.getLoopbackAddress());
    front = com.beeico.bixi.TestServers.create(new InetSocketAddress("127.0.0.1", 0), 0);
    front.createContext("/", new ProxyHandler(new ProxyHandler.HostPort("127.0.0.1", upstream.getLocalPort(), "http")));
    front.start();
  }

  @AfterEach
  void tearDown() throws IOException {
    if (front != null) {
      front.stop(0);
    }
    if (served != null) {
      served.close();
    }
    upstream.close();
  }

  /** accept one upstream connection, answer it, and leave it open (so the proxy pools it) */
  private void answerOnce(String body) throws IOException {
    Socket peer = upstream.accept();
    drainRequest(peer.getInputStream());
    OutputStream out = peer.getOutputStream();
    out.write(
        ("HTTP/1.1 200 OK\r\nContent-Length: " + body.length() + "\r\n\r\n" + body).getBytes(StandardCharsets.ISO_8859_1));
    out.flush();
    served = peer;
  }

  private static void drainRequest(InputStream in) throws IOException {
    ByteArrayOutputStream head = new ByteArrayOutputStream();
    int b;
    while ((b = in.read()) >= 0) {
      head.write(b);
      // the request head ends at the blank line: CRLFCRLF
      if (head.toString(StandardCharsets.ISO_8859_1).endsWith("\r\n\r\n")) {
        return;
      }
    }
  }

  private String proxyGet() throws IOException {
    try (Socket socket = new Socket("127.0.0.1", front.getAddress().getPort())) {
      socket.setSoTimeout(8000);
      OutputStream out = socket.getOutputStream();
      // Connection: close so the read below ends at EOF instead of waiting on
      // a keep-alive connection
      out.write("GET /x HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
      out.flush();
      ByteArrayOutputStream all = new ByteArrayOutputStream();
      byte[] buf = new byte[4096];
      int n;
      while ((n = socket.getInputStream().read(buf)) > 0) {
        all.write(buf, 0, n);
      }
      return all.toString(StandardCharsets.ISO_8859_1);
    }
  }

  @Test
  public void stalePooledUpstreamIsReplayedOnce() throws Exception {
    Thread first = new Thread(() -> {
      try {
        answerOnce("one");
      } catch (IOException ignored) { /* best-effort close; failure is not actionable */ }
    });
    first.start();
    String response = proxyGet();
    Assertions.assertTrue(response.startsWith("HTTP/1.1 200"), response);
    Assertions.assertTrue(response.endsWith("one"));
    first.join(5000);

    // the upstream finishes its side of the keep-alive connection: the proxy
    // still holds the socket in its pool
    served.shutdownOutput();

    Thread second = new Thread(() -> {
      try {
        answerOnce("two");
      } catch (IOException ignored) { /* best-effort close; failure is not actionable */ }
    });
    second.start();
    String replayed = proxyGet();
    second.join(5000);
    Assertions.assertTrue(replayed.startsWith("HTTP/1.1 200"), "the retryable GET must be replayed, got: " + replayed);
    Assertions.assertTrue(replayed.endsWith("two"), replayed);
  }

  /**
   * an upstream whose body is LONGER than its Content-Length leaves the
   * surplus queued on the socket: pooling that socket hands the leftovers to
   * the next request as its response. the framing break must discard the
   * connection instead
   */
  @Test
  public void testOversizedUpstreamBodyIsNotPooled() throws Exception {
    Thread first = new Thread(() -> {
      try {
        Socket peer = upstream.accept();
        drainRequest(peer.getInputStream());
        served = peer;
        peer.getOutputStream()
            .write(("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nhiEXTRA").getBytes(StandardCharsets.ISO_8859_1));
        peer.getOutputStream().flush();
      } catch (IOException ignored) { /* best-effort close; failure is not actionable */ }
    });
    first.start();
    String response = proxyGet();
    first.join(5000);
    Assertions.assertTrue(response.startsWith("HTTP/1.1 200"), response);
    Assertions.assertTrue(response.endsWith("hi"), "the client gets exactly the declared body: " + response);

    // if the broken socket were pooled, this answer would never be reached
    // (the proxy would read "EXTRA" as the response) and this accept would
    // hang until the test times out
    Thread second = new Thread(() -> {
      try {
        answerOnce("two");
      } catch (IOException ignored) { /* best-effort close; failure is not actionable */ }
    });
    second.start();
    String next = proxyGet();
    second.join(5000);
    Assertions.assertTrue(next.startsWith("HTTP/1.1 200") && next.endsWith("two"),
        "the surplus bytes must not poison the next response, got: " + next);
  }

}
