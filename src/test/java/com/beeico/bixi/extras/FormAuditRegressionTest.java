package com.beeico.bixi.extras;

import com.beeico.bixi.api.HeaderMap;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/** regressions for the form / multipart / charset review fixes. */
public class FormAuditRegressionTest {

  @Test
  public void formInvalidCharsetHintFallsBackInsteadOfFailingParse() throws IOException {
    Map<String, List<String>> params =
        FormParser.parse("UTF-8", new ByteArrayInputStream("_charset_=NO_SUCH_CHARSET&k=v".getBytes(StandardCharsets.UTF_8)));
    Assertions.assertEquals(params.get("k"), List.of("v"));
  }

  @Test
  public void charsetExtractorIgnoresCharsetInsideQuotedParameter() {
    HeaderMap headers = HeaderMap.of("Content-Type", "multipart/form-data; profile=\"a;charset=utf-16\"; charset=UTF-8");
    Assertions.assertEquals(CharsetExtractor.charset(headers), "UTF-8");
    HeaderMap unsupported = HeaderMap.of("Content-Type", "text/plain; charset=NO_SUCH_CHARSET");
    Assertions.assertEquals(CharsetExtractor.charset(unsupported), "ISO-8859-1");
  }

  @Test
  public void multipartUtf16FieldValueUsesAsciiFraming() throws IOException {
    ByteArrayOutputStream body = new ByteArrayOutputStream();
    body.write("--b\r\nContent-Disposition: form-data; name=\"k\"\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
    body.write("hi".getBytes(StandardCharsets.UTF_16LE));
    body.write("\r\n--b--\r\n".getBytes(StandardCharsets.ISO_8859_1));
    Path storage = Files.createTempDirectory("mp-utf16");
    var result = MultipartFormParser.parse("UTF-16LE", "multipart/form-data; boundary=b",
        new ByteArrayInputStream(body.toByteArray()), storage);
    Assertions.assertEquals(result.get("k").getFirst().data(), "hi");
  }

  @Test
  public void multipartAcceptsUnquotedParametersAndExtendedFilename() throws IOException {
    String disposition = "Content-Disposition: form-data; name=up; filename*=UTF-8''a%20b.txt\r\n";
    String body = "--b\r\n" + disposition + "Content-Type: text/plain\r\n\r\n" + "data\r\n--b--\r\n";
    Path storage = Files.createTempDirectory("mp-params");
    var result = MultipartFormParser.parse("UTF-8", "multipart/form-data; boundary=b",
        new ByteArrayInputStream(body.getBytes(StandardCharsets.ISO_8859_1)), storage);
    var part = result.get("up").getFirst();
    Assertions.assertEquals(part.filename(), "a b.txt");
    Assertions.assertNotNull(part.file());
    Assertions.assertTrue(Files.exists(part.file().toPath()));
  }

  @Test
  public void multipartRejectsReservedAndUnsafeFilenames() {
    Assertions.assertThrows(IOException.class, () -> parseFilePart("CON"));
    Assertions.assertThrows(IOException.class, () -> parseFilePart("bad\u0001name.txt"));
    Assertions.assertThrows(IOException.class, () -> parseFilePart("x:y.txt"));
  }

  @Test
  public void multipartRejectsNonMultipartContentType() {
    Assertions.assertThrows(IOException.class, () -> MultipartFormParser.parse("UTF-8", "text/plain; boundary=b",
        new ByteArrayInputStream(new byte[0]), Files.createTempDirectory("mp-type")));
  }

  private static void parseFilePart(String filename) throws IOException {
    String body = "--b\r\nContent-Disposition: form-data; name=\"f\"; filename=\"" + filename + "\"\r\n\r\nx\r\n--b--\r\n";
    MultipartFormParser.parse("UTF-8", "multipart/form-data; boundary=b",
        new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)), Files.createTempDirectory("mp-name"));
  }

}
