package com.beeico.bixi;

import org.junit.jupiter.api.Assertions;

import com.beeico.bixi.api.HeaderMap;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

public class RequestHeadersTest {

  @Test
  public void TestHeaderParse() throws IOException {
    String request = "GET blah\r\nKEY:VALUE\r\n\r\n";
    var is = new ByteArrayInputStream(request.getBytes());
    var os = new ByteArrayOutputStream();

    HttpRequestParser r = new HttpRequestParser(is, os);
    assertTrue("GET blah".contentEquals(r.requestLine()));
    assertEquals(r.headers().getFirst("KEY"), "VALUE");
  }

  @Test
  public void TestNormalizeUnicodeFallback() {
    // the tchar validation (RFC 9110 5.1) rejects any name containing a
    // non-ASCII char: a field name is a pure-ASCII token on the wire, so
    // there is no unicode-fold fallback (no 'ÿ' -> "Ÿx" mapping) - a hard
    // rejection instead
    var h = new com.beeico.bixi.api.HeaderMap();
    assertThrows(IllegalArgumentException.class, () -> h.add("x-ž", "v"));
    assertThrows(IllegalArgumentException.class, () -> h.add("ünicode-key", "u"));
    assertThrows(IllegalArgumentException.class, () -> h.add("ÿX", "y"));
    assertTrue(h.isEmpty());
    // pure ASCII mixed case: the fast fold, one slot per name
    h.add("set-cookie", "c1");
    assertEquals(h.getFirst("Set-Cookie"), "c1");
    assertEquals(h.getFirst("set-cookie"), "c1");
    final int[] slots = {0};
    h.forEachRaw((key, value) -> slots[0]++);
    assertEquals(slots[0], 1);
  }

  @Test
  public void TestNormalizeCRLFRejection() {
    var h = new com.beeico.bixi.api.HeaderMap();
    // a lowercase-first name with a hidden CR in the tail passed the
    // old scan loop; the fold must reject it like the JDK does.
    // the raw API rejects CRLF at mutation time on both names and values
    assertThrows(IllegalArgumentException.class, () -> h.add("bad\rname", "v"));
    assertThrows(IllegalArgumentException.class, () -> h.add("good", "v\rvalue"));
  }

  @Test
  public void TestMultiLineHeaderParse() throws IOException {
    String request = "GET blah\r\nKEY:VAL\r\n 2\r\n\r\n";
    var is = new ByteArrayInputStream(request.getBytes());
    var os = new ByteArrayOutputStream();

    HttpRequestParser r = new HttpRequestParser(is, os);
    assertTrue("GET blah".contentEquals(r.requestLine()));
    // RFC 9112 5.2: obs-fold is replaced by a single SP
    assertEquals(r.headers().getFirst("KEY"), "VAL 2");
  }

  @Test
  public void TestMultipleHeaders() throws IOException {
    String request = "GET blah\r\nKEY:VAL\r\nKEY2:VAL2\r\n\r\n";
    var is = new ByteArrayInputStream(request.getBytes());
    var os = new ByteArrayOutputStream();

    HttpRequestParser r = new HttpRequestParser(is, os);
    assertTrue("GET blah".contentEquals(r.requestLine()));
    assertEquals(r.headers().getFirst("KEY"), "VAL");
    assertEquals(r.headers().getFirst("KEY2"), "VAL2");
  }

  @Test
  public void TestMultipleHeadersThenBody() throws IOException {
    String request = "GET blah\r\nKEY:VAL\r\nKEY2:VAL2\r\n\r\nSome Body Data";
    var is = new ByteArrayInputStream(request.getBytes());
    var os = new ByteArrayOutputStream();

    HttpRequestParser r = new HttpRequestParser(is, os);
    assertTrue("GET blah".contentEquals(r.requestLine()));
    assertEquals(r.headers().getFirst("KEY"), "VAL");
    assertEquals(r.headers().getFirst("KEY2"), "VAL2");
  }

  @Test
  public void TestWhitespace() throws IOException {
    // RFC 9112 5.1: whitespace between the field name and colon MUST be
    // rejected with 400 (a request-smuggling differential against
    // RFC-compliant proxies; the JDK 400s it). a lenient trim that accepts
    // "KEY : VAL" is exactly that differential
    String request = "GET blah\r\nKEY : VAL\r\nKEY2:VAL2 \r\n\r\nSome Body Data";
    var is = new ByteArrayInputStream(request.getBytes());
    var os = new ByteArrayOutputStream();

    var r = new HttpRequestParser(is, os);
    assertTrue("GET blah".contentEquals(r.requestLine()));
    assertThrows(IOException.class, r::headers);
    // the legal whitespace cases still work: trailing space in the VALUE
    String ok = "GET blah\r\nKEY2:VAL2 \r\n\r\n";
    var r2 = new HttpRequestParser(new ByteArrayInputStream(ok.getBytes()), new ByteArrayOutputStream());
    assertEquals(r2.headers().getFirst("KEY2"), "VAL2");
  }

  @Test
  public void TestDuplicateHeaders() throws IOException {
    String request = "GET blah\r\nKEY:VAL\r\nKEY:VAL2\r\nKEY:VAL3 \r\n\r\nSome Body Data";
    var is = new ByteArrayInputStream(request.getBytes());
    var os = new ByteArrayOutputStream();

    HttpRequestParser r = new HttpRequestParser(is, os);
    assertTrue("GET blah".contentEquals(r.requestLine()));
    assertEquals(r.headers().get("KEY"), List.of("VAL", "VAL2", "VAL3"));
  }

  // ---- bulk line reader rewrite: pin the preserved CR quirks and edges ----

  @Test
  public void TestBareLfRequestLineRejected() throws IOException {
    Assertions.assertThrows(IOException.class, () -> {
      // RFC 9112 2.2 lets a receiver MAY accept bare LF, but doing so is a
      // request-smuggling differential against a strict front proxy that
      // only honors CRLF. We reject it: the request line must end in CRLF.
      String request = "GET blah\nKEY:VAL\n\n";
      new HttpRequestParser(new ByteArrayInputStream(request.getBytes()), new ByteArrayOutputStream());
    });
  }

  @Test
  public void TestBareLfHeaderLineRejected() throws IOException {
    Assertions.assertThrows(IOException.class, () -> {
      // same rule for header lines: a bare LF before the blank terminator
      // must not be treated as a line boundary (headers parse lazily)
      String request = "GET blah\r\nKEY:VAL\n\r\n";
      var r = new HttpRequestParser(new ByteArrayInputStream(request.getBytes()), new ByteArrayOutputStream());
      r.headers();
    });
  }

  @Test
  public void TestRequestLineTrailingCrQuirk() throws IOException {
    // a trailing CR run of exactly 1 is the CRLF terminator...
    var r1 = new HttpRequestParser(new ByteArrayInputStream("GET a\r\n\r\n".getBytes()), new ByteArrayOutputStream());
    assertEquals(r1.requestLine(), "GET a");
    // ... a run of 2+ is all CONTENT (the LF then terminated the line bare)
    var r2 = new HttpRequestParser(new ByteArrayInputStream("GET a\r\r\n\r\n".getBytes()), new ByteArrayOutputStream());
    assertEquals(r2.requestLine(), "GET a\r\r");
  }

  @Test
  public void TestHeaderTrailingCrSwallowed() throws IOException {
    // ALL trailing CRs before the LF are swallowed in header lines
    String request = "GET blah\r\nKEY:VAL\r\r\r\n\r\n";
    var r = new HttpRequestParser(new ByteArrayInputStream(request.getBytes()), new ByteArrayOutputStream());
    assertEquals(r.headers().getFirst("KEY"), "VAL");
  }

  @Test
  public void TestHeaderBareCrRejected() throws IOException {
    // a CR followed by a non-CR/non-LF byte inside a header line is an error
    String request = "GET blah\r\nKE\rY:VAL\r\n\r\n";
    var r = new HttpRequestParser(new ByteArrayInputStream(request.getBytes()), new ByteArrayOutputStream());
    assertEquals(r.requestLine(), "GET blah");
    assertThrows(IOException.class, r::headers);
  }

  @Test
  public void TestObsFoldTabInsertsSpace() throws IOException {
    // a tab-led line folds into the value; the obs-fold is replaced by
    // a single SP (RFC 9112 5.2)
    String request = "GET blah\r\nKEY:VAL\r\n\tEXT\r\n\r\n";
    var r = new HttpRequestParser(new ByteArrayInputStream(request.getBytes()), new ByteArrayOutputStream());
    assertEquals(r.headers().getFirst("KEY"), "VAL EXT");
  }

  @Test
  public void TestWhitespaceOnlyLineIsNoOpFold() throws IOException {
    // a whitespace-only line is an obs-fold that appends nothing: the
    // header block continues after it
    String request = "GET blah\r\nKEY:VAL\r\n \r\nOTHER:V2\r\n\r\n";
    var r = new HttpRequestParser(new ByteArrayInputStream(request.getBytes()), new ByteArrayOutputStream());
    assertEquals(r.headers().getFirst("KEY"), "VAL");
    assertEquals(r.headers().getFirst("OTHER"), "V2");
  }

  @Test
  public void TestNoColonHeaderRejected() throws IOException {
    // a header line without a colon is a malformed field-line
    // (RFC 9112 5) and is rejected, matching the JDK
    String request = "GET blah\r\nKEYNOOLON\r\n\r\n";
    var r = new HttpRequestParser(new ByteArrayInputStream(request.getBytes()), new ByteArrayOutputStream());
    assertThrows(IOException.class, r::headers);
  }

  @Test
  public void TestIllegalHeaderNameRejected() throws IOException {
    // a space inside the field-name is not an RFC 7230 tchar
    String request = "GET blah\r\nFoo Bar: 1\r\n\r\n";
    var r = new HttpRequestParser(new ByteArrayInputStream(request.getBytes()), new ByteArrayOutputStream());
    assertThrows(IOException.class, r::headers);
  }

  @Test
  public void TestHeaderBlockBudgetExceeded() throws IOException {
    // the total header block budget (default 380KB) bounds the worst
    // case that the per-line and count limits alone allow (~25MB)
    byte[] bigValue = new byte[60 * 1024];
    java.util.Arrays.fill(bigValue, (byte) 'v');
    StringBuilder sb = new StringBuilder("GET blah\r\n");
    for (int i = 0; i < 8; i++) { // 8 x ~60KB = ~480KB > 380KB
      sb.append("X-Big-").append(i).append(':').append(new String(bigValue)).append("\r\n");
    }
    sb.append("\r\n");
    var r = new HttpRequestParser(new ByteArrayInputStream(sb.toString().getBytes()), new ByteArrayOutputStream());
    assertEquals(r.requestLine(), "GET blah");
    assertThrows(IOException.class, r::headers);
  }

  @Test
  public void TestEofDropsPendingHeader() throws IOException {
    // a header line parsed but unflushed at EOF is an incomplete header
    // block: rejected (RFC 9112 3) - dropping the trailing header silently
    // and dispatching the truncated request is the failure shape here
    String request = "GET blah\r\nKEY:VAL\r\n";
    var r = new HttpRequestParser(new ByteArrayInputStream(request.getBytes()), new ByteArrayOutputStream());
    assertEquals(r.requestLine(), "GET blah");
    try {
      r.headers();
      fail("an EOF-truncated header block must be rejected, not parsed as complete");
    } catch (java.io.IOException expected) {
      // incomplete header block: EOF mid-header-line
    }
  }

  @Test
  public void TestLeadingEmptyLinesSkipped() throws IOException {
    String request = "\r\n\r\nGET blah\r\nKEY:VAL\r\n\r\n";
    var r = new HttpRequestParser(new ByteArrayInputStream(request.getBytes()), new ByteArrayOutputStream());
    assertEquals(r.requestLine(), "GET blah");
    assertEquals(r.headers().getFirst("KEY"), "VAL");
  }

  @Test
  public void TestHeaderLineTooLong() throws IOException {
    // the per-builder limit: a value pushing past request.maxLineSize throws
    // the 431-mapped exception, not the plain IOException that would demote
    // it to a 400 (the name path throws the same type for the same condition)
    byte[] longValue = new byte[9 * 1024];
    java.util.Arrays.fill(longValue, (byte) 'v');
    String request = "GET blah\r\nKEY:" + new String(longValue) + "\r\n\r\n";
    var r = new HttpRequestParser(new ByteArrayInputStream(request.getBytes()), new ByteArrayOutputStream());
    assertEquals(r.requestLine(), "GET blah");
    assertThrows(HttpRequestParser.HeaderTooLargeException.class, r::headers);
  }

  /**
   * a null header name is an explicit contract violation (NPE by design),
   * and a name outside the RFC 9110 5.1 tchar set is rejected so a handler
   * cannot write an unparseable head through the user-facing API
   */
  @Test
  public void TestHeaderNameTokenValidation() {
    assertThrows(NullPointerException.class, () -> HeaderMap.normalize(null));
    assertThrows(IllegalArgumentException.class, () -> new HeaderMap().set("X@Bad", "v"));
    assertThrows(IllegalArgumentException.class, () -> new HeaderMap().set("Bad Header", "v"));
    assertEquals(HeaderMap.normalize("valid-token_1.~"), "Valid-token_1.~");
  }

}
