package com.beeico.bixi;

import com.beeico.bixi.api.HttpExchange;
import com.beeico.bixi.api.AbstractHttpServer;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Guards the ContextRegistry lookup-cache invariant: the cache only stores exact
 * matches, so registering a more specific context after requests have already
 * been served must not be shadowed by a stale cache entry. If the caching
 * policy is ever relaxed to prefix matches, add() must invalidate and this
 * test will fail.
 */
public class ContextRegistryCacheTest {

  private AbstractHttpServer server;

  private HttpClient client;

  @BeforeEach
  void setUp() throws IOException {
    server = com.beeico.bixi.TestServers.create(new InetSocketAddress("127.0.0.1", 0), 0);
    client = HttpClient.newHttpClient();
  }

  @AfterEach
  void tearDown() {
    server.stop(0);
  }

  @Test
  public void addAfterLookupNotShadowedByCache() throws Exception {
    AtomicInteger rootHits = new AtomicInteger();
    AtomicInteger fooHits = new AtomicInteger();
    server.createContext("/", ex -> {
      rootHits.incrementAndGet();
      respond(ex, "root");
    });
    server.start();
    int port = server.getAddress().getPort();
    URI foo = URI.create("http://127.0.0.1:" + port + "/foo");

    // prime the lookup path before /foo exists: the prefix match "/"
    // must not be cached for /foo (only exact matches are cached)
    Assertions.assertEquals(get(foo), "root");

    // register the more specific context; subsequent lookups must see it
    server.createContext("/foo", ex -> {
      fooHits.incrementAndGet();
      respond(ex, "foo");
    });

    Assertions.assertEquals(get(foo), "foo");
    Assertions.assertEquals(get(foo), "foo");
    Assertions.assertEquals(rootHits.get(), 1, "the priming request is the only one hitting /");
    Assertions.assertEquals(fooHits.get(), 2, "both post-add requests must hit the new context");
  }

  static void respond(HttpExchange ex, String body) throws IOException {
    ex.sendResponseHeaders(200, body.getBytes().length);
    try (var os = ex.getResponseBody()) {
      os.write(body.getBytes());
    }
  }

  String get(URI uri) throws Exception {
    HttpResponse<String> r = client.send(HttpRequest.newBuilder(uri).GET().build(), HttpResponse.BodyHandlers.ofString());
    Assertions.assertEquals(r.statusCode(), 200);
    return r.body();
  }

}
