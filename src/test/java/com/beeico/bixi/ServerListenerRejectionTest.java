package com.beeico.bixi;

import com.beeico.bixi.api.ServerBuilder;
import com.beeico.bixi.api.ServerListener;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * rejected requests never reach the filter chain but still fire the
 * requestStarted/requestCompleted pair - the event shape (method, path,
 * protocol) must match dispatched requests across ALL rejection paths:
 * h1 request-line rejects, h2 stream rejects, and the pre-request
 * connection-level 503
 */
public class ServerListenerRejectionTest {

  record Started(String method, String path, String protocol) {}

  record Completed(String method, String path, int status) {}

  static final class Recorder implements ServerListener {

    final List<Started> started = new ArrayList<>();

    final List<Completed> completed = new ArrayList<>();

    @Override
    public void requestStarted(String method, String path, String protocol) {
      started.add(new Started(method, path, protocol));
    }

    @Override
    public void requestCompleted(String method, String path, int status, long elapsedNanos) {
      completed.add(new Completed(method, path, status));
    }

  }

  /** a 404 on an unparsable-context h1 request reports method/path/protocol */
  @Test
  public void testH1RejectEvents() throws Exception {
    Recorder recorder = new Recorder();
    var server = ServerBuilder.http().port(0).listener(recorder).context("/echo", exchange -> {
      exchange.sendResponseHeaders(200, 2);
      exchange.getResponseBody().write("ok".getBytes());
      exchange.close();
    }).build();
    server.start();
    try {
      int port = server.address().getPort();
      try (Socket s = new Socket("127.0.0.1", port)) {
        s.setSoTimeout(5000);
        s.getOutputStream().write("GET /nope HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n".getBytes());
        readHead(s.getInputStream());
      }
      assertEquals(recorder.started, List.of(new Started("GET", "/nope", "HTTP/1.1")), "started events");
      assertEquals(recorder.completed, List.of(new Completed("GET", "/nope", 404)), "completed events");
    } finally {
      server.stop();
    }
  }

  /** a garbage request line cannot be split: all fields stay "-" */
  @Test
  public void testH1UnparsableRejectEvents() throws Exception {
    Recorder recorder = new Recorder();
    var server = ServerBuilder.http().port(0).listener(recorder).context("/echo", exchange -> {
      exchange.sendResponseHeaders(200, 2);
      exchange.getResponseBody().write("ok".getBytes());
      exchange.close();
    }).build();
    server.start();
    try {
      int port = server.address().getPort();
      try (Socket s = new Socket("127.0.0.1", port)) {
        s.setSoTimeout(5000);
        s.getOutputStream().write("GARBAGE\r\n\r\n".getBytes());
        readHead(s.getInputStream());
      }
      assertEquals(recorder.started, List.of(new Started("-", "-", "-")), "started events");
      assertEquals(recorder.completed, List.of(new Completed("-", "-", 400)), "completed events");
    } finally {
      server.stop();
    }
  }

  /** the connection-level 503 fires the pair with placeholder fields */
  @Test
  public void testConnectionLevel503Events() throws Exception {
    Recorder recorder = new Recorder();
    var props = new Properties();
    props.setProperty("connection.maxCount", "1");
    var server = ServerBuilder.http().config(com.beeico.bixi.api.ServerConfig.from(props)).port(0).listener(recorder)
        .context("/echo", exchange -> {
          exchange.sendResponseHeaders(200, 2);
          exchange.getResponseBody().write("ok".getBytes());
          exchange.close();
        }).build();
    server.start();
    try {
      int port = server.address().getPort();
      try (Socket hold = new Socket("127.0.0.1", port)) {
        // accept + connectionCount().incrementAndGet() run on virtual threads,
        // so the two sockets can race to be counted. wait until hold is the
        // admitted connection before opening the one that must be rejected.
        assertTrue(
            com.beeico.bixi.testutil.Await.until(5000,
                () -> ((com.beeico.bixi.ServerFacadeImpl) server).server.connectionCount().get() == 1),
            "the first connection was never admitted");
        try (Socket rejected = new Socket("127.0.0.1", port)) {
          rejected.setSoTimeout(2000);
          byte[] head = new byte[64];
          int n = rejected.getInputStream().read(head);
          assertTrue(n > 0 && new String(head, 0, n, java.nio.charset.StandardCharsets.ISO_8859_1).startsWith("HTTP/1.1 503"),
              "the over-limit connection must be answered with 503");
        }
      }
      assertEquals(recorder.started, List.of(new Started("-", "-", "-")), "started events");
      assertEquals(recorder.completed, List.of(new Completed("-", "-", 503)), "completed events");
    } finally {
      server.stop();
    }
  }

  private static void readHead(InputStream in) throws IOException {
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
  }

}
