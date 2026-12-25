package com.beeico.bixi.http2.hpack;

import com.beeico.bixi.http2.Http2Exception;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

/**
 * Huffman decoding against the RFC 7541 appendix vectors, plus the two
 * regressions found while rewriting the decoder: decoded output longer than the input, and invalid padding.
 */
public class HuffmanCodecTest {

  @Test
  public void testRfc7541Vectors() throws Exception {
    // appendix C.4.1 - C.4.4
    Assertions.assertEquals(HuffmanCodec.decode(hex("f1e3c2e5f23a6ba0ab90f4ff")), "www.example.com");
    Assertions.assertEquals(HuffmanCodec.decode(hex("a8eb10649cbf")), "no-cache");
    Assertions.assertEquals(HuffmanCodec.decode(hex("25a849e95ba97d7f")), "custom-key");
    Assertions.assertEquals(HuffmanCodec.decode(hex("25a849e95bb8e8b4bf")), "custom-value");
  }

  @Test
  public void testDecodedOutputLongerThanInput() throws Exception {
    // 5 zero bytes = 40 bits = 8 five-bit '0' symbols: the decoded output
    // (8 bytes) is longer than the input (5 bytes), which once overflowed
    // a buffer sized to "output <= input"
    Assertions.assertEquals(HuffmanCodec.decode(new byte[5]), "00000000");
  }

  @Test
  public void testInvalidPaddingRejected() throws Exception {
    Assertions.assertThrows(Http2Exception.class, () -> {
      // 0x00 = '0' (5 bits) + 3 zero bits: padding must be the EOS prefix
      // (all ones, fewer than 8 bits) per RFC 7541 5.2
      HuffmanCodec.decode(new byte[] {0x00});
    });
  }

  @Test
  public void testEosSymbolRejected() throws Exception {
    Assertions.assertThrows(Http2Exception.class, () -> {
      // 0xFF... is the prefix of the 30+ bit EOS symbol: decoding it must
      // fail rather than produce data
      HuffmanCodec.decode(new byte[] {(byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF});
    });
  }

  /**
   * the encoder must reproduce the RFC 7541 appendix C vectors bit-exactly
   * (they are canonical codes from the same table)
   */
  @Test
  public void testEncodeMatchesRfcVectors() {
    Assertions.assertEquals(toHex(HuffmanCodec.encode("www.example.com".getBytes(java.nio.charset.StandardCharsets.UTF_8))),
        "f1e3c2e5f23a6ba0ab90f4ff");
    Assertions.assertEquals(toHex(HuffmanCodec.encode("no-cache".getBytes(java.nio.charset.StandardCharsets.UTF_8))),
        "a8eb10649cbf");
    Assertions.assertEquals(toHex(HuffmanCodec.encode("custom-key".getBytes(java.nio.charset.StandardCharsets.UTF_8))),
        "25a849e95ba97d7f");
    Assertions.assertEquals(toHex(HuffmanCodec.encode("custom-value".getBytes(java.nio.charset.StandardCharsets.UTF_8))),
        "25a849e95bb8e8b4bf");
  }

  /** encode -> decode round trip over representative payloads */
  @Test
  public void testEncodeDecodeRoundTrip() throws Exception {
    String[] samples = {"", "a", "www.example.com", "0123456789".repeat(20), "值中文多字节".repeat(10), "mixed ASCII éü and CJK 中文",
        new String(java.util.Arrays.copyOf(new byte[512], 512), java.nio.charset.StandardCharsets.ISO_8859_1),};
    for (String s : samples) {
      byte[] raw = s.getBytes(java.nio.charset.StandardCharsets.UTF_8);
      byte[] encoded = HuffmanCodec.encode(raw);
      Assertions.assertEquals(HuffmanCodec.decode(encoded), s, "round trip failed for: " + s);
      Assertions.assertEquals(HuffmanCodec.encodedLength(raw), encoded.length);
    }
  }

  private static String toHex(byte[] bytes) {
    StringBuilder sb = new StringBuilder(bytes.length * 2);
    for (byte b : bytes) {
      sb.append(String.format("%02x", b));
    }
    return sb.toString();
  }

  private static byte[] hex(String s) {
    int len = s.length() / 2;
    byte[] out = new byte[len];
    for (int i = 0; i < len; i++) {
      out[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
    }
    return out;
  }

}
