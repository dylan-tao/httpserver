package com.beeico.bixi;

import com.beeico.bixi.api.AbstractHttpServer;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

/**
 * The Keep-Alive header is the one place where a duration leaves the server as seconds: the window is
 * milliseconds, the advertisement is whole seconds, and the client acts on what it reads. RFC 9112 9.4
 * defines the advertised number as the MINIMUM the sender will hold the socket, so the conversion is
 * rounded down and, below a second, not made at all. A window of 1500ms advertised as {@code timeout=2}
 * invites the client to reuse a socket this side dropped at 1.5s; {@code timeout=1} only ever means the
 * client hangs up a moment early. And a sub-second window has no honest seconds in it - {@code timeout=1}
 * would describe a connection that dies in 400ms, and the floor-clamped older spelling {@code timeout=0}
 * told the client to hang up on a connection being kept.
 */
public class KeepAliveTimeoutHeaderTest {

  /** a window shorter than the unit the header speaks has nothing true left to say */
  @Test
  public void subSecondWindowAdvertisesNoTimeout() throws Exception {
    Assertions.assertNull(keepAliveValue("500ms"),
        "a sub-second idle window must omit Keep-Alive rather than advertise a timeout it cannot honor");
  }

  /** omitting the advisory does not drop persistence itself */
  @Test
  public void subSecondWindowStillPersistsTheConnection() throws Exception {
    Assertions.assertTrue(rawHead("500ms").contains("Connection: keep-alive"),
        "an HTTP/1.0 keep-alive response stays persistent with no timeout to advertise");
  }

  /** the ordinary window is advertised as itself, so the rounding is not silently rewriting real values */
  @Test
  public void ordinaryWindowAdvertisesItsOwnSeconds() throws Exception {
    Assertions.assertEquals(seconds("30s"), 30, "connection.idleDuration=30s must read back as timeout=30");
  }

  /** the rounding direction: a partial second is rounded down, never up onto a socket already closed */
  @Test
  public void partialSecondIsRoundedDown() throws Exception {
    Assertions.assertEquals(seconds("1500ms"), 1, "a window of 1.5s may not advertise the 2s it cannot honor");
    Assertions.assertEquals(seconds("60s"), 60, "an exact window is advertised exactly");
  }

  /** a duration no connection will ever live through is still a number a client can use */
  @Test
  public void oversizedWindowDoesNotWrapIntoANegativeTimeout() throws Exception {
    Assertions.assertTrue(seconds("25000d") > 0, "the seconds conversion must saturate instead of wrapping negative");
  }

  private static int seconds(String idleDuration) throws IOException {
    String value = keepAliveValue(idleDuration);
    Assertions.assertNotNull(value, "an idle window of a second or more must advertise its own seconds");
    Assertions.assertTrue(value.startsWith("timeout="), "the Keep-Alive parameter is timeout: " + value);
    return Integer.parseInt(value.substring("timeout=".length()));
  }

  /** the Keep-Alive header value the server sent, or null when it sent no such header */
  private static String keepAliveValue(String idleDuration) throws IOException {
    for (String line : rawHead(idleDuration).split("\r\n")) {
      if (line.toLowerCase().startsWith("keep-alive:")) {
        return line.substring(line.indexOf(':') + 1).trim();
      }
    }
    return null;
  }

  /**
   * start a server with the given idle window, send one HTTP/1.0 keep-alive request and return the
   * response head
   */
  private static String rawHead(String idleDuration) throws IOException {
    java.util.Properties props = new java.util.Properties();
    props.setProperty("connection.idleDuration", idleDuration);
    AbstractHttpServer server = com.beeico.bixi.TestServers.create(new InetSocketAddress("127.0.0.1", 0), 0, props);
    server.createContext("/", exchange -> {
      exchange.sendResponseHeaders(200, 2);
      try (OutputStream os = exchange.getResponseBody()) {
        os.write("ok".getBytes(StandardCharsets.UTF_8));
      }
    });
    server.start();
    try (Socket socket = new Socket("127.0.0.1", server.getAddress().getPort())) {
      socket.setSoTimeout(3000);
      socket.getOutputStream()
          .write("GET / HTTP/1.0\r\nHost: x\r\nConnection: keep-alive\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
      socket.getOutputStream().flush();
      return readHead(socket.getInputStream());
    } finally {
      server.stop(0);
    }
  }

  private static String readHead(InputStream in) throws IOException {
    ByteArrayOutputStream buf = new ByteArrayOutputStream();
    int b;
    while ((b = in.read()) >= 0) {
      buf.write(b);
      if (buf.toString(StandardCharsets.ISO_8859_1).endsWith("\r\n\r\n")) {
        return buf.toString(StandardCharsets.ISO_8859_1);
      }
    }
    return buf.toString(StandardCharsets.ISO_8859_1);
  }

}
