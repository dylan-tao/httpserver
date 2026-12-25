package com.beeico.bixi.extras;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * regressions for multipart hardening: the OOM caps,
 * same-filename clobbering, and silent truncation
 */
public class MultipartHardeningTest {

  private Path storage;

  @BeforeEach
  void setUp() throws java.io.IOException {
    storage = Files.createTempDirectory("multipart-test");
  }

  @AfterEach
  void tearDown() throws java.io.IOException {
    try (var walk = Files.walk(storage)) {
      for (var p : walk.sorted(java.util.Comparator.reverseOrder()).toList()) {
        java.nio.file.Files.delete(p);
      }
    }
  }

  private static byte[] multipart(String boundary, String... parts) {
    StringBuilder b = new StringBuilder();
    for (String p : parts) {
      b.append("--").append(boundary).append("\r\n").append(p).append("\r\n");
    }
    b.append("--").append(boundary).append("--\r\n");
    return b.toString().getBytes(StandardCharsets.UTF_8);
  }

  private static String field(String name, String value) {
    return "Content-Disposition: form-data; name=\"" + name + "\"\r\n\r\n" + value;
  }

  private static String file(String name, String filename, String value) {
    return "Content-Disposition: form-data; name=\"" + name + "\"; filename=\"" + filename + "\"\r\n"
        + "Content-Type: text/plain\r\n\r\n" + value;
  }

  /** two file parts with the same filename must not overwrite each other */
  @Test
  public void testDuplicateFilenamesDoNotClobber() throws IOException {
    byte[] body = multipart("b", file("f1", "a.txt", "FIRST"), file("f2", "a.txt", "SECOND"));
    var result = MultipartFormParser.parse("UTF-8", "multipart/form-data; boundary=b", new ByteArrayInputStream(body), storage);
    List<MultipartFormParser.Part> f1 = result.get("f1");
    List<MultipartFormParser.Part> f2 = result.get("f2");
    Assertions.assertEquals(new String(Files.readAllBytes(f1.getFirst().file().toPath())), "FIRST");
    Assertions.assertEquals(new String(Files.readAllBytes(f2.getFirst().file().toPath())), "SECOND");
    Assertions.assertNotEquals(f1.getFirst().file(), f2.getFirst().file(), "same-named parts need distinct files");
  }

  /** a body cut off mid-part-data must throw, not return the partial map */
  @Test
  public void testTruncatedBodyThrows() {
    String full = "--b\r\n" + field("a", "first") + "\r\n--b\r\n" + field("b", "seco"); // cut mid-data, no closing boundary
    try {
      MultipartFormParser.parse("UTF-8", "multipart/form-data; boundary=b",
          new ByteArrayInputStream(full.getBytes(StandardCharsets.UTF_8)), storage);
      Assertions.fail("a truncated multipart body must throw");
    } catch (IOException expected) {
      Assertions.assertTrue(expected.getMessage().contains("truncated"),
          "message should name the truncation: " + expected.getMessage());
    }
  }

  /** a body cut off immediately after a boundary marker must throw, not NPE */
  @Test
  public void testTruncatedAfterBoundaryThrows() {
    String full = "--b\r\n" + field("a", "first") + "\r\n--b"; // EOF right at next boundary, no CRLF / close
    try {
      MultipartFormParser.parse("UTF-8", "multipart/form-data; boundary=b",
          new ByteArrayInputStream(full.getBytes(StandardCharsets.UTF_8)), storage);
      Assertions.fail("a truncated multipart body must throw");
    } catch (IOException expected) {
      Assertions.assertTrue(expected.getMessage().contains("truncated"),
          "message should name the truncation: " + expected.getMessage());
    }
  }

  /**
   * a filename containing ';' inside quotes must be extracted intact
   * (the plain split(";") cut it mid-value)
   */
  @Test
  public void testQuotedSemicolonFilename() throws IOException {
    byte[] body = multipart("b", file("f", "a;b.txt", "X"));
    var result = MultipartFormParser.parse("UTF-8", "multipart/form-data; boundary=b", new ByteArrayInputStream(body), storage);
    Assertions.assertEquals(result.get("f").getFirst().filename(), "a;b.txt");
  }

  /**
   * the boundary parameter is case-insensitive and must not match
   * xboundary=
   */
  @Test
  public void testBoundaryCaseInsensitiveAndWordBound() throws IOException {
    byte[] body = multipart("REAL", field("k", "v"));
    var result = MultipartFormParser.parse("UTF-8", "multipart/form-data; xboundary=WRONG; BOUNDARY=REAL",
        new ByteArrayInputStream(body), storage);
    Assertions.assertEquals(result.get("k").getFirst().data(), "v");
  }

  /** an endless part header line must be rejected, not OOM the JVM */
  @Test
  public void testEndlessPartHeaderLineRejected() {
    StringBuilder head = new StringBuilder("--b\r\nX-Huge: ");
    head.repeat('a', 200 * 1024); // 200KB single header line, no CRLF
    head.append("\r\n\r\nv\r\n--b--\r\n");
    try {
      MultipartFormParser.parse("UTF-8", "multipart/form-data; boundary=b",
          new ByteArrayInputStream(head.toString().getBytes(StandardCharsets.UTF_8)), storage);
      Assertions.fail("an oversized part header line must be rejected");
    } catch (IOException expected) {
      // capped: either the line limit or the truncation at EOF
    }
  }

  /**
   * an aborted parse must not leave its already-created files on disk: a
   * body that creates a file part, then hits the truncation, throws -
   * and the file must be deleted on the way out, not pile up until the JVM
   * exits (repeated abuse piles files until disk exhaustion). without the
   * delete-on-abort only the shutdown hook keeps the disk clean
   */
  @Test
  public void testAbortedParseDeletesCreatedFiles() throws IOException {
    // a file part whose data is cut off mid-stream: no closing boundary
    byte[] body = ("--b\r\n" + "Content-Disposition: form-data; name=\"f\"; filename=\"aborted.txt\"\r\n"
        + "Content-Type: text/plain\r\n\r\n" + "partial-content-without-closing-boundary").getBytes(StandardCharsets.UTF_8);
    try {
      MultipartFormParser.parse("UTF-8", "multipart/form-data; boundary=b", new ByteArrayInputStream(body), storage);
      Assertions.fail("the truncated body must be rejected");
    } catch (IOException expected) {
      // truncated multipart body - but the file was already created
    }
    try (var left = Files.list(storage)) {
      var leftovers = left.toList();
      Assertions.assertTrue(leftovers.isEmpty(), "an aborted parse must delete its already-created files: " + leftovers);
    }
  }

  /**
   * RFC 2046: a boundary match is a boundary only if transport padding and
   * then CRLF (or the closing --) follow. a data line merely STARTING with
   * the boundary must stay data - the lenient prefix match cut the part at
   * the forged line and re-parsed the remainder, so one such line turned a
   * corrupt upload into a smaller silently-valid one
   */
  @Test
  public void testForgedBoundaryPrefixInsideDataStaysData() throws IOException {
    byte[] body = ("--b\r\n" + field("a", "before\r\n--bXtra\r\nafter") + "\r\n--b--\r\n").getBytes(StandardCharsets.UTF_8);
    var result = MultipartFormParser.parse("UTF-8", "multipart/form-data; boundary=b", new ByteArrayInputStream(body), storage);
    Assertions.assertEquals(result.size(), 1, "the forged line must not split the part: " + result.keySet());
    Assertions.assertEquals(result.get("a").getFirst().data(), "before\r\n--bXtra\r\nafter");
  }

  /**
   * same rule on the FIRST boundary: a preamble line starting with the
   * boundary used to be accepted, so everything up to the real boundary was
   * re-parsed as headers and a phantom part appeared that no sender put there.
   * the REAL boundary sits on the very next line: rejecting the forged line
   * must restart the matcher at line-start, since its CRLF was consumed with
   * the forged line
   */
  @Test
  public void testForgedFirstBoundaryInPreambleIsIgnored() throws IOException {
    byte[] body = ("x\r\n--bQ\r\n--b\r\n" + "Content-Disposition: form-data; name=\"real\"\r\n\r\nv\r\n--b--\r\n")
        .getBytes(StandardCharsets.UTF_8);
    var result = MultipartFormParser.parse("UTF-8", "multipart/form-data; boundary=b", new ByteArrayInputStream(body), storage);
    Assertions.assertFalse(result.containsKey("phantom"),
        "the preamble forged boundary must not create a part: " + result.keySet());
    Assertions.assertEquals(result.size(), 1, String.valueOf(result.keySet()));
    Assertions.assertEquals(result.get("real").getFirst().data(), "v");
  }

  /** the charset arrives on the client's Content-Type: an unknown one is a 4xx input error, not a 500 */
  @Test
  public void testUnknownCharsetIsIOException() {
    byte[] body = multipart("b", field("a", "v"));
    try {
      MultipartFormParser.parse("no-such-charset!!", "multipart/form-data; boundary=b", new ByteArrayInputStream(body),
          storage);
      Assertions.fail("an unsupported charset must be rejected as input, not crash");
    } catch (IOException expected) {
      Assertions.assertTrue(expected.getMessage().contains("charset"), expected.getMessage());
    }
  }

  /**
   * the total cap covers EVERY byte of the body, not just part data: a
   * boundary-less preamble larger than form.maxSize must trip the
   * total cap. if the preamble streamed uncounted, only the EOF at the end
   * would reject the body (a different error) - leaving the door open to
   * unbounded streaming under data-only accounting
   */
  @Test
  public void testPreambleCountsTowardTotalCap() {
    // 10MB + 1 of preamble garbage, no boundary anywhere
    byte[] preamble = new byte[10 * 1024 * 1024 + 1];
    java.util.Arrays.fill(preamble, (byte) 'x');
    try {
      MultipartFormParser.parse("UTF-8", "multipart/form-data; boundary=never-found", new ByteArrayInputStream(preamble),
          storage);
      Assertions.fail("a preamble above the total cap must be rejected");
    } catch (IOException e) {
      Assertions.assertTrue(e.getMessage().contains("exceeds the configured maximum"),
          "the total-bytes cap must trip during the preamble, not the EOF at the end: " + e.getMessage());
    }
  }

}
