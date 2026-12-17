package com.beeico.httpserver;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertTrue;

import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import org.testng.annotations.Test;
import com.beeico.httpserver.api.ServerBuilder;
import com.beeico.httpserver.api.ServerListener;

/**
 * a listener must never see connectionClosed before connectionOpened for
 * the same connection: stop()'s sweep or the idle cleaner can close a
 * freshly registered connection between the dispatcher's registration and
 * its post-registration open event. the one-shot latch in HttpConnection
 * makes close() fire the open event itself when it won the race
 */
public class ConnectionEventOrderingTest {

  static final class Recorder implements ServerListener {

    final List<String> events = new ArrayList<>();

    @Override
    public synchronized void connectionOpened(InetSocketAddress remote) {
      events.add("open:" + remote);
    }

    @Override
    public synchronized void connectionClosed(InetSocketAddress remote) {
      events.add("close:" + remote);
    }

  }

  /**
   * simulate the lost race: the close path runs BEFORE the dispatcher's
   * open fire would - the latch must still deliver open first, and the
   * late dispatcher fire must be a no-op
   */
  @Test
  public void closeWinningTheRaceStillFiresOpenFirst() throws Exception {
    Recorder recorder = new Recorder();
    var server = ServerBuilder.http().port(0).listener(recorder).context("/echo", exchange -> {
      exchange.sendResponseHeaders(200, 2);
      exchange.getResponseBody().write("ok".getBytes());
      exchange.close();
    }).build();
    server.start();
    try {
      try (Socket s = new Socket("127.0.0.1", ((InetSocketAddress) server.address()).getPort())) {
        ServerImpl impl = ((HttpServerImpl) server).server;
        long deadline = System.currentTimeMillis() + 5000;
        while (impl.allConnections().size() < 1) {
          assertTrue(System.currentTimeMillis() < deadline, "connection was not registered");
          Thread.sleep(20);
        }
        HttpConnection c = impl.allConnections().iterator().next();
        // the close path wins the race against the dispatcher's fire
        impl.closeConnection(c);
        // the dispatcher's post-registration fire runs afterwards: must
        // not produce a second open (and must not reorder)
        c.fireConnectionOpened();
        assertEquals(recorder.events.size(), 2, "exactly one open/close pair: " + recorder.events);
        assertTrue(recorder.events.get(0).startsWith("open:"), "open must precede close: " + recorder.events);
        assertTrue(recorder.events.get(1).startsWith("close:"), "open must precede close: " + recorder.events);
        assertEquals(recorder.events.get(0).substring(5), recorder.events.get(1).substring(6),
            "the pair must belong to the same connection");
      }
    } finally {
      server.stop();
    }
  }

  /** sanity: the normal request lifecycle still opens then closes */
  @Test
  public void normalLifecycleOpensThenCloses() throws Exception {
    Recorder recorder = new Recorder();
    var server = ServerBuilder.http().port(0).listener(recorder).context("/echo", exchange -> {
      exchange.sendResponseHeaders(200, 2);
      exchange.getResponseBody().write("ok".getBytes());
      exchange.close();
    }).build();
    server.start();
    try {
      int port = ((InetSocketAddress) server.address()).getPort();
      try (Socket s = new Socket("127.0.0.1", port)) {
        s.setSoTimeout(5000);
        s.getOutputStream().write("GET /echo HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n".getBytes());
        InputStream in = s.getInputStream();
        while (in.read() != -1) {
          // drain to the connection close
        }
      }
      assertEquals(recorder.events.size(), 2, "exactly one open/close pair: " + recorder.events);
      assertTrue(recorder.events.get(0).startsWith("open:"), "open must precede close: " + recorder.events);
      assertTrue(recorder.events.get(1).startsWith("close:"), "open must precede close: " + recorder.events);
    } finally {
      server.stop();
    }
  }

}
