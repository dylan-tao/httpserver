package com.beeico.bixi.websockets;

import com.beeico.bixi.api.AbstractFilter;
import com.beeico.bixi.api.HttpExchange;
import com.beeico.bixi.api.AbstractHttpServer;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

/**
 * regression guard for a null openWebSocket: the 101 is already on the
 * wire by then, so a late 500 attempt dies on the "headers already sent"
 * IOException - a user handler legitimately rejecting the handshake would
 * produce an exception through the filter chain instead of a clean
 * teardown. the exchange must close cleanly right after the 101 and a
 * recording filter must see no exception.
 */
public class WebSocketOpenNullTest {

  private AbstractHttpServer server;

  private final AtomicReference<Throwable> filterCaught = new AtomicReference<>();

  @BeforeEach
  void setUp() throws IOException {
    filterCaught.set(null);
    server = com.beeico.bixi.TestServers.create(new InetSocketAddress("127.0.0.1", 0), 0);
    var context = server.createContext("/ws", new AbstractWebSocketHandler() {

      @Override
      protected com.beeico.bixi.websockets.AbstractWebSocket openWebSocket(HttpExchange exchange) {
        // the user handler's own rejection of the handshake
        return null;
      }

    });
    // record anything escaping the handler through the chain
    context.addFilter(new AbstractFilter() {

      @Override
      public void doFilter(HttpExchange exchange, AbstractFilter.Chain chain) throws IOException {
        try {
          chain.doFilter(exchange);
        } catch (Throwable t) {
          filterCaught.compareAndSet(null, t);
          throw t;
        }
      }

      @Override
      public String description() {
        return "exception recorder";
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

  @Test
  public void testNullOpenWebSocketClosesCleanly() throws Exception {
    try (Socket socket = new Socket("127.0.0.1", server.getAddress().getPort())) {
      socket.setSoTimeout(5000);
      OutputStream out = socket.getOutputStream();
      out.write(("GET /ws HTTP/1.1\r\nHost: 127.0.0.1\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
          + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n\r\n")
              .getBytes(StandardCharsets.ISO_8859_1));
      out.flush();

      // the client sees the 101, then the tunnel ends (EOF): the
      // handshake completed, the null rejection ends it right after
      String head = readResponseHead(socket);
      Assertions.assertTrue(head.startsWith("HTTP/1.1 101"), "the 101 must be sent: " + head);
      int trailing = socket.getInputStream().read();
      Assertions.assertEquals(trailing, -1, "the connection must close after the 101");

      // the teardown must be clean: no exception may escape to filters
      Assertions.assertNull(filterCaught.get(),
          "a null openWebSocket must not throw through the chain, caught: " + filterCaught.get());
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
