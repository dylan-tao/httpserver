package com.beeico.bixi.http2;

import com.beeico.bixi.TestServers;
import com.beeico.bixi.api.HeaderMap;
import com.beeico.bixi.api.AbstractHttpServer;
import com.beeico.bixi.api.PreRenderedResponse;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;

/**
 * Adversarial checks for the HTTP/2 reader inline path for pre-rendered
 * responses: mixed streams, RST races and context removal must all leave the
 * connection usable and never wedge the reader.
 */
public class PreRenderedResponseInlineTest {

  private AbstractHttpServer server;

  @BeforeEach
  void setUp() throws Exception {
    server = TestServers.createH2c(new InetSocketAddress("127.0.0.1", 0), 0);
    server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
    server.createPreRendered("/pre", PreRenderedResponse.of(200, HeaderMap.of("X-Kind", "pre"), "PREBODY"));
    // an ordinary handler path on the same server, for mixed-stream checks
    server.createContext("/plain", ex -> {
      byte[] b = "PLAINBODY".getBytes(StandardCharsets.UTF_8);
      ex.sendResponseHeaders(200, b.length);
      ex.getResponseBody().write(b);
      ex.close();
    });
    server.start();
  }

  @AfterEach
  void tearDown() {
    if (server != null) {
      server.stop(0);
    }
  }

  /** many concurrent pre-rendered streams, then a plain one, on one connection. */
  @Test
  public void mixedMultiplexedStreams() throws Exception {
    try (H2Client client = new H2Client(server.getAddress().getPort())) {
      int n = 200;
      int[] ids = new int[n];
      for (int i = 0; i < n; i++) {
        ids[i] = client.sendRequest("GET", "/pre", true);
      }
      int plain = client.sendRequest("GET", "/plain", true);
      for (int id : ids) {
        var r = client.awaitResponse(id);
        Assertions.assertNull(r.rstErrorCode(), "unexpected RST on " + id);
        Assertions.assertEquals(r.status(), 200);
        Assertions.assertEquals(new String(r.data(), StandardCharsets.UTF_8), "PREBODY");
      }
      var pr = client.awaitResponse(plain);
      assertEqualsBody(pr, "PLAINBODY");
    }
  }

  /** an RST on one stream must not wedge the reader for later pre-rendered streams. */
  @Test
  public void rstThenServerStillServes() throws Exception {
    try (H2Client client = new H2Client(server.getAddress().getPort())) {
      int first = client.sendRequest("GET", "/pre", true);
      int reset = client.sendRequest("GET", "/pre", true);
      client.sendRstStream(reset, 8); // CANCEL
      var r = client.awaitResponse(first);
      assertEqualsBody(r, "PREBODY");

      int after = client.sendRequest("GET", "/pre", true);
      var r2 = client.awaitResponse(after);
      assertEqualsBody(r2, "PREBODY");
    }
  }

  /** removing a pre-rendered context must drop both the handler and the inline index. */
  @Test
  public void removedContextNoLongerServed() throws Exception {
    server.removeContext("/pre");
    try (H2Client client = new H2Client(server.getAddress().getPort())) {
      int stream = client.sendRequest("GET", "/pre", true);
      var r = client.awaitResponse(stream);
      Assertions.assertNotEquals(r.status(), 200, "removed pre-rendered path must not return 200");
    }
  }

  /**
   * a filter on a pre-rendered context must run on the executor (not the
   * connection reader) and may rewrite the body without colliding with the
   * pre-reserved inline credit
   */
  @Test
  public void inlinePathBypassedWhenContextHasFilterOrAuthenticator() throws Exception {
    var filtered = server.createPreRendered("/pref", PreRenderedResponse.of(200, HeaderMap.of(), "PRE"));
    filtered.addFilter(new com.beeico.bixi.api.AbstractFilter() {

      @Override
      public String description() {
        return "rewrite filter";
      }

      @Override
      public void doFilter(com.beeico.bixi.api.HttpExchange ex, com.beeico.bixi.api.AbstractFilter.Chain chain)
          throws java.io.IOException {
        if ("1".equals(ex.getRequestHeaders().getFirst("X-Rewrite"))) {
          byte[] b = "REWRITTEN-BODY-IS-LONGER".getBytes(StandardCharsets.UTF_8);
          ex.sendResponseHeaders(200, b.length);
          ex.getResponseBody().write(b);
          ex.close();
          return;
        }
        chain.doFilter(ex);
      }

    });
    var secured = server.createPreRendered("/prea", PreRenderedResponse.of(200, HeaderMap.of(), "SECRET"));
    secured.setAuthenticator(new com.beeico.bixi.api.AbstractAuthenticator() {

      @Override
      public com.beeico.bixi.api.AuthResult authenticate(com.beeico.bixi.api.HttpExchange exchange) {
        return new com.beeico.bixi.api.AuthResult.Retry();
      }

    });
    try (H2Client client = new H2Client(server.getAddress().getPort())) {
      int plain = client.sendRequest("GET", "/pref", true);
      assertEqualsBody(client.awaitResponse(plain), "PRE");
      int rewritten = client.sendRequest("GET", "/pref", true, "x-rewrite", "1");
      var rr = client.awaitResponse(rewritten);
      Assertions.assertNull(rr.rstErrorCode(), "filter rewrite must not hit the inline credit reservation");
      Assertions.assertEquals(rr.status(), 200);
      Assertions.assertEquals(new String(rr.data(), StandardCharsets.UTF_8), "REWRITTEN-BODY-IS-LONGER");
      int denied = client.sendRequest("GET", "/prea", true);
      var dr = client.awaitResponse(denied);
      Assertions.assertEquals(dr.status(), 401, "authenticator must not be bypassed by the inline path");
    }
  }

  private static void assertEqualsBody(H2Client.ResponseDescriptor r, String expected) {
    Assertions.assertNull(r.rstErrorCode(), "unexpected RST");
    Assertions.assertEquals(r.status(), 200);
    Assertions.assertEquals(new String(r.data(), StandardCharsets.UTF_8), expected);
  }

}
