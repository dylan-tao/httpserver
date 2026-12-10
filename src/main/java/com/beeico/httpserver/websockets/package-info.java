/**
 * WebSocket support: {@link com.beeico.httpserver.websockets.WebSocketHandler}
 * registers a WebSocket endpoint, {@link com.beeico.httpserver.websockets.WebSocket}
 * is the server-side session, and
 * {@link com.beeico.httpserver.websockets.BufferedWebSocket} adds a bounded
 * send queue with backpressure for producers that must not block.
 */
package com.beeico.httpserver.websockets;
