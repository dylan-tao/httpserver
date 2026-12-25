/*
 * Copyright (c) 2021, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * This code is free software; you can redistribute it and/or modify it
 * under the terms of the GNU General Public License version 2 only, as
 * published by the Free Software Foundation.
 *
 * This code is distributed in the hope that it will be useful, but WITHOUT
 * ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or
 * FITNESS FOR A PARTICULAR PURPOSE.  See the GNU General Public License
 * version 2 for more details (a copy is included in the LICENSE file that
 * accompanied this code).
 *
 * You should have received a copy of the GNU General Public License version
 * 2 along with this work; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin St, Fifth Floor, Boston, MA 02110-1301 USA.
 *
 * Please contact Oracle, 500 Oracle Parkway, Redwood Shores, CA 94065 USA
 * or visit www.oracle.com if you need additional information or have any
 * questions.
 */

/*
 */

import com.beeico.bixi.api.AttributeKey;
import com.beeico.bixi.api.AbstractFilter;
import com.beeico.bixi.api.HttpExchange;
import com.beeico.bixi.api.HttpHandler;
import com.beeico.bixi.api.AbstractHttpServer;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.ConsoleHandler;
import java.util.logging.Level;
import java.util.logging.Logger;

import static java.net.http.HttpClient.Builder.NO_PROXY;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class FilterTest {

  static final Class<NullPointerException> NPE = NullPointerException.class;

  static final Class<IOException> IOE = IOException.class;

  static final InetAddress LOOPBACK_ADDR = InetAddress.getLoopbackAddress();

  /** one key for every attribute assertion below: AttributeKey is identity-compared */
  static final AttributeKey<String> ATTR = new AttributeKey<>("test-attr");

  static final boolean ENABLE_LOGGING = true;

  static final Logger logger = Logger.getLogger(FilterTest.class.getName());

  @BeforeAll
  public void setup() {
    if (ENABLE_LOGGING) {
      ConsoleHandler ch = new ConsoleHandler();
      logger.setLevel(Level.ALL);
      ch.setLevel(Level.ALL);
      logger.addHandler(ch);
    }
  }

  @Test
  public void testNull() {
    assertThrows(NPE, () -> AbstractFilter.beforeHandler(null, e -> e.getResponseHeaders().set("X-Foo", "Bar")));
    assertThrows(NPE, () -> AbstractFilter.beforeHandler("Some description", null));

    assertThrows(NPE, () -> AbstractFilter.afterHandler("Some description", null));
    assertThrows(NPE, () -> AbstractFilter.afterHandler(null, HttpExchange::getResponseCode));

    assertThrows(NPE, () -> AbstractFilter.adaptRequest("Some description", null));
    assertThrows(NPE, () -> AbstractFilter.adaptRequest(null, r -> r.with("Foo", List.of("Bar"))));
  }

  @Test
  public void testDescription() {
    var desc = "Some description";

    var beforeFilter = AbstractFilter.beforeHandler(desc, HttpExchange::getRequestBody);
    assertEquals(beforeFilter.description(), desc);

    var afterFilter = AbstractFilter.afterHandler(desc, HttpExchange::getResponseCode);
    assertEquals(afterFilter.description(), desc);

    var adaptFilter = AbstractFilter.adaptRequest(desc, r -> r.with("Foo", List.of("Bar")));
    assertEquals(adaptFilter.description(), desc);
  }

  public static Object[][] throwingFilters() {
    return new Object[][] {{AbstractFilter.beforeHandler("before RE", e -> {
      throw new RuntimeException();
    }), 500, null}, {AbstractFilter.beforeHandler("before AE", e -> {
      throw new AssertionError();
    }), -1, IOE},

        {AbstractFilter.afterHandler("after RE", e -> {
          throw new RuntimeException();
        }), 200, null}, {AbstractFilter.afterHandler("after AE", e -> {
          throw new AssertionError();
        }), 200, null},};
  }

  @ParameterizedTest

  @MethodSource("throwingFilters")
  public void testException(AbstractFilter filter, int expectedStatus, Class<Exception> exception) throws Exception {
    var handler = new EchoHandler();
    var server = com.beeico.bixi.TestServers.create(new InetSocketAddress(LOOPBACK_ADDR, 0), 10);
    server.createContext("/", handler).addFilter(filter);
    server.start();
    try (var client = HttpClient.newBuilder().proxy(NO_PROXY).build()) {
      var request = HttpRequest.newBuilder(uri(server, "")).build();
      if (exception != null) {
        assertThrows(exception, () -> client.send(request, HttpResponse.BodyHandlers.ofString()));
      } else {
        var response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(response.statusCode(), expectedStatus);
        if (expectedStatus == 200) {
          assertEquals(response.body(), "hello world");
        }
      }
    } finally {
      server.stop(0);
    }
  }

  @Test
  public void testBeforeHandler() throws Exception {
    var handler = new EchoHandler();
    var filter = AbstractFilter.beforeHandler("Add x-foo response header", e -> e.getResponseHeaders().set("x-foo", "bar"));
    var server = com.beeico.bixi.TestServers.create(new InetSocketAddress(LOOPBACK_ADDR, 0), 10);
    server.createContext("/", handler).addFilter(filter);
    server.start();
    try (var client = HttpClient.newBuilder().proxy(NO_PROXY).build()) {
      var request = HttpRequest.newBuilder(uri(server, "")).build();
      var response = client.send(request, HttpResponse.BodyHandlers.ofString());
      assertEquals(response.statusCode(), 200);
      assertEquals(response.headers().map().size(), 3);
      assertEquals(response.headers().firstValue("x-foo").orElseThrow(), "bar");
    } finally {
      server.stop(0);
    }
  }

  @Test
  public void testBeforeHandlerRepeated() throws Exception {
    var handler = new EchoHandler();
    var filter1 = AbstractFilter.beforeHandler("Add x-foo response header", e -> e.getResponseHeaders().set("x-foo", "bar"));
    var filter2 =
        AbstractFilter.beforeHandler("Update x-foo response header", e -> e.getResponseHeaders().set("x-foo", "barbar"));
    var server = com.beeico.bixi.TestServers.create(new InetSocketAddress(LOOPBACK_ADDR, 0), 10);
    var context = server.createContext("/", handler);
    context.addFilter(filter1);
    context.addFilter(filter2);
    server.start();
    try (var client = HttpClient.newBuilder().proxy(NO_PROXY).build()) {
      var request = HttpRequest.newBuilder(uri(server, "")).build();
      var response = client.send(request, HttpResponse.BodyHandlers.ofString());
      assertEquals(response.statusCode(), 200);
      assertEquals(response.headers().map().size(), 3);
      assertEquals(response.headers().firstValue("x-foo").orElseThrow(), "barbar");
    } finally {
      server.stop(0);
    }
  }

  @Test
  public void testBeforeHandlerSendResponse() throws Exception {
    var handler = new NoResponseHandler();
    var filter = AbstractFilter.beforeHandler("Add x-foo response header and send response", e -> {
      try (InputStream is = e.getRequestBody(); OutputStream os = e.getResponseBody()) {
        is.readAllBytes();
        e.getResponseHeaders().set("x-foo", "bar");
        var resp = "hello world".getBytes(StandardCharsets.UTF_8);
        e.sendResponseHeaders(200, resp.length);
        os.write(resp);
      } catch (IOException ioe) {
        ioe.printStackTrace(System.out);
        throw new UncheckedIOException(ioe);
      }
    });
    var server = com.beeico.bixi.TestServers.create(new InetSocketAddress(LOOPBACK_ADDR, 0), 10);
    server.createContext("/", handler).addFilter(filter);
    server.start();
    try (var client = HttpClient.newBuilder().proxy(NO_PROXY).build()) {
      var request = HttpRequest.newBuilder(uri(server, "")).build();
      var response = client.send(request, HttpResponse.BodyHandlers.ofString());
      assertEquals(response.statusCode(), 200);
      assertEquals(response.headers().map().size(), 3);
      assertEquals(response.headers().firstValue("x-foo").orElseThrow(), "bar");
    } finally {
      server.stop(0);
    }
  }

  @Test
  public void testAfterHandler() throws Exception {
    var handler = new EchoHandler();
    var respCode = new CompletableFuture<Integer>();
    var filter = AbstractFilter.afterHandler("Log response code", e -> respCode.complete(e.getResponseCode()));
    var server = com.beeico.bixi.TestServers.create(new InetSocketAddress(LOOPBACK_ADDR, 0), 10);
    server.createContext("/", handler).addFilter(filter);
    server.start();
    try (var client = HttpClient.newBuilder().proxy(NO_PROXY).build()) {
      var request = HttpRequest.newBuilder(uri(server, "")).build();
      var response = client.send(request, HttpResponse.BodyHandlers.ofString());
      assertEquals(response.statusCode(), 200);
      assertEquals(response.statusCode(), (int) respCode.get());
    } finally {
      server.stop(0);
    }
  }

  @Test
  public void testAfterHandlerRepeated() throws Exception {
    var handler = new EchoHandler();
    var attr = new CompletableFuture<String>();
    final var value = "some value";
    var filter1 = AbstractFilter.afterHandler("Set attribute", e -> e.setAttribute(ATTR, value));
    var filter2 = AbstractFilter.afterHandler("Read attribute", e -> attr.complete(e.getAttribute(ATTR)));
    var server = com.beeico.bixi.TestServers.create(new InetSocketAddress(LOOPBACK_ADDR, 0), 10);
    var context = server.createContext("/", handler);
    context.addFilter(filter2);
    context.addFilter(filter1);
    server.start();
    try (var client = HttpClient.newBuilder().proxy(NO_PROXY).build()) {
      var request = HttpRequest.newBuilder(uri(server, "")).build();
      var response = client.send(request, HttpResponse.BodyHandlers.ofString());
      assertEquals(response.statusCode(), 200);
      assertEquals(attr.get(), value);
    } finally {
      server.stop(0);
    }
  }

  @Test
  public void testAfterHandlerSendResponse() throws Exception {
    var handler = new NoResponseHandler();
    var respCode = new CompletableFuture<Integer>();
    var filter = AbstractFilter.afterHandler("Log response code and send response", e -> {
      try (InputStream is = e.getRequestBody(); OutputStream os = e.getResponseBody()) {
        is.readAllBytes();
        var resp = "hello world".getBytes(StandardCharsets.UTF_8);
        e.sendResponseHeaders(200, resp.length);
        os.write(resp);
        respCode.complete(e.getResponseCode());
      } catch (IOException ioe) {
        ioe.printStackTrace(System.out);
        throw new UncheckedIOException(ioe);
      }
    });
    var server = com.beeico.bixi.TestServers.create(new InetSocketAddress(LOOPBACK_ADDR, 0), 10);
    server.createContext("/", handler).addFilter(filter);
    server.start();
    try (var client = HttpClient.newBuilder().proxy(NO_PROXY).build()) {
      var request = HttpRequest.newBuilder(uri(server, "")).build();
      var response = client.send(request, HttpResponse.BodyHandlers.ofString());
      assertEquals(response.statusCode(), 200);
      assertEquals(response.statusCode(), (int) respCode.get());
    } finally {
      server.stop(0);
    }
  }

  @Test
  public void testBeforeAndAfterHandler() throws Exception {
    var handler = new EchoHandler();
    var respCode = new CompletableFuture<Integer>();
    var beforeFilter =
        AbstractFilter.beforeHandler("Add x-foo response header", e -> e.getResponseHeaders().set("x-foo", "bar"));
    var afterFilter = AbstractFilter.afterHandler("Log response code", e -> respCode.complete(e.getResponseCode()));
    var server = com.beeico.bixi.TestServers.create(new InetSocketAddress(LOOPBACK_ADDR, 0), 10);
    var context = server.createContext("/", handler);
    context.addFilter(beforeFilter);
    context.addFilter(afterFilter);
    server.start();
    try (var client = HttpClient.newBuilder().proxy(NO_PROXY).build()) {
      var request = HttpRequest.newBuilder(uri(server, "")).build();
      var response = client.send(request, HttpResponse.BodyHandlers.ofString());
      assertEquals(response.statusCode(), 200);
      assertEquals(response.headers().map().size(), 3);
      assertEquals(response.headers().firstValue("x-foo").orElseThrow(), "bar");
      assertEquals(response.statusCode(), (int) respCode.get());
    } finally {
      server.stop(0);
    }
  }

  @Test
  public void testInspectRequest() throws Exception {
    var handler = new EchoHandler();
    var inspectedURI = new AtomicReference<URI>();
    var filter = AbstractFilter.adaptRequest("Inspect request URI", r -> {
      inspectedURI.set(r.target().toURI());
      return r;
    });
    var server = com.beeico.bixi.TestServers.create(new InetSocketAddress(LOOPBACK_ADDR, 0), 10);
    server.createContext("/", handler).addFilter(filter);
    server.start();
    try (var client = HttpClient.newBuilder().proxy(NO_PROXY).build()) {
      var request = HttpRequest.newBuilder(uri(server, "foo/bar")).build();
      var response = client.send(request, HttpResponse.BodyHandlers.ofString());
      assertEquals(response.statusCode(), 200);
      assertEquals(inspectedURI.get(), URI.create("/foo/bar"));
    } finally {
      server.stop(0);
    }
  }

  private static HttpExchange originalExchange;

  /**
   * Confirms that adaptRequest changes only the expected request state and
   * all other exchange state remains unchanged.
   */
  @Test
  public void testAdaptRequest() throws Exception {
    var handler = new CompareStateAndEchoHandler();
    var captureFilter = AbstractFilter.beforeHandler("capture exchange", e -> {
      e.setAttribute(ATTR, "bar");
      originalExchange = e;
    });
    var adaptFilter = AbstractFilter.adaptRequest("Add x-foo request header", r -> {
      // Confirm request state is unchanged
      assertEquals(r.getRequestHeaders(), originalExchange.getRequestHeaders());
      assertEquals(r.target().toURI(), originalExchange.target().toURI());
      assertEquals(r.getRequestMethod(), originalExchange.getRequestMethod());
      return r.with("x-foo", List.of("bar"));
    });
    var server = com.beeico.bixi.TestServers.create(new InetSocketAddress(LOOPBACK_ADDR, 0), 10);
    var context = server.createContext("/", handler);
    context.addFilter(captureFilter);
    context.addFilter(adaptFilter);
    server.start();
    try (var client = HttpClient.newBuilder().proxy(NO_PROXY).build()) {
      var request = HttpRequest.newBuilder(uri(server, "")).build();
      var response = client.send(request, HttpResponse.BodyHandlers.ofString());
      assertEquals(response.statusCode(), 200);
      assertEquals(response.body(), "bar");
    } finally {
      server.stop(0);
    }
  }

  // --- infra ---

  static URI uri(AbstractHttpServer server, String path) {
    return URI.create("http://localhost:%s/%s".formatted(server.getAddress().getPort(), path));
  }

  /**
   * A test handler that discards the request and sends a response
   */
  static class EchoHandler implements HttpHandler {

    @Override
    public void handle(HttpExchange exchange) throws IOException {
      try (InputStream is = exchange.getRequestBody(); OutputStream os = exchange.getResponseBody()) {
        is.readAllBytes();
        var resp = "hello world".getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(200, resp.length);
        os.write(resp);
      }
    }

  }

  /**
   * A handler that compares the adapted exchange with the original exchange,
   * before discarding the request and returning the test request header value.
   */
  static class CompareStateAndEchoHandler implements HttpHandler {

    @Override
    public void handle(HttpExchange exchange) throws IOException {
      assertEquals(exchange.getLocalAddress(), originalExchange.getLocalAddress());
      assertEquals(exchange.getRemoteAddress(), originalExchange.getRemoteAddress());
      assertEquals(exchange.getProtocol(), originalExchange.getProtocol());
      assertEquals(exchange.getPrincipal(), originalExchange.getPrincipal());
      assertEquals(exchange.getHttpContext(), originalExchange.getHttpContext());
      assertEquals(exchange.getRequestMethod(), originalExchange.getRequestMethod());
      assertEquals(exchange.target().toURI(), originalExchange.target().toURI());
      assertEquals(exchange.getRequestBody(), originalExchange.getRequestBody());
      assertEquals(exchange.getResponseHeaders(), originalExchange.getResponseHeaders());
      assertEquals(exchange.getResponseCode(), originalExchange.getResponseCode());
      assertEquals(exchange.getResponseBody(), originalExchange.getResponseBody());
      assertEquals(exchange.getAttribute(ATTR), originalExchange.getAttribute(ATTR));
      assertNotEquals(originalExchange.getRequestHeaders(), exchange.getRequestHeaders());

      exchange.setAttribute(ATTR, "barbar");
      assertEquals(exchange.getAttribute(ATTR), originalExchange.getAttribute(ATTR));

      try (InputStream is = exchange.getRequestBody(); OutputStream os = exchange.getResponseBody()) {
        is.readAllBytes();
        List<String> fooValues = exchange.getRequestHeaders().get("x-foo");
        if (fooValues == null) {
          throw new AssertionError("x-foo header missing in filter test exchange");
        }
        var resp = fooValues.getFirst().getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(200, resp.length);
        os.write(resp);
      }
    }

  }

  /**
   * A test handler that does nothing
   */
  static class NoResponseHandler implements HttpHandler {

    @Override
    public void handle(HttpExchange exchange) { /* no-op callback */ }

  }

}
