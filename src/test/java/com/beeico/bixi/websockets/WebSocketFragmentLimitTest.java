package com.beeico.bixi.websockets;

import com.beeico.bixi.api.HttpExchange;
import com.beeico.bixi.api.AbstractHttpServer;
import com.beeico.bixi.api.ServerConfig;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * regression guard for the websocket fragment-count cap: the byte cap
 * alone bounds the aggregated payload but not the object count - a 1-byte
 * x 4M-fragment flood stays under the 4MB byte cap while retaining ~330MB
 * of frame objects on a single connection. the count cap is DERIVED from
 * the message cap (maxFragments(config): messageSize /64B, floored 1024) - a
 * flat count limit either misses object floods or rejects legitimate
 * fine-grained fragmenting (a 4MB message in 2KB fragments is 2048
 * frames). the client is a raw socket with hand-built masked frames (the
 * JDK client's partial-send semantics made the flood unobservable); the
 * close code is asserted server-side via onClose, the same contract
 * WebSocketFrameValidationTest pins for the error-path close (which sends
 * no Close frame on the wire).
 * <p>Every fixture carries the {@link ServerConfig} its server was built from and derives its cap
 * from that same object, so the number the test floods past is the number the connection enforces -
 * not whichever server happened to start first and populate a process-wide snapshot.
 */
public class WebSocketFragmentLimitTest {

  /** one running server, the config it runs, and what its close path reported */
  private static final class Fixture {

    private final AbstractHttpServer server;

    private final ServerConfig config;

    private final AtomicReference<String> closeInfo = new AtomicReference<>();

    private final CountDownLatch closed = new CountDownLatch(1);

    private Fixture(String maxMessageSize) throws IOException {
      Properties props = new Properties();
      // the registry refuses a message cap below one frame, so the frame cap moves with it
      props.setProperty("webSocket.maxFrameSize", "1kb");
      props.setProperty("webSocket.maxMessageSize", maxMessageSize);
      config = ServerConfig.from(props);
      server = com.beeico.bixi.TestServers.create(new InetSocketAddress("127.0.0.1", 0), 0, props);
      server.createContext("/ws", new AbstractWebSocketHandler() {

        @Override
        protected AbstractWebSocket openWebSocket(HttpExchange exchange) {
          return new AbstractWebSocket(exchange) {

            @Override
            protected void onOpen() {
              // no-op
            }

            @Override
            protected void onClose(CloseCode code, String reason, boolean initiatedByRemote) {
              closeInfo.set("code=" + code + ", reason=" + reason + ", remote=" + initiatedByRemote);
              closed.countDown();
            }

            @Override
            protected void onMessage(WebSocketFrame message) { /* no-op callback */ }

          };
        }

      });
      server.start();
    }

    /** the fragment cap this server enforces, read from its own config */
    int cap() {
      return AbstractWebSocket.maxFragments(config);
    }

    /** an upgraded, hand-framed client against this server */
    Socket connect() throws IOException {
      Socket socket = new Socket("127.0.0.1", server.getAddress().getPort());
      socket.setSoTimeout(5000);
      OutputStream out = socket.getOutputStream();
      out.write(("GET /ws HTTP/1.1\r\nHost: 127.0.0.1\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
          + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n\r\n")
              .getBytes(StandardCharsets.ISO_8859_1));
      out.flush();
      Assertions.assertTrue(readResponseHead(socket).startsWith("HTTP/1.1 101"), "the websocket handshake must succeed");
      return socket;
    }

    /**
     * send {@code frames} one-byte fragments: a Text opener plus continuations, none of them FIN, so
     * every one counts against the cap. EXACTLY the number that trips it and nothing more - fragments
     * still unread in the server's receive buffer when it closes turn the close into an RST, which the
     * read below could not tell apart from the intended end of connection.
     */
    void flood(Socket socket, int frames) throws IOException {
      byte[] key = {1, 2, 3, 4};
      byte[] payload = {'x'};
      OutputStream out = socket.getOutputStream();
      WebSocketFrame first = new WebSocketFrame(OpCode.TEXT, false, payload);
      first.setMaskingKey(key);
      first.write(out);
      for (int i = 1; i < frames; i++) {
        WebSocketFrame fragment = new WebSocketFrame(OpCode.CONTINUATION, false, payload);
        fragment.setMaskingKey(key);
        fragment.write(out);
      }
      out.flush();
    }

    void stop() {
      server.stop(0);
    }

  }

  private Fixture tight;

  private Fixture generous;

  @AfterEach
  void tearDown() {
    if (tight != null) {
      tight.stop();
    }
    if (generous != null) {
      generous.stop();
    }
    tight = null;
    generous = null;
  }

  @Test
  public void testFragmentFloodClosesWith1009() throws Exception {
    tight = new Fixture("128kb");
    try (Socket socket = tight.connect()) {
      tight.flood(socket, tight.cap() + 1);

      // RFC 6455 5.5.1: the error path must put a Close frame (1009) on the
      // wire before ending the connection
      boolean sawClose = false;
      try {
        WebSocketFrame frame = WebSocketFrame.read(socket.getInputStream());
        sawClose = frame.getOpCode() == OpCode.CLOSE;
        if (sawClose) {
          try {
            WebSocketFrame.read(socket.getInputStream());
            Assertions.fail("the connection must end after the Close frame");
          } catch (java.io.EOFException | java.net.SocketException expected) {
            // the server closed
          }
        }
      } catch (java.io.EOFException | java.net.SocketException expected) {
        // no Close frame was sent
      }
      Assertions.assertTrue(sawClose, "a protocol error must send a Close frame before closing");
      Assertions.assertTrue(tight.closed.await(5, TimeUnit.SECONDS),
          "the fragment flood must close the connection instead of accumulating frames");
      Assertions.assertTrue(String.valueOf(tight.closeInfo.get()).contains("code=MESSAGE_TOO_BIG"),
          "the fragment-count cap must close with MESSAGE_TOO_BIG, got: " + tight.closeInfo.get());
    }
  }

  /**
   * the cap comes from the server the connection belongs to: a flood sized against one message cap
   * is legal traffic for a looser server, and a per-process snapshot would have made whichever server
   * started first decide both answers.
   */
  @Test
  public void eachServerEnforcesItsOwnFragmentCap() throws Exception {
    tight = new Fixture("128kb");
    generous = new Fixture("4mb");
    Assertions.assertTrue(generous.cap() > tight.cap(),
        "a 4mb message cap must allow more fragments than a 128kb one, saw " + generous.cap() + " vs " + tight.cap());

    try (Socket loose = generous.connect()) {
      generous.flood(loose, tight.cap() + 1);
      Assertions.assertFalse(generous.closed.await(500, TimeUnit.MILLISECONDS),
          "the same flood is legitimate fragmentation for the server with the wider message cap");
      // still open: nothing to read, and the socket has not been torn down
      loose.setSoTimeout(1500);
      boolean quiet = false;
      try {
        WebSocketFrame.read(loose.getInputStream());
      } catch (java.net.SocketTimeoutException noneArrived) {
        quiet = true;
      }
      Assertions.assertTrue(quiet, "the generous server must keep a connection its own cap allows");
    }

    try (Socket strict = tight.connect()) {
      tight.flood(strict, tight.cap() + 1);
      Assertions.assertTrue(tight.closed.await(5, TimeUnit.SECONDS),
          "the tight server must still cut off what it alone has no room for");
    }
  }

  private static String readResponseHead(Socket socket) throws IOException {
    ByteArrayOutputStream bos = new ByteArrayOutputStream();
    byte[] buf = new byte[1024];
    while (true) {
      int n = socket.getInputStream().read(buf);
      if (n < 0) {
        throw new IOException("EOF while reading the handshake response");
      }
      bos.write(buf, 0, n);
      String s = bos.toString(StandardCharsets.ISO_8859_1);
      if (s.contains("\r\n\r\n")) {
        return s;
      }
    }
  }

}
