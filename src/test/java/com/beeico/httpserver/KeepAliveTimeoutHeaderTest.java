package com.beeico.httpserver;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import org.testng.Assert;
import org.testng.annotations.Test;
import com.beeico.httpserver.api.HttpServer;

/**
 * The Keep-Alive header is the one place where a duration leaves the server as seconds: the window
 * is milliseconds, the advertisement is whole seconds, and the client acts on what it reads. The
 * conversion used to be a bare int cast of the division, so a sub-second window - an aggressive
 * sweeper, which the key permits down to 1ms - advertised "timeout=0": hang up now, on a connection
 * the server intends to keep. The same cast wraps past roughly 68 years, which is what an
 * unbounded duration key allows a typo to reach.
 */
public class KeepAliveTimeoutHeaderTest {

  /** an HTTP/1.0 keep-alive request against a server whose idle window is under a second */
  @Test
  public void subSecondWindowStillAdvisesAWait() throws Exception {
    Assert.assertTrue(advertised("500ms") >= 1,
        "a sub-second idle window must not advertise timeout=0, which tells the client to close a connection the server keeps");
  }

  /** the ordinary window is advertised as itself, so the clamp is not silently rewriting real values */
  @Test
  public void ordinaryWindowAdvertisesItsOwnSeconds() throws Exception {
    Assert.assertEquals(advertised("30s"), 30, "connection.idleDuration=30s must read back as timeout=30");
  }

  /** a duration no connection will ever live through is still a number a client can use */
  @Test
  public void oversizedWindowDoesNotWrapIntoANegativeTimeout() throws Exception {
    Assert.assertTrue(advertised("25000d") > 0, "the seconds cast must saturate instead of wrapping negative");
  }

  /**
   * start a server with the given idle window, send one HTTP/1.0 keep-alive request and return the
   * advertised timeout seconds
   */
  private static int advertised(String idleDuration) throws IOException {
    java.util.Properties props = new java.util.Properties();
    props.setProperty("connection.idleDuration", idleDuration);
    HttpServer server = com.beeico.httpserver.TestServers.create(new InetSocketAddress("127.0.0.1", 0), 0, props);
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
      String head = readHead(socket.getInputStream());
      for (String line : head.split("\r\n")) {
        if (line.toLowerCase().startsWith("keep-alive:")) {
          String value = line.substring(line.indexOf(':') + 1).trim();
          Assert.assertTrue(value.startsWith("timeout="), "the Keep-Alive parameter is timeout: " + value);
          return Integer.parseInt(value.substring("timeout=".length()));
        }
      }
      throw new AssertionError("an HTTP/1.0 keep-alive response must advertise its own idle window: " + head);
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
