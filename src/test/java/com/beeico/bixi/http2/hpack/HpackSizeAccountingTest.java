package com.beeico.bixi.http2.hpack;

import com.beeico.bixi.http2.Http2ErrorCode;
import com.beeico.bixi.http2.Http2Exception;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

/**
 * P0 HPACK accounting regressions: the dynamic table size must count UTF-8
 * wire bytes (RFC 7541 4.1), and the advertised SETTINGS_MAX_HEADER_LIST_SIZE
 * must be enforced against the DECODED field list, not the compressed block.
 */
public class HpackSizeAccountingTest {

  private static HeaderField field(String name, String value) {
    HeaderField f = new HeaderField();
    f.setName(name, name);
    f.setValue(value);
    return f;
  }

  /**
   * table limit 68: entries ("a","中")=36 bytes (1+3+32) and ("b","中")=36
   * and ("c","x")=34. byte accounting evicts a, then b, leaving only c.
   * UTF-16 accounting (String.length()) sizes the multibyte entries 34/34,
   * keeps b after adding c, and lands on b at index 62
   */
  @Test
  public void dynamicTableCountsUtf8Bytes() {
    HpackContext ctx = new HpackContext(68);
    ctx.addHeaderField(field("a", "中"));
    ctx.addHeaderField(field("b", "中"));
    ctx.addHeaderField(field("c", "x"));
    Assertions.assertEquals(ctx.getHeaderField(62).getName(), "c",
        "dynamic table size must count UTF-8 wire bytes, not UTF-16 code units");
  }

  /**
   * the decoded-size limit surfaces ENHANCE_YOUR_CALM once exceeded. it is
   * recorded rather than thrown from addHeaderField so the HPACK block still
   * decodes to its end (the dynamic table is connection-wide state)
   */
  @Test
  public void decodedHeaderListLimitEnforced() {
    HeaderFieldValidator list = new HeaderFieldValidator(80);
    try {
      list.addHeaderField(field("a", "x")); // 35 bytes
      list.addHeaderField(field("b", "a".repeat(60))); // 93 bytes -> 128 total
      list.validate();
      Assertions.fail("decoded header list over the limit must be rejected");
    } catch (Http2Exception e) {
      Assertions.assertEquals(e.getErrorCode(), Http2ErrorCode.ENHANCE_YOUR_CALM);
    }
  }

  /**
   * a field that compresses below the limit but decodes above it must be
   * rejected: the raw block is 64 bytes, the decoded field 93. the block still
   * decodes fully - only validate() reports it
   */
  @Test
  public void decodedSizeEnforcedBeyondCompressedBlock() throws Http2Exception {
    byte[] block = literal("a", "a".repeat(60));
    Assertions.assertTrue(block.length < 80, "the compressed block must sit under the limit");
    HpackContext ctx = new HpackContext(4096);
    HeaderFieldValidator list = new HeaderFieldValidator(80);
    list.reset();
    ctx.decodeInto(block, list);
    try {
      list.validate();
      Assertions.fail("a decoded list over the limit must be rejected even when compressed");
    } catch (Http2Exception e) {
      Assertions.assertEquals(e.getErrorCode(), Http2ErrorCode.ENHANCE_YOUR_CALM);
    }
  }

  /** literal-without-indexing, no Huffman, plain length-prefixed pairs */
  private static byte[] literal(String name, String value) {
    byte[] n = name.getBytes(StandardCharsets.US_ASCII);
    byte[] v = value.getBytes(StandardCharsets.US_ASCII);
    byte[] block = new byte[1 + 1 + n.length + 1 + v.length];
    int i = 0;
    block[i++] = 0x00;
    block[i++] = (byte) n.length;
    System.arraycopy(n, 0, block, i, n.length);
    i += n.length;
    block[i++] = (byte) v.length;
    System.arraycopy(v, 0, block, i, v.length);
    return block;
  }

}
