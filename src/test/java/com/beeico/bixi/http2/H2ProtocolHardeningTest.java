package com.beeico.bixi.http2;

import com.beeico.bixi.api.AbstractHttpServer;
import com.beeico.bixi.http2.hpack.HpackContext;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * P0 protocol-correctness regressions: HEAD rejects must not carry a body,
 * a HEADERS+END_STREAM request must honor its declared Content-Length,
 * zero-increment WINDOW_UPDATE and ENABLE_PUSH=1 must be scoped correctly,
 * response commit must strip hop-by-hop headers, and :authority/Host must
 * agree.
 */
public class H2ProtocolHardeningTest {

  private AbstractHttpServer server;

  @BeforeEach
  void setUp() throws IOException {
    server = com.beeico.bixi.TestServers.createH2c(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/echo", exchange -> {
      byte[] body = exchange.getRequestBody().readAllBytes();
      exchange.sendResponseHeaders(200, body.length);
      try (var os = exchange.getResponseBody()) {
        os.write(body);
      }
    });
    // consumes the body, answers without one: upload probes never depend
    // on the window-limited response path
    server.createContext("/sink", exchange -> {
      exchange.getRequestBody().readAllBytes();
      exchange.sendResponseHeaders(200, -1);
    });
    server.createContext("/hop", exchange -> {
      exchange.getResponseHeaders().set("Connection", "X-Foo");
      exchange.getResponseHeaders().set("X-Foo", "bar");
      exchange.getResponseHeaders().set("Transfer-encoding", "chunked");
      exchange.sendResponseHeaders(200, 3);
      try (var os = exchange.getResponseBody()) {
        os.write("abc".getBytes(StandardCharsets.UTF_8));
      }
    });
    server.start();
  }

  @AfterEach
  void tearDown() {
    if (server != null) {
      server.stop(0);
    }
  }

  /** HEAD on a rejected (404) stream: headers say Content-length, but no DATA may follow */
  @Test
  public void testHeadRejectHasNoBody() throws Exception {
    try (H2Client client = new H2Client(server.getAddress().getPort())) {
      int stream = client.sendRequest("HEAD", "/nope", true);
      var response = client.awaitResponse(stream);
      Assertions.assertEquals(response.status(), 404);
      Assertions.assertEquals(response.data().length, 0, "a HEAD reject must not carry DATA frames");
    }
  }

  /**
   * HEADERS+END_STREAM with a declared Content-length and no DATA frames:
   * a stream error (RST PROTOCOL_ERROR), not a dispatched request, and the
   * connection stays usable
   */
  @Test
  public void testHeadersEndStreamContentLengthMismatch() throws Exception {
    try (H2Client client = new H2Client(server.getAddress().getPort())) {
      // field NAMES must be lowercase in h2 (RFC 9113 8.1.2) - an
      // upper-case name is itself a connection-level PROTOCOL_ERROR
      int stream = client.sendRequest("POST", "/echo", true, "content-length", "5");
      var response = client.awaitResponse(stream);
      Assertions.assertFalse(response.goaway(),
          "a request-side CL mismatch is stream-scoped (goaway code " + client.goawayErrorCode + ")");
      Assertions.assertNotNull(response.rstErrorCode(), "stream must be reset");
      Assertions.assertEquals(response.rstErrorCode().intValue(), H2Client.PROTOCOL_ERROR);

      int stream2 = client.sendRequest("GET", "/echo", true);
      var response2 = client.awaitResponse(stream2);
      Assertions.assertFalse(response2.goaway());
      Assertions.assertEquals(response2.status(), 200, "connection must stay usable after the stream error");
    }
  }

  /**
   * RFC 9113 8.1.2.6: DATA pushing total body past the declared
   * Content-Length is a stream error checked on EVERY frame, not deferred
   * to END_STREAM. Declaring 5 and sending 10 must reset as soon as the
   * sixth byte arrives - waiting for END_STREAM would hand the excess to
   * the handler and (with no END_STREAM) never fire at all: a smuggling
   * differential with a strict front proxy.
   */
  @Test
  public void testDataOverDeclaredContentLengthResetsImmediately() throws Exception {
    try (H2Client client = new H2Client(server.getAddress().getPort())) {
      int stream = client.sendRequest("POST", "/sink", false, "content-length", "5");
      client.sendData(stream, "12345".getBytes(StandardCharsets.US_ASCII), false); // exactly 5, ok
      client.sendData(stream, "67890".getBytes(StandardCharsets.US_ASCII), false); // 6th..10th -> over
      var response = client.awaitResponse(stream);
      Assertions.assertFalse(response.goaway(), "over-length DATA must stay stream-scoped");
      Assertions.assertNotNull(response.rstErrorCode(), "the over-length stream must be reset before END_STREAM");
      Assertions.assertEquals(response.rstErrorCode().intValue(), H2Client.PROTOCOL_ERROR);

      int stream2 = client.sendRequest("GET", "/echo", true);
      Assertions.assertEquals(client.awaitResponse(stream2).status(), 200, "connection must stay usable");
    }
  }

  /**
   * RFC 9112 6.3 / RFC 9113 8.3.1: Content-Length is 1*DIGIT. "-1" is the
   * server's internal sentinel for "not declared"; a client-supplied "-1"
   * must be a stream error, never silently treated as absent (which would
   * skip the body consistency check entirely).
   */
  @Test
  public void testNegativeContentLengthIsStreamError() throws Exception {
    try (H2Client client = new H2Client(server.getAddress().getPort())) {
      int stream = client.sendRequest("POST", "/echo", true, "content-length", "-1");
      var response = client.awaitResponse(stream);
      Assertions.assertFalse(response.goaway(), "an invalid content-length is stream-scoped");
      Assertions.assertNotNull(response.rstErrorCode(), "stream must be reset");
      Assertions.assertEquals(response.rstErrorCode().intValue(), H2Client.PROTOCOL_ERROR);
      Assertions.assertEquals(client.awaitResponse(client.sendRequest("GET", "/echo", true)).status(), 200,
          "connection must stay usable");
    }
  }

  /** like the negative case, a plus-prefixed length ("+5") is not 1*DIGIT */
  @Test
  public void testPlusPrefixedContentLengthIsStreamError() throws Exception {
    try (H2Client client = new H2Client(server.getAddress().getPort())) {
      int stream = client.sendRequest("POST", "/echo", true, "content-length", "+5");
      var response = client.awaitResponse(stream);
      Assertions.assertFalse(response.goaway());
      Assertions.assertNotNull(response.rstErrorCode());
      Assertions.assertEquals(response.rstErrorCode().intValue(), H2Client.PROTOCOL_ERROR);
      Assertions.assertEquals(client.awaitResponse(client.sendRequest("GET", "/echo", true)).status(), 200,
          "connection must stay usable");
    }
  }

  /**
   * a Content-Length of 1*DIGIT that overflows long must be rejected at
   * decode. Otherwise parseExpectedSize returns its -2 sentinel, which
   * skips the immediate DATA-over-length reset and hands body bytes to
   * the handler - a boundary differential against a strict front proxy.
   */
  @Test
  public void testOverflowingContentLengthIsStreamError() throws Exception {
    try (H2Client client = new H2Client(server.getAddress().getPort())) {
      int stream = client.sendRequest("POST", "/echo", true, "content-length", "99999999999999999999999");
      var response = client.awaitResponse(stream);
      Assertions.assertFalse(response.goaway(), "an out-of-range CL is stream-scoped");
      Assertions.assertNotNull(response.rstErrorCode(), "stream must be reset");
      Assertions.assertEquals(response.rstErrorCode().intValue(), H2Client.PROTOCOL_ERROR);
      Assertions.assertEquals(client.awaitResponse(client.sendRequest("GET", "/echo", true)).status(), 200,
          "connection must stay usable");
    }
  }

  /**
   * RFC 9110 5.6.2 via RFC 9113 8.3.1: :method is a token; whitespace inside
   * the method would be a routing differential against h1 (which now rejects it)
   */
  @Test
  public void testMethodWithWhitespaceIsStreamError() throws Exception {
    try (H2Client client = new H2Client(server.getAddress().getPort())) {
      int stream = client.sendRawRequest(":method", "GE T", ":scheme", "http", ":path", "/echo", ":authority", "127.0.0.1");
      var response = client.awaitResponse(stream);
      Assertions.assertFalse(response.goaway(), "an invalid :method is stream-scoped");
      Assertions.assertNotNull(response.rstErrorCode(), "stream must be reset");
      Assertions.assertEquals(response.rstErrorCode().intValue(), H2Client.PROTOCOL_ERROR);
      Assertions.assertEquals(client.awaitResponse(client.sendRequest("GET", "/echo", true)).status(), 200,
          "connection must stay usable");
    }
  }

  /**
   * RFC 9113 8.3.1: a field name is a token. a name carrying a non-token
   * byte (a space here, controls and 0x7F+ the same) must end the stream
   * with PROTOCOL_ERROR at decode, not ride into the request HeaderMap and
   * surface later as a write-side normalize RuntimeException - a 500 for
   * what is purely client input
   */
  @Test
  public void testNonTokenFieldNameIsStreamError() throws Exception {
    try (H2Client client = new H2Client(server.getAddress().getPort())) {
      int stream = client.sendRequest("GET", "/echo", true, "bad name", "v");
      var response = client.awaitResponse(stream);
      Assertions.assertFalse(response.goaway(),
          "an illegal field name is stream-scoped (goaway code " + client.goawayErrorCode + ")");
      Assertions.assertNotNull(response.rstErrorCode(), "stream must be reset");
      Assertions.assertEquals(response.rstErrorCode().intValue(), H2Client.PROTOCOL_ERROR);

      int stream2 = client.sendRequest("GET", "/echo", true);
      Assertions.assertEquals(client.awaitResponse(stream2).status(), 200, "connection must stay usable");
    }
  }

  /**
   * RFC 9113 8.3.1: a field value must not contain CR/LF/NUL. Such a value
   * must be a stream-scoped PROTOCOL_ERROR; letting HeaderMap's CRLF guard
   * throw IllegalArgumentException would escape as a connection GOAWAY
   * and kill every other multiplexed stream.
   */
  @Test
  public void testFieldValueWithCRLFIsStreamError() throws Exception {
    try (H2Client client = new H2Client(server.getAddress().getPort())) {
      int stream = client.sendRawRequest(":method", "GET", ":scheme", "http", ":path", "/echo", ":authority", "127.0.0.1",
          "x-bad", "line1\r\nline2");
      var response = client.awaitResponse(stream);
      Assertions.assertFalse(response.goaway(),
          "a bad field value must be stream-scoped (goaway " + client.goawayErrorCode + ")");
      Assertions.assertNotNull(response.rstErrorCode(), "stream must be reset");
      Assertions.assertEquals(response.rstErrorCode().intValue(), H2Client.PROTOCOL_ERROR);
      Assertions.assertEquals(client.awaitResponse(client.sendRequest("GET", "/echo", true)).status(), 200,
          "connection must stay usable");
    }
  }

  /**
   * RFC 9113 6.4: "RST_STREAM frames MUST NOT be sent for a stream in the
   * idle state. If a RST_STREAM frame identifying an idle stream is
   * received, the recipient MUST treat this as a connection error of type
   * PROTOCOL_ERROR." This is deliberately a connection error (unlike a
   * stream-scoped RST on a closed stream), so the whole connection is torn
   * down and the high-water mark must NOT be advanced by the offending RST.
   */
  @Test
  public void testRstOnIdleStreamIsConnectionError() throws Exception {
    try (H2Client client = new H2Client(server.getAddress().getPort())) {
      int live = client.sendRequest("GET", "/echo", true);
      Assertions.assertEquals(client.awaitResponse(live).status(), 200, "baseline stream must succeed");

      // stream 3 was never opened (idle), and 3 > lastSeenStreamId=1
      client.sendRstStream(3, H2Client.CANCEL);
      var response = client.awaitResponse(3);
      Assertions.assertTrue(response.goaway(), "RST on an idle stream must be a connection error (GOAWAY)");
      Assertions.assertEquals(client.goawayErrorCode, H2Client.PROTOCOL_ERROR,
          "the GOAWAY on an idle-stream RST must carry PROTOCOL_ERROR");
    }
  }

  /**
   * zero-increment WINDOW_UPDATE on a stream: RFC 9113 6.9 - a STREAM
   * error (RST on that stream only), never a connection GOAWAY
   */
  @Test
  public void testZeroWindowUpdateOnStreamIsStreamScoped() throws Exception {
    try (H2Client client = new H2Client(server.getAddress().getPort())) {
      int stream = client.sendRequest("POST", "/sink", false);
      client.writeRawFrame(H2Client.TYPE_WINDOW_UPDATE, 0, stream, new byte[4]);
      var response = client.awaitResponse(stream);
      Assertions.assertFalse(response.goaway(), "zero stream increment must not GOAWAY the connection");
      Assertions.assertNotNull(response.rstErrorCode(), "the stream must be reset");
      Assertions.assertEquals(response.rstErrorCode().intValue(), H2Client.PROTOCOL_ERROR);

      int stream2 = client.sendRequest("GET", "/echo", true);
      var response2 = client.awaitResponse(stream2);
      Assertions.assertFalse(response2.goaway());
      Assertions.assertEquals(response2.status(), 200, "connection must stay usable after the stream reset");
    }
  }

  /** zero-increment WINDOW_UPDATE on stream 0: a CONNECTION error (GOAWAY PROTOCOL_ERROR) */
  @Test
  public void testZeroWindowUpdateOnConnectionIsConnectionScoped() throws Exception {
    try (H2Client client = new H2Client(server.getAddress().getPort())) {
      client.writeRawFrame(H2Client.TYPE_WINDOW_UPDATE, 0, 0, new byte[4]);
      int stream = client.sendRequest("GET", "/echo", true);
      var response = client.awaitResponse(stream);
      Assertions.assertTrue(response.goaway(), "zero connection increment must GOAWAY");
      Assertions.assertEquals(client.goawayErrorCode, H2Client.PROTOCOL_ERROR);
    }
  }

  /**
   * SETTINGS_ENABLE_PUSH=1 from a client: an accepted permission the server simply never uses. RFC 9113
   * 6.5.2 bounds the domain to {0, 1}, so GOAWAYing a conforming client that grants push would break
   * interop for zero benefit
   */
  @Test
  public void testEnablePushOneIsAccepted() throws Exception {
    try (H2Client client = new H2Client(server.getAddress().getPort())) {
      byte[] payload = {0x00, 0x02, 0x00, 0x00, 0x00, 0x01};
      client.writeRawFrame(H2Client.TYPE_SETTINGS, 0, 0, payload);
      int stream = client.sendRequest("GET", "/echo", true);
      var response = client.awaitResponse(stream);
      Assertions.assertFalse(response.goaway(), "ENABLE_PUSH=1 is inside the RFC value domain, not a connection error");
      Assertions.assertEquals(response.status(), 200, "the push permission must not disturb ordinary requests");
    }
  }

  /** SETTINGS_ENABLE_PUSH=2: outside the {0,1} domain, so a connection error PROTOCOL_ERROR (RFC 9113 6.5.2) */
  @Test
  public void testEnablePushTwoIsProtocolError() throws Exception {
    try (H2Client client = new H2Client(server.getAddress().getPort())) {
      byte[] payload = {0x00, 0x02, 0x00, 0x00, 0x00, 0x02};
      client.writeRawFrame(H2Client.TYPE_SETTINGS, 0, 0, payload);
      int stream = client.sendRequest("GET", "/echo", true);
      var response = client.awaitResponse(stream);
      Assertions.assertTrue(response.goaway(), "ENABLE_PUSH=2 must be a connection error");
      Assertions.assertEquals(client.goawayErrorCode, H2Client.PROTOCOL_ERROR);
    }
  }

  /**
   * SETTINGS_MAX_CONCURRENT_STREAMS=0xFFFFFFFF: RFC 9113 6.5.2 bounds no
   * domain for this setting beyond the 4-byte field - the full width is the
   * canonical "as many as you can" spelling, and GOAWAYing it would kill
   * connections from conforming clients. this server opens no streams, so the
   * value has no consumer either way
   */
  @Test
  public void testMaxConcurrentStreamsFullRangeIsAccepted() throws Exception {
    try (H2Client client = new H2Client(server.getAddress().getPort())) {
      byte[] payload = {0x00, 0x03, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF};
      client.writeRawFrame(H2Client.TYPE_SETTINGS, 0, 0, payload);
      int stream = client.sendRequest("GET", "/echo", true);
      var response = client.awaitResponse(stream);
      Assertions.assertFalse(response.goaway(), "0xFFFFFFFF is inside the value domain, not a connection error");
      Assertions.assertEquals(response.status(), 200);
    }
  }

  /** a request without :authority is malformed: a clean 400, not an INTERNAL_ERROR reset */
  @Test
  public void testMissingAuthorityRejected400() throws Exception {
    try (H2Client client = new H2Client(server.getAddress().getPort())) {
      int stream = client.sendRawRequest(":method", "GET", ":scheme", "http", ":path", "/echo");
      var response = client.awaitResponse(stream);
      Assertions.assertFalse(response.goaway());
      Assertions.assertEquals(response.status(), 400, "missing :authority must be a clean 400");
    }
  }

  /** Host disagreeing with :authority is malformed (RFC 9113 8.3.1): 400 */
  @Test
  public void testHostAuthorityMismatchRejected400() throws Exception {
    try (H2Client client = new H2Client(server.getAddress().getPort())) {
      int stream = client.sendRawRequest(":method", "GET", ":scheme", "http", ":path", "/echo", ":authority", "127.0.0.1",
          "host", "evil.example.com");
      var response = client.awaitResponse(stream);
      Assertions.assertFalse(response.goaway());
      Assertions.assertEquals(response.status(), 400, "Host != :authority must be a clean 400");
    }
  }

  /**
   * RFC 9113 8.3: every request pseudo-header appears at most once. routing on
   * the first :authority while a front entity trusts the last is the same
   * caching/smuggling differential the Host check above closes
   */
  @Test
  public void testDuplicateAuthorityIsStreamError() throws Exception {
    try (H2Client client = new H2Client(server.getAddress().getPort())) {
      int stream = client.sendRawRequest(":method", "GET", ":scheme", "http", ":path", "/echo", ":authority", "127.0.0.1",
          ":authority", "other.example.com");
      var response = client.awaitResponse(stream);
      Assertions.assertFalse(response.goaway(), "a malformed request is scoped to its stream");
      Assertions.assertEquals(response.rstErrorCode(), Integer.valueOf(H2Client.PROTOCOL_ERROR),
          "a duplicated :authority must reset the stream, not be served");
    }
  }

  /**
   * RFC 9113 8.3.1: an h2 request target is always origin-form. an
   * absolute-form :path is a malformed request, not a path named "http:"
   */
  @Test
  public void testNonOriginFormPathIsStreamError() throws Exception {
    try (H2Client client = new H2Client(server.getAddress().getPort())) {
      int stream = client.sendRawRequest(":method", "GET", ":scheme", "http", ":path", "http://127.0.0.1/echo", ":authority",
          "127.0.0.1");
      var response = client.awaitResponse(stream);
      Assertions.assertFalse(response.goaway());
      Assertions.assertEquals(response.rstErrorCode(), Integer.valueOf(H2Client.PROTOCOL_ERROR),
          ":path must be origin-form: " + response.rstErrorCode());
    }
  }

  /**
   * a client-originated PUSH_PROMISE carries a header block no other branch
   * decodes. skipping that block desyncs the connection-wide HPACK dynamic
   * table, so every LATER request on the connection would be indexed
   * against entries the client never inserted. RFC 9113 6.7 makes it a
   * connection error, which also makes the desync moot
   */
  @Test
  public void testClientPushPromiseIsConnectionError() throws Exception {
    try (H2Client client = new H2Client(server.getAddress().getPort())) {
      byte[] block = H2Client.encodeHeaders("x-promise", "1");
      byte[] payload = new byte[4 + block.length];
      payload[3] = 2; // promised stream id (server ids are even)
      System.arraycopy(block, 0, payload, 4, block.length);
      client.writeRawFrame(H2Client.TYPE_PUSH_PROMISE, H2Client.FLAG_END_HEADERS, 3, payload);
      int stream = client.sendRequest("GET", "/echo", true);
      var response = client.awaitResponse(stream);
      Assertions.assertTrue(response.goaway(), "PUSH_PROMISE must GOAWAY rather than be skipped undecoded");
      Assertions.assertEquals(client.goawayErrorCode, H2Client.PROTOCOL_ERROR);
    }
  }

  /** handler-set hop-by-hop headers (and Connection-named fields) must not reach the wire */
  @Test
  public void testHopByHopHeadersStripped() throws Exception {
    try (H2Client client = new H2Client(server.getAddress().getPort())) {
      int stream = client.sendRequest("GET", "/hop", true);
      var response = client.awaitResponse(stream);
      Assertions.assertEquals(response.status(), 200);
      List<String> names = decodeHeaderNames(response.headers());
      Assertions.assertFalse(names.contains("connection"), "Connection must be stripped: " + names);
      Assertions.assertFalse(names.contains("x-foo"), "Connection-named fields must be stripped: " + names);
      Assertions.assertFalse(names.contains("transfer-encoding"), "Transfer-encoding must be stripped: " + names);
    }
  }

  /**
   * decode the header NAMES of a server response block: the server
   * encodes :status indexed and regular names either via the static table
   * or as literal-without-indexing (possibly Huffman-coded payloads)
   */
  static List<String> decodeHeaderNames(byte[] block) throws IOException {
    List<String> names = new ArrayList<>();
    if (block == null) {
      return names;
    }
    HpackContext staticTable = new HpackContext(0);
    int i = 0;
    while (i < block.length) {
      int b = block[i] & 0xFF;
      if ((b & 0x80) != 0) {
        // indexed field, 7-bit prefix (static indices are < 127)
        int index = b & 0x7F;
        var field = staticTable.getHeaderField(index);
        if (field == null) {
          throw new IOException("unexpected dynamic-table index " + index + " at " + i);
        }
        names.add(field.getName());
        i += 1;
        continue;
      }
      String name;
      if ((b & 0xC0) == 0x40) {
        // literal with incremental indexing, 6-bit name prefix
        int[] pos = {i};
        int index = readVarint(block, pos, 6);
        name = index == 0 ? decodeLiteral(block, pos) : staticTable.getHeaderField(index).getName();
        i = decodeSkipValue(block, pos[0]);
      } else {
        // literal without/never indexing, 4-bit name prefix
        int[] pos = {i};
        int index = readVarint(block, pos, 4);
        name = index == 0 ? decodeLiteral(block, pos) : staticTable.getHeaderField(index).getName();
        i = decodeSkipValue(block, pos[0]);
      }
      names.add(name);
    }
    return names;
  }

  /** 4/6/7-bit prefix varint: returns (value << 32) | nextIndex packed like the server decoder */
  private static int readVarint(byte[] block, int[] pos, int prefixBits) {
    int i = pos[0];
    int value = block[i] & ((1 << prefixBits) - 1);
    i++;
    if (value < (1 << prefixBits) - 1) {
      pos[0] = i;
      return value;
    }
    int m = 0;
    int b;
    do {
      b = block[i++] & 0xFF;
      value += (b & 0x7F) << m;
      m += 7;
    } while ((b & 0x80) != 0);
    pos[0] = i;
    return value;
  }

  /** decode a length-prefixed literal string (raw or Huffman); advances pos past it */
  private static String decodeLiteral(byte[] block, int[] pos) throws IOException {
    int i = pos[0];
    boolean huffman = (block[i] & 0x80) != 0;
    int[] lenPos = {i};
    int len = readVarint(block, lenPos, 7);
    pos[0] = lenPos[0] + len;
    try {
      if (huffman) {
        return com.beeico.bixi.http2.hpack.HuffmanCodec.decode(block, lenPos[0], len);
      }
      return new String(block, lenPos[0], len, StandardCharsets.US_ASCII);
    } catch (com.beeico.bixi.http2.Http2Exception e) {
      throw new IOException(e);
    }
  }

  /** skip (without decoding) the value literal starting at i; returns the next offset */
  private static int decodeSkipValue(byte[] block, int i) throws IOException {
    int[] pos = {i};
    decodeLiteral(block, pos);
    return pos[0];
  }

}
