/**
 * WebSocket support: {@link com.beeico.bixi.websockets.WebSocketHandler}
 * registers a WebSocket endpoint, {@link com.beeico.bixi.websockets.WebSocket}
 * is the server-side session, and
 * {@link com.beeico.bixi.websockets.BufferedWebSocket} adds a bounded
 * send queue with backpressure for producers that must not block.
 */
package com.beeico.bixi.websockets;
