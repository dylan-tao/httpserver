package com.beeico.httpserver.http2;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.concurrent.atomic.AtomicReference;
import org.testng.Assert;
import org.testng.SkipException;
import org.testng.annotations.Test;
import com.beeico.httpserver.TestServers;
import com.beeico.httpserver.api.HttpServer;

/**
 * h1 throws IOException("headers already sent") on a second FINAL
 * sendResponseHeaders; h2's one-shot CAS silently no-op'd and dropped the
 * new status/headers. verify the h2 exchange now reports the same error
 * while 1xx interim frames remain repeatable (H2InterimResponseTest).
 */
public class H2DuplicateFinalHeadersTest {

  @Test
  public void secondFinalSendThrows() throws Exception {
    if (!"true".equals(System.getProperty("com.beeico.httpserver.http2OverNonSSL"))) {
      throw new SkipException("com.beeico.httpserver.http2OverNonSSL is not enabled");
    }
    AtomicReference<String> secondSendError = new AtomicReference<>();
    AtomicReference<String> statusAfterRejectedSend = new AtomicReference<>();
    HttpServer server = TestServers.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/dup", exchange -> {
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
    });
    server.start();
    try (H2Client client = new H2Client(server.getAddress().getPort())) {
      int stream = client.sendRequest("GET", "/dup", true);
      var response = client.awaitResponse(stream);
      Assert.assertEquals(response.status(), 200, "first final response must be delivered");
      Assert.assertEquals(secondSendError.get(), "headers already sent",
          "a second final sendResponseHeaders on h2 must throw like h1");
      Assert.assertEquals(statusAfterRejectedSend.get(), "200",
          "a rejected second send must not overwrite the committed :status header");
    } finally {
      server.stop(0);
    }
  }

}
