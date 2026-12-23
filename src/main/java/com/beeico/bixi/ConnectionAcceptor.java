package com.beeico.bixi;

import com.beeico.bixi.api.ServerConfig;
import com.beeico.bixi.internal.UnsyncedBufferedInputStream;

import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import java.io.IOException;
import java.lang.System.Logger.Level;
import java.net.Socket;
import java.util.List;
import java.util.function.BiFunction;

/**
 * The accept loop, extracted from ServerImpl (the structural diet): owns the
 * listening socket, accepts connections, performs the TLS handshake with
 * ALPN selection when the server fronts https, and hands each connection
 * to its handler (h2 for the negotiated/preface paths, h1 otherwise) on
 * the executor. all policy and state stay on ServerImpl; this class only
 * sequences the accept-to-handoff lifecycle.
 */
class ConnectionAcceptor implements Runnable {

  private static final BiFunction<SSLSocket, List<String>, String> ALPN_H2 =
      (_sslSocket, protocols) -> selectAlpn(protocols, true);

  private static final BiFunction<SSLSocket, List<String>, String> ALPN_H1 =
      (_sslSocket, protocols) -> selectAlpn(protocols, false);

  private static String selectAlpn(List<String> protocols, boolean h2Allowed) {
    if (h2Allowed && protocols.contains("h2")) {
      return "h2";
    }
    if (protocols.contains("http/1.1")) {
      return "http/1.1";
    }
    // RFC 7301 3.2: no acceptable protocol must abort the handshake with a
    // fatal no_application_protocol alert. Returning "" silently omits the
    // ALPN extension and lets an h2-only client proceed with no protocol.
    return null;
  }

  private final ServerImpl server;

  ConnectionAcceptor(ServerImpl server) {
    this.server = server;
  }

  @Override
  public void run() {
    long backoff = 1;
    while (true) {
      try {
        Socket s = server.serverSocket().accept();
        backoff = 1;
        try {
          server.getExecutor().execute(() -> {
            try {
              acceptConnection(s);
            } catch (IOException | RuntimeException t) {
              // socket-level failures during connection setup are
              // client-side noise, not server faults: an RST'd
              // connection fails setTcpNoDelay with EINVAL on
              // macOS ("Invalid argument") and resets during the
              // preface peek surface as SocketException too.
              // keep them out of the WARNING stream; anything
              // else (e.g. SSL handshake problems) stays visible
              Level level = t instanceof java.net.SocketException ? Level.DEBUG : Level.WARNING;
              server.logger().log(level, "unable to accept connection", t);
              try {
                s.close();
              } catch (IOException ex) {
                // socket already dead; nothing to close
              }
            }
          });
        } catch (RuntimeException e) {
          // REE is the standard overload signal; any other
          // RuntimeException from a user-supplied executor
          // (custom bounded pools throw ISE) would otherwise escape and
          // kill the accept loop permanently - the server stays
          // "started" while accepting nothing
          server.logger().log(Level.DEBUG, "executor rejected connection", e);
          try {
            s.close();
          } catch (IOException closeFailed) {
            // the outer IOException catch would misattribute
            // a close failure as an accept failure
          }
        }
      } catch (IOException e) {
        if (server.isFinishing() || server.serverSocket().isClosed()) {
          if (!server.isFinishing()) {
            server.logger().log(Level.ERROR, "socket accept failed", e);
          }
          return;
        }
        // a transient accept failure (e.g. EMFILE when the process
        // runs out of file descriptors) must not kill the
        // dispatcher: retry with exponential backoff so the server
        // recovers once the resource is freed
        server.logger().log(Level.ERROR, "socket accept failed, retrying in " + backoff + "ms", e);
        try {
          Thread.sleep(backoff);
        } catch (InterruptedException ie) {
          Thread.currentThread().interrupt();
          return;
        }
        backoff = Math.min(backoff * 2, 1000);
      }
    }
  }

  private void acceptConnection(Socket s) throws IOException {
    if (server.isFinishing()) {
      // a queued accept task running after stop()'s connection sweep:
      // the connection would be registered into the freshly swept set
      // with the cleaner timer already cancelled, so nothing would
      // ever close it (leaked socket + blocked exchange thread)
      try {
        s.close();
      } catch (IOException ignored) {}
      return;
    }
    if (server.logger().isLoggable(Level.TRACE)) {
      server.logger().log(Level.TRACE, "accepted connection: " + s.toString());
    }
    // ATOMIC reservation against the connection limit: a check-then-increment
    // straddles the TLS handshake, so a burst of concurrent handshakes all pass
    // the check before any of them increments and the limit is only enforced one
    // handshake-duration late. the reservation counts the slot from accept; the
    // registration below does not increment again, and every path that fails
    // before registration releases its reservation.
    // the increment runs UNCONDITIONALLY - on the right side of an && it is
    // short-circuited away whenever the limit
    // is disabled (default -1), while closeConnection always decrements:
    // the count then drifts one lower per closed connection on every default
    // deployment
    int reserved = server.connectionCount().incrementAndGet();
    int maxConnectionCount = server.config().getConnectionMaxCount();
    if (maxConnectionCount != ServerConfig.UNLIMITED && reserved > maxConnectionCount) {
      // we've hit max limit of current open connections, so we go
      // ahead and close this connection without processing it
      server.connectionCount().decrementAndGet();
      server.logger().log(Level.WARNING, "closing accepted connection due to too many connections");
      // connection-level rejection before any request was parsed: the
      // requestStarted/Completed pair fires with placeholder method/path
      server.fireRejected("-", "-", "-", 503);
      try {
        if (!server.isHttps()) {
          // only plaintext can answer before the TLS handshake; a 503 here
          // would be parsed as a TLS record and break the handshake
          byte[] body = ("HTTP/1.1 503 Service Unavailable\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
              .getBytes(java.nio.charset.StandardCharsets.US_ASCII);
          s.getOutputStream().write(body);
          s.getOutputStream().flush();
        }
      } catch (IOException ignore) {
        // a vanished client fails the 503 write; the socket must still close below
      }
      // close is NOT inside the write's try: an EPIPE on the 503 used to skip
      // s.close() entirely - the socket was never registered, so no cleaner
      // could ever see it and the fd leaked until the phantom-cleaner ran
      try {
        s.close();
      } catch (IOException ignore) {}
      return;
    }
    // the reservation is owned by the connection's close path once
    // registered; until then this method's failure paths must release it
    boolean registered = false;
    try {

      if (server.config().getConnectionTcpNoDelayEnabled()) {
        s.setTcpNoDelay(true);
      }

      boolean http2 = false;

      if (server.isHttps()) {
        // for some reason, creating an SSLServerSocket and setting the default parameters would
        // not work, so upgrade to a SSLSocket after connection
        SSLSocketFactory ssf = server.httpsConfig().getSSLContext().getSocketFactory();
        // autoClose=true: with false, closing the layered SSLSocket
        // never closes the underlying accepted socket (JDK
        // SSLSocketImpl.closeSocket only calls super.close() when
        // autoClose || !isLayered()) - every HTTPS connection leaked
        // its raw socket fd (CLOSE_WAIT accumulation until EMFILE)
        SSLSocket sslSocket = (SSLSocket) ssf.createSocket(s, null, true);
        TlsSocketConfigurator.configure(sslSocket, server.httpsConfig());

        sslSocket.setHandshakeApplicationProtocolSelector(server.config().getHttp2OverSslEnabled() ? ALPN_H2 : ALPN_H1);
        // the following forces the SSL handshake to complete in order to determine the negotiated protocol.
        // the handshake is bounded so a stalled client cannot hold the connection thread indefinitely
        // clamp before the int cast: a huge configured timeout
        // overflowed to negative and made every https accept throw
        sslSocket.setSoTimeout((int) Math.min(Math.max(server.config().getSslHandshakeTimeout(), 1), Integer.MAX_VALUE));
        try {
          // getSession() SWALLOWS IOExceptions and returns a dummy
          // invalid session on handshake failure (the JDK closes the
          // socket in that case): without the validity check a dead
          // socket proceeded into connection registration, and the
          // finally's setSoTimeout(0) on the closed socket threw
          // SocketException - misclassified as client noise at
          // DEBUG, hiding every real handshake failure from the logs
          if (!sslSocket.getSession().isValid()) {
            throw new java.net.SocketException("SSL handshake failed");
          }
        } finally {
          try {
            sslSocket.setSoTimeout(0);
          } catch (java.net.SocketException closedDuringHandshake) {
            // socket already closed by the failed handshake
          }
        }
        if ("h2".equals(sslSocket.getApplicationProtocol())) {
          server.logger().log(Level.DEBUG, () -> "http2 connection " + sslSocket);
          http2 = true;
          // protocol-specific TCP_NODELAY (see beeico.bixi.http2.tcpNoDelayEnabled)
          sslSocket.setTcpNoDelay(server.config().getHttp2TcpNoDelayEnabled());
        } else {
          server.logger().log(Level.DEBUG, () -> "http/1.1 connection " + sslSocket);
        }
        s = sslSocket;
      }

      HttpConnection c = new HttpConnection(s, server);
      try {
        if (!server.registerConnection(c)) {
          // stop() had already begun while this socket was being set up (an SSL
          // handshake can stretch that window by seconds). Its sweep snapshotted
          // a registry this connection is not in and will never be added to, so
          // nothing else will close it: refuse it here and let the reservation go
          // back with the finally block below
          try {
            s.close();
          } catch (IOException ignored) {}
          return;
        }
        // the reservation now belongs to the connection: its close path
        // (closeConnection) is what releases the slot
        registered = true;
        server.connectionRegistered();
        // the one-shot latch: even if a concurrent stop/cleaner close
        // lands between the registration and here, the open event fires
        // before (or from within) the close path
        c.fireConnectionOpened();

        if (http2) {
          if (c.getInputStream() instanceof UnsyncedBufferedInputStream nis) {
            nis.growBuffer();
          }
          Http2ConnectionRunner t = server.newHttp2Handler(c);
          t.run();
        } else {
          Http1ConnectionRunner t = new Http1ConnectionRunner(server, c);
          t.run();
        }
      } catch (Throwable t) {
        server.logger().log(Level.WARNING, "Dispatcher Exception", t);
        server.closeConnection(c);
      }
    } finally {
      if (!registered) {
        // the setup failed before registration (e.g. the TLS handshake):
        // the reservation has no owner that would release it
        server.connectionCount().decrementAndGet();
      }
    }
  }

}
