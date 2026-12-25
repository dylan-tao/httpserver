package com.beeico.bixi;

import com.beeico.bixi.api.AbstractHttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.PriorityQueue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * the idle-cap heap must key on the offer-time SNAPSHOT of
 * lastActivityTime: a PriorityQueue keyed on the live mutable field loses
 * its invariant when a request thread bumps the field while the entry sits
 * in the heap, and peek() then hands a newer connection to the "oldest"
 * comparison - the cap closes the wrong connections
 */
public class ConnectionCleanerSnapshotTest {

  @Test
  public void capComparesOfferTimeSnapshots() throws Exception {
    AbstractHttpServer server = TestServers.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.start();
    try {
      // two live sockets to grab real HttpConnection instances
      try (Socket sa = new Socket("127.0.0.1", server.getAddress().getPort()); Socket sb =
          new Socket("127.0.0.1", server.getAddress().getPort())) {
        ServerImpl impl = ((ServerFacadeImpl) server).server;
        long deadline = System.currentTimeMillis() + 5000;
        while (impl.allConnections().size() < 2) {
          assertTrue(System.currentTimeMillis() < deadline, "connections were not registered");
          Thread.sleep(20);
        }
        Iterator<HttpConnection> it = impl.allConnections().iterator();
        HttpConnection connA = it.next();
        HttpConnection connB = it.next();

        var idleKeep = new PriorityQueue<ConnectionCleanerTask.IdleCandidate>(
            Comparator.comparingLong(ConnectionCleanerTask.IdleCandidate::lastActivityTime));
        var idleOverflow = new ArrayList<HttpConnection>();

        connA.setLastActivityTime(100);
        ConnectionCleanerTask.offerIdle(idleKeep, idleOverflow, connA, 1);
        // connA becomes active AFTER it was offered: its live field no
        // longer reflects the heap key. a live-field comparator would read
        // 500 here and keep connA, overflowing connB (200) instead
        connA.setLastActivityTime(500);
        connB.setLastActivityTime(200);
        ConnectionCleanerTask.offerIdle(idleKeep, idleOverflow, connB, 1);

        assertEquals(idleOverflow, List.of(connA), "the offer-time-oldest connection must be overflowed");
        ConnectionCleanerTask.IdleCandidate kept = idleKeep.peek();
        if (kept == null) {
          throw new AssertionError("the newer connection must be kept");
        }
        assertEquals(kept.connection(), connB, "the newer connection must be kept");
      }
    } finally {
      server.stop(0);
    }
  }

}
