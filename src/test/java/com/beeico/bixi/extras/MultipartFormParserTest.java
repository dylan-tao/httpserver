package com.beeico.bixi.extras;

import com.beeico.bixi.extras.MultipartFormParser.Part;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import static com.beeico.bixi.extras.MultipartFormParser.parse;

public class MultipartFormParserTest {

  @Test
  public void testFiles() throws IOException {
    var body = "trash1\r\n";
    body += "------WebKitFormBoundaryvef1fLxmoUdYZWXp\r\n";
    body += "Content-Disposition: form-data; name=\"uploads[]\"; filename=\"A.txt\"\r\n";
    body += "Content-Type: text/plain\r\n";
    body += "\r\n\r\n";
    body += "@11X";
    body += "111Y\r\n";
    body += "111Z\rCCCC\nCCCC\r\nCCCCC@\r\n\r\n";
    body += "------WebKitFormBoundaryvef1fLxmoUdYZWXp\r\n";
    body += "Content-Disposition: form-data; name=\"uploads[]\"; filename=\"B.txt\"\r\n";
    body += "Content-Type: text/plain\r\n";
    body += "\r\n\r\n";
    body += "@22X";
    body += "222Y\r\n";
    body += "222Z\r222W\n2220\r\n666@\r\n";
    body += "------WebKitFormBoundaryvef1fLxmoUdYZWXp--\r\n";

    Path storage = Path.of("/tmp", "parser_test");
    storage.toFile().mkdirs();

    var results = parse("UTF-8", "Content-Type: multipart/form-data; boundary=----WebKitFormBoundaryvef1fLxmoUdYZWXp",
        new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)), storage);

    Assertions.assertEquals(results.size(), 1);
    List<Part> values = results.get("uploads[]");
    Assertions.assertEquals(values.size(), 2);

    var s = "\r\n";
    s += "@11X";
    s += "111Y\r\n";
    s += "111Z\rCCCC\nCCCC\r\nCCCCC@\r\n";

    Assertions.assertEquals(values.getFirst().contentType(), "text/plain");
    Assertions.assertArrayEquals(s.getBytes(StandardCharsets.UTF_8), Files.readAllBytes((values.getFirst().file()).toPath()),
        "file1 failed");

    s = "\r\n";
    s += "@22X";
    s += "222Y\r\n";
    s += "222Z\r222W\n2220\r\n666@";

    Assertions.assertEquals(values.get(1).contentType(), "text/plain");
    Assertions.assertArrayEquals(s.getBytes(StandardCharsets.UTF_8), Files.readAllBytes((values.get(1).file()).toPath()),
        "file2 failed");
  }

  @Test
  public void testBinary() throws IOException {
    String hex = // data generated using curl --form
        "0d 0a " + "2d 2d 2d 2d 2d 2d 2d 2d 2d 2d 2d 2d 2d 2d 2d 2d " // ----------------
            + "2d 2d 2d 2d 2d 2d 2d 2d 2d 2d 35 38 32 34 33 32 " // ----------582432
            + "38 64 62 37 65 32 33 30 61 35 0d 0a 43 6f 6e 74 " // 8db7e230a5..Cont
            + "65 6e 74 2d 44 69 73 70 6f 73 69 74 69 6f 6e 3a " // ent-Disposition:
            + "20 66 6f 72 6d 2d 64 61 74 61 3b 20 6e 61 6d 65 " // form-data; name
            + "3d 22 70 69 63 74 75 72 65 5b 75 70 6c 6f 61 64 " // ="picture[upload
            + "65 64 5f 64 61 74 61 5d 22 3b 20 66 69 6c 65 6e " // ed_data]"; filen
            + "61 6d 65 3d 22 73 6d 61 6c 6c 2e 70 6e 67 22 0d " // ame="small.png".
            + "0a 43 6f 6e 74 65 6e 74 2d 54 79 70 65 3a 20 69 " // .Content-Type: i
            + "6d 61 67 65 2f 70 6e 67 0d 0a 0d 0a 89 50 4e 47 " // mage/png.....PNG
            + "0d 0a 1a 0a 00 00 00 0d 49 48 44 52 00 00 01 00 " // ........IHDR....
            + "00 00 01 00 01 03 00 00 00 66 bc 3a 25 00 00 00 " // .........f.:%...
            + "03 50 4c 54 45 b5 d0 d0 63 04 16 ea 00 00 00 1f " // .PLTE...c.......
            + "49 44 41 54 68 81 ed c1 01 0d 00 00 00 c2 a0 f7 " // IDATh...........
            + "4f 6d 0e 37 a0 00 00 00 00 00 00 00 00 be 0d 21 " // Om.7...........!
            + "00 00 01 9a 60 e1 d5 00 00 00 00 49 45 4e 44 ae " // ....`......IEND.
            + "42 60 82 0d 0a 2d 2d 2d 2d 2d 2d 2d 2d 2d 2d 2d " // B`...-----------
            + "2d 2d 2d 2d 2d 2d 2d 2d 2d 2d 2d 2d 2d 2d 2d 35 " // ---------------5
            + "38 32 34 33 32 38 64 62 37 65 32 33 30 61 35 2d " // 824328db7e230a5-
            + "2d 0d 0a"; // -..

    ByteArrayOutputStream bos = new ByteArrayOutputStream();
    Arrays.stream(hex.split(" ")).map(s -> Integer.parseInt(s, 16)).forEach(bos::write);
    byte[] input = bos.toByteArray();

    String boundary = "------------------------5824328db7e230a5";

    Path storage = Path.of("/tmp", "parser_test");
    storage.toFile().mkdirs();

    var results =
        parse("UTF-8", "Content-Type: multipart/form-data; boundary=" + boundary, new ByteArrayInputStream(input), storage);

    Assertions.assertEquals(results.size(), 1);
    List<Part> values = results.get("picture[uploaded_data]");
    Assertions.assertEquals(values.size(), 1);

    Assertions.assertArrayEquals(Files.readAllBytes(Path.of("src/test/resources/small.png")),
        Files.readAllBytes((values.getFirst().file()).toPath()), "parse failed");
  }

  @Test
  public void testFormSample() throws IOException {
    var header =
        "Content-Type: multipart/form-data; boundary=4609619347543341391615453960832768302792558901106961879221078060666143";
    InputStream is = new FileInputStream("src/test/resources/formcapture.bin");

    Path storage = Path.of("/tmp", "parser_test");
    storage.toFile().mkdirs();

    var results = parse("UTF-8", header, is, storage);

    Assertions.assertEquals(results.size(), 1);
    List<Part> values = results.get("myfile");
    Assertions.assertEquals(values.getFirst().contentType(), "text/plain");
    Assertions.assertEquals(values.size(), 1);
  }

  @Test
  public void testMultiFileFormSample() throws IOException {
    var header =
        "Content-Type: multipart/form-data; boundary=3272795675667161718129978749685096647858670973388389520824539856822540";
    InputStream is = new FileInputStream("src/test/resources/multifile_formcapture.bin");

    Path storage = Path.of("/tmp", "parser_test");
    storage.toFile().mkdirs();

    var results = parse("UTF-8", header, is, storage);

    Assertions.assertEquals(results.size(), 2);
    List<Part> values = results.get("myfile");
    Assertions.assertEquals(values.getFirst().contentType(), "text/plain");
    Assertions.assertEquals(values.size(), 1);

    values = results.get("myfile2");
    Assertions.assertEquals(values.getFirst().contentType(), "image/png");
    Assertions.assertEquals(values.size(), 1);

  }

  /**
   * filename="" is what browsers send for a file input left empty: the
   * upload must succeed (part stored as a field), not crash with
   * the IOException sanitizeFilename raises for names that sanitize away
   */
  @Test
  public void testEmptyFilename() throws IOException {
    var body = "trash\r\n";
    body += "--boundary\r\n";
    body += "Content-Disposition: form-data; name=\"upload\"; filename=\"\"\r\n";
    body += "Content-Type: application/octet-stream\r\n";
    body += "\r\n\r\n";
    body += "\r\n--boundary--\r\n";

    Path storage = Path.of("/tmp", "parser_test");
    storage.toFile().mkdirs();

    var results = parse("UTF-8", "Content-Type: multipart/form-data; boundary=boundary",
        new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)), storage);

    Assertions.assertEquals(results.size(), 1);
    List<Part> values = results.get("upload");
    Assertions.assertEquals(values.size(), 1);
    Assertions.assertNull(values.getFirst().file(), "an empty filename must not create a file part");
  }

  /**
   * a filename that sanitizes away entirely (a traversal ending in a
   * separator) is a malformed upload: refused on the IOException channel so
   * the connection answers it as a client error, not a 500-shaped crash
   */
  @Test
  public void testUnsanitizableFilenameIsIoException() {
    String body = "--boundary\r\n" + "Content-Disposition: form-data; name=\"upload\"; filename=\"../\"\r\n"
        + "Content-Type: application/octet-stream\r\n" + "\r\npayload\r\n" + "--boundary--\r\n";

    Path storage = Path.of("/tmp", "parser_test");
    storage.toFile().mkdirs();

    Assertions.assertThrows(IOException.class, () -> parse("UTF-8", "Content-Type: multipart/form-data; boundary=boundary",
        new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)), storage));
  }

  /** the 16KB block scanner must carry a boundary that straddles two reads */
  @Test
  public void testBoundaryStraddlesBlockBoundary() throws IOException {
    // place the "\r\n--boundary" marker exactly across the 16384-byte read
    byte[] data = new byte[16380];
    Arrays.fill(data, (byte) 'x');
    ByteArrayOutputStream body = new ByteArrayOutputStream();
    body.write("--b\r\n".getBytes(StandardCharsets.UTF_8));
    body.write("Content-Disposition: form-data; name=\"f\"; filename=\"big.bin\"\r\n\r\n".getBytes(StandardCharsets.UTF_8));
    body.write(data);
    body.write("\r\n--b\r\n".getBytes(StandardCharsets.UTF_8));
    body.write("Content-Disposition: form-data; name=\"tail\"\r\n\r\nsecond".getBytes(StandardCharsets.UTF_8));
    body.write("\r\n--b--\r\n".getBytes(StandardCharsets.UTF_8));

    Path storage = Files.createTempDirectory("mp-block-test");
    var results = parse("UTF-8", "multipart/form-data; boundary=b", new ByteArrayInputStream(body.toByteArray()), storage);
    List<Part> files = results.get("f");
    Assertions.assertNotNull(files);
    Assertions.assertEquals(files.size(), 1);
    Assertions.assertNotNull(files.getFirst().file(), "large part must be stored as a file");
    Assertions.assertTrue(Arrays.equals(Files.readAllBytes(files.getFirst().file().toPath()), data),
        "part data must survive the block boundary byte-for-byte");
    Assertions.assertEquals(results.get("tail").getFirst().data(), "second", "headers after the boundary must still be parsed");
  }

  /**
   * RFC 2046 5.1.1 caps a boundary at 70 characters, and the cap is load bearing:
   * the copy loop carries a straddling marker inside one read block, so a boundary
   * longer than the block leaves the loop with nothing to read. connection.bufferSize
   * reaches the 512b floor, so the length has to be bounded by the protocol limit
   * rather than by whatever block size an operator picked
   */
  @Test
  public void testBoundaryLengthCap() throws IOException {
    String longest = "b".repeat(70);
    ByteArrayOutputStream body = new ByteArrayOutputStream();
    body.write(("--" + longest + "\r\n").getBytes(StandardCharsets.UTF_8));
    body.write("Content-Disposition: form-data; name=\"f\"\r\n\r\nvalue".getBytes(StandardCharsets.UTF_8));
    body.write(("\r\n--" + longest + "--\r\n").getBytes(StandardCharsets.UTF_8));
    byte[] bytes = body.toByteArray();
    Path storage = Files.createTempDirectory("mp-boundary-test");

    var results = parse("UTF-8", "multipart/form-data; boundary=" + longest, new ByteArrayInputStream(bytes), storage);
    Assertions.assertEquals(results.get("f").getFirst().data(), "value", "the longest legal boundary must parse");

    try {
      parse("UTF-8", "multipart/form-data; boundary=" + longest + "x", new ByteArrayInputStream(bytes), storage);
      Assertions.fail("a boundary past 70 characters must be refused");
    } catch (IOException expected) {
      Assertions.assertTrue(expected.getMessage().contains("70"), "the refusal must name the limit: " + expected.getMessage());
    }
  }

  /**
   * form.maxPartHeaderLineSize is a line length, not a hint: exactly the configured number of content
   * bytes parses and one more is refused. the bound used to be tested before the byte was read, so the
   * longest line that got through was limit + 1 and the refusal named a number the parser did not hold
   */
  @Test
  public void testPartHeaderLineSizeCapIsExact() throws IOException {
    Path storage = Files.createTempDirectory("mp-line-test");
    Properties props = new Properties();
    props.setProperty("form.maxPartHeaderLineSize", "128b");
    com.beeico.bixi.api.ServerConfig config = com.beeico.bixi.api.ServerConfig.from(props);

    Assertions.assertEquals(partWithHeaderLine(storage, config, 128).get("f").getFirst().data(), "value",
        "a line of exactly the configured limit must parse");
    try {
      partWithHeaderLine(storage, config, 129);
      Assertions.fail("one byte past the configured line limit must be refused");
    } catch (IOException expected) {
      Assertions.assertTrue(expected.getMessage().contains("128"), "the refusal must name the limit: " + expected.getMessage());
    }
  }

  /** one part carrying an {@code X-Pad} header line whose content is exactly {@code lineBytes} long */
  private static Map<String, List<Part>> partWithHeaderLine(Path storage, com.beeico.bixi.api.ServerConfig config,
      int lineBytes) throws IOException {
    String pad = "X-Pad: " + "a".repeat(lineBytes - "X-Pad: ".length());
    ByteArrayOutputStream body = new ByteArrayOutputStream();
    body.write("--b\r\n".getBytes(StandardCharsets.UTF_8));
    body.write("Content-Disposition: form-data; name=\"f\"\r\n".getBytes(StandardCharsets.UTF_8));
    body.write((pad + "\r\n").getBytes(StandardCharsets.UTF_8));
    body.write("\r\nvalue\r\n--b--\r\n".getBytes(StandardCharsets.UTF_8));
    return parse("UTF-8", "multipart/form-data; boundary=b", new ByteArrayInputStream(body.toByteArray()), storage, config);
  }

  /**
   * the other axis of the same abuse: form.maxPartHeaderCount is how many lines one part may carry, so
   * a stream of millions of short ones cannot outlast the per-line length cap. the count lived as an
   * unread literal until it joined the registry, and nothing drove it from a config
   */
  @Test
  public void testPartHeaderCountCapIsConfigurable() throws IOException {
    Path storage = Files.createTempDirectory("mp-count-test");
    Properties props = new Properties();
    props.setProperty("form.maxPartHeaderCount", "3");
    com.beeico.bixi.api.ServerConfig config = com.beeico.bixi.api.ServerConfig.from(props);

    Assertions.assertEquals(partWithHeaderLines(storage, config, 3).get("f").getFirst().data(), "value",
        "a part with exactly the configured number of header lines must parse");
    try {
      partWithHeaderLines(storage, config, 4);
      Assertions.fail("one header line past the configured count must be refused");
    } catch (IOException expected) {
      Assertions.assertTrue(expected.getMessage().contains("3"), "the refusal must name the limit: " + expected.getMessage());
    }
  }

  /** one part whose header block carries {@code lineCount} lines, the first being the disposition */
  private static Map<String, List<Part>> partWithHeaderLines(Path storage, com.beeico.bixi.api.ServerConfig config,
      int lineCount) throws IOException {
    ByteArrayOutputStream body = new ByteArrayOutputStream();
    body.write("--b\r\n".getBytes(StandardCharsets.UTF_8));
    body.write("Content-Disposition: form-data; name=\"f\"\r\n".getBytes(StandardCharsets.UTF_8));
    for (int extra = 1; extra < lineCount; extra++) {
      body.write(("X-Pad" + extra + ": v\r\n").getBytes(StandardCharsets.UTF_8));
    }
    body.write("\r\nvalue\r\n--b--\r\n".getBytes(StandardCharsets.UTF_8));
    return parse("UTF-8", "multipart/form-data; boundary=b", new ByteArrayInputStream(body.toByteArray()), storage, config);
  }

}
