/**
 * AbstractWebSocket support: {@link com.beeico.bixi.websockets.AbstractWebSocketHandler}
 * registers a AbstractWebSocket endpoint, {@link com.beeico.bixi.websockets.AbstractWebSocket}
 * is the server-side session, and
 * {@link com.beeico.bixi.websockets.AbstractBufferedWebSocket} adds a bounded
 * send queue with backpressure for producers that must not block.
 */
package com.beeico.bixi.websockets;
