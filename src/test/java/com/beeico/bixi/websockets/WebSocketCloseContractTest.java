package com.beeico.bixi.websockets;

import com.beeico.bixi.TestServers;
import com.beeico.bixi.api.HttpExchange;
import com.beeico.bixi.api.AbstractHttpServer;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Close-code contract on the wire and in onClose: reserved/illegal peer close
 * codes are answered with 1002 and reported as PROTOCOL_ERROR (never echoed);
 * a locally initiated close keeps its own code and reason exactly once.
 */
public class WebSocketCloseContractTest {

  private AbstractHttpServer server;

  private final AtomicReference<AbstractWebSocket> lastSocket = new AtomicReference<>();

  private final List<String> reports = new CopyOnWriteArrayList<>();

  @BeforeEach
  void setUp() throws IOException {
    server = TestServers.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/ws", new AbstractWebSocketHandler() {

      @Override
      protected AbstractWebSocket openWebSocket(HttpExchange exchange) {
        return new AbstractWebSocket(exchange) {

          @Override
          protected void onOpen() {
            lastSocket.set(this);
          }

          @Override
          protected void onClose(CloseCode code, String reason, boolean initiatedByRemote) {
            reports.add("code=" + code + ", reason=" + reason + ", remote=" + initiatedByRemote);
          }

          @Override
          protected void onMessage(WebSocketFrame message) { /* no-op callback */ }

        };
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
  public void reservedPeerCloseCodesAnswer1002AndReportProtocolError() throws Exception {
    for (int illegal : new int[] {1004, 1005, 1006, 1015, 2000}) {
      reports.clear();
      try (Socket socket = handshake()) {
        OutputStream out = socket.getOutputStream();
        WebSocketFrame close = new WebSocketFrame(OpCode.CLOSE, true, new byte[] {(byte) (illegal >> 8), (byte) illegal});
        close.setMaskingKey(new byte[] {1, 2, 3, 4});
        close.write(out);
        WebSocketFrame reply = WebSocketFrame.read(socket.getInputStream());
        Assertions.assertEquals(reply.getOpCode(), OpCode.CLOSE, "reply to close code " + illegal + " must be Close");
        Assertions.assertEquals(new CloseFrame(reply).getCloseCode(), CloseCode.PROTOCOL_ERROR,
            "close code " + illegal + " must be answered with 1002");
        String report = awaitReport();
        Assertions.assertTrue(report.contains("code=PROTOCOL_ERROR"),
            "onClose must report PROTOCOL_ERROR for illegal code " + illegal + ", got: " + report);
        Assertions.assertEquals(reports.size(), 1, "onClose must fire exactly once");
      }
    }
  }

  @Test
  public void localCloseKeepsItsOwnCodeAndReason() throws Exception {
    try (Socket socket = handshake()) {
      AbstractWebSocket ws = awaitSocket();
      ws.close(CloseCode.NORMAL_CLOSURE, "bye");
      WebSocketFrame close = WebSocketFrame.read(socket.getInputStream());
      Assertions.assertEquals(close.getOpCode(), OpCode.CLOSE);
      CloseFrame frame = new CloseFrame(close);
      Assertions.assertEquals(frame.getCloseCode(), CloseCode.NORMAL_CLOSURE);
      Assertions.assertEquals(frame.getCloseReason(), "bye");
      // echo the close so the handshake completes
      WebSocketFrame echo = new WebSocketFrame(OpCode.CLOSE, true, new byte[] {0x03, (byte) 0xE8});
      echo.setMaskingKey(new byte[] {1, 2, 3, 4});
      echo.write(socket.getOutputStream());
      String report = awaitReport();
      Assertions.assertTrue(
          report.contains("code=NORMAL_CLOSURE") && report.contains("reason=bye") && report.contains("remote=false"),
          "local close must be reported as initiated locally, got: " + report);
      Assertions.assertEquals(reports.size(), 1, "onClose must fire exactly once");
    }
  }

  private Socket handshake() throws IOException {
    Socket socket = new Socket("127.0.0.1", server.getAddress().getPort());
    socket.setSoTimeout(5000);
    OutputStream out = socket.getOutputStream();
    out.write(("GET /ws HTTP/1.1\r\nHost: 127.0.0.1\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
        + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n\r\n")
            .getBytes(StandardCharsets.ISO_8859_1));
    out.flush();
    InputStream in = socket.getInputStream();
    int state = 0;
    int b;
    while ((b = in.read()) != -1) {
      state = (b == '\r' || b == '\n') ? state + 1 : 0;
      if (state == 4) {
        break;
      }
    }
    return socket;
  }

  private AbstractWebSocket awaitSocket() throws InterruptedException {
    long deadline = System.currentTimeMillis() + 5000;
    while (lastSocket.get() == null && System.currentTimeMillis() < deadline) {
      Thread.sleep(10);
    }
    Assertions.assertNotNull(lastSocket.get(), "websocket handler did not open");
    return lastSocket.get();
  }

  private String awaitReport() throws InterruptedException {
    long deadline = System.currentTimeMillis() + 5000;
    while (reports.isEmpty() && System.currentTimeMillis() < deadline) {
      Thread.sleep(10);
    }
    Assertions.assertFalse(reports.isEmpty(), "onClose was not reported");
    return reports.getFirst();
  }

}
