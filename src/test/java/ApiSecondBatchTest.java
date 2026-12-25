import com.beeico.bixi.api.AttributeKey;
import com.beeico.bixi.api.AttributeStore;
import com.beeico.bixi.api.HeaderMap;
import com.beeico.bixi.api.AbstractHttpContext;
import com.beeico.bixi.api.HttpExchange;
import com.beeico.bixi.api.HttpPrincipal;
import com.beeico.bixi.api.RequestBody;
import com.beeico.bixi.api.RequestTarget;
import com.beeico.bixi.api.ResponseBody;
import com.beeico.bixi.api.ServerConfig;
import com.beeico.bixi.internal.ExchangeBundle;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class ApiSecondBatchTest {

  @Test
  public void testRequestTarget() {
    RequestTarget raw = RequestTarget.ofRaw("/a%2Fb?q=a%26b");
    assertEquals(raw.rawPath(), "/a%2Fb");
    assertEquals(raw.path(), "/a/b");
    assertEquals(raw.rawQuery(), "q=a%26b");
    assertEquals(raw.query(), "q=a&b");
    assertEquals(raw.toURI().getPath(), "/a/b");

    RequestTarget h2 = RequestTarget.ofComponents("https", "example.com", "/x", "y=1");
    assertEquals(h2.scheme(), "https");
    assertEquals(h2.authority(), "example.com");
    assertEquals(h2.toURI().toString(), "https://example.com/x?y=1");
    assertSame(h2.toURI(), h2.toURI());
  }

  @Test
  public void testNormalizedHeaderNameValidation() {
    HeaderMap h = new HeaderMap();
    assertThrows(IllegalArgumentException.class, () -> h.setNormalized("Bad\r\nName", "x"));
    assertThrows(IllegalArgumentException.class, () -> h.addNormalized("Bad Name", "x"));
    assertThrows(IllegalArgumentException.class, () -> h.putNormalized("Bad:Name", java.util.List.of("x")));
    // valid names still work, including h2 pseudo-headers
    h.setNormalized(":status", "200");
    h.setNormalized("X-Test", "ok");
    assertEquals(h.getFirstNormalized(":status"), "200");
    assertEquals(h.getFirstNormalized("X-Test"), "ok");
  }

  @Test
  public void testOfComponentsDecodesPathAndQuery() {
    RequestTarget t = RequestTarget.ofComponents("http", "example.com", "/a%2Fb%20c", "q=a%26b");
    assertEquals(t.rawPath(), "/a%2Fb%20c");
    assertEquals(t.rawQuery(), "q=a%26b");
    assertEquals(t.path(), "/a/b c");
    assertEquals(t.query(), "q=a&b");
    // the URI/raw view must preserve the wire encoding rather than
    // re-encoding the decoded path (where %2F would become a separator)
    assertEquals(t.toURI().toString(), "http://example.com/a%2Fb%20c?q=a%26b");
    assertEquals(t.rawTarget(), "http://example.com/a%2Fb%20c?q=a%26b");
    assertEquals(RequestTarget.ofRaw("/public/%2e%2e/admin").path(), "/admin");
    assertEquals(RequestTarget.ofRaw("/public/%zz/../admin").path(), "/public/admin");
  }

  @Test
  public void testRequestBodyBulk() throws IOException {
    RequestBody body = RequestBody.of(new ByteArrayInputStream("hello-world".getBytes(StandardCharsets.UTF_8)), 11);
    assertEquals(body.contentLength(), 11);

    ByteBuffer dst = ByteBuffer.allocate(5);
    assertEquals(body.read(dst), 5);
    dst.flip();
    assertEquals(new String(dst.array(), 0, dst.limit(), StandardCharsets.UTF_8), "hello");

    ByteArrayOutputStream out = new ByteArrayOutputStream();
    assertEquals(body.transferTo(out), 6);
    assertEquals(out.toString(StandardCharsets.UTF_8), "-world");
    body.discard();
  }

  @Test
  public void testResponseBodyWriteAndDeclarations() throws IOException {
    TestExchange exchange = new TestExchange(new byte[0]);
    exchange.responseBody().write(new ByteBuffer[] {ByteBuffer.wrap("hello".getBytes(StandardCharsets.UTF_8)),
        ByteBuffer.wrap("-world".getBytes(StandardCharsets.UTF_8))});
    assertEquals(exchange.body().toString(StandardCharsets.UTF_8), "hello-world");

    var body = exchange.responseBody();
    body.status(201).length(42);
    assertEquals(exchange.responseCode, 201);
    assertEquals(exchange.responseLength, 42L);

    body.status(202).streamed();
    assertEquals(exchange.responseCode, 202);
    // streamed commits length 0: chunked framing on h1, not a silent
    // Content-length: 0
    assertEquals(exchange.responseLength, 0L);

    body.status(204).noBody();
    assertEquals(exchange.responseCode, 204);
    assertEquals(exchange.responseLength, -1L);
  }

  @Test
  public void testResponseBodySendFile() throws IOException {
    Path file = Files.createTempFile("api-sendfile", ".txt");
    try {
      Files.writeString(file, "file-body");
      TestExchange exchange = new TestExchange(new byte[0]);
      exchange.responseBody().sendFile(file);
      assertEquals(exchange.body().toString(StandardCharsets.UTF_8), "file-body");
      assertEquals(exchange.responseCode, 200);
      assertEquals(exchange.responseLength, Files.size(file));
    } finally {
      Files.deleteIfExists(file);
    }
  }

  @Test
  public void testTypedAttributesAreIdentityScoped() {
    TestExchange exchange = new TestExchange(new byte[0]);
    AttributeKey<String> first = new AttributeKey<>("marker");
    AttributeKey<String> second = new AttributeKey<>("marker");

    assertNull(exchange.getAttribute(first));
    exchange.setAttribute(first, "v1");
    assertEquals(exchange.getAttribute(first), "v1");
    assertNull(exchange.getAttribute(second));

    exchange.setAttribute(first, null);
    assertNull(exchange.getAttribute(first));
  }

  @Test
  public void testAttributeStoreFacade() {
    TestExchange exchange = new TestExchange(new byte[0]);
    AttributeKey<String> key = new AttributeKey<>("store");
    AttributeStore store = exchange.attributes();

    assertSame(store, exchange.attributes());
    assertFalse(store.contains(key));
    store.set(key, "v1");
    assertTrue(store.contains(key));
    assertEquals(store.get(key), "v1");
    assertEquals(store.remove(key), "v1");
    assertFalse(store.contains(key));
  }

  @Test
  public void testHeaderOverrideUsesDelegatingExchange() {
    TestExchange base = new TestExchange(new byte[0]);
    base.requestHeaders().set("X-Base", "1");

    HttpExchange adapted = base.with("x-base", List.of("2"));
    assertEquals(adapted.requestHeaders().getFirst("X-Base"), "2");
    assertEquals(base.requestHeaders().getFirst("X-Base"), "1");
    assertSame(adapted.target(), base.target());
    assertSame(adapted.attributes(), base.attributes());
    assertEquals(adapted.getRequestMethod(), "GET");
  }

  /**
   * chained with() calls through delegating views must stack: an override that
   * forwards with() to the delegate re-attaches every new override to the
   * innermost exchange, silently dropping the overrides the chain already added
   */
  @Test
  public void testChainedHeaderOverridesStack() {
    TestExchange base = new TestExchange(new byte[0]);
    base.requestHeaders().set("X-Base", "1");

    HttpExchange view = base.with("x-base", List.of("2")).with("x-extra", List.of("3"));
    assertEquals(view.requestHeaders().getFirst("X-Base"), "2");
    assertEquals(view.requestHeaders().getFirst("X-Extra"), "3");
    assertNull(base.requestHeaders().getFirst("X-Extra"));
  }

  @Test
  public void testRequestTargetRawForms() {
    RequestTarget absolute = RequestTarget.ofRaw("http://example.com/a%2Fb?q=1");
    assertEquals(absolute.scheme(), "http");
    assertEquals(absolute.authority(), "example.com");
    assertEquals(absolute.path(), "/a/b");
    assertEquals(absolute.query(), "q=1");
    assertEquals(absolute.toURI().toString(), "http://example.com/a%2Fb?q=1");

    RequestTarget connect = RequestTarget.ofRaw("example.com:443");
    assertEquals(connect.authority(), "example.com:443");
    assertNull(connect.path());
    assertEquals(connect.rawTarget(), "example.com:443");
  }

  public static Object[][] rawTargets() {
    return new Object[][] {{"/plain", null, null, "/plain", null, "/plain", null, "/plain"},
        {"http://example.com", "http", "example.com", "", null, "", null, "http://example.com"},
        {"https://example.com:8443/a%2Fb?q=1", "https", "example.com:8443", "/a%2Fb", "q=1", "/a/b", "q=1",
            "https://example.com:8443/a%2Fb?q=1"},
        {"HTTP+unix://host/path", "HTTP+unix", "host", "/path", null, "/path", null, "HTTP+unix://host/path"},
        {"example.com:443", null, "example.com:443", null, null, null, null, "example.com:443"},
        {"[::1]:80", null, "[::1]:80", null, null, null, null, "//[::1]:80"},
        {"example.com:abc", null, null, "example.com:abc", null, "example.com:abc", null, "example.com:abc"},
        {"*", null, null, "*", null, "*", null, "*"}, {"/p?%41=%42", null, null, "/p", "%41=%42", "/p", "A=B", "/p?%41=%42"},};
  }

  @ParameterizedTest

  @MethodSource("rawTargets")
  public void testRequestTargetFormMatrix(String raw, String scheme, String authority, String rawPath, String rawQuery,
      String path, String query, String uri) {
    RequestTarget target = RequestTarget.ofRaw(raw);
    assertEquals(target.rawTarget(), raw);
    assertEquals(target.scheme(), scheme);
    assertEquals(target.authority(), authority);
    assertEquals(target.rawPath(), rawPath);
    assertEquals(target.rawQuery(), rawQuery);
    assertEquals(target.path(), path);
    assertEquals(target.query(), query);
    assertEquals(target.toURI().toString(), uri);
    assertSame(target.toURI(), target.toURI());
  }

  @Test
  public void testRequestTargetRejectsNullAndPreservesInvalidUriForm() {
    assertThrows(NullPointerException.class, () -> RequestTarget.ofRaw(null));
    RequestTarget bad = RequestTarget.ofRaw("/bad%zz");
    assertEquals(bad.path(), "/bad%zz");
    assertThrows(IllegalArgumentException.class, bad::toURI);
  }

  @Test
  public void testRawTargetViewCachedForComponents() {
    RequestTarget target = RequestTarget.ofComponents("https", "example.com", "/x", "y=1");
    String view = target.rawTarget();
    assertEquals(view, "https://example.com/x?y=1");
    assertSame(view, target.rawTarget());
    assertSame(target.toURI(), target.toURI());
  }

  @Test
  public void testToUriFailureIsCached() {
    RequestTarget bad = RequestTarget.ofRaw("/bad%zz");
    IllegalArgumentException first = null;
    IllegalArgumentException second = null;
    try {
      bad.toURI();
    } catch (IllegalArgumentException e) {
      first = e;
    }
    try {
      bad.toURI();
    } catch (IllegalArgumentException e) {
      second = e;
    }
    assertThrows(IllegalArgumentException.class, bad::toURI);
    assertTrue(first != null && first == second);
  }

  @Test
  public void testRequestBodyCachedPerExchange() throws Exception {
    var server = com.beeico.bixi.TestServers.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    AtomicBoolean sameBody = new AtomicBoolean();
    server.createContext("/", exchange -> {
      try (var in = exchange.getRequestBody()) {
        in.readAllBytes();
      }
      sameBody.set(exchange.requestBody() == exchange.requestBody());
      exchange.sendResponseHeaders(200, -1);
      exchange.close();
    });
    server.start();
    try (var client = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build()) {
      var request = HttpRequest.newBuilder(URI.create("http://localhost:" + server.getAddress().getPort() + "/")).build();
      var response = client.send(request, HttpResponse.BodyHandlers.discarding());
      assertEquals(response.statusCode(), 200);
      assertTrue(sameBody.get());
    } finally {
      server.stop(0);
    }
  }

  @Test
  public void testRequestBodyReadIntoDirectAndSlicedBuffers() throws IOException {
    RequestBody body = RequestBody.of(new ByteArrayInputStream("abcdef".getBytes(StandardCharsets.US_ASCII)), 6);

    ByteBuffer direct = ByteBuffer.allocateDirect(3);
    assertEquals(body.read(direct), 3);
    direct.flip();
    byte[] first = new byte[3];
    direct.get(first);
    assertEquals(new String(first, StandardCharsets.US_ASCII), "abc");

    ByteBuffer backing = ByteBuffer.wrap("xxxxdefxxxx".getBytes(StandardCharsets.US_ASCII));
    backing.position(4);
    backing.limit(7);
    ByteBuffer slice = backing.slice();
    assertEquals(body.read(slice), 3);
    assertEquals(slice.position(), 3);
    assertEquals(new String(slice.array(), slice.arrayOffset(), 3, StandardCharsets.US_ASCII), "def");
  }

  @Test
  public void testResponseBodyWriteBuffersLargeDirectAndFailureInvariant() throws IOException {
    byte[] payload = new byte[10000];
    Arrays.fill(payload, (byte) 'x');
    ByteBuffer direct = ByteBuffer.allocateDirect(payload.length);
    direct.put(payload);
    direct.flip();

    ByteArrayOutputStream out = new ByteArrayOutputStream();
    ResponseBody.writeBuffers(out, new ByteBuffer[] {direct});
    assertEquals(direct.position(), payload.length);
    assertEquals(out.toString(StandardCharsets.ISO_8859_1), new String(payload, StandardCharsets.ISO_8859_1));

    ByteBuffer failingBuffer = ByteBuffer.allocateDirect(3);
    failingBuffer.put("abc".getBytes(StandardCharsets.US_ASCII));
    failingBuffer.flip();
    OutputStream failing = new OutputStream() {

      @Override
      public void write(int b) throws IOException {
        throw new IOException("boom");
      }

      @Override
      public void write(byte[] b, int off, int len) throws IOException {
        throw new IOException("boom");
      }

    };
    assertThrows(IOException.class, () -> ResponseBody.writeBuffers(failing, new ByteBuffer[] {failingBuffer}));
    assertEquals(failingBuffer.position(), 0);
  }

  @Test
  public void testWriteBuffersMixedKindsAndPositions() throws IOException {
    ByteBuffer heap = ByteBuffer.wrap("abc".getBytes(StandardCharsets.US_ASCII));

    ByteBuffer backing = ByteBuffer.wrap("xxdefxx".getBytes(StandardCharsets.US_ASCII));
    backing.position(2);
    backing.limit(5);
    ByteBuffer sliced = backing.slice();

    byte[] payload = new byte[20000];
    Arrays.fill(payload, (byte) 'z');
    ByteBuffer direct = ByteBuffer.allocateDirect(payload.length);
    direct.put(payload);
    direct.flip();

    ByteArrayOutputStream out = new ByteArrayOutputStream();
    ResponseBody.writeBuffers(out, new ByteBuffer[] {ByteBuffer.allocate(0), heap, null, sliced, direct});

    byte[] result = out.toByteArray();
    assertEquals(result.length, 6 + payload.length);
    assertEquals(new String(result, 0, 6, StandardCharsets.US_ASCII), "abcdef");
    assertEquals(heap.position(), 3);
    assertEquals(sliced.position(), 3);
    assertEquals(direct.position(), payload.length);
  }

  @Test
  public void testWriteBuffersReadOnlyDirectBuffer() throws IOException {
    byte[] payload = new byte[10000];
    Arrays.fill(payload, (byte) 'q');
    ByteBuffer direct = ByteBuffer.allocateDirect(payload.length);
    direct.put(payload);
    direct.flip();
    ByteBuffer readOnly = direct.asReadOnlyBuffer();

    ByteArrayOutputStream out = new ByteArrayOutputStream();
    ResponseBody.writeBuffers(out, new ByteBuffer[] {readOnly});
    assertEquals(readOnly.position(), payload.length);
    assertEquals(out.size(), payload.length);
  }

  @Test
  public void testWriteBuffersFailureKeepsPositionsAcrossBuffers() {
    ByteBuffer first = ByteBuffer.wrap("ok".getBytes(StandardCharsets.US_ASCII));
    byte[] payload = new byte[20000];
    Arrays.fill(payload, (byte) 'x');
    ByteBuffer direct = ByteBuffer.allocateDirect(payload.length);
    direct.put(payload);
    direct.flip();

    int[] writes = {0};
    OutputStream failing = new OutputStream() {

      @Override
      public void write(int b) {
        writes[0]++;
      }

      @Override
      public void write(byte[] b, int off, int len) throws IOException {
        if (++writes[0] >= 2) {
          throw new IOException("boom");
        }
      }

    };
    assertThrows(IOException.class, () -> ResponseBody.writeBuffers(failing, new ByteBuffer[] {first, direct}));
    assertEquals(first.position(), 2);
    assertEquals(direct.position(), 0);
  }

  @Test
  public void testResponseBodyStatusValidation() {
    TestExchange exchange = new TestExchange(new byte[0]);
    assertThrows(IllegalArgumentException.class, () -> exchange.responseBody().status(99));
    assertThrows(IllegalArgumentException.class, () -> exchange.responseBody().status(600));
  }

  public static Object[][] connectUriForms() {
    return new Object[][] {{"example.com:443", "example.com", "443", "example.com:443"},
        {"proxy.internal:8080", "proxy.internal", "8080", "proxy.internal:8080"}, {"[::1]:80", null, null, "//[::1]:80"},
        {"[2001:db8::1]:8443", null, null, "//[2001:db8::1]:8443"}};
  }

  @ParameterizedTest

  @MethodSource("connectUriForms")
  public void testConnectTargetUriCompatibility(String raw, String scheme, String port, String uri) {
    RequestTarget target = RequestTarget.ofRaw(raw);
    assertNull(target.scheme());
    assertEquals(target.authority(), raw);
    assertNull(target.rawPath());
    assertNull(target.path());
    assertNull(target.rawQuery());
    assertEquals(target.rawTarget(), raw);

    URI parsed = target.toURI();
    assertEquals(parsed.toString(), uri);
    assertEquals(parsed.getScheme(), scheme);
    if (port != null) {
      assertEquals(parsed.getSchemeSpecificPart(), port);
    }
    assertSame(target.toURI(), parsed);
  }

  @Test
  public void testExchangeFacadeDerivesFromTarget() {
    TestExchange origin = new TestExchange(new byte[0], RequestTarget.ofRaw("/a%2Fb?q=1"));
    assertEquals(origin.getRequestPath(), "/a/b");
    assertEquals(origin.getRequestRawPath(), "/a%2Fb");
    assertEquals(origin.getRequestQuery(), "q=1");
    assertEquals(origin.getRequestRawQuery(), "q=1");
    assertNull(origin.getRequestScheme());
    assertNull(origin.getRequestAuthority());
    assertEquals(origin.getRequestPath(), "/a/b");

    TestExchange absolute = new TestExchange(new byte[0], RequestTarget.ofRaw("https://example.com/x?y=2"));
    assertEquals(absolute.getRequestScheme(), "https");
    assertEquals(absolute.getRequestAuthority(), "example.com");
    assertEquals(absolute.getRequestPath(), "/x");
    assertEquals(absolute.getRequestQuery(), "y=2");

    TestExchange connect = new TestExchange(new byte[0], RequestTarget.ofRaw("example.com:443"));
    assertEquals(connect.getRequestAuthority(), "example.com:443");
    assertEquals(connect.getRequestPath(), "/");
    assertEquals(connect.getRequestRawPath(), "/");
    assertNull(connect.getRequestQuery());
    assertEquals(connect.target().toURI().getSchemeSpecificPart(), "443");

    TestExchange ipv6 = new TestExchange(new byte[0], RequestTarget.ofRaw("[::1]:80"));
    assertEquals(ipv6.target().toURI().toString(), "//[::1]:80");
  }

  @Test
  public void testAttributeStoreIdentityAndNullSemantics() {
    AttributeStore store = AttributeStore.create();
    AttributeKey<String> first = new AttributeKey<>("k");
    AttributeKey<String> second = new AttributeKey<>("k");

    assertThrows(NullPointerException.class, () -> store.get(null));
    assertThrows(NullPointerException.class, () -> store.set(null, "v"));
    assertThrows(NullPointerException.class, () -> store.remove(null));
    assertThrows(NullPointerException.class, () -> store.contains(null));

    store.set(first, null);
    assertFalse(store.contains(first));
    store.set(first, "v1");
    store.set(second, "v2");
    assertEquals(store.get(first), "v1");
    assertEquals(store.get(second), "v2");
    assertEquals(store.remove(first), "v1");
    assertFalse(store.contains(first));
    assertEquals(store.get(second), "v2");
    assertNull(store.remove(first));
    assertNull(store.get(first));
  }

  @Test
  public void testWriteBuffersArrayBackedWithOffset() throws IOException {
    ByteBuffer buffer = ByteBuffer.wrap("xxabcxx".getBytes(StandardCharsets.US_ASCII), 2, 3);
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    ResponseBody.writeBuffers(out, new ByteBuffer[] {buffer});
    assertEquals(out.toString(StandardCharsets.US_ASCII), "abc");
    assertEquals(buffer.position(), 5);
  }

  @Test
  public void testExchangeStateSharesApiReferences() {
    RequestTarget target = RequestTarget.ofRaw("/state");
    HeaderMap request = new HeaderMap();
    HeaderMap response = new HeaderMap();
    ExchangeBundle state = new ExchangeBundle(target, request, response);

    assertSame(state.target(), target);
    assertSame(state.requestHeaders(), request);
    assertSame(state.responseHeaders(), response);
    assertSame(state.attributes(), state.attributes());
    AttributeKey<String> key = new AttributeKey<>("state");
    state.attributes().set(key, "v");
    assertEquals(state.attributes().get(key), "v");
  }

  private static final class TestExchange implements HttpExchange {

    private final ByteArrayOutputStream body = new ByteArrayOutputStream();

    private final AttributeStore typedAttributes = AttributeStore.create();

    @Override
    public ServerConfig config() {
      return ServerConfig.defaults();
    }

    @Override
    public AttributeStore attributes() {
      return typedAttributes;
    }

    private final HeaderMap requestHeaders = new HeaderMap();

    private final HeaderMap responseHeaders = new HeaderMap();

    private final RequestTarget target;

    private int responseCode = -1;

    private long responseLength = Long.MIN_VALUE;

    TestExchange(byte[] requestBody) {
      this(requestBody, RequestTarget.ofRaw("/a"));
    }

    TestExchange(byte[] requestBody, RequestTarget target) {
      this.requestBody = requestBody;
      this.target = target;
    }

    private final byte[] requestBody;

    ByteArrayOutputStream body() {
      return body;
    }

    @Override
    public HeaderMap getRequestHeaders() { return requestHeaders; }

    @Override
    public HeaderMap getResponseHeaders() { return responseHeaders; }

    @Override
    public RequestTarget target() {
      return target;
    }

    @Override
    public String getRequestMethod() { return "GET"; }

    @Override
    public String getProtocol() { return "HTTP/1.1"; }

    @Override
    public AbstractHttpContext getHttpContext() { return null; }

    @Override
    public InputStream getRequestBody() { return new ByteArrayInputStream(requestBody); }

    @Override
    public OutputStream getResponseBody() { return body; }

    @Override
    public int getResponseCode() { return responseCode; }

    @Override
    public void sendResponseHeaders(int rCode, long responseLength) {
      this.responseCode = rCode;
      this.responseLength = responseLength;
    }

    @Override
    public InetSocketAddress getRemoteAddress() { return null; }

    @Override
    public InetSocketAddress getLocalAddress() { return null; }

    @Override
    public HttpPrincipal getPrincipal() { return null; }

    @Override
    public void setPrincipal(HttpPrincipal principal) { /* no-op callback */ }

    @Override
    public void close() { /* no-op callback */ }

  }

}
