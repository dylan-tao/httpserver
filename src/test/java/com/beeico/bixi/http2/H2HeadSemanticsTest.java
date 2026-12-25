package com.beeico.bixi.http2;

import com.beeico.bixi.TestServers;
import com.beeico.bixi.api.AbstractHttpServer;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

/**
 * h2 HEAD parity: a normal handler that writes the response body on a HEAD
 * stream must have the body discarded without tearing down the connection or
 * logging WARNING noise; the response Content-Length must match the GET
 * response's Content-Length.
 */
public class H2HeadSemanticsTest {

  private AbstractHttpServer server;

  private final List<LogRecord> warnings = new CopyOnWriteArrayList<>();

  private Logger rootLogger;

  private Handler capture;

  @BeforeEach
  void setUp() throws Exception {
    rootLogger = Logger.getLogger("com.beeico.bixi");
    capture = new Handler() {

      @Override
      public void publish(LogRecord logRecord) {
        if (logRecord.getLevel().intValue() >= Level.WARNING.intValue()) {
          warnings.add(logRecord);
        }
      }

      @Override
      public void flush() { /* no-op callback */ }

      @Override
      public void close() { /* no-op callback */ }

    };
    capture.setLevel(Level.ALL);
    rootLogger.addHandler(capture);

    server = TestServers.createH2c(new InetSocketAddress("127.0.0.1", 0), 0);
    // a typical handler that writes its body without special-casing HEAD
    server.createContext("/head", exchange -> {
      byte[] body = "hello".getBytes(StandardCharsets.US_ASCII);
      exchange.sendResponseHeaders(200, body.length);
      try (OutputStream os = exchange.getResponseBody()) {
        os.write(body);
      }
    });
    server.createContext("/ok", exchange -> {
      exchange.sendResponseHeaders(200, 2);
      try (OutputStream os = exchange.getResponseBody()) {
        os.write("ok".getBytes(StandardCharsets.US_ASCII));
      }
    });
    server.start();
  }

  @AfterEach
  void tearDown() {
    if (capture != null) {
      rootLogger.removeHandler(capture);
    }
    if (server != null) {
      server.stop(0);
    }
  }

  @Test
  public void handlerBodyWriteOnHeadIsDiscardedWithoutClosingConnection() throws Exception {
    try (H2Client client = new H2Client(server.getAddress().getPort())) {
      int head = client.sendRequest("HEAD", "/head", true);
      var headResponse = client.awaitResponse(head);
      Assertions.assertEquals(headResponse.status(), 200, "HEAD stream must be answered");
      Assertions.assertEquals(headResponse.data().length, 0, "HEAD must not carry a DATA body");
      Assertions.assertNull(headResponse.rstErrorCode(), "HEAD must not be reset");
      Assertions.assertFalse(headResponse.goaway(), "HEAD body suppression must not send GOAWAY");

      // the connection must survive for the next stream
      int next = client.sendRequest("GET", "/ok", true);
      var nextResponse = client.awaitResponse(next);
      Assertions.assertEquals(nextResponse.status(), 200, "a following GET on the same connection must be served");
      Assertions.assertEquals(new String(nextResponse.data(), StandardCharsets.US_ASCII), "ok");

      Assertions.assertTrue(warnings.isEmpty(), "HEAD body suppression must not log WARNING: "
          + warnings.stream().map(r -> r.getLevel() + " " + r.getLoggerName() + " " + r.getMessage()).toList());
    }
  }

  @Test
  public void headResponseCarriesContentLengthOfGet() throws Exception {
    try (H2Client client = new H2Client(server.getAddress().getPort())) {
      int get = client.sendRequest("GET", "/head", true);
      var getResponse = client.awaitResponse(get);
      Assertions.assertEquals(getResponse.status(), 200);
      Assertions.assertEquals(new String(getResponse.data(), StandardCharsets.US_ASCII), "hello");

      int head = client.sendRequest("HEAD", "/head", true);
      var headResponse = client.awaitResponse(head);
      Assertions.assertEquals(headResponse.status(), 200);
      Assertions.assertEquals(headResponse.data().length, 0);

      // decode both header blocks and compare the content-length value
      String getLength = headerValue(getResponse.headers(), "content-length");
      String headLength = headerValue(headResponse.headers(), "content-length");
      Assertions.assertEquals(headLength, getLength, "HEAD Content-length must match GET");
      Assertions.assertEquals(headLength, "5");
    }
  }

  /** minimal HPACK response header decoder for the fields asserted here */
  private static String headerValue(byte[] block, String wantedName) throws IOException {
    if (block == null) {
      return null;
    }
    var staticTable = new com.beeico.bixi.http2.hpack.HpackContext(0);
    int i = 0;
    while (i < block.length) {
      int b = block[i] & 0xFF;
      if ((b & 0x80) != 0) {
        int index = b & 0x7F;
        var field = staticTable.getHeaderField(index);
        if (field != null && wantedName.equalsIgnoreCase(field.getName())) {
          return field.getValue();
        }
        i += 1;
        continue;
      }
      int prefixBits;
      int index;
      i++;
      if ((b & 0xC0) == 0x40) {
        prefixBits = 6;
        index = b & 0x3F;
      } else {
        prefixBits = 4;
        index = b & 0x0F;
      }
      if (index == (1 << prefixBits) - 1) {
        int value = index;
        int m = 0;
        int cont;
        do {
          cont = block[i++] & 0xFF;
          value += (cont & 0x7F) << m;
          m += 7;
        } while ((cont & 0x80) != 0);
        index = value;
      }
      String name;
      if (index == 0) {
        int[] pos = {i};
        name = readString(block, pos);
        i = pos[0];
      } else {
        var field = staticTable.getHeaderField(index);
        name = field == null ? "" : field.getName();
      }
      int[] pos = {i};
      String value = readString(block, pos);
      i = pos[0];
      if (wantedName.equalsIgnoreCase(name)) {
        return value;
      }
    }
    return null;
  }

  private static String readString(byte[] block, int[] pos) throws IOException {
    int i = pos[0];
    int first = block[i++] & 0xFF;
    boolean huffman = (first & 0x80) != 0;
    int len = first & 0x7F;
    if (len == 0x7F) {
      int value = len;
      int m = 0;
      int cont;
      do {
        cont = block[i++] & 0xFF;
        value += (cont & 0x7F) << m;
        m += 7;
      } while ((cont & 0x80) != 0);
      len = value;
    }
    String out;
    try {
      out = huffman ? com.beeico.bixi.http2.hpack.HuffmanCodec.decode(block, i, len)
          : new String(block, i, len, StandardCharsets.US_ASCII);
    } catch (com.beeico.bixi.http2.Http2Exception e) {
      throw new IOException("bad HPACK literal", e);
    }
    pos[0] = i + len;
    return out;
  }

}
