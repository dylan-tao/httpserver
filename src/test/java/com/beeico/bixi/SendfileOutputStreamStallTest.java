package com.beeico.bixi;

import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Timeout;

import com.beeico.bixi.api.ServerBuilder;
import com.beeico.bixi.api.ServerConfig;
import com.beeico.bixi.api.ServerLifecycle;
import com.beeico.bixi.extras.StaticFileResponder;
import com.beeico.bixi.testutil.Await;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Locale;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicReference;

/**
 * the h1 sendfile bypass. FileChannel.transferTo runs on a non-blocking fd
 * under virtual threads, so a full send buffer makes it return 0 instead of
 * blocking, and SendfileOutputStream.close() turns that into a bounded park-retry
 * loop. Three behaviours only a real stalled client reaches, plus the two
 * documented entry points (extras.StaticFileResponder.serve and
 * responseBody().sendFile), which own the whole body and so must close it:
 * h1 has no framework-side exchange close.
 */
public class SendfileOutputStreamStallTest {

  /** larger than any sane socket buffer pair, so the transfer must park */
  private static final int BODY_BYTES = 8 * 1024 * 1024;

  private ServerLifecycle server;

  private Path file;

  /** the IOException the sendfile handler saw, if any */
  private final AtomicReference<IOException> served = new AtomicReference<>();

  /**
   * @param idleDurationSecs also drives the stall budget:
   *          stallLimit = max(1000, idleDurationMillis)
   */
  private void start(long idleDurationSecs) throws IOException {
    served.set(null);
    Properties props = new Properties();
    props.setProperty("connection.idleDuration", idleDurationSecs + "s");
    byte[] body = new byte[BODY_BYTES];
    for (int i = 0; i < body.length; i++) {
      body[i] = (byte) i;
    }
    file = Files.createTempFile("sendfile-stall", ".bin");
    Files.write(file, body);
    server = ServerBuilder.http().port(0).config(ServerConfig.from(props)).context("/serve", ex -> {
      try {
        StaticFileResponder.serve(ex, file, "application/octet-stream");
      } catch (IOException e) {
        served.set(e);
        throw e;
      }
    }).context("/direct", ex -> {
      try {
        ex.responseBody().status(200).sendFile(file);
      } catch (IOException e) {
        served.set(e);
        throw e;
      }
    }).context("/ok", ex -> {
      ex.sendResponseHeaders(200, 2);
      try (var os = ex.getResponseBody()) {
        os.write("ok".getBytes(StandardCharsets.UTF_8));
      }
    }).build();
    server.start();
  }

  @AfterEach
  void tearDown() throws IOException {
    if (server != null) {
      server.stop();
    }
    if (file != null) {
      Files.deleteIfExists(file);
    }
  }

  /** a raw socket whose read pacing the test controls by hand */
  private Socket request(String method, String path) throws IOException {
    Socket socket = new Socket();
    socket.connect(new InetSocketAddress("127.0.0.1", server.address().getPort()), 5000);
    // bounded: a guard that never fires must fail with a clear message
    // rather than as a bare test timeout
    socket.setSoTimeout(10_000);
    socket.getOutputStream()
        .write((method + " " + path + " HTTP/1.1\r\nHost: sendfile.test\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
    socket.getOutputStream().flush();
    return socket;
  }

  private static String readHead(InputStream in) throws IOException {
    StringBuilder sb = new StringBuilder();
    int c;
    while ((c = in.read()) != -1) {
      sb.append((char) c);
      int n = sb.length();
      if (n >= 4 && sb.charAt(n - 4) == '\r' && sb.charAt(n - 3) == '\n' && sb.charAt(n - 2) == '\r'
          && sb.charAt(n - 1) == '\n') {
        break;
      }
    }
    return sb.toString();
  }

  private static void assertDeclaredLength(String head, long len) {
    // HeaderMap folds names on output, so match case-insensitively
    Assertions.assertTrue(head.toLowerCase(Locale.ROOT).contains("content-length: " + len),
        "declared length missing from: " + head);
  }

  /**
   * read the declared body: stops at len bytes (keep-alive does not EOF) or
   * early at EOF, which is what a truncated transfer looks like
   */
  private static long drain(InputStream in, long len) throws IOException {
    byte[] buf = new byte[64 * 1024];
    long total = 0;
    int n;
    while (total < len && (n = in.read(buf, 0, (int) Math.min(buf.length, len - total))) > 0) {
      total += n;
    }
    return total;
  }

  /**
   * the documented helper must actually put the declared body on the wire.
   * sendFile runs the transfer from the body close, and h1 does not close the
   * exchange for the handler: without it the client gets a Content-length and
   * zero bytes
   */
  @Test
  @Timeout(value = 40_000, unit = TimeUnit.MILLISECONDS)
  public void serveHelperDeliversTheWholeFile() throws Exception {
    start(30);
    try (Socket socket = request("GET", "/serve")) {
      String head = readHead(socket.getInputStream());
      Assertions.assertTrue(head.startsWith("HTTP/1.1 200"), "expected 200, got: " + head);
      assertDeclaredLength(head, BODY_BYTES);
      Assertions.assertEquals(drain(socket.getInputStream(), BODY_BYTES), BODY_BYTES, "the whole file must reach the client");
      Assertions.assertNull(served.get(), "the transfer must complete without a server-side error");
    }
  }

  /** the bare API route is documented too, and must behave identically */
  @Test
  @Timeout(value = 40_000, unit = TimeUnit.MILLISECONDS)
  public void directSendFileDeliversTheWholeFile() throws Exception {
    start(30);
    try (Socket socket = request("GET", "/direct")) {
      String head = readHead(socket.getInputStream());
      assertDeclaredLength(head, BODY_BYTES);
      Assertions.assertEquals(drain(socket.getInputStream(), BODY_BYTES), BODY_BYTES, "the whole file must reach the client");
      Assertions.assertNull(served.get(), "the transfer must complete without a server-side error");
    }
  }

  /**
   * RFC 9112 4.3.2: HEAD reports the length a GET would but carries no
   * content, and the connection stays reusable - a leaked body would shift
   * the next response
   */
  @Test
  @Timeout(value = 40_000, unit = TimeUnit.MILLISECONDS)
  public void headRequestDeclaresLengthAndSendsNoBody() throws Exception {
    start(30);
    try (Socket socket = request("HEAD", "/serve")) {
      String head = readHead(socket.getInputStream());
      Assertions.assertTrue(head.startsWith("HTTP/1.1 200"), "expected 200, got: " + head);
      assertDeclaredLength(head, BODY_BYTES);
      socket.getOutputStream().write("GET /ok HTTP/1.1\r\nHost: sendfile.test\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
      socket.getOutputStream().flush();
      String next = readHead(socket.getInputStream());
      Assertions.assertTrue(next.startsWith("HTTP/1.1 200"), "the pipelined response head came back as: " + next);
      byte[] buf = new byte[16];
      int n = socket.getInputStream().read(buf);
      Assertions.assertEquals(new String(buf, 0, n, StandardCharsets.UTF_8), "ok",
          "HEAD must not leak body bytes into the next response");
    }
  }

  /**
   * a client that stops reading leaves transferTo returning 0 forever: the
   * park loop must give up within the idle budget and close the connection
   * instead of holding a handler thread and an open file indefinitely
   */
  @Test
  @Timeout(value = 40_000, unit = TimeUnit.MILLISECONDS)
  public void stalledClientIsDisconnectedWithinTheIdleBudget() throws Exception {
    start(1);
    try (Socket socket = request("GET", "/serve")) {
      InputStream in = socket.getInputStream();
      Assertions.assertTrue(readHead(in).startsWith("HTTP/1.1 200"), "expected a 200 head before stalling");
      long began = System.currentTimeMillis();
      // nothing further is read: the send buffer fills and the transfer
      // parks, so the observable end of the guard is the handler error
      Assertions.assertTrue(Await.until(8_000, () -> served.get() != null),
          "the stall guard never fired: the park loop is unbounded");
      long elapsed = System.currentTimeMillis() - began;
      Assertions.assertTrue(elapsed < 8_000, "the stall must be bounded by the idle budget, took " + elapsed + "ms");
      IOException error = served.get();
      Assertions.assertTrue(error.getMessage().contains("stopped reading"),
          "unexpected stall diagnosis: " + error.getMessage());
      // the guard closed the exchange: the kernel may still hold a prefix of
      // the body, but the declared length is never met
      Assertions.assertTrue(drain(in, BODY_BYTES) < BODY_BYTES, "a stalled transfer must not deliver the whole declared body");
    }

    // a stalled sendfile must not wedge the server
    try (Socket socket = request("GET", "/ok")) {
      Assertions.assertTrue(readHead(socket.getInputStream()).startsWith("HTTP/1.1 200"),
          "the server must stay healthy after a stall");
    }
  }

  /**
   * the length is stat'd before the transfer starts, so a file truncated
   * underneath it leaves transferTo at 0 with nothing left to send: the loop
   * must break and close. the stall budget here is 60s, so only the
   * short-file branch can end this transfer
   */
  @Test
  @Timeout(value = 40_000, unit = TimeUnit.MILLISECONDS)
  public void fileShorterThanDeclaredLengthStopsTheTransfer() throws Exception {
    start(60);
    try (Socket socket = request("GET", "/serve")) {
      String head = readHead(socket.getInputStream());
      assertDeclaredLength(head, BODY_BYTES);
      // readHead returns only once the head is on the wire, which is after
      // the server stat'd the file, so the declared length is already fixed
      try (FileChannel fc = FileChannel.open(file, StandardOpenOption.WRITE)) {
        fc.truncate(0);
      }
      long began = System.currentTimeMillis();
      long received = drain(socket.getInputStream(), BODY_BYTES);
      long elapsed = System.currentTimeMillis() - began;
      Assertions.assertTrue(received < BODY_BYTES, "the body must stay truncated, got " + received + " of " + BODY_BYTES);
      Assertions.assertTrue(elapsed < 8_000, "a truncated file must end the transfer at once, took " + elapsed + "ms");
    } catch (SocketTimeoutException expected) {
      throw new AssertionError("a file shorter than the declared length kept the transfer parked", expected);
    }
    IOException error = served.get();
    Assertions.assertNotNull(error, "the truncated file must surface as an IO error");
    Assertions.assertTrue(error.getMessage().contains("shorter than the declared"),
        "unexpected diagnosis: " + error.getMessage());
  }

  /**
   * a slow reader is not a stalled one: every successful transfer resets the
   * stall clock and re-stamps connection activity. with a 2s budget the whole
   * transfer spans seconds, so a guard that measured total request time (or
   * stopped stamping activity) would kill this client mid-body. the 20x gap
   * between the 100ms client pace and the 2s budget keeps a single scheduling
   * pause under full-suite load from being mistaken for a stalled client
   */
  @Test
  @Timeout(value = 60_000, unit = TimeUnit.MILLISECONDS)
  public void slowReaderSurvivesItsOwnPace() throws Exception {
    start(2);
    try (Socket socket = request("GET", "/serve")) {
      String head = readHead(socket.getInputStream());
      Assertions.assertTrue(head.startsWith("HTTP/1.1 200"), "expected a 200 head, got: " + head);
      InputStream in = socket.getInputStream();
      byte[] buf = new byte[256 * 1024];
      long received = 0;
      long began = System.currentTimeMillis();
      while (received < BODY_BYTES) {
        int n = in.read(buf);
        if (n < 0) {
          break;
        }
        received += n;
        // deliberate pacing: this IS the scenario (a consumer that drains
        // slowly but continuously) and each gap stays under the budget
        Thread.sleep(100);
      }
      long elapsed = System.currentTimeMillis() - began;
      Assertions.assertEquals(received, BODY_BYTES, "a continuously reading client must receive the whole body");
      Assertions.assertTrue(elapsed > 2_000,
          "the transfer must outlive the 2s stall budget to prove anything, took " + elapsed + "ms");
    }
  }

}
