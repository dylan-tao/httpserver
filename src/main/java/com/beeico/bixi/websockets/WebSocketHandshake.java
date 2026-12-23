package com.beeico.bixi.websockets;

import com.beeico.bixi.api.HttpExchange;

import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;

/**
 * Constants and helpers for the RFC 6455 opening handshake.
 */
public final class WebSocketHandshake {

  private WebSocketHandshake() {}

  /**
   * Request header carrying the {@code Upgrade} token.
   */
  public static final String HEADER_UPGRADE = "Upgrade";

  /**
   * Expected {@code Upgrade} token for WebSocket upgrades.
   */
  public static final String HEADER_UPGRADE_VALUE = "websocket";

  /**
   * Request and response header carrying the {@code Connection} tokens.
   */
  public static final String HEADER_CONNECTION = "Connection";

  /**
   * Expected {@code Connection} token for WebSocket upgrades.
   */
  public static final String HEADER_CONNECTION_VALUE = "Upgrade";

  /**
   * Request header carrying the WebSocket protocol version.
   */
  public static final String HEADER_WEBSOCKET_VERSION = "sec-websocket-version";

  /**
   * WebSocket protocol version implemented by this library.
   */
  public static final String HEADER_WEBSOCKET_VERSION_VALUE = "13";

  /**
   * Request header carrying the client key.
   */
  public static final String HEADER_WEBSOCKET_KEY = "sec-websocket-key";

  /**
   * Response header carrying the derived accept key.
   */
  public static final String HEADER_WEBSOCKET_ACCEPT = "sec-websocket-accept";

  /**
   * Request and response header carrying subprotocol names.
   */
  public static final String HEADER_WEBSOCKET_PROTOCOL = "sec-websocket-protocol";

  /**
   * precomputed HeaderMap-normalized forms: the lowercase constants above
   * would allocate a new String on every getFirst/add/containsKey call
   */
  public static final String NORM_VERSION = "Sec-websocket-version";

  /**
   * Pre-normalized form of {@link #HEADER_WEBSOCKET_KEY} for {@link com.beeico.bixi.api.HeaderMap}.
   */
  public static final String NORM_KEY = "Sec-websocket-key";

  /**
   * Pre-normalized form of {@link #HEADER_WEBSOCKET_ACCEPT} for {@link com.beeico.bixi.api.HeaderMap}.
   */
  public static final String NORM_ACCEPT = "Sec-websocket-accept";

  /**
   * Pre-normalized form of {@link #HEADER_WEBSOCKET_PROTOCOL} for {@link com.beeico.bixi.api.HeaderMap}.
   */
  public static final String NORM_PROTOCOL = "Sec-websocket-protocol";

  /**
   * Pre-normalized form of the {@code Origin} header.
   */
  public static final String NORM_ORIGIN = "Origin";

  private final static String WEBSOCKET_KEY_MAGIC = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";

  private static String encodeBase64(byte[] buf) {
    return Base64.getEncoder().encodeToString(buf);
  }

  /**
   * Computes the {@code Sec-WebSocket-Accept} value for a client key.
   * @param key the {@code Sec-WebSocket-Key} header value
   * @return the Base64 accept value
   * @throws java.security.NoSuchAlgorithmException if SHA-1 is unavailable
   */
  public static String makeAcceptKey(String key) throws NoSuchAlgorithmException {
    MessageDigest md = MessageDigest.getInstance("SHA-1");
    String text = key + WebSocketHandshake.WEBSOCKET_KEY_MAGIC;
    // the key and magic are ASCII; hashing the char count instead of the
    // byte count truncates the input when non-ASCII characters appear
    md.update(text.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
    byte[] sha1hash = md.digest();
    return encodeBase64(sha1hash);
  }

  private static final String CONTENT_TYPE = "Content-type";

  /**
   * Sends a plain-text handshake error response and flushes it.
   * @param exchange the exchange to write to
   * @param code HTTP status code
   * @param reason plain-text reason body
   * @throws java.io.IOException if writing fails
   */
  public static void sendResponseHeaders(HttpExchange exchange, int code, String reason) throws IOException {
    var bytes = reason.getBytes(java.nio.charset.StandardCharsets.UTF_8);
    // the content type describes the RESPONSE, not the request
    exchange.getResponseHeaders().set(CONTENT_TYPE, "text/plain");
    exchange.sendResponseHeaders(code, bytes.length);
    // closing the response stream flushes it: the handshake error must
    // actually reach the client. do NOT close the request stream here -
    // for upgrade requests it is the raw socket stream, and closing it
    // kills the socket before the response is flushed
    try (var os = exchange.getResponseBody()) {
      os.write(bytes);
    }
  }

}
