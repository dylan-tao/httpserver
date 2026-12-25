package com.beeico.bixi.http2;

import com.beeico.bixi.api.AbstractHttpServer;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * regression for the stream-buffer handoff slot (P0-4): every Http2Stream takes
 * its output buffer from the connection pool when the reader creates it and
 * returns it when the handler closes, and the fast path now stages one buffer in
 * a CAS slot instead of walking the concurrent deque. A buffer handed to two
 * streams at once would not deadlock or leak - it would silently interleave two
 * responses, so this asserts byte-exact bodies across a long rotation of streams
 * with distinct payloads (each cycle exercises one poll plus one offer) and a
 * concurrent burst on the same connection.
 */
public class H2StreamBufferHandoffTest {

  private AbstractHttpServer server;

  @BeforeEach
  public void setUp() throws IOException {
    server = com.beeico.bixi.TestServers.createH2c(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/size", exchange -> {
      String path = exchange.getRequestPath();
      int size = Integer.parseInt(path.substring("/size/".length()));
      byte[] body = new byte[size];
      Arrays.fill(body, (byte) ('A' + (size % 26)));
      exchange.sendResponseHeaders(200, body.length);
      try (var os = exchange.getResponseBody()) {
        os.write(body);
      }
    });
    server.start();
  }

  @AfterEach
  public void tearDown() {
    if (server != null) {
      server.stop(0);
    }
  }

  /** one connection, sequential streams: the slot must alternate hand and reuse */
  @Test
  public void sequentialStreamsGetTheirOwnBody() throws IOException {
    try (H2Client client = new H2Client(server.getAddress().getPort())) {
      for (int i = 0; i < 120; i++) {
        int size = 16 + ((i * 977) % 40000);
        int stream = client.sendRequest("GET", "/size/" + size, true);
        H2Client.ResponseDescriptor response = client.awaitResponse(stream);
        Assertions.assertEquals(response.status(), 200, "stream " + stream + " for size " + size);
        byte[] expected = new byte[size];
        Arrays.fill(expected, (byte) ('A' + (size % 26)));
        Assertions.assertArrayEquals(response.data(), expected,
            "stream " + stream + " body did not match its own handler (buffer aliasing)");
      }
    }
  }

  /** concurrent streams on one connection: reuse races the reader thread */
  @Test
  public void multiplexedStreamsGetTheirOwnBody() throws IOException {
    try (H2Client client = new H2Client(server.getAddress().getPort())) {
      int lanes = 24;
      int[] streams = new int[lanes];
      int[] sizes = new int[lanes];
      for (int i = 0; i < lanes; i++) {
        sizes[i] = 1024 + i * 1531;
        streams[i] = client.sendRequest("GET", "/size/" + sizes[i], true);
      }
      for (int i = 0; i < lanes; i++) {
        H2Client.ResponseDescriptor response = client.awaitResponse(streams[i]);
        Assertions.assertEquals(response.status(), 200);
        byte[] expected = new byte[sizes[i]];
        Arrays.fill(expected, (byte) ('A' + (sizes[i] % 26)));
        Assertions.assertArrayEquals(response.data(), expected, "lane " + i + " received another stream's body");
      }
    }
  }

  /** a handler that abandons its buffer mid-write must still return it cleanly */
  @Test
  public void abortedStreamDoesNotPoisonThePool() throws IOException {
    server.createContext("/abort", exchange -> {
      byte[] body = "tail".getBytes(StandardCharsets.US_ASCII);
      exchange.sendResponseHeaders(200, body.length * 4L);
      exchange.getResponseBody().write(body);
      exchange.close();
    });
    try (H2Client client = new H2Client(server.getAddress().getPort())) {
      for (int i = 0; i < 8; i++) {
        int stream = client.sendRequest("GET", "/abort", true);
        client.awaitResponse(stream, 3000);
      }
      int probe = client.sendRequest("GET", "/size/2048", true);
      H2Client.ResponseDescriptor response = client.awaitResponse(probe);
      Assertions.assertEquals(response.status(), 200);
      byte[] expected = new byte[2048];
      Arrays.fill(expected, (byte) ('A' + (2048 % 26)));
      Assertions.assertArrayEquals(response.data(), expected, "the stream after an aborted one got a corrupted buffer");
    }
  }

}
