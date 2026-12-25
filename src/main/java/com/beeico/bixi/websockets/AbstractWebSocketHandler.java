package com.beeico.bixi.websockets;

import com.beeico.bixi.HttpStatusCode;
import com.beeico.bixi.api.HeaderMap;
import com.beeico.bixi.api.HttpExchange;
import com.beeico.bixi.api.HttpHandler;

import java.io.IOException;
import java.security.NoSuchAlgorithmException;

/**
 * Serves a AbstractWebSocket endpoint: validates the upgrade handshake and then runs the socket created by {@link #openWebSocket(HttpExchange)}.
 */
public abstract class AbstractWebSocketHandler implements HttpHandler {

  /** Creates a handler for subclassing. */
  protected AbstractWebSocketHandler() { /* no-op */ }

  @Override
  public void handle(final HttpExchange exchange) throws IOException {
    final HeaderMap headers = exchange.getRequestHeaders();

    if (rejectInvalidHandshake(exchange, headers)) {
      return;
    }

    final String wsKey = headers.getFirstNormalized(WebSocketHandshake.NORM_KEY);
    try {
      exchange.getResponseHeaders().addNormalized(WebSocketHandshake.NORM_ACCEPT, WebSocketHandshake.makeAcceptKey(wsKey));
    } catch (NoSuchAlgorithmException e) {
      WebSocketHandshake.sendResponseHeaders(exchange, HttpStatusCode.HTTP_INTERNAL_ERROR,
          "The SHA-1 Algorithm required for websockets is not available on the server.");
      return;
    }

    // only echo a sub protocol this handler actually supports; echoing an
    // unsupported one would make the client believe it was negotiated
    final String requestedProtocol = headers.getFirstNormalized(WebSocketHandshake.NORM_PROTOCOL);
    if (requestedProtocol != null) {
      for (final String candidate : requestedProtocol.split(",")) {
        final String accepted = supportsProtocol(candidate.trim());
        if (accepted != null) {
          exchange.getResponseHeaders().addNormalized(WebSocketHandshake.NORM_PROTOCOL, accepted);
          break;
        }
      }
    }

    exchange.getResponseHeaders().add(WebSocketHandshake.HEADER_UPGRADE, WebSocketHandshake.HEADER_UPGRADE_VALUE);
    exchange.getResponseHeaders().add(WebSocketHandshake.HEADER_CONNECTION, WebSocketHandshake.HEADER_CONNECTION_VALUE);

    exchange.sendResponseHeaders(HttpStatusCode.HTTP_SWITCHING_PROTOCOLS, 0);

    // construct the user websocket only after the 101: the raw-stream
    // handoff (getRequestBody/getResponseBody) switches to the tunnel
    // streams only once the 101 ran (ExchangeImpl sets connectionUpgraded
    // there) - constructing EARLIER would hand the websocket the framed
    // request stream instead of the raw tunnel
    final AbstractWebSocket webSocket = openWebSocket(exchange);
    if (webSocket == null) {
      // a user handler rejecting the handshake with null: the 101 is
      // already on the wire, so no second status line can be sent (a late
      // 500 dies on the "headers already sent" IOException). close the
      // exchange: the raw-stream
      // teardown ends the connection right after the 101, through the
      // normal no-leak close path
      exchange.close();
      return;
    }

    // this won't return until websocket is closed
    webSocket.readWebsocket();
  }

  private static boolean rejectInvalidHandshake(final HttpExchange exchange, final HeaderMap headers) throws IOException {
    // the handshake must be a GET request (RFC 6455 4.2.1). a null method
    // (e.g. from a stubbed exchange) is not rejected.
    final String requestMethod = exchange.getRequestMethod();
    if (requestMethod != null && !"GET".equalsIgnoreCase(requestMethod)) {
      WebSocketHandshake.sendResponseHeaders(exchange, HttpStatusCode.HTTP_BAD_REQUEST, "websocket handshake must be a GET");
      return true;
    }

    // RFC 6455 4.2.1: the handshake is an HTTP/1.1 GET - a 1.0 request has no
    // tunnel semantics to switch into. a null protocol only comes from a
    // stubbed exchange, so it is not rejected (same shape as the method check)
    final String requestVersion = exchange.getProtocol();
    if (requestVersion != null && !"HTTP/1.1".equalsIgnoreCase(requestVersion)) {
      WebSocketHandshake.sendResponseHeaders(exchange, HttpStatusCode.HTTP_BAD_REQUEST,
          "websocket handshake requires HTTP/1.1");
      return true;
    }

    if (!isWebsocketRequested(headers)) {
      WebSocketHandshake.sendResponseHeaders(exchange, HttpStatusCode.HTTP_BAD_REQUEST, "not a websocket upgrade request");
      return true;
    }

    if (headers.countNormalized(WebSocketHandshake.NORM_VERSION) > 1
        || headers.countNormalized(WebSocketHandshake.NORM_KEY) > 1) {
      WebSocketHandshake.sendResponseHeaders(exchange, HttpStatusCode.HTTP_BAD_REQUEST, "duplicate websocket handshake header");
      return true;
    }

    if (!WebSocketHandshake.HEADER_WEBSOCKET_VERSION_VALUE
        .equalsIgnoreCase(headers.getFirstNormalized(WebSocketHandshake.NORM_VERSION))) {
      exchange.getResponseHeaders().setNormalized(WebSocketHandshake.NORM_VERSION,
          WebSocketHandshake.HEADER_WEBSOCKET_VERSION_VALUE);
      WebSocketHandshake.sendResponseHeaders(exchange, 426,
          "Invalid Websocket-Version " + headers.getFirstNormalized(WebSocketHandshake.NORM_VERSION));
      return true;
    }

    // RFC 6455 10.2: without an Origin policy any page the user visits can open
    // a socket to this endpoint and ride its cookies. the check runs before the
    // key validation so a refused handshake pays no SHA-1. the switch is
    // webSocket.originPolicy: while it reads ignore - the default - the
    // allow-list is not consulted at all
    final String origin = headers.getFirstNormalized(WebSocketHandshake.NORM_ORIGIN);
    if (!exchange.config().isWebSocketOriginAllowed(origin)) {
      WebSocketHandshake.sendResponseHeaders(exchange, HttpStatusCode.HTTP_FORBIDDEN, "websocket origin not allowed");
      return true;
    }

    if (!headers.containsNormalized(WebSocketHandshake.NORM_KEY)) {
      WebSocketHandshake.sendResponseHeaders(exchange, HttpStatusCode.HTTP_BAD_REQUEST, "Missing Websocket-Key");
      return true;
    }
    // RFC 6455 4.2.1: the key MUST be base64 of 16 random bytes (24
    // chars). accepting any non-empty value lets a
    // non-conformant client get a 101 computed over garbage
    final String wsKey = headers.getFirstNormalized(WebSocketHandshake.NORM_KEY);
    if (wsKey == null || wsKey.length() != 24 || !wsKey.matches("[A-Za-z0-9+/]{22}==")) {
      WebSocketHandshake.sendResponseHeaders(exchange, HttpStatusCode.HTTP_BAD_REQUEST, "Invalid Websocket-Key");
      return true;
    }
    return false;
  }

  /**
   * override to declare support for a requested websocket sub protocol.
   * @param protocol a protocol name requested by the client (already trimmed)
   * @return the protocol name to confirm (may normalize case), or null if not supported
   */
  protected String supportsProtocol(String protocol) {
    return null;
  }

  /**
   * Tests whether the headers request a AbstractWebSocket upgrade.
   * @param headers request headers
   * @return {@code true} when both Connection and Upgrade name the expected tokens
   */
  public static boolean isWebsocketRequested(final HeaderMap headers) {
    // Connection is a comma separated token list (an "X-UpgradeFoo" value must
    // not match an "Upgrade" token) AND it may span several field lines
    // (RFC 9112 7.6.1): reading only the first value rejected a valid
    // "Connection: keep-alive" + "Connection: Upgrade" pair, while the h1 core
    // accepted that very shape when looking for the close/keep-alive tokens
    // check for proper upgrade type (RFC 9110 7.8 allows a comma-separated list)
    return headers.containsTokenNormalized(WebSocketHandshake.HEADER_CONNECTION, WebSocketHandshake.HEADER_CONNECTION_VALUE)
        && headers.containsTokenNormalized(WebSocketHandshake.HEADER_UPGRADE, WebSocketHandshake.HEADER_UPGRADE_VALUE);
  }

  /**
   * Creates the AbstractWebSocket for an accepted upgrade handshake.
   * @param exchange the upgraded exchange
   * @return the socket to run, or {@code null} to close the exchange after the 101
   */
  protected abstract AbstractWebSocket openWebSocket(HttpExchange exchange);

}
