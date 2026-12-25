package com.beeico.bixi.http2;

import com.beeico.bixi.TestServers;
import com.beeico.bixi.api.AbstractHttpServer;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.concurrent.atomic.AtomicReference;

/**
 * h1 throws IOException("headers already sent") on a second FINAL
 * sendResponseHeaders; h2's one-shot CAS silently no-op'd and dropped the
 * new status/headers. verify the h2 exchange now reports the same error
 * while 1xx interim frames remain repeatable (H2InterimResponseTest).
 */
public class H2DuplicateFinalHeadersTest {

  @Test
  public void secondFinalSendThrows() throws Exception {
    AtomicReference<String> secondSendError = new AtomicReference<>();
    AtomicReference<String> statusAfterRejectedSend = new AtomicReference<>();
    // the response is READABLE the moment it commits, while the handler is
    // still running its post-commit sequence: without this latch the client
    // thread could assert on references the handler has not assigned yet
    java.util.concurrent.CountDownLatch handlerDone = new java.util.concurrent.CountDownLatch(1);
    AbstractHttpServer server = TestServers.createH2c(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/dup", exchange -> {
      try {
        exchange.sendResponseHeaders(200, 0);
        exchange.getResponseBody().close();
        try {
          exchange.sendResponseHeaders(500, 0);
        } catch (IOException e) {
          secondSendError.set(e.getMessage());
        }
        // a rejected second final send must not overwrite the committed
        // :status header with the discarded response's value
        statusAfterRejectedSend.set(exchange.getResponseHeaders().getFirst(":status"));
      } finally {
        handlerDone.countDown();
      }
    });
    server.start();
    try (H2Client client = new H2Client(server.getAddress().getPort())) {
      int stream = client.sendRequest("GET", "/dup", true);
      var response = client.awaitResponse(stream);
      Assertions.assertEquals(response.status(), 200, "first final response must be delivered");
      Assertions.assertTrue(handlerDone.await(5, java.util.concurrent.TimeUnit.SECONDS),
          "the handler must reach the second send");
      Assertions.assertEquals(secondSendError.get(), "headers already sent",
          "a second final sendResponseHeaders on h2 must throw like h1");
      Assertions.assertEquals(statusAfterRejectedSend.get(), "200",
          "a rejected second send must not overwrite the committed :status header");
    } finally {
      server.stop(0);
    }
  }

}
