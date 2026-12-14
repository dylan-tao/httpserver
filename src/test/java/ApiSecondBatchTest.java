import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.IdentityHashMap;
import java.util.Map;
import org.testng.annotations.Test;
import com.beeico.httpserver.api.AttributeKey;
import com.beeico.httpserver.api.HeaderMap;
import com.beeico.httpserver.api.HttpContext;
import com.beeico.httpserver.api.HttpExchange;
import com.beeico.httpserver.api.HttpPrincipal;
import com.beeico.httpserver.api.RequestBody;
import com.beeico.httpserver.api.RequestTarget;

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
    assertTrue(h2.toURI() == h2.toURI());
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

    exchange.responseBody().length(42);
    assertEquals(exchange.responseCode, 200);
    assertEquals(exchange.responseLength, 42L);
    exchange.responseBody().chunked();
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
    assertFalse(exchange.stringAttributes.containsKey("marker"));
  }

  private static final class TestExchange extends HttpExchange {

    private final ByteArrayOutputStream body = new ByteArrayOutputStream();

    private final Map<String, Object> stringAttributes = new IdentityHashMap<>();

    private final IdentityHashMap<AttributeKey<?>, Object> typedAttributes = new IdentityHashMap<>();

    private final HeaderMap requestHeaders = new HeaderMap();

    private final HeaderMap responseHeaders = new HeaderMap();

    private int responseCode = -1;

    private long responseLength = Long.MIN_VALUE;

    TestExchange(byte[] requestBody) {
      this.requestBody = requestBody;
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
    public URI getRequestURI() { return URI.create("http://localhost/a"); }

    @Override
    public RequestTarget getRequestTarget() { return RequestTarget.ofRaw("/a"); }

    @Override
    public String getRequestMethod() { return "GET"; }

    @Override
    public String getProtocol() { return "HTTP/1.1"; }

    @Override
    public HttpContext getHttpContext() { return null; }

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
    public Object getAttribute(String name) {
      return stringAttributes.get(name);
    }

    @Override
    public void setAttribute(String name, Object value) {
      if (value == null) {
        stringAttributes.remove(name);
      } else {
        stringAttributes.put(name, value);
      }
    }

    @Override
    public <T> T getAttribute(AttributeKey<T> key) {
      @SuppressWarnings("unchecked")
      T value = (T) typedAttributes.get(key);
      return value;
    }

    @Override
    public <T> void setAttribute(AttributeKey<T> key, T value) {
      if (value == null) {
        typedAttributes.remove(key);
      } else {
        typedAttributes.put(key, value);
      }
    }

    @Override
    public HttpPrincipal getPrincipal() { return null; }

    @Override
    public void setPrincipal(HttpPrincipal principal) {}

    @Override
    public void close() {}

  }

}
