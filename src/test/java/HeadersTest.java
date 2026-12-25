/*
 * Copyright (c) 2020, 2021, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * This code is free software; you can redistribute it and/or modify it
 * under the terms of the GNU General Public License version 2 only, as
 * published by the Free Software Foundation.  Oracle designates this
 * particular file as subject to the "Classpath" exception as provided
 * by Oracle in the LICENSE file that accompanied this code.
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

import com.beeico.bixi.api.AttributeStore;
import com.beeico.bixi.api.HeaderMap;
import com.beeico.bixi.api.AbstractHttpContext;
import com.beeico.bixi.api.HttpExchange;
import com.beeico.bixi.api.HttpHandler;
import com.beeico.bixi.api.HttpPrincipal;
import com.beeico.bixi.api.AbstractHttpServer;
import com.beeico.bixi.api.RequestTarget;
import com.beeico.bixi.api.ServerConfig;
import com.beeico.bixi.testutil.URIBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import static java.net.http.HttpClient.Builder.NO_PROXY;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Tests for the project-owned HeaderMap API (no Map compatibility surface). */
public class HeadersTest {

  static final Class<IllegalArgumentException> IAE = IllegalArgumentException.class;

  static final Class<IOException> IOE = IOException.class;

  static final Class<NullPointerException> NPE = NullPointerException.class;

  @Test
  public void testDefaultConstructor() {
    assertTrue(new HeaderMap().isEmpty());
  }

  @Test
  public void testNormalizeFastPathAndSnapshot() {
    String canonical = "Content-type";
    assertSame(HeaderMap.normalize(canonical), canonical);
    assertEquals(HeaderMap.normalize("content-TYPE"), canonical);
    assertThrows(IAE, () -> HeaderMap.normalize("\rContent-Type"));

    HeaderMap source = new HeaderMap();
    source.set("Host", "example.com");
    HeaderMap snapshot = source.snapshot();
    source.set("Host", "changed.example");
    assertEquals(snapshot.getFirst("Host"), "example.com");
  }

  @Test
  public void testWithUsesOverlayWithoutMutatingSource() {
    HeaderMap source = new HeaderMap();
    source.set("Host", "example.com");
    source.set("X-Test", "a");

    HttpExchange adapted = new HeaderOnlyExchange(source).with("x-test", List.of("b"));
    HeaderMap view = adapted.getRequestHeaders();
    assertEquals(view.getFirst("X-Test"), "b");
    assertEquals(view.getFirst("Host"), "example.com");
    assertEquals(source.getFirst("X-Test"), "a");
    assertEquals(source.size(), 2);

    view.set("X-Added", "c");
    assertEquals(view.getFirst("X-Added"), "c");
    assertEquals(view.size(), 3);
    assertFalse(source.containsKey("X-Added"));
  }

  @Test
  public void testOverlayIterationAndSnapshotBeforeMutation() {
    HeaderMap source = new HeaderMap();
    source.set("Host", "example.com");
    source.set("X-Test", "a");

    HeaderMap view = new HeaderOnlyExchange(source).with("x-test", List.of("b")).requestHeaders();
    assertEquals(view.size(), 2);
    assertEquals(view.get("X-Test"), List.of("b"));

    List<String> keys = new ArrayList<>();
    view.forEachRaw((key, value) -> keys.add(key));
    assertTrue(keys.contains("Host"));
    assertTrue(keys.contains(HeaderMap.normalize("X-Test")));

    HeaderMap copy = new HeaderMap(view);
    assertEquals(copy.getFirst("X-Test"), "b");
    assertEquals(copy.getFirst("Host"), "example.com");
    assertEquals(copy.size(), 2);
  }

  @Test
  public void testOverlayEmptyValuesAndRemoveAreIsolated() {
    HeaderMap source = new HeaderMap();
    source.set("Host", "example.com");
    source.set("X-Remove", "old");

    HeaderMap view = new HeaderOnlyExchange(source).with("x-remove", List.of()).requestHeaders();
    assertTrue(view.containsKey("X-Remove"));
    assertEquals(view.get("X-Remove"), List.of());
    assertEquals(view.size(), 2);
    assertEquals(source.getFirst("X-Remove"), "old");

    view.remove("X-Remove");
    assertFalse(view.containsKey("X-Remove"));
    assertEquals(view.size(), 1);
    assertEquals(source.getFirst("X-Remove"), "old");
  }

  @Test
  public void testNestedOverlayAndSnapshotIsolation() {
    HeaderMap base = HeaderMap.of("Host", "a", "X-One", "1");
    HeaderMap first = new HeaderOnlyExchange(base).with("x-one", List.of("2")).requestHeaders();
    HeaderMap second = new HeaderOnlyExchange(first).with("host", List.of("b")).requestHeaders();

    assertEquals(second.size(), 2);
    assertEquals(second.get("X-One"), List.of("2"));
    assertEquals(second.get("Host"), List.of("b"));

    HeaderMap snapshot = second.snapshot();
    List<String> seen = new ArrayList<>();
    second.forEachRaw((key, value) -> seen.add(key));
    assertEquals(seen.size(), 2);
    assertTrue(seen.contains(HeaderMap.normalize("X-One")));
    assertTrue(seen.contains(HeaderMap.normalize("Host")));

    first.set("X-Added", "later");
    assertEquals(snapshot.size(), 2);
    assertFalse(snapshot.containsKey("X-Added"));
    assertEquals(snapshot.getFirst("Host"), "b");
    assertEquals(snapshot.getFirst("X-One"), "2");
    assertEquals(base.getFirst("Host"), "a");
    assertEquals(base.getFirst("X-One"), "1");
  }

  @Test
  public void testSnapshotIsMutableAndIndependent() {
    HeaderMap source = HeaderMap.of("Host", "example.com", "X-Test", "a");
    HeaderMap snapshot = source.snapshot();

    // snapshot is a mutable copy: mutating it is allowed and stays local
    snapshot.set("Host", "changed.example");
    snapshot.add("X-Snapshot-Only", "yes");
    assertEquals(snapshot.getFirst("Host"), "changed.example");
    assertEquals(snapshot.getFirst("X-Snapshot-Only"), "yes");

    // the source is untouched
    assertEquals(source.getFirst("Host"), "example.com");
    assertFalse(source.containsKey("X-Snapshot-Only"));
  }

  @Test
  public void testOverlayAddPutRemoveStayIsolated() {
    HeaderMap source = HeaderMap.of("Host", "example.com", "X-Test", "a");
    HeaderMap view = new HeaderOnlyExchange(source).with("x-test", List.of("b", "c")).requestHeaders();

    assertEquals(view.get("X-Test"), List.of("b", "c"));
    view.add("X-Test", "d");
    assertEquals(view.get("X-Test"), List.of("b", "c", "d"));
    assertEquals(source.get("X-Test"), List.of("a"));

    view.put("X-Put", List.of("p"));
    assertFalse(source.containsKey("X-Put"));

    view.remove("X-Test");
    assertFalse(view.containsKey("X-Test"));
    assertEquals(view.size(), 2);
    assertEquals(source.get("X-Test"), List.of("a"));
  }

  @Test
  public void testOverlayDoesNotAliasCallerValueList() {
    HeaderMap source = HeaderMap.of("X", "base");
    List<String> values = new ArrayList<>(List.of("a", "b"));
    HeaderMap view = new HeaderOnlyExchange(source).with("x", values).requestHeaders();

    values.set(0, "mutated");
    assertEquals(view.get("X"), List.of("a", "b"));
    assertEquals(source.get("X"), List.of("base"));
  }

  @Test
  public void testChainedOverlayMaterializationStable() {
    HeaderMap base = HeaderMap.of("A", "1", "B", "1", "B", "2");
    HeaderMap first = new HeaderOnlyExchange(base).with("b", List.of("3")).requestHeaders();
    HeaderMap second = new HeaderOnlyExchange(first).with("c", List.of("4")).requestHeaders();

    assertEquals(second.get("A"), List.of("1"));
    assertEquals(second.get("B"), List.of("3"));
    assertEquals(second.get("C"), List.of("4"));

    second.set("D", "5");
    assertEquals(second.get("A"), List.of("1"));
    assertEquals(second.get("B"), List.of("3"));
    assertEquals(second.get("C"), List.of("4"));
    assertEquals(second.get("D"), List.of("5"));
    assertEquals(base.get("B"), List.of("1", "2"));
    assertFalse(base.containsKey("C"));
  }

  @Test
  public void testOverlayMaterializingReads() {
    HeaderMap source = HeaderMap.of("Host", "a", "X", "1");
    HeaderMap view = new HeaderOnlyExchange(source).with("x", List.of("2")).requestHeaders();

    assertTrue(view.containsValue(List.of("2")));
    assertTrue(view.containsValue("a"));
    assertFalse(view.containsValue(List.of("1")));

    HeaderMap copy = new HeaderMap();
    view.copyInto(copy);
    assertEquals(copy.get("X"), List.of("2"));
    assertEquals(copy.get("Host"), List.of("a"));

    assertTrue(view.toString().contains("X=2"));
    assertEquals(source.get("X"), List.of("1"));
  }

  @Test
  public void testNullAndCrLfValidation() {
    HeaderMap h = new HeaderMap();
    h.add("Foo", "Bar");

    LinkedList<String> listWithNull = new LinkedList<>();
    listWithNull.add(null);

    assertThrows(NPE, () -> h.add(null, "Bar"));
    assertThrows(NPE, () -> h.add("Foo", null));
    assertThrows(NPE, () -> h.set(null, "Bar"));
    assertThrows(NPE, () -> h.set("Foo", null));
    assertThrows(NPE, () -> h.get(null));
    assertThrows(NPE, () -> h.getFirst(null));
    assertThrows(NPE, () -> h.containsKey(null));
    assertThrows(NPE, () -> h.remove(null));
    assertThrows(NPE, () -> h.put(null, List.of("Bar")));
    assertThrows(NPE, () -> h.put("Foo", null));
    assertThrows(NPE, () -> h.put("Foo", listWithNull));
    assertThrows(NPE, () -> h.containsValue(null));

    assertThrows(IAE, () -> h.add("Foo\r\n", "Bar"));
    assertThrows(IAE, () -> h.add("Foo", "Ba\r\nr"));
    assertThrows(IAE, () -> h.set("Foo", "Ba\nr"));
    assertThrows(IAE, () -> h.put("Foo", List.of("\n")));
  }

  @Test
  public void testCaseInsensitiveNormalization() {
    for (String name : List.of("Accept-Encoding", "accept-encoding", "AccePT-ENCoding", "ACCEPT-ENCODING")) {
      HeaderMap h = new HeaderMap();
      h.set(name, "gzip, deflate");
      assertTrue(h.containsKey("Accept-encoding"));
      assertTrue(h.containsNormalized("Accept-encoding"));
      assertEquals(h.getFirst("accept-ENCODING"), "gzip, deflate");
      assertEquals(h.getFirstNormalized("Accept-encoding"), "gzip, deflate");
      assertEquals(h.size(), 1);
    }
  }

  @Test
  public void testMultiValueAndNormalizedAccess() {
    HeaderMap h = new HeaderMap();
    h.add("Foo", "Bar");
    h.addNormalized("Foo", "Bazz");
    h.add("Foo", "Qux");
    assertEquals(h.get("Foo"), List.of("Bar", "Bazz", "Qux"));
    assertEquals(h.getFirst("foo"), "Bar");
    assertEquals(h.countNormalized("Foo"), 3);

    h.removeNormalized("Foo");
    assertFalse(h.containsNormalized("Foo"));
    assertEquals(h.size(), 0);
  }

  @Test
  public void testTokenLookup() {
    HeaderMap h = HeaderMap.of("Connection", "keep-alive, CLOSE", "Connection", "\tupgrade ");
    assertTrue(h.containsTokenNormalized("Connection", "close"));
    assertTrue(h.containsTokenNormalized("Connection", "Keep-Alive"));
    assertTrue(h.containsTokenNormalized("Connection", "upgrade"));
    assertFalse(h.containsTokenNormalized("Connection", "te"));
  }

  @Test
  public void testForEachRawValue() {
    HeaderMap h = HeaderMap.of("X", "a", "X", "b", "Y", "c");
    StringBuilder seen = new StringBuilder();
    h.forEachRawValue("X", seen::append);
    assertEquals(seen.toString(), "ab");
    StringBuilder none = new StringBuilder();
    h.forEachRawValue("Z", none::append);
    assertEquals(none.length(), 0);
  }

  @Test
  public void testCopyInto() {
    HeaderMap source = HeaderMap.of("a", "1", "b", "1", "b", "2");
    HeaderMap target = new HeaderMap();
    source.copyInto(target);
    assertEquals(target.get("a"), List.of("1"));
    assertEquals(target.get("b"), List.of("1", "2"));
    assertEquals(target.size(), 2);
    assertEquals(source.size(), 2);
  }

  @Test
  public void testRawSlotApi() {
    HeaderMap h = HeaderMap.of("Content-length", "5", "X-Test", "a");
    StringBuilder seen = new StringBuilder();
    for (int slot = h.nextEntry(0); slot >= 0; slot = h.nextEntry(slot + 1)) {
      seen.append(h.keyAt(slot)).append('=').append(h.rawValueAt(slot)).append(';');
    }
    assertTrue(seen.indexOf("Content-length=5;") >= 0);
    assertTrue(seen.indexOf("X-test=a;") >= 0);

    StringBuilder raw = new StringBuilder();
    h.forEachRaw((key, value) -> raw.append(key).append(':').append(value).append(';'));
    assertTrue(raw.indexOf("Content-length:5;") >= 0);
  }

  @Test
  public void testOf() {
    HeaderMap h = HeaderMap.of("a", "1", "b", "1", "b", "2", "b", "3");
    assertEquals(h.size(), 2);
    assertTrue(h.containsKey("A"));
    assertTrue(h.containsValue(List.of("1")));
    assertTrue(h.containsValue(List.of("1", "2", "3")));
    assertThrows(IAE, () -> HeaderMap.of("a"));
    assertThrows(IAE, () -> HeaderMap.of("a", "1", "b"));
  }

  @Test
  public void testToString() {
    HeaderMap h = new HeaderMap();
    h.set("Accept-Encoding", "gzip, deflate");
    assertEquals(h.toString(), "HeaderMap { {Accept-encoding=gzip, deflate} }");
  }

  public static Object[][] responseHeaders() {
    LinkedList<String> listWithNull = new LinkedList<>();
    listWithNull.add(null);
    return new Object[][] {{null, List.of("Bar")}, {"Foo", null}, {"Foo", listWithNull}};
  }

  /** Confirms sendResponseHeaders throws NPE for a null key or value; h1 answers the failed exchange with 500. */
  @ParameterizedTest
  @MethodSource("responseHeaders")
  public void testNullResponseHeaders(String headerKey, List<String> headerVal) throws Exception {
    var handler = new Handler(headerKey, headerVal);
    var server = com.beeico.bixi.TestServers.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    server.createContext("/", handler);
    server.start();
    try (var client = HttpClient.newBuilder().proxy(NO_PROXY).build()) {
      var request = HttpRequest.newBuilder(uri(server, "")).build();
      HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
      assertEquals(response.statusCode(), 500, "handler exception before commit must answer 500");
      assertEquals(throwable.get().getClass(), NPE);
      assertTrue(Arrays.stream(throwable.get().getStackTrace()).anyMatch(e -> e.getClassName().startsWith("com.beeico.bixi")));
    } finally {
      server.stop(0);
    }
  }

  private static final CompletableFuture<Throwable> throwable = new CompletableFuture<>();

  private record Handler(String headerKey, List<String> headerVal) implements HttpHandler {

    @Override
    public void handle(HttpExchange exchange) throws IOException {
      try (InputStream is = exchange.getRequestBody(); OutputStream os = exchange.getResponseBody()) {
        is.readAllBytes();
        byte[] resp = "hello world".getBytes(StandardCharsets.UTF_8);
        try {
          putHeaders(exchange.getResponseHeaders(), headerKey, headerVal);
          exchange.sendResponseHeaders(200, resp.length);
        } catch (Throwable t) {
          throwable.complete(t);
          throw t;
        }
        os.write(resp);
      }
    }

  }

  private static URI uri(AbstractHttpServer server, String path) {
    return URIBuilder.newBuilder().host("localhost").port(server.getAddress().getPort()).scheme("http").path("/" + path)
        .buildUnchecked();
  }

  private static void putHeaders(HeaderMap headers, String headerKey, List<String> headerVal) {
    headers.put(headerKey, headerVal);
  }

  private static final class HeaderOnlyExchange implements HttpExchange {

    private final HeaderMap headers;

    private final AttributeStore typedAttributes = AttributeStore.create();

    @Override
    public ServerConfig config() {
      return ServerConfig.defaults();
    }

    @Override
    public AttributeStore attributes() {
      return typedAttributes;
    }

    HeaderOnlyExchange(HeaderMap headers) {
      this.headers = headers;
    }

    @Override
    public HeaderMap getRequestHeaders() { return headers; }

    @Override
    public HeaderMap getResponseHeaders() { return null; }

    @Override
    public RequestTarget target() {
      return RequestTarget.ofRaw("/");
    }

    @Override
    public String getRequestMethod() { return "GET"; }

    @Override
    public String getProtocol() { return "HTTP/1.1"; }

    @Override
    public AbstractHttpContext getHttpContext() { return null; }

    @Override
    public InputStream getRequestBody() { return null; }

    @Override
    public OutputStream getResponseBody() { return null; }

    @Override
    public int getResponseCode() { return -1; }

    @Override
    public void sendResponseHeaders(int rCode, long responseLength) { /* no-op callback */ }

    @Override
    public InetSocketAddress getRemoteAddress() { return null; }

    @Override
    public InetSocketAddress getLocalAddress() { return null; }

    @Override
    public HttpPrincipal getPrincipal() { return null; }

    @Override
    public void close() { /* no-op callback */ }

  }

}
