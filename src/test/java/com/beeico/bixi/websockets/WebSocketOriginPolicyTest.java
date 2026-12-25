package com.beeico.bixi.websockets;

import com.beeico.bixi.api.HttpExchange;
import com.beeico.bixi.api.ServerBuilder;
import com.beeico.bixi.api.ServerConfig;
import com.beeico.bixi.api.ServerLifecycle;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Properties;

/**
 * A websocket handshake is a cross-origin request a browser never blocks: the
 * same-origin policy stops reading the RESPONSE of a fetch, but RFC 6455 4.1.3
 * deliberately lets any page open a socket, and the endpoint then rides the
 * victim's cookies. Without an Origin policy (RFC 6455 10.2) every cookie-authed
 * websocket is reachable from anywhere on the internet.
 */
public class WebSocketOriginPolicyTest {

  private ServerLifecycle server;

  @AfterEach
  void tearDown() {
    if (server != null) {
      server.close();
    }
  }

  private void start(Properties props) throws IOException {
    ServerBuilder builder = ServerBuilder.http().port(0).context("/ws", new AbstractWebSocketHandler() {

      @Override
      protected AbstractWebSocket openWebSocket(HttpExchange exchange) {
        return new AbstractWebSocket(exchange) {

          @Override
          protected void onClose(CloseCode code, String reason, boolean initiatedByRemote) { /* no-op callback */ }

          @Override
          protected void onMessage(WebSocketFrame message) { /* no-op callback */ }

        };
      }

    });
    server = props == null ? builder.build() : builder.config(ServerConfig.from(props)).build();
    server.start();
  }

  /** {@code null} origin sends no Origin header at all, as a non-browser client would */
  private String handshake(String origin) throws IOException {
    StringBuilder request = new StringBuilder("GET /ws HTTP/1.1\r\n" + "Host: 127.0.0.1\r\n" + "Upgrade: websocket\r\n"
        + "Connection: Upgrade\r\n" + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n" + "Sec-WebSocket-Version: 13\r\n");
    if (origin != null) {
      request.append("Origin: ").append(origin).append("\r\n");
    }
    try (Socket socket = new Socket("127.0.0.1", server.address().getPort())) {
      socket.setSoTimeout(5000);
      OutputStream out = socket.getOutputStream();
      out.write((request + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
      out.flush();
      ByteArrayOutputStream bos = new ByteArrayOutputStream();
      byte[] buf = new byte[1024];
      int n;
      while ((n = socket.getInputStream().read(buf)) > 0) {
        bos.write(buf, 0, n);
        if (bos.toString(StandardCharsets.ISO_8859_1).contains("\r\n\r\n")) {
          break;
        }
      }
      return bos.toString(StandardCharsets.ISO_8859_1);
    }
  }

  private static void assertUpgraded(String head) {
    Assertions.assertTrue(head.startsWith("HTTP/1.1 101"), "expected an upgrade, got: " + head);
  }

  private static void assertRefused(String head) {
    String lowered = head.toLowerCase(java.util.Locale.ROOT);
    Assertions.assertTrue(head.startsWith("HTTP/1.1 403"), "expected 403, got: " + head);
    Assertions.assertFalse(lowered.contains("sec-websocket-accept"),
        "a refused handshake must not echo an accept key: " + head);
    Assertions.assertFalse(lowered.contains("upgrade: websocket"), "a refused handshake must not declare an upgrade: " + head);
  }

  /** with no list configured the endpoint keeps answering every origin */
  @Test
  public void noPolicyKeepsAcceptingAnyOrigin() throws Exception {
    start(null);
    assertUpgraded(handshake("https://evil.example"));
  }

  @Test
  public void listedOriginUpgrades() throws Exception {
    Properties props = new Properties();
    props.setProperty("webSocket.allowedOrigins", "https://ok.example,https://also-ok.example");
    props.setProperty("webSocket.originPolicy", "requireMatchOrMissing");
    start(props);
    assertUpgraded(handshake("https://ok.example"));
  }

  @Test
  public void unlistedOriginIsRefused() throws Exception {
    Properties props = new Properties();
    props.setProperty("webSocket.allowedOrigins", "https://ok.example");
    props.setProperty("webSocket.originPolicy", "requireMatchOrMissing");
    start(props);
    assertRefused(handshake("https://evil.example"));
  }

  /** an authoritative origin is case-insensitive in scheme and host (RFC 6454) */
  @Test
  public void originComparisonFoldsCase() throws Exception {
    Properties props = new Properties();
    props.setProperty("webSocket.allowedOrigins", "HTTPS://OK.Example");
    props.setProperty("webSocket.originPolicy", "requireMatchOrMissing");
    start(props);
    assertUpgraded(handshake("https://ok.EXAMPLE"));
  }

  /** a missing Origin is a non-browser client, which requireMatchOrMissing admits */
  @Test
  public void missingOriginIsAllowedByDefault() throws Exception {
    Properties props = new Properties();
    props.setProperty("webSocket.allowedOrigins", "https://ok.example");
    props.setProperty("webSocket.originPolicy", "requireMatchOrMissing");
    start(props);
    assertUpgraded(handshake(null));
  }

  @Test
  public void missingOriginCanBeRefused() throws Exception {
    Properties props = new Properties();
    props.setProperty("webSocket.allowedOrigins", "https://ok.example");
    props.setProperty("webSocket.originPolicy", "requireMatch");
    start(props);
    assertRefused(handshake(null));
    assertUpgraded(handshake("https://ok.example"));
  }

  /** "*" still requires the header when the policy is plain requireMatch */
  @Test
  public void wildcardAcceptsAnyPresentOrigin() throws Exception {
    Properties props = new Properties();
    props.setProperty("webSocket.allowedOrigins", "*");
    props.setProperty("webSocket.originPolicy", "requireMatch");
    start(props);
    assertUpgraded(handshake("https://anything.example"));
    assertRefused(handshake(null));
  }

  /** the policy is per-server: a second server on the same JVM keeps accepting */
  @Test
  public void policyIsPerServerNotProcessWide() throws Exception {
    Properties props = new Properties();
    props.setProperty("webSocket.allowedOrigins", "https://ok.example");
    props.setProperty("webSocket.originPolicy", "requireMatchOrMissing");
    start(props);
    assertRefused(handshake("https://evil.example"));
    ServerLifecycle restricted = server;
    start(null);
    try {
      assertUpgraded(handshake("https://evil.example"));
    } finally {
      restricted.close();
    }
  }

}
